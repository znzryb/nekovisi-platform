package com.contesthelper.service;

import com.contesthelper.model.*;
import com.contesthelper.repository.*;
import com.contesthelper.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 座位分配服务 — 对应 services/seat_assignment.py。
 * Hamilton 最大余数法加权分配 + 机房内随机/顺序选座。
 */
@Service
public class SeatAssignmentService {

    private final ContestRepository contests;
    private final RegistrationRepository registrations;
    private final RegistrationFormRepository forms;
    private final GroupRoomMappingRepository groupRoomMappings;
    private final ContestRoomRepository contestRooms;
    private final RoomRepository rooms;
    private final SeatRepository seats;
    private final SeatAssignmentRepository seatAssignments;
    private final ContestAccountRepository contestAccounts;

    public SeatAssignmentService(ContestRepository contests,
                                 RegistrationRepository registrations,
                                 RegistrationFormRepository forms,
                                 GroupRoomMappingRepository groupRoomMappings,
                                 ContestRoomRepository contestRooms,
                                 RoomRepository rooms,
                                 SeatRepository seats,
                                 SeatAssignmentRepository seatAssignments,
                                 ContestAccountRepository contestAccounts) {
        this.contests = contests;
        this.registrations = registrations;
        this.forms = forms;
        this.groupRoomMappings = groupRoomMappings;
        this.contestRooms = contestRooms;
        this.rooms = rooms;
        this.seats = seats;
        this.seatAssignments = seatAssignments;
        this.contestAccounts = contestAccounts;
    }

    /**
     * 按可用座位数加权分配人数到各机房（Hamilton 最大余数法）。
     *
     * @param total          需要分配的总人数
     * @param roomCapacities {room_id: available_seat_count}
     * @return {room_id: allocated_count}，保证 sum(values) == total
     */
    public Map<Long, Integer> weightedDistribute(int total, Map<Long, Integer> roomCapacities) {
        Map<Long, Integer> zeroMap = new LinkedHashMap<>();
        for (Long rid : roomCapacities.keySet()) {
            zeroMap.put(rid, 0);
        }
        if (roomCapacities.isEmpty() || total <= 0) {
            return zeroMap;
        }
        long totalCapacity = 0;
        for (int cap : roomCapacities.values()) {
            totalCapacity += cap;
        }
        if (totalCapacity == 0) {
            return zeroMap;
        }

        // 计算精确配额
        Map<Long, Double> quotas = new LinkedHashMap<>();
        for (Map.Entry<Long, Integer> e : roomCapacities.entrySet()) {
            quotas.put(e.getKey(), (e.getValue() / (double) totalCapacity) * total);
        }

        // 取整数部分
        Map<Long, Integer> allocation = new LinkedHashMap<>();
        int sum = 0;
        for (Map.Entry<Long, Double> e : quotas.entrySet()) {
            int floor = (int) Math.floor(e.getValue());
            allocation.put(e.getKey(), floor);
            sum += floor;
        }

        // 用最大余数法分配剩余名额
        int remainder = total - sum;
        if (remainder > 0) {
            List<Map.Entry<Long, Double>> fractional = new ArrayList<>(quotas.entrySet());
            fractional.sort(Comparator.comparingDouble((Map.Entry<Long, Double> e) -> e.getValue() - Math.floor(e.getValue()))
                    .reversed());
            for (int i = 0; i < remainder && i < fractional.size(); i++) {
                Long rid = fractional.get(i).getKey();
                allocation.put(rid, allocation.get(rid) + 1);
            }
        }
        return allocation;
    }

    /**
     * 统一实现：从报名记录中过滤掉已分配（账号/座位）的记录 — 对应 Python get_unassigned_registrations。
     * AccountGenerator 与 SeatAssignmentService 共用此过滤逻辑，避免重复实现。
     */
    public static List<Registration> filterExcluded(List<Registration> all, Collection<Long> excludedIds) {
        if (all == null || all.isEmpty()) {
            return new ArrayList<>();
        }
        Set<Long> excluded = excludedIds == null ? Set.of() : new HashSet<>(excludedIds);
        List<Registration> result = new ArrayList<>();
        for (Registration r : all) {
            if (!excluded.contains(r.getId())) {
                result.add(r);
            }
        }
        return result;
    }

    /** 获取该比赛关联报名表中尚未分配座位的选手 — 对应 get_unassigned_registrations */
    public List<Registration> getUnassignedRegistrations(Contest contest) {
        return filterExcluded(
                registrations.findByFormIdOrderByIdAsc(contest.getFormId()),
                seatAssignments.findRegistrationIdsByContestId(contest.getId()));
    }

    /** 获取某机房中尚未被该比赛占用的座位 — 对应 get_available_seats */
    public List<Seat> getAvailableSeats(Long contestId, Long roomId) {
        // 已占用的 seat_id
        Set<Long> occupiedIds = new HashSet<>(seatAssignments.findSeatIdsByContestId(contestId));
        // 该机房所有座位
        List<Seat> allSeats = seats.findByRoomIdOrderBySortOrder(roomId);
        List<Seat> result = new ArrayList<>();
        for (Seat s : allSeats) {
            if (s.getSeatNo() != null && s.getSeatNo() > 0 && !s.isDisabled() && !occupiedIds.contains(s.getId())) {
                result.add(s);
            }
        }
        result.sort(Comparator.comparing(Seat::getSeatNo).thenComparing(Seat::getId));
        return result;
    }

    /**
     * 执行座位分配 — 对应 assign_seats_for_contest。
     *
     * <p>1. 如果 force_reassign=True 且状态为 preparing，清除所有现有分配
     * <p>2. 获取未分配的选手，按组别分组
     * <p>3. 对每个组别，获取映射的机房和可用座位
     * <p>4. 按容量加权分配人数，机房内随机或顺序选座
     *
     * @param mode "random" 随机选座, "sequential" 按座位顺序分配
     * @return {"assigned_count": int, "errors": list[str]}
     */
    @Transactional
    public Map<String, Object> assignSeatsForContest(Long contestId, boolean forceReassign, String mode) {
        Contest contest = contests.findLockedById(contestId).orElse(null);
        if (contest == null) {
            return result(0, List.of("比赛不存在"));
        }

        if (!List.of("preparing", "running").contains(contest.getStatus())) throw com.contesthelper.exception.ApiException.conflict("当前比赛状态不允许排位");
        if (!List.of("random", "sequential", "row_spaced", "grid_spaced").contains(mode)) throw com.contesthelper.exception.ApiException.badRequest("无效分配方式");

        // force_reassign 只在 preparing 状态允许
        if (forceReassign) {
            if (!"preparing".equals(contest.getStatus())) {
                return result(0, List.of("只有赛前状态可以全量重分配"));
            }

        }

        // 获取报名表信息（用于提取组别字段）
        RegistrationForm form = forms.findById(contest.getFormId()).orElse(null);
        if (form == null) {
            return result(0, List.of("关联的报名表不存在"));
        }
        Map<String, Object> sourceGroups = form.getSourceGroups() == null ? new HashMap<>() : form.getSourceGroups();

        // 获取未分配的选手
        List<Registration> unassigned = forceReassign ? registrations.findByFormIdOrderByIdAsc(contest.getFormId()) : getUnassignedRegistrations(contest);
        if (unassigned.isEmpty() && !forceReassign) {
            return result(0, List.of());
        }

        // 按组别分组
        Map<String, List<Registration>> groups = new LinkedHashMap<>();
        for (Registration reg : unassigned) {
            Object gv = sourceGroups.get(reg.getSource());
            String groupValue = gv == null ? "" : String.valueOf(gv);
            if (groupValue == null || groupValue.isBlank()) {
                groupValue = "__default__";
            }
            groups.computeIfAbsent(groupValue, k -> new ArrayList<>()).add(reg);
        }

        // 获取组别-机房映射
        Map<String, List<Long>> groupRooms = new HashMap<>();
        for (GroupRoomMapping m : groupRoomMappings.findByContestId(contestId)) {
            groupRooms.computeIfAbsent(m.getGroupName(), k -> new ArrayList<>()).add(m.getRoomId());
        }

        List<String> errors = new ArrayList<>();
        int assignedCount = 0;
        List<SeatAssignment> planned = new ArrayList<>();
        Set<Long> reserved = new HashSet<>();
        Set<Long> dbOccupiedSeatIds = forceReassign
                ? Set.of()
                : new HashSet<>(seatAssignments.findSeatIdsByContestId(contestId));
        boolean isSpacedMode = "row_spaced".equals(mode) || "grid_spaced".equals(mode);

        for (Map.Entry<String, List<Registration>> groupEntry : groups.entrySet()) {
            String groupName = groupEntry.getKey();
            List<Registration> registrations = groupEntry.getValue();

            // 查找该组别映射的机房
            List<Long> roomIds = groupRooms.get(groupName);
            if (roomIds == null || roomIds.isEmpty()) {
                if ("__default__".equals(groupName) && sourceGroups.isEmpty()) {
                    // 没有 source_groups 配置时，使用所有比赛关联的机房
                    roomIds = new ArrayList<>();
                    for (ContestRoom cr : contestRooms.findByContestId(contestId)) {
                        roomIds.add(cr.getRoomId());
                    }
                } else if ("__default__".equals(groupName)) {
                    // 有 source_groups 配置但某些选手的数据源不在配置中
                    errors.add(String.format("有 %d 名选手的数据源未配置组别，无法分配", registrations.size()));
                    continue;
                } else {
                    errors.add(String.format("组别「%s」未配置机房映射，%d 名选手未分配", groupName, registrations.size()));
                    continue;
                }
            }

            // 校验机房可用性：空/无编号/有重号 → 不参与本次分配（用 SeatAvailabilityCalculator 统一规则）
            List<Long> problematicRoomIds = new ArrayList<>();
            for (Long roomId : roomIds) {
                com.contesthelper.model.Room room = rooms.findById(roomId).orElse(null);
                if (room == null) {
                    problematicRoomIds.add(roomId);
                    errors.add(String.format("机房 #%d 不存在", roomId));
                    continue;
                }
                List<Seat> roomSeats = seats.findByRoomIdOrderBySortOrder(roomId);
                SeatAvailabilityCalculator.AvailabilityResult av =
                    SeatAvailabilityCalculator.compute(roomSeats);
                if (!av.assignable) {
                    problematicRoomIds.add(roomId);
                    String reason = switch (av.assignableIssue) {
                        case "empty" -> String.format("机房「%s」没有座位，无法用于比赛座位分配", room.getName());
                        case "no_numbers" -> String.format("机房「%s」有座位但均未编号，无法用于比赛座位分配", room.getName());
                        case "duplicate_numbers" -> String.format("机房「%s」存在重复座位编号，无法用于比赛座位分配", room.getName());
                        case "all_disabled" -> String.format("机房「%s」的所有已编号座位均已故障禁用，无法用于比赛座位分配", room.getName());
                        default -> String.format("机房「%s」不可用于比赛座位分配", room.getName());
                    };
                    errors.add(reason);
                }
            }
            // 剔除有问题机房后再分配
            if (!problematicRoomIds.isEmpty()) {
                roomIds = new ArrayList<>(roomIds);
                roomIds.removeAll(problematicRoomIds);
            }

            if (roomIds.isEmpty()) {
                errors.add(String.format("组别「%s」没有可用机房，%d 名选手未分配", groupName, registrations.size()));
                continue;
            }

            // 获取各机房可用座位数
            Map<Long, Integer> roomCapacities = new LinkedHashMap<>();
            Map<Long, List<Seat>> roomAvailableSeats = new HashMap<>();
            for (Long roomId : roomIds) {
                List<Seat> allRoomSeats = seats.findByRoomIdOrderBySortOrder(roomId);
                List<Seat> available = allRoomSeats.stream()
                        .filter(s -> s.getSeatNo() != null && s.getSeatNo() > 0 && !s.isDisabled())
                        .filter(s -> !dbOccupiedSeatIds.contains(s.getId()) && !reserved.contains(s.getId()))
                        .sorted(Comparator.comparing(Seat::getSeatNo).thenComparing(Seat::getId))
                        .toList();
                if (isSpacedMode) {
                    List<Seat> occupiedInRoom = allRoomSeats.stream()
                            .filter(s -> dbOccupiedSeatIds.contains(s.getId()) || reserved.contains(s.getId()))
                            .toList();
                    available = selectSpacedSeats(available, occupiedInRoom, mode);
                }
                roomCapacities.put(roomId, available.size());
                roomAvailableSeats.put(roomId, available);
            }

            int totalAvailable = 0;
            for (int cap : roomCapacities.values()) {
                totalAvailable += cap;
            }
            int need = registrations.size();

            if (totalAvailable < need) {
                int shortage = need - totalAvailable;
                if ("row_spaced".equals(mode)) {
                    errors.add(String.format("座位不足（同排间隔模式）：「%s」组还需 %d 个可用间隔座位。请追加机房或改用其他分配方式。", groupName, shortage));
                } else if ("grid_spaced".equals(mode)) {
                    errors.add(String.format("座位不足（前后左右间隔模式）：「%s」组还需 %d 个可用间隔座位。请追加机房或改用其他分配方式。", groupName, shortage));
                } else {
                    errors.add(String.format("座位不足：「%s」组还需 %d 个座位。请为该组别追加机房后重试。", groupName, shortage));
                }
                // 分配能分配的部分
                need = totalAvailable;
                if (need == 0) {
                    continue;
                }
            }

            // Hamilton 加权分配
            Map<Long, Integer> allocation = weightedDistribute(need, roomCapacities);

            // 选手顺序（随机与间隔防作弊模式均打乱选手顺序）
            List<Registration> toAssign = new ArrayList<>(registrations.subList(0, need));
            if ("random".equals(mode) || isSpacedMode) {
                Collections.shuffle(toAssign);
            }

            int idx = 0;
            for (Map.Entry<Long, Integer> allocEntry : allocation.entrySet()) {
                int count = allocEntry.getValue();
                if (count == 0) {
                    continue;
                }
                List<Seat> availableSeats = roomAvailableSeats.get(allocEntry.getKey());
                // 选座方式
                List<Seat> selectedSeats;
                if ("random".equals(mode)) {
                    selectedSeats = randomSample(availableSeats, Math.min(count, availableSeats.size()));
                } else {
                    selectedSeats = availableSeats.subList(0, Math.min(count, availableSeats.size()));
                }

                for (Seat seat : selectedSeats) {
                    if (idx >= toAssign.size()) {
                        break;
                    }
                    Registration reg = toAssign.get(idx);
                    SeatAssignment assignment = SeatAssignment.builder()
                            .contestId(contestId)
                            .registrationId(reg.getId())
                            .seatId(seat.getId())
                            .createdAt(LocalDateTime.now())
                            .build();
                    planned.add(assignment);
                    reserved.add(seat.getId());
                    idx++;
                    assignedCount++;
                }
            }
        }

        // A failed full plan must leave the old seating untouched.
        if (forceReassign && !errors.isEmpty()) return result(0, errors);
        // 记录重排前每位选手的实际 seat_id，用于判断哪些已推送账号换了物理座位
        Map<Long, Long> prevRegSeatId = new HashMap<>();
        for (SeatAssignment oldSa : seatAssignments.findByContestId(contestId)) {
            if (oldSa.getRegistrationId() != null) {
                prevRegSeatId.put(oldSa.getRegistrationId(), oldSa.getSeatId());
            }
        }
        if (forceReassign) {
            contestAccounts.clearSeatAssignmentIds(contestId);
            seatAssignments.deleteByContestId(contestId);
            seatAssignments.flush();
        }
        for (SeatAssignment assignment : planned) seatAssignments.save(assignment);

        // 重新关联已有账号的 seat_assignment_id（通过 registration_id 匹配）
        // Relink every push status; pushed/failed accounts retain the same credentials.
        // 若已推送账号的物理座位发生变化（首次落座或换座），自动标记为 pending 以便原地同步 DOMjudge location。
        List<ContestAccount> existingAccounts =
                contestAccounts.findByContestId(contestId);
        if (!existingAccounts.isEmpty()) {
            Set<Long> regIds = existingAccounts.stream()
                .map(ContestAccount::getRegistrationId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
            Map<Long, SeatAssignment> regToAssignment = new HashMap<>();
            if (!regIds.isEmpty()) {
                for (SeatAssignment a : seatAssignments.findByContestIdAndRegistrationIdIn(contestId, regIds)) {
                    regToAssignment.put(a.getRegistrationId(), a);
                }
            }
            for (ContestAccount acc : existingAccounts) {
                SeatAssignment newSa = regToAssignment.get(acc.getRegistrationId());
                if (newSa != null) {
                    acc.setSeatAssignmentId(newSa.getId());
                    Long prevSeatId = prevRegSeatId.get(acc.getRegistrationId());
                    if ("pushed".equals(acc.getPushStatus()) && !Objects.equals(prevSeatId, newSa.getSeatId())) {
                        acc.setPushStatus("pending");
                    }
                    contestAccounts.save(acc);
                }
            }
        }

        return result(assignedCount, errors);
    }

    /**
     * 手动为选手指定座位、移座或与目标座位上的选手互换座位（支持跨机房）。
     *
     * <p>规则：
     * <ul>
     *   <li>仅 {@code preparing} / {@code running} 状态允许手动调座；</li>
     *   <li>目标座位必须属于当前比赛关联的机房，且为有效编号座位（{@code seatNo > 0}）；</li>
     *   <li>目标为空座：未分配选手直接落座，已落座选手直接移座；</li>
     *   <li>目标已被另一选手占用：已落座选手且 {@code swapIfOccupied=true} 时原子互换两人物理座位；未分配选手不可直接覆盖已占座位；</li>
     *   <li>调座后自动同步关联 {@code ContestAccount.seatAssignmentId}，并将已推送（{@code pushed}）的账号标记为 {@code pending} 以便增量同步 DOMjudge location。</li>
     * </ul>
     */
    @Transactional
    public Map<String, Object> manualAssignOrSwap(Long contestId, Long registrationId, Long seatId, boolean swapIfOccupied) {
        Contest contest = contests.findLockedById(contestId)
                .orElseThrow(() -> com.contesthelper.exception.ApiException.notFound("比赛不存在"));
        if (!List.of("preparing", "running").contains(contest.getStatus())) {
            throw com.contesthelper.exception.ApiException.conflict("当前比赛状态不允许手动调整座位");
        }
        if (registrationId == null || seatId == null) {
            throw com.contesthelper.exception.ApiException.badRequest("选手 ID 与目标座位 ID 不能为空");
        }

        Registration reg = registrations.findById(registrationId)
                .orElseThrow(() -> com.contesthelper.exception.ApiException.notFound("选手报名记录不存在"));
        if (!Objects.equals(reg.getFormId(), contest.getFormId())) {
            throw com.contesthelper.exception.ApiException.badRequest("该选手不属于当前比赛的报名表");
        }

        Seat targetSeat = seats.findById(seatId)
                .orElseThrow(() -> com.contesthelper.exception.ApiException.notFound("目标座位不存在"));
        if (targetSeat.getSeatNo() == null || targetSeat.getSeatNo() <= 0) {
            throw com.contesthelper.exception.ApiException.badRequest("目标座位未编号或为故障占位格，无法落座");
        }
        if (targetSeat.isDisabled()) {
            String reasonSuffix = targetSeat.getDisabledReason() != null && !targetSeat.getDisabledReason().isBlank()
                    ? "（" + targetSeat.getDisabledReason() + "）"
                    : "";
            throw com.contesthelper.exception.ApiException.badRequest("目标座位已标记故障禁用" + reasonSuffix + "，无法落座");
        }
        Set<Long> contestRoomIds = contestRooms.findByContestId(contestId).stream()
                .map(ContestRoom::getRoomId)
                .collect(Collectors.toSet());
        if (!contestRoomIds.contains(targetSeat.getRoomId())) {
            throw com.contesthelper.exception.ApiException.badRequest("目标座位所在机房未关联到当前比赛");
        }

        SeatAssignment fromSa = seatAssignments.findByContestIdAndRegistrationId(contestId, registrationId).orElse(null);
        SeatAssignment targetSa = seatAssignments.findByContestIdAndSeatId(contestId, seatId).orElse(null);

        String action;
        List<Long> affectedRegIds = new ArrayList<>();
        int markedPending = 0;

        if (fromSa != null && Objects.equals(fromSa.getSeatId(), seatId)) {
            action = "unchanged";
        } else if (targetSa == null) {
            if (fromSa == null) {
                SeatAssignment created = seatAssignments.saveAndFlush(SeatAssignment.builder()
                        .contestId(contestId)
                        .registrationId(registrationId)
                        .seatId(seatId)
                        .createdAt(LocalDateTime.now())
                        .build());
                action = "assigned";
                affectedRegIds.add(registrationId);
                markedPending += syncAccountsForRegistrationSeat(contestId, registrationId, created.getId(), true);
            } else {
                fromSa.setSeatId(seatId);
                seatAssignments.saveAndFlush(fromSa);
                action = "moved";
                affectedRegIds.add(registrationId);
                markedPending += syncAccountsForRegistrationSeat(contestId, registrationId, fromSa.getId(), true);
            }
        } else {
            if (fromSa == null) {
                throw com.contesthelper.exception.ApiException.conflict("目标座位已被其他选手占用，请选择空座或先将其移出");
            }
            if (!swapIfOccupied) {
                throw com.contesthelper.exception.ApiException.conflict("目标座位已被其他选手占用");
            }
            Long oldSeatId = fromSa.getSeatId();
            Long otherRegId = targetSa.getRegistrationId();
            // 利用 PostgreSQL 允许多个 NULL 的唯一约束特性，安全原子互换 seat_id 且保留原 assignment id。
            targetSa.setSeatId(null);
            seatAssignments.saveAndFlush(targetSa);
            fromSa.setSeatId(seatId);
            seatAssignments.saveAndFlush(fromSa);
            targetSa.setSeatId(oldSeatId);
            seatAssignments.saveAndFlush(targetSa);

            action = "swapped";
            affectedRegIds.add(registrationId);
            markedPending += syncAccountsForRegistrationSeat(contestId, registrationId, fromSa.getId(), true);
            if (otherRegId != null) {
                affectedRegIds.add(otherRegId);
                markedPending += syncAccountsForRegistrationSeat(contestId, otherRegId, targetSa.getId(), true);
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("action", action);
        out.put("affected_registration_ids", affectedRegIds);
        out.put("accounts_marked_pending", markedPending);
        return out;
    }

    /**
     * 撤销单个选手的座位分配，将其退回待分配池。
     * 赛中（running）已推送到 OJ 的选手禁止直接撤空座位（请直接移座或互换，避免 OJ 位置信息丢失）。
     */
    @Transactional
    public Map<String, Object> unassignSeat(Long contestId, Long assignmentId) {
        Contest contest = contests.findLockedById(contestId)
                .orElseThrow(() -> com.contesthelper.exception.ApiException.notFound("比赛不存在"));
        if (!List.of("preparing", "running").contains(contest.getStatus())) {
            throw com.contesthelper.exception.ApiException.conflict("当前比赛状态不允许撤销座位");
        }
        SeatAssignment sa = seatAssignments.findByContestIdAndId(contestId, assignmentId)
                .orElseThrow(() -> com.contesthelper.exception.ApiException.notFound("座位分配记录不存在"));
        Long regId = sa.getRegistrationId();
        int markedPending = 0;
        if (regId != null) {
            List<ContestAccount> accounts = contestAccounts.findByContestIdAndRegistrationIdIn(contestId, List.of(regId));
            boolean hasPushed = accounts.stream().anyMatch(a -> "pushed".equals(a.getPushStatus()));
            if ("running".equals(contest.getStatus()) && hasPushed) {
                throw com.contesthelper.exception.ApiException.conflict("赛中已推送到 OJ 的选手不能直接撤空座位，请直接移座或与其他选手互换");
            }
            for (ContestAccount acc : accounts) {
                acc.setSeatAssignmentId(null);
                if ("pushed".equals(acc.getPushStatus())) {
                    acc.setPushStatus("pending");
                    acc.setPushError(null);
                    markedPending++;
                }
                contestAccounts.save(acc);
            }
        }
        seatAssignments.delete(sa);
        seatAssignments.flush();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("registration_id", regId);
        out.put("accounts_marked_pending", markedPending);
        return out;
    }

    private int syncAccountsForRegistrationSeat(Long contestId, Long registrationId, Long seatAssignmentId, boolean seatChanged) {
        if (registrationId == null) return 0;
        List<ContestAccount> accounts = contestAccounts.findByContestIdAndRegistrationIdIn(contestId, List.of(registrationId));
        int markedPending = 0;
        for (ContestAccount acc : accounts) {
            acc.setSeatAssignmentId(seatAssignmentId);
            if (seatChanged && "pushed".equals(acc.getPushStatus())) {
                acc.setPushStatus("pending");
                acc.setPushError(null);
                markedPending++;
            }
            contestAccounts.save(acc);
        }
        return markedPending;
    }

    /**
     * 在不规则/分段 2D 机房上按间隔规则选出最大可用座位集（已考虑既有占用座位与跨组保留座位）。
     *
     * <ul>
     *   <li>{@code row_spaced}: 同排左右不相邻（y 相同且 |x1-x2|==1 禁止），前后不限；按连续横段取 0,2,4... 为精确最大独立集。</li>
     *   <li>{@code grid_spaced}: 前后左右均不相邻（|x1-x2|+|y1-y2|==1 禁止）；网格图天然二分，
     *       对每个 4-连通分量求二分图最大匹配（König 定理）得出精确最大独立集；当单色棋盘已达最优时优先返回规整棋盘。</li>
     * </ul>
     */
    public static List<Seat> selectSpacedSeats(List<Seat> available, Collection<Seat> occupiedSeats, String mode) {
        if (available == null || available.isEmpty()) {
            return List.of();
        }
        Set<Long> blockedCoords = new HashSet<>();
        if (occupiedSeats != null) {
            for (Seat occ : occupiedSeats) {
                if (occ.getX() == null || occ.getY() == null) continue;
                int ox = occ.getX(), oy = occ.getY();
                blockedCoords.add(coordKey(ox, oy));
                blockedCoords.add(coordKey(ox - 1, oy));
                blockedCoords.add(coordKey(ox + 1, oy));
                if ("grid_spaced".equals(mode)) {
                    blockedCoords.add(coordKey(ox, oy - 1));
                    blockedCoords.add(coordKey(ox, oy + 1));
                }
            }
        }
        List<Seat> candidates = new ArrayList<>();
        for (Seat s : available) {
            if (s.getX() == null || s.getY() == null) continue;
            if (!blockedCoords.contains(coordKey(s.getX(), s.getY()))) {
                candidates.add(s);
            }
        }
        if (candidates.isEmpty()) {
            return List.of();
        }

        List<Seat> chosen;
        if ("row_spaced".equals(mode)) {
            chosen = selectRowSpaced(candidates);
        } else if ("grid_spaced".equals(mode)) {
            chosen = selectGridSpaced(candidates);
        } else {
            chosen = candidates;
        }
        chosen.sort(Comparator.comparing(Seat::getSeatNo, Comparator.nullsLast(Integer::compareTo))
                .thenComparing(Seat::getId, Comparator.nullsLast(Long::compareTo)));
        return chosen;
    }

    private static List<Seat> selectRowSpaced(List<Seat> candidates) {
        Map<Integer, List<Seat>> byRow = new TreeMap<>();
        for (Seat s : candidates) {
            byRow.computeIfAbsent(s.getY(), k -> new ArrayList<>()).add(s);
        }
        List<Seat> out = new ArrayList<>();
        for (List<Seat> row : byRow.values()) {
            row.sort(Comparator.comparingInt(Seat::getX));
            Integer lastPickedX = null;
            for (Seat s : row) {
                if (lastPickedX == null || s.getX() - lastPickedX > 1) {
                    out.add(s);
                    lastPickedX = s.getX();
                }
            }
        }
        return out;
    }

    private static List<Seat> selectGridSpaced(List<Seat> candidates) {
        int n = candidates.size();
        Map<Long, Integer> coordToIdx = new HashMap<>(n * 2);
        for (int i = 0; i < n; i++) {
            Seat s = candidates.get(i);
            coordToIdx.put(coordKey(s.getX(), s.getY()), i);
        }

        boolean[] visited = new boolean[n];
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        List<Seat> out = new ArrayList<>();

        for (int i = 0; i < n; i++) {
            if (visited[i]) continue;
            List<Integer> comp = new ArrayList<>();
            ArrayDeque<Integer> q = new ArrayDeque<>();
            q.add(i);
            visited[i] = true;
            while (!q.isEmpty()) {
                int u = q.poll();
                comp.add(u);
                Seat su = candidates.get(u);
                for (int[] d : dirs) {
                    Integer nb = coordToIdx.get(coordKey(su.getX() + d[0], su.getY() + d[1]));
                    if (nb != null && !visited[nb]) {
                        visited[nb] = true;
                        q.add(nb);
                    }
                }
            }
            out.addAll(solveBipartiteComponentMis(candidates, comp, coordToIdx));
        }
        return out;
    }

    /** 二分图连通分量精确最大独立集（Kuhn 最大匹配 + König 交替路构造）。 */
    private static List<Seat> solveBipartiteComponentMis(List<Seat> candidates,
                                                         List<Integer> comp,
                                                         Map<Long, Integer> coordToIdx) {
        List<Integer> even = new ArrayList<>();
        List<Integer> odd = new ArrayList<>();
        Map<Integer, Integer> globalToOdd = new HashMap<>();
        for (int idx : comp) {
            Seat s = candidates.get(idx);
            if (((s.getX() + s.getY()) & 1) == 0) {
                even.add(idx);
            } else {
                globalToOdd.put(idx, odd.size());
                odd.add(idx);
            }
        }
        int leftSize = even.size();
        int rightSize = odd.size();
        if (leftSize == 0) return odd.stream().map(candidates::get).toList();
        if (rightSize == 0) return even.stream().map(candidates::get).toList();

        List<List<Integer>> adj = new ArrayList<>(leftSize);
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int u = 0; u < leftSize; u++) {
            Seat su = candidates.get(even.get(u));
            List<Integer> neighbors = new ArrayList<>(4);
            for (int[] d : dirs) {
                Integer nbGlobal = coordToIdx.get(coordKey(su.getX() + d[0], su.getY() + d[1]));
                if (nbGlobal != null) {
                    Integer v = globalToOdd.get(nbGlobal);
                    if (v != null) neighbors.add(v);
                }
            }
            adj.add(neighbors);
        }

        int[] matchLeft = new int[leftSize];
        int[] matchRight = new int[rightSize];
        Arrays.fill(matchLeft, -1);
        Arrays.fill(matchRight, -1);
        int matching = 0;
        for (int u = 0; u < leftSize; u++) {
            boolean[] seenRight = new boolean[rightSize];
            if (kuhnDfs(u, adj, seenRight, matchLeft, matchRight)) {
                matching++;
            }
        }

        int misSize = comp.size() - matching;
        // 若规整单色棋盘已达精确最大独立集，优先返回规整棋盘
        if (Math.max(leftSize, rightSize) == misSize) {
            List<Integer> side = leftSize >= rightSize ? even : odd;
            return side.stream().map(candidates::get).toList();
        }

        // König 定理：从未匹配左点出发走交替路（未匹配边 左→右，匹配边 右→左）
        boolean[] visLeft = new boolean[leftSize];
        boolean[] visRight = new boolean[rightSize];
        ArrayDeque<Integer> q = new ArrayDeque<>();
        for (int u = 0; u < leftSize; u++) {
            if (matchLeft[u] == -1) {
                visLeft[u] = true;
                q.add(u);
            }
        }
        while (!q.isEmpty()) {
            int u = q.poll();
            for (int v : adj.get(u)) {
                if (!visRight[v] && matchLeft[u] != v) {
                    visRight[v] = true;
                    int nextU = matchRight[v];
                    if (nextU != -1 && !visLeft[nextU]) {
                        visLeft[nextU] = true;
                        q.add(nextU);
                    }
                }
            }
        }

        List<Seat> mis = new ArrayList<>(misSize);
        for (int u = 0; u < leftSize; u++) {
            if (visLeft[u]) mis.add(candidates.get(even.get(u)));
        }
        for (int v = 0; v < rightSize; v++) {
            if (!visRight[v]) mis.add(candidates.get(odd.get(v)));
        }
        return mis;
    }

    private static boolean kuhnDfs(int u, List<List<Integer>> adj, boolean[] seenRight,
                                   int[] matchLeft, int[] matchRight) {
        for (int v : adj.get(u)) {
            if (seenRight[v]) continue;
            seenRight[v] = true;
            if (matchRight[v] == -1 || kuhnDfs(matchRight[v], adj, seenRight, matchLeft, matchRight)) {
                matchLeft[u] = v;
                matchRight[v] = u;
                return true;
            }
        }
        return false;
    }

    private static long coordKey(int x, int y) {
        return (((long) x) << 32) ^ (y & 0xffffffffL);
    }

    /** 无放回随机取样（对应 random.sample） */
    private List<Seat> randomSample(List<Seat> source, int k) {
        List<Seat> copy = new ArrayList<>(source);
        Collections.shuffle(copy);
        return copy.subList(0, Math.min(k, copy.size()));
    }

    private Map<String, Object> result(int assignedCount, List<String> errors) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("assigned_count", assignedCount);
        m.put("errors", errors);
        return m;
    }
}

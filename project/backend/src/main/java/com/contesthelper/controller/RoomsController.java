package com.contesthelper.controller;

import com.contesthelper.dto.RoomCreate;
import com.contesthelper.dto.RoomResponse;
import com.contesthelper.dto.RoomUpdate;
import com.contesthelper.dto.SeatBatchCreate;
import com.contesthelper.dto.SeatResponse;
import com.contesthelper.exception.ApiException;
import com.contesthelper.model.Contest;
import com.contesthelper.model.ContestRoom;
import com.contesthelper.model.Room;
import com.contesthelper.model.Seat;
import com.contesthelper.model.SeatAssignment;
import com.contesthelper.repository.ContestRepository;
import com.contesthelper.repository.ContestRoomRepository;
import com.contesthelper.repository.GroupRoomMappingRepository;
import com.contesthelper.repository.RoomRepository;
import com.contesthelper.repository.SeatAssignmentRepository;
import com.contesthelper.repository.SeatRepository;
import jakarta.validation.Valid;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 机房管理路由 — 对应 routers/rooms.py。
 */
@RestController
@RequestMapping("/api/rooms")
public class RoomsController {

    private final RoomRepository rooms;
    private final SeatRepository seats;
    private final ContestRoomRepository contestRooms;
    private final ContestRepository contests;
    private final SeatAssignmentRepository seatAssignments;
    private final GroupRoomMappingRepository groupMappings;

    public RoomsController(RoomRepository rooms, SeatRepository seats,
                           ContestRoomRepository contestRooms, ContestRepository contests,
                           SeatAssignmentRepository seatAssignments) {
        this(rooms, seats, contestRooms, contests, seatAssignments, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RoomsController(RoomRepository rooms, SeatRepository seats,
                           ContestRoomRepository contestRooms, ContestRepository contests,
                           SeatAssignmentRepository seatAssignments,
                           GroupRoomMappingRepository groupMappings) {
        this.rooms = rooms;
        this.seats = seats;
        this.contestRooms = contestRooms;
        this.contests = contests;
        this.seatAssignments = seatAssignments;
        this.groupMappings = groupMappings;
    }

    // ---------- helpers ----------

    private RoomResponse toResponse(Room room) {
        List<Seat> seatList = seats.findByRoomIdOrderBySortOrder(room.getId());
        List<SeatResponse> sr = new ArrayList<>();
        for (Seat s : seatList) {
            SeatResponse x = new SeatResponse();
            x.setId(s.getId());
            x.setRoomId(s.getRoomId());
            x.setLabel(s.getLabel());
            x.setSortOrder(s.getSortOrder());
            x.setX(s.getX());
            x.setY(s.getY());
            x.setSeatNo(s.getSeatNo());
            x.setDisabled(s.isDisabled());
            x.setDisabledReason(s.getDisabledReason());
            sr.add(x);
        }
        return RoomResponse.fromSeatSelections(room.getId(), room.getName(), sr.size(),
                sr, room.getCreatedAt(), room.getUpdatedAt());
    }

    /** 规则生成座位号列表，自动补零 — 对应 generate_seat_labels */
    public static List<String> generateSeatLabels(String prefix, int start, int end) {
        if (end < start) {
            throw new IllegalArgumentException("结束编号不能小于起始编号");
        }
        int count = end - start + 1;
        if (count > 500) {
            throw new IllegalArgumentException("单次最多生成 500 个座位");
        }
        int width = String.valueOf(end).length();
        List<String> labels = new ArrayList<>();
        for (int i = start; i <= end; i++) {
            labels.add(prefix + String.format("%0" + width + "d", i));
        }
        return labels;
    }

    private List<String> resolveLabels(SeatBatchCreate data) {
        if ("rule".equals(data.getMode())) {
            if (data.getPrefix() == null || data.getStart() == null || data.getEnd() == null) {
                throw ApiException.badRequest("规则模式需要 prefix, start, end");
            }
            try {
                return generateSeatLabels(data.getPrefix(), data.getStart(), data.getEnd());
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest(e.getMessage());
            }
        } else {
            if (data.getLabels() == null || data.getLabels().isEmpty()) {
                throw ApiException.badRequest("手动模式需要 labels 列表");
            }
            return data.getLabels();
        }
    }

    // ---------- 机房 CRUD ----------

    @GetMapping("/")
    public List<RoomResponse> listRooms() {
        List<Room> all = rooms.findAllByOrderByIdAsc();
        List<RoomResponse> out = new ArrayList<>();
        for (Room r : all) {
            out.add(toResponse(r));
        }
        return out;
    }

    /**
     * 导出单个/多个/全部机房配置（JSON，schema = nekovisi-rooms/1）。
     *
     * @param ids 可选逗号分隔的机房 ID 列表；为空时导出全部机房。
     */
    @GetMapping("/export")
    public java.util.Map<String, Object> exportRooms(@RequestParam(name = "ids", required = false) String ids) {
        List<Room> targetRooms;
        if (ids != null && !ids.isBlank()) {
            List<Long> idList = new ArrayList<>();
            for (String token : ids.split(",")) {
                String t = token.trim();
                if (t.isEmpty()) continue;
                try {
                    idList.add(Long.parseLong(t));
                } catch (NumberFormatException e) {
                    throw ApiException.badRequest("无效的机房 ID: " + t);
                }
            }
            if (idList.isEmpty()) {
                throw ApiException.badRequest("请至少选择一个机房导出");
            }
            java.util.Map<Long, Room> byId = rooms.findAllById(idList).stream()
                    .collect(java.util.stream.Collectors.toMap(Room::getId, r -> r));
            targetRooms = new ArrayList<>();
            for (Long id : idList) {
                Room r = byId.get(id);
                if (r == null) {
                    throw ApiException.notFound("机房 #" + id + " 不存在");
                }
                targetRooms.add(r);
            }
        } else {
            targetRooms = rooms.findAllByOrderByIdAsc();
        }

        List<java.util.Map<String, Object>> exportedRooms = new ArrayList<>(targetRooms.size());
        for (Room r : targetRooms) {
            List<Seat> seatList = new ArrayList<>(seats.findByRoomIdOrderBySortOrder(r.getId()));
            seatList.sort(java.util.Comparator
                    .comparing(Seat::getY, java.util.Comparator.nullsLast(Integer::compareTo))
                    .thenComparing(Seat::getX, java.util.Comparator.nullsLast(Integer::compareTo))
                    .thenComparing(Seat::getSeatNo, java.util.Comparator.nullsLast(Integer::compareTo))
                    .thenComparing(Seat::getId));
            List<java.util.Map<String, Object>> exportedSeats = new ArrayList<>(seatList.size());
            for (Seat s : seatList) {
                java.util.Map<String, Object> sm = new java.util.LinkedHashMap<>();
                sm.put("x", s.getX());
                sm.put("y", s.getY());
                sm.put("seat_no", s.getSeatNo());
                if (s.getLabel() != null && !s.getLabel().isBlank()) {
                    sm.put("label", s.getLabel());
                }
                if (s.isDisabled()) {
                    sm.put("disabled", true);
                    if (s.getDisabledReason() != null && !s.getDisabledReason().isBlank()) {
                        sm.put("disabled_reason", s.getDisabledReason());
                    }
                }
                exportedSeats.add(sm);
            }
            java.util.Map<String, Object> rm = new java.util.LinkedHashMap<>();
            rm.put("name", r.getName());
            rm.put("seats", exportedSeats);
            exportedRooms.add(rm);
        }

        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("schema", "nekovisi-rooms/1");
        out.put("exported_at", java.time.OffsetDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString());
        out.put("rooms", exportedRooms);
        return out;
    }

    /**
     * 导入单个或多个机房配置（支持 rename / skip / overwrite 同名冲突策略）。
     */
    @PostMapping("/import")
    @Transactional
    @SuppressWarnings("unchecked")
    public java.util.Map<String, Object> importRooms(@RequestBody java.util.Map<String, Object> payload) {
        if (payload == null) {
            throw ApiException.badRequest("导入内容不能为空");
        }
        String strategy = payload.get("conflict_strategy") == null
                ? "rename"
                : String.valueOf(payload.get("conflict_strategy")).trim().toLowerCase(java.util.Locale.ROOT);
        if (!List.of("rename", "skip", "overwrite").contains(strategy)) {
            throw ApiException.badRequest("无效的冲突策略: " + strategy + "（仅支持 rename / skip / overwrite）");
        }

        List<java.util.Map<String, Object>> roomEntries = new ArrayList<>();
        Object rawRooms = payload.get("rooms");
        if (rawRooms instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof java.util.Map<?, ?> m) {
                    roomEntries.add((java.util.Map<String, Object>) m);
                }
            }
        } else if (payload.containsKey("name") && payload.containsKey("seats")) {
            // 兼容直接传入单个机房对象
            roomEntries.add(payload);
        }
        if (roomEntries.isEmpty()) {
            throw ApiException.badRequest("导入文件中未包含任何机房配置（缺少 rooms 列表）");
        }
        if (roomEntries.size() > 100) {
            throw ApiException.badRequest("单次最多导入 100 个机房");
        }

        List<RoomResponse> created = new ArrayList<>();
        List<RoomResponse> overwritten = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> errors = new ArrayList<>();

        for (int idx = 0; idx < roomEntries.size(); idx++) {
            java.util.Map<String, Object> entry = roomEntries.get(idx);
            String rawName = entry.get("name") == null ? "" : String.valueOf(entry.get("name")).trim();
            if (rawName.isEmpty()) {
                errors.add("第 " + (idx + 1) + " 个机房缺少名称，已跳过");
                continue;
            }
            if (rawName.length() > 100) {
                errors.add("机房「" + rawName.substring(0, 20) + "...」名称超过 100 字符，已跳过");
                continue;
            }

            List<java.util.Map<String, Object>> rawSeats = new ArrayList<>();
            if (entry.get("seats") instanceof List<?> sl) {
                for (Object so : sl) {
                    if (so instanceof java.util.Map<?, ?> sm) {
                        rawSeats.add((java.util.Map<String, Object>) sm);
                    }
                }
            }

            // 预校验当前机房全部座位：坐标合法、无重复坐标、无重复编号
            List<Seat> validatedSeats = new ArrayList<>(rawSeats.size());
            Set<String> seenCoords = new HashSet<>();
            Set<Integer> seenNos = new HashSet<>();
            String seatErr = null;
            for (int si = 0; si < rawSeats.size(); si++) {
                java.util.Map<String, Object> sm = rawSeats.get(si);
                Integer x = parsePositiveInt(sm.get("x"));
                Integer y = parsePositiveInt(sm.get("y"));
                if (x == null || y == null || x > 9999 || y > 9999) {
                    seatErr = "机房「" + rawName + "」第 " + (si + 1) + " 个座位坐标不合法（需 1..9999 整数）";
                    break;
                }
                String coordKey = x + "," + y;
                if (!seenCoords.add(coordKey)) {
                    seatErr = "机房「" + rawName + "」存在重复坐标 (" + x + "," + y + ")";
                    break;
                }
                Integer seatNo = null;
                if (sm.get("seat_no") != null && !String.valueOf(sm.get("seat_no")).isBlank()) {
                    seatNo = parsePositiveInt(sm.get("seat_no"));
                    if (seatNo == null) {
                        seatErr = "机房「" + rawName + "」坐标 (" + x + "," + y + ") 的座位编号必须为正整数";
                        break;
                    }
                    if (!seenNos.add(seatNo)) {
                        seatErr = "机房「" + rawName + "」存在重复座位编号 #" + seatNo;
                        break;
                    }
                }
                String label = sm.get("label") == null ? "" : String.valueOf(sm.get("label")).trim();
                if (label.isEmpty()) {
                    label = colLetter(x) + y;
                }
                boolean disabled = parseBooleanFlag(sm.get("disabled"));
                String disabledReason = null;
                if (disabled && sm.get("disabled_reason") != null) {
                    String dr = String.valueOf(sm.get("disabled_reason")).trim();
                    if (dr.length() > 200) {
                        seatErr = "机房「" + rawName + "」坐标 (" + x + "," + y + ") 的故障原因超过 200 字";
                        break;
                    }
                    if (!dr.isEmpty()) {
                        disabledReason = dr;
                    }
                }
                Seat s = new Seat();
                s.setX(x);
                s.setY(y);
                s.setSeatNo(seatNo);
                s.setDisabled(disabled);
                s.setDisabledReason(disabledReason);
                s.setLabel(label);
                s.setSortOrder(si + 1);
                s.setCreatedAt(LocalDateTime.now());
                validatedSeats.add(s);
            }
            if (seatErr != null) {
                errors.add(seatErr);
                continue;
            }

            Room existing = rooms.findByName(rawName).orElse(null);
            if (existing != null) {
                if ("skip".equals(strategy)) {
                    skipped.add(rawName);
                    continue;
                } else if ("overwrite".equals(strategy)) {
                    List<Long> existingSeatIds = seats.findIdsByRoomId(existing.getId());
                    if (!existingSeatIds.isEmpty() && seatAssignments.countActiveBySeatIds(existingSeatIds) > 0) {
                        errors.add("机房「" + rawName + "」已有活跃比赛的座位分配，禁止覆盖，已跳过");
                        continue;
                    }
                    seats.deleteByRoomId(existing.getId());
                    seats.flush();
                    for (Seat s : validatedSeats) {
                        s.setRoomId(existing.getId());
                    }
                    if (!validatedSeats.isEmpty()) {
                        seats.saveAll(validatedSeats);
                    }
                    existing.setUpdatedAt(LocalDateTime.now());
                    rooms.save(existing);
                    overwritten.add(toResponse(existing));
                    continue;
                } else {
                    // rename：自动生成唯一名称
                    rawName = uniqueRoomName(rawName);
                }
            }

            Room room = new Room();
            room.setName(rawName);
            room.setCreatedAt(LocalDateTime.now());
            room.setUpdatedAt(LocalDateTime.now());
            room = rooms.saveAndFlush(room);
            for (Seat s : validatedSeats) {
                s.setRoomId(room.getId());
            }
            if (!validatedSeats.isEmpty()) {
                seats.saveAll(validatedSeats);
            }
            created.add(toResponse(room));
        }

        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("created_count", created.size());
        out.put("overwritten_count", overwritten.size());
        out.put("skipped_count", skipped.size());
        out.put("created", created);
        out.put("overwritten", overwritten);
        out.put("skipped", skipped);
        out.put("errors", errors);
        return out;
    }

    private String uniqueRoomName(String base) {
        int suffix = 2;
        while (true) {
            String candidate = base + " (" + suffix + ")";
            if (candidate.length() > 100) {
                candidate = base.substring(0, Math.max(1, 95 - String.valueOf(suffix).length())) + " (" + suffix + ")";
            }
            if (rooms.findByName(candidate).isEmpty()) {
                return candidate;
            }
            suffix++;
        }
    }

    private static Integer parsePositiveInt(Object val) {
        if (val == null) return null;
        try {
            int n = val instanceof Number num ? num.intValue() : Integer.parseInt(String.valueOf(val).trim());
            return n >= 1 ? n : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean parseBooleanFlag(Object val) {
        if (val == null) return false;
        if (val instanceof Boolean b) return b;
        if (val instanceof Number n) return n.intValue() != 0;
        String s = String.valueOf(val).trim().toLowerCase(java.util.Locale.ROOT);
        return "true".equals(s) || "1".equals(s);
    }

    private static String colLetter(int x) {
        StringBuilder sb = new StringBuilder();
        int n = x;
        while (n > 0) {
            n--;
            sb.insert(0, (char) ('A' + (n % 26)));
            n /= 26;
        }
        return sb.toString();
    }

    @PostMapping("/")
    @Transactional
    public RoomResponse createRoom(@Valid @RequestBody RoomCreate data) {
        if (rooms.findByName(data.getName()).isPresent()) {
            throw ApiException.conflict("机房名称「" + data.getName() + "」已存在");
        }
        Room room = new Room();
        room.setName(data.getName());
        room.setCreatedAt(LocalDateTime.now());
        room.setUpdatedAt(LocalDateTime.now());
        room = rooms.save(room);
        return toResponse(room);
    }

    @PutMapping("/{roomId}")
    @Transactional
    public RoomResponse updateRoom(@PathVariable Long roomId, @Valid @RequestBody RoomUpdate data) {
        Room room = rooms.findById(roomId)
                .orElseThrow(() -> ApiException.notFound("机房不存在"));
        if (rooms.findByName(data.getName()).filter(r -> !r.getId().equals(roomId)).isPresent()) {
            throw ApiException.conflict("机房名称「" + data.getName() + "」已存在");
        }
        room.setName(data.getName());
        room.setUpdatedAt(LocalDateTime.now());
        room = rooms.save(room);
        return toResponse(room);
    }

    @DeleteMapping("/{roomId}")
    @Transactional
    public Object deleteRoom(@PathVariable Long roomId) {
        Room room = rooms.findById(roomId)
                .orElseThrow(() -> ApiException.notFound("机房不存在"));
        // 检查是否有活跃比赛引用该机房
        List<Contest> activeRefs = contestRooms.findActiveContestsByRoomId(roomId);
        if (!activeRefs.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (Contest c : activeRefs) {
                names.add(c.getName());
            }
            throw ApiException.badRequest("该机房被以下活跃比赛引用，无法删除: " + String.join(", ", names));
        }
        // 同步删除机房下座位以及已归档比赛的历史机房/分组关联，避免孤儿记录残留（W13）
        contestRooms.deleteByRoomId(roomId);
        if (groupMappings != null) {
            groupMappings.deleteByRoomId(roomId);
        }
        seats.deleteByRoomId(roomId);
        rooms.delete(room);
        return java.util.Map.of("ok", true);
    }

    // ---------- 座位管理 ----------

    @PostMapping("/{roomId}/seats")
    @Transactional
    public List<SeatResponse> addSeats(@PathVariable Long roomId, @Valid @RequestBody SeatBatchCreate data) {
        Room room = rooms.findById(roomId)
                .orElseThrow(() -> ApiException.notFound("机房不存在"));
        List<String> labels = resolveLabels(data);

        // 获取当前最大 sort_order 与最大 seat_no（画布编排后的 seat_no 可能大于 sort_order）
        Integer maxOrder = seats.findMaxSortOrder(roomId);
        if (maxOrder == null) {
            maxOrder = 0;
        }
        int maxSeatNo = seats.findByRoomIdOrderBySortOrder(roomId).stream()
                .map(Seat::getSeatNo)
                .filter(java.util.Objects::nonNull)
                .mapToInt(Integer::intValue)
                .max()
                .orElse(0);
        int baseSeatNo = Math.max(maxOrder, maxSeatNo);

        Set<String> existing = new HashSet<>(seats.findLabelsByRoomId(roomId));
        List<Seat> newSeats = new ArrayList<>();
        for (int i = 0; i < labels.size(); i++) {
            String label = labels.get(i);
            if (existing.contains(label)) {
                throw ApiException.conflict("座位号「" + label + "」在该机房中已存在");
            }
            Seat seat = new Seat();
            seat.setRoomId(roomId);
            seat.setLabel(label);
            applyLegacyCoordinates(seat, label);
            seat.setSeatNo(baseSeatNo + i + 1);
            seat.setSortOrder(maxOrder + i + 1);
            seat.setCreatedAt(LocalDateTime.now());
            newSeats.add(seat);
            existing.add(label);
        }
        newSeats = seats.saveAll(newSeats);
        room.setUpdatedAt(LocalDateTime.now());
        rooms.save(room);
        return toSeatResponses(newSeats);
    }

    @PutMapping("/{roomId}/seats")
    @Transactional
    public List<SeatResponse> replaceSeats(@PathVariable Long roomId, @Valid @RequestBody SeatBatchCreate data) {
        Room room = rooms.findById(roomId)
                .orElseThrow(() -> ApiException.notFound("机房不存在"));
        List<String> labels = resolveLabels(data);
        if (new HashSet<>(labels).size() != labels.size()) {
            throw ApiException.badRequest("座位号列表中存在重复");
        }
        // 清空现有座位
        List<Long> occupiedCandidates = seats.findIdsByRoomId(roomId);
        if (!occupiedCandidates.isEmpty() && seatAssignments.countActiveBySeatIds(occupiedCandidates) > 0) {
            throw ApiException.conflict("机房座位已被比赛分配，不能替换。请先清除分配");
        }
        // Validate every coordinate before replacing the existing layout.
        for (String label : labels) applyLegacyCoordinates(new Seat(), label);
        seats.deleteByRoomId(roomId);
        seats.flush();
        List<Seat> newSeats = new ArrayList<>();
        for (int i = 0; i < labels.size(); i++) {
            Seat seat = new Seat();
            seat.setRoomId(roomId);
            seat.setLabel(labels.get(i));
            applyLegacyCoordinates(seat, labels.get(i));
            seat.setSeatNo(i + 1);
            seat.setSortOrder(i + 1);
            seat.setCreatedAt(LocalDateTime.now());
            newSeats.add(seat);
        }
        newSeats = seats.saveAll(newSeats);
        room.setUpdatedAt(LocalDateTime.now());
        rooms.save(room);
        return toSeatResponses(newSeats);
    }

    @DeleteMapping("/{roomId}/seats")
    @Transactional
    public Object clearSeats(@PathVariable Long roomId) {
        Room room = rooms.findById(roomId)
                .orElseThrow(() -> ApiException.notFound("机房不存在"));
        List<Long> seatIds = seats.findIdsByRoomId(roomId);
        if (!seatIds.isEmpty()) {
            long active = seatAssignments.countActiveBySeatIds(seatIds);
            if (active > 0) {
                throw ApiException.conflict("有 " + active + " 条活跃比赛的座位分配引用了这些座位，请先清除分配");
            }
        }
        seats.deleteByRoomId(roomId);
        room.setUpdatedAt(LocalDateTime.now());
        rooms.save(room);
        return java.util.Map.of("ok", true);
    }

    private void applyLegacyCoordinates(Seat seat, String label) {
        if (label == null || !label.matches("[A-Z]{1,3}[1-9][0-9]{0,3}")) {
            throw ApiException.badRequest("旧座位接口仅接受 A1、AA2 形式的坐标，请用画布接口创建其他布局");
        }
        int split = 0, x = 0;
        while (split < label.length() && Character.isLetter(label.charAt(split))) {
            x = x * 26 + label.charAt(split++) - 'A' + 1;
        }
        if (x > 9999) throw ApiException.badRequest("座位横坐标不能超过 9999");
        seat.setX(x);seat.setY(Integer.parseInt(label.substring(split)));
    }

    private List<SeatResponse> toSeatResponses(List<Seat> seatList) {
        List<SeatResponse> out = new ArrayList<>();
        for (Seat s : seatList) {
            SeatResponse x = new SeatResponse();
            x.setId(s.getId());
            x.setRoomId(s.getRoomId());
            // label/sortOrder 已废弃，仅保留为兼容旧客户端
            x.setLabel(s.getLabel());
            x.setSortOrder(s.getSortOrder());
            x.setX(s.getX());
            x.setY(s.getY());
            x.setSeatNo(s.getSeatNo());
            x.setDisabled(s.isDisabled());
            x.setDisabledReason(s.getDisabledReason());
            out.add(x);
        }
        return out;
    }
}

package com.contesthelper.service;

import com.contesthelper.repository.*;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * SeatAssignmentService 座位配额分配单测（Hamilton 最大余数法）。
 */
class SeatAssignmentServiceTest {

    private final SeatAssignmentService service = new SeatAssignmentService(
            mock(ContestRepository.class), mock(RegistrationRepository.class),
            mock(RegistrationFormRepository.class), mock(GroupRoomMappingRepository.class),
            mock(ContestRoomRepository.class), mock(RoomRepository.class),
            mock(SeatRepository.class),
            mock(SeatAssignmentRepository.class), mock(ContestAccountRepository.class));

    @Test
    void weightedDistributeEqualCapacities() {
        Map<Long, Integer> caps = new LinkedHashMap<>();
        caps.put(1L, 5);
        caps.put(2L, 5);
        Map<Long, Integer> out = service.weightedDistribute(10, caps);
        assertEquals(5, out.get(1L));
        assertEquals(5, out.get(2L));
        assertEquals(10, out.values().stream().mapToInt(Integer::intValue).sum());
    }

    @Test
    void weightedDistributeProportionalToCapacity() {
        Map<Long, Integer> caps = new LinkedHashMap<>();
        caps.put(1L, 7);
        caps.put(2L, 3);
        Map<Long, Integer> out = service.weightedDistribute(10, caps);
        assertEquals(7, out.get(1L));
        assertEquals(3, out.get(2L));
    }

    @Test
    void weightedDistributeExactQuotas() {
        Map<Long, Integer> caps = new LinkedHashMap<>();
        caps.put(1L, 3);
        caps.put(2L, 3);
        caps.put(3L, 4);
        Map<Long, Integer> out = service.weightedDistribute(10, caps);
        assertEquals(3, out.get(1L));
        assertEquals(3, out.get(2L));
        assertEquals(4, out.get(3L));
    }

    @Test
    void weightedDistributeRemainderGoesToLargestFraction() {
        Map<Long, Integer> caps = new LinkedHashMap<>();
        caps.put(1L, 1);
        caps.put(2L, 1);
        // 配额 0.5/0.5，floor 后余 1，分配给第一个（同余数时保持顺序）
        Map<Long, Integer> out = service.weightedDistribute(1, caps);
        assertEquals(1, out.get(1L));
        assertEquals(0, out.get(2L));
    }

    @Test
    void weightedDistributeSumAlwaysEqualsTotal() {
        Map<Long, Integer> caps = new LinkedHashMap<>();
        caps.put(1L, 6);
        caps.put(2L, 4);
        caps.put(3L, 2);
        Map<Long, Integer> out = service.weightedDistribute(9, caps);
        assertEquals(9, out.values().stream().mapToInt(Integer::intValue).sum());
    }

    @Test
    void weightedDistributeEmptyCapacitiesReturnsEmpty() {
        Map<Long, Integer> out = service.weightedDistribute(10, Map.of());
        assertTrue(out.isEmpty());
    }

    @Test
    void weightedDistributeNonPositiveTotalReturnsZeros() {
        Map<Long, Integer> caps = new LinkedHashMap<>();
        caps.put(1L, 5);
        Map<Long, Integer> out = service.weightedDistribute(0, caps);
        assertEquals(0, out.get(1L));
        Map<Long, Integer> outNeg = service.weightedDistribute(-3, caps);
        assertEquals(0, outNeg.get(1L));
    }

    @Test
    void weightedDistributeMorePeopleThanCapacity() {
        Map<Long, Integer> caps = new LinkedHashMap<>();
        caps.put(1L, 2);
        caps.put(2L, 2);
        Map<Long, Integer> out = service.weightedDistribute(10, caps);
        // 不变量：总和必须等于 total（超额分配由调用方负责校验容量）
        assertEquals(10, out.values().stream().mapToInt(Integer::intValue).sum());
    }

    // ==================== filterExcluded（getUnassignedRegistrations 统一实现） ====================

    private com.contesthelper.model.Registration reg(long id) {
        com.contesthelper.model.Registration r = new com.contesthelper.model.Registration();
        r.setId(id);
        return r;
    }

    @Test
    void filterExcludedKeepsOnlyUnassigned() {
        List<com.contesthelper.model.Registration> all = List.of(reg(1L), reg(2L), reg(3L));
        List<com.contesthelper.model.Registration> out =
                SeatAssignmentService.filterExcluded(all, List.of(2L));
        assertEquals(List.of(1L, 3L), out.stream().map(com.contesthelper.model.Registration::getId).toList());
    }

    @Test
    void filterExcludedEmptyExcludedKeepsAll() {
        List<com.contesthelper.model.Registration> all = List.of(reg(1L), reg(2L));
        assertEquals(2, SeatAssignmentService.filterExcluded(all, List.of()).size());
        assertEquals(2, SeatAssignmentService.filterExcluded(all, null).size());
    }

    @Test
    void filterExcludedNullListReturnsEmpty() {
        assertTrue(SeatAssignmentService.filterExcluded(null, List.of(1L)).isEmpty());
    }

    @Test
    void filterExcludedAllExcludedReturnsEmpty() {
        List<com.contesthelper.model.Registration> all = List.of(reg(1L), reg(2L));
        assertTrue(SeatAssignmentService.filterExcluded(all, List.of(1L, 2L)).isEmpty());
    }

    // ==================== 机房可用性（assignSeatsForContest 集成测试） ====================
    // 这里只验证空映射/缺报名表时返回 result 形状；详细校验需要数据库，留在集成测试做

    // ==================== 间隔座位分配（row_spaced / grid_spaced） ====================

    private com.contesthelper.model.Seat seat(long id, int x, int y, int no) {
        return com.contesthelper.model.Seat.builder()
                .id(id).roomId(1L).x(x).y(y).seatNo(no).label("S" + no).build();
    }

    @Test
    void rowSpacedNeverPlacesHorizontallyAdjacentAndRespectsAisles() {
        // 两排、中间 x=4 为过道：左区 x=1..3 (每排最多2座)，右区 x=5..8 (每排最多2座) → 每排 4 座，共 8 座
        List<com.contesthelper.model.Seat> avail = new java.util.ArrayList<>();
        int no = 1;
        for (int y = 1; y <= 2; y++) {
            for (int x : new int[]{1, 2, 3, 5, 6, 7, 8}) {
                avail.add(seat(no, x, y, no));
                no++;
            }
        }
        List<com.contesthelper.model.Seat> picked = SeatAssignmentService.selectSpacedSeats(avail, List.of(), "row_spaced");
        assertEquals(8, picked.size());
        // 断言：任意两座同排不能左右相邻（|x1-x2|==1 && y1==y2），但允许前后相邻（y=1 与 y=2 同列）
        for (int i = 0; i < picked.size(); i++) {
            for (int j = i + 1; j < picked.size(); j++) {
                var a = picked.get(i);
                var b = picked.get(j);
                assertFalse(a.getY().equals(b.getY()) && Math.abs(a.getX() - b.getX()) == 1,
                        "同排间隔不应相邻: " + a.getX() + "," + a.getY() + " vs " + b.getX() + "," + b.getY());
            }
        }
    }

    @Test
    void gridSpacedNeverPlacesOrthogonallyAdjacentAndHandlesIrregularOccupied() {
        // 不规则 301 分段机房：左区 4×3，过道 x=5，中区 4×3（含柱子空缺 (7,3),(8,3)），横过道 y=4，后排 4×2
        List<com.contesthelper.model.Seat> avail = new java.util.ArrayList<>();
        int no = 1;
        for (int y = 1; y <= 3; y++) {
            for (int x = 1; x <= 4; x++) avail.add(seat(no, x, y, no++));
            for (int x = 6; x <= 9; x++) {
                if (y == 3 && (x == 7 || x == 8)) continue;
                avail.add(seat(no, x, y, no++));
            }
        }
        for (int y = 5; y <= 6; y++) {
            for (int x = 1; x <= 4; x++) avail.add(seat(no, x, y, no++));
        }

        // 模拟增量排座：已有 2 个座位被占用 (1,1) 和 (6,2)
        com.contesthelper.model.Seat occ1 = avail.stream().filter(s -> s.getX() == 1 && s.getY() == 1).findFirst().orElseThrow();
        com.contesthelper.model.Seat occ2 = avail.stream().filter(s -> s.getX() == 6 && s.getY() == 2).findFirst().orElseThrow();
        List<com.contesthelper.model.Seat> remaining = avail.stream()
                .filter(s -> !s.getId().equals(occ1.getId()) && !s.getId().equals(occ2.getId())).toList();

        List<com.contesthelper.model.Seat> picked = SeatAssignmentService.selectSpacedSeats(
                remaining, List.of(occ1, occ2), "grid_spaced");
        assertTrue(picked.size() >= 12);

        List<com.contesthelper.model.Seat> allSeated = new java.util.ArrayList<>(picked);
        allSeated.add(occ1);
        allSeated.add(occ2);
        for (int i = 0; i < allSeated.size(); i++) {
            for (int j = i + 1; j < allSeated.size(); j++) {
                var a = allSeated.get(i);
                var b = allSeated.get(j);
                int dist = Math.abs(a.getX() - b.getX()) + Math.abs(a.getY() - b.getY());
                assertTrue(dist > 1, "前后左右间隔不应相邻: (" + a.getX() + "," + a.getY() + ") vs (" + b.getX() + "," + b.getY() + ")");
            }
        }
    }

    @Test
    void gridSpacedKonigBeatsSingleParityOnIrregularShape() {
        // 不规则六座图形：(1,1),(1,2),(2,2),(3,2),(3,1),(4,2) 呈 U+尾
        // 偶奇分布：(1,1)E, (1,2)O, (2,2)E, (3,2)O, (3,1)E, (4,2)E → 4 Even, 2 Odd；
        // 再加 (1,3)E → 5 Even, 2 Odd；检查另一个真实非单色最优图：
        // 树形 6 点：(2,1)O - (2,2)E - (2,3)O, (1,1)E - (2,1)O, (3,3)E - (2,3)O, (2,4)E - (2,3)O
        // Even: (1,1),(2,2),(3,3),(2,4) = 4, Odd: (2,1),(2,3) = 2 → 单色最优 = 4
        // 经典双爪图（6 点，3 Even, 3 Odd，但最大独立集 = 4！）：
        // (1,1)E-(2,1)O-(2,2)E-(2,3)O-(3,3)E, 再加 (2,0)E-(2,1)O → Even: (1,1),(2,0),(2,2),(3,3)=4
        // 经典 8 点双奇枝：(1,1)E-(2,1)O-(3,1)E-(3,2)O-(3,3)E-(4,3)O + (2,0)E-(2,1)O + (4,2)E?
        // 简化：树 (1,2)O-(2,2)E-(3,2)O-(4,2)E + (1,1)E-(1,2)O + (4,3)O-(4,2)E
        // Even: (1,1),(2,2),(4,2) = 3; Odd: (1,2),(3,2),(4,3) = 3;
        // 最大独立集 = {(1,1),(2,2),(4,3)}? wait (1,1)E + (2,2)E + (4,3)O + (3,2)? no (2,2)-(3,2) adjacent.
        // 正确 6 点树（3 Even, 3 Odd, MIS=4）：
        // (1,1)E - (2,1)O - (2,2)E - (3,2)O - (3,3)E  (5 pts: 3E, 2O) + (3,1)? no cycle -> + (4,2)E (4E,2O)
        // 用 6 点：E1=(1,1), O1=(2,1), E2=(2,2), O2=(2,3), E3=(3,1) -> wait (3,1)-(2,1) adj!
        // 设两棵相邻叶：O1=(2,1) 连 E1=(1,1), E2=(2,0), E3=(2,2)；E3=(2,2) 连 O2=(3,2)；O2=(3,2) 不连其他 -> 5 点
        // 再给 E3=(2,2) 换成 E_mid=(2,2) 连 O2=(3,2), O3=(2,3), O4=(1,2)?
        // 最简单：2 条链合并：
        // (1,1)E - (2,1)O - (2,2)E - (2,3)O, plus (2,0)E - (2,1)O, plus (3,2)O - (2,2)E, plus (1,3)E - (2,3)O?
        // 6点: (1,1)E, (2,0)E -> (2,1)O -> (2,2)E -> (3,2)O, (2,3)O
        // Even={(1,1),(2,0),(2,2)} (size 3), Odd={(2,1),(3,2),(2,3)} (size 3)
        // MIS = {(1,1),(2,0),(3,2),(2,3)} (size 4 > max(3,3)=3)!!
        List<com.contesthelper.model.Seat> graph = List.of(
                seat(1, 1, 1, 1),
                seat(2, 2, 0, 2),
                seat(3, 2, 1, 3),
                seat(4, 2, 2, 4),
                seat(5, 3, 2, 5),
                seat(6, 2, 3, 6)
        );
        List<com.contesthelper.model.Seat> picked = SeatAssignmentService.selectSpacedSeats(graph, List.of(), "grid_spaced");
        assertEquals(4, picked.size(), "König 精确最大独立集应选出 4 座（超越单色棋盘的 3 座）");
        for (int i = 0; i < picked.size(); i++) {
            for (int j = i + 1; j < picked.size(); j++) {
                var a = picked.get(i);
                var b = picked.get(j);
                assertTrue(Math.abs(a.getX() - b.getX()) + Math.abs(a.getY() - b.getY()) > 1);
            }
        }
    }

    // ==================== 故障禁用避障（getAvailableSeats & 4 种排座模式） ====================

    @Test
    void getAvailableSeatsSkipsDisabledAndOccupiedSeats() {
        SeatRepository seatsRepo = mock(SeatRepository.class);
        SeatAssignmentRepository saRepo = mock(SeatAssignmentRepository.class);
        SeatAssignmentService svc = new SeatAssignmentService(
                mock(ContestRepository.class), mock(RegistrationRepository.class),
                mock(RegistrationFormRepository.class), mock(GroupRoomMappingRepository.class),
                mock(ContestRoomRepository.class), mock(RoomRepository.class),
                seatsRepo, saRepo, mock(ContestAccountRepository.class));

        com.contesthelper.model.Seat s1 = seat(1L, 1, 1, 1);
        com.contesthelper.model.Seat s2Disabled = com.contesthelper.model.Seat.builder()
                .id(2L).roomId(1L).x(2).y(1).seatNo(2).label("S2").disabled(true).disabledReason("黑屏未亮").build();
        com.contesthelper.model.Seat s3Occupied = seat(3L, 3, 1, 3);
        com.contesthelper.model.Seat s4Unnumbered = com.contesthelper.model.Seat.builder()
                .id(4L).roomId(1L).x(4).y(1).seatNo(null).label("S4").build();

        org.mockito.Mockito.when(saRepo.findSeatIdsByContestId(10L)).thenReturn(List.of(3L));
        org.mockito.Mockito.when(seatsRepo.findByRoomIdOrderBySortOrder(1L))
                .thenReturn(List.of(s1, s2Disabled, s3Occupied, s4Unnumbered));

        List<com.contesthelper.model.Seat> avail = svc.getAvailableSeats(10L, 1L);
        assertEquals(List.of(1L), avail.stream().map(com.contesthelper.model.Seat::getId).toList());
    }

    @Test
    void assignSeatsForContestSkipsDisabledInAllFourModesAndUsesDisabledAsSpacerGap() {
        // 3 连座 (1,1)#1 正常、(2,1)#2 故障禁用、(3,1)#3 正常；2 名选手
        // 全部 4 种模式都必须跳过 #2，且在 row_spaced / grid_spaced 下 #2 作为空缺间隔，#1 与 #3 均可同时入选！
        for (String mode : List.of("random", "sequential", "row_spaced", "grid_spaced")) {
            ContestRepository contests = mock(ContestRepository.class);
            RegistrationRepository regs = mock(RegistrationRepository.class);
            RegistrationFormRepository forms = mock(RegistrationFormRepository.class);
            GroupRoomMappingRepository groupMappings = mock(GroupRoomMappingRepository.class);
            ContestRoomRepository contestRooms = mock(ContestRoomRepository.class);
            RoomRepository rooms = mock(RoomRepository.class);
            SeatRepository seatsRepo = mock(SeatRepository.class);
            SeatAssignmentRepository saRepo = mock(SeatAssignmentRepository.class);
            ContestAccountRepository accRepo = mock(ContestAccountRepository.class);

            com.contesthelper.model.Contest contest = new com.contesthelper.model.Contest();
            contest.setId(1L);
            contest.setFormId(2L);
            contest.setStatus("preparing");
            org.mockito.Mockito.when(contests.findLockedById(1L)).thenReturn(java.util.Optional.of(contest));

            com.contesthelper.model.RegistrationForm form = new com.contesthelper.model.RegistrationForm();
            form.setId(2L);
            form.setSourceGroups(Map.of());
            org.mockito.Mockito.when(forms.findById(2L)).thenReturn(java.util.Optional.of(form));

            com.contesthelper.model.Registration r1 = reg(101L);
            com.contesthelper.model.Registration r2 = reg(102L);
            org.mockito.Mockito.when(regs.findByFormIdOrderByIdAsc(2L)).thenReturn(List.of(r1, r2));
            org.mockito.Mockito.when(saRepo.findRegistrationIdsByContestId(1L)).thenReturn(List.of());
            org.mockito.Mockito.when(saRepo.findSeatIdsByContestId(1L)).thenReturn(List.of());
            org.mockito.Mockito.when(saRepo.findByContestId(1L)).thenReturn(List.of());
            org.mockito.Mockito.when(groupMappings.findByContestId(1L)).thenReturn(List.of());

            com.contesthelper.model.ContestRoom cr = new com.contesthelper.model.ContestRoom();
            cr.setContestId(1L);
            cr.setRoomId(10L);
            org.mockito.Mockito.when(contestRooms.findByContestId(1L)).thenReturn(List.of(cr));

            com.contesthelper.model.Room room = new com.contesthelper.model.Room();
            room.setId(10L);
            room.setName("实验楼 201");
            org.mockito.Mockito.when(rooms.findById(10L)).thenReturn(java.util.Optional.of(room));

            com.contesthelper.model.Seat s1 = seat(11L, 1, 1, 1);
            com.contesthelper.model.Seat s2Disabled = com.contesthelper.model.Seat.builder()
                    .id(12L).roomId(10L).x(2).y(1).seatNo(2).label("B1")
                    .disabled(true).disabledReason("黑屏未亮").build();
            com.contesthelper.model.Seat s3 = seat(13L, 3, 1, 3);
            org.mockito.Mockito.when(seatsRepo.findByRoomIdOrderBySortOrder(10L))
                    .thenReturn(List.of(s1, s2Disabled, s3));

            List<com.contesthelper.model.SeatAssignment> saved = new java.util.ArrayList<>();
            org.mockito.Mockito.when(saRepo.save(org.mockito.ArgumentMatchers.any()))
                    .thenAnswer(inv -> {
                        com.contesthelper.model.SeatAssignment sa = inv.getArgument(0);
                        saved.add(sa);
                        return sa;
                    });
            org.mockito.Mockito.when(accRepo.findByContestId(1L)).thenReturn(List.of());

            SeatAssignmentService svc = new SeatAssignmentService(
                    contests, regs, forms, groupMappings, contestRooms, rooms, seatsRepo, saRepo, accRepo);

            Map<String, Object> res = svc.assignSeatsForContest(1L, false, mode);
            assertEquals(2, res.get("assigned_count"), "模式 " + mode + " 应成功为 2 名选手分配两侧座位");
            assertEquals(List.of(), res.get("errors"), "模式 " + mode + " 不应有报错");
            List<Long> assignedSeatIds = saved.stream().map(com.contesthelper.model.SeatAssignment::getSeatId).sorted().toList();
            assertEquals(List.of(11L, 13L), assignedSeatIds, "模式 " + mode + " 绝不能分配故障座 #12");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void assignSeatsForContestRejectsAllDisabledRoomAndReportsDisabledShortage() {
        ContestRepository contests = mock(ContestRepository.class);
        RegistrationRepository regs = mock(RegistrationRepository.class);
        RegistrationFormRepository forms = mock(RegistrationFormRepository.class);
        GroupRoomMappingRepository groupMappings = mock(GroupRoomMappingRepository.class);
        ContestRoomRepository contestRooms = mock(ContestRoomRepository.class);
        RoomRepository rooms = mock(RoomRepository.class);
        SeatRepository seatsRepo = mock(SeatRepository.class);
        SeatAssignmentRepository saRepo = mock(SeatAssignmentRepository.class);
        ContestAccountRepository accRepo = mock(ContestAccountRepository.class);

        com.contesthelper.model.Contest contest = new com.contesthelper.model.Contest();
        contest.setId(1L);
        contest.setFormId(2L);
        contest.setStatus("preparing");
        org.mockito.Mockito.when(contests.findLockedById(1L)).thenReturn(java.util.Optional.of(contest));

        com.contesthelper.model.RegistrationForm form = new com.contesthelper.model.RegistrationForm();
        form.setId(2L);
        form.setSourceGroups(Map.of());
        org.mockito.Mockito.when(forms.findById(2L)).thenReturn(java.util.Optional.of(form));
        org.mockito.Mockito.when(regs.findByFormIdOrderByIdAsc(2L)).thenReturn(List.of(reg(101L), reg(102L)));
        org.mockito.Mockito.when(saRepo.findRegistrationIdsByContestId(1L)).thenReturn(List.of());
        org.mockito.Mockito.when(saRepo.findSeatIdsByContestId(1L)).thenReturn(List.of());
        org.mockito.Mockito.when(saRepo.findByContestId(1L)).thenReturn(List.of());
        org.mockito.Mockito.when(groupMappings.findByContestId(1L)).thenReturn(List.of());
        org.mockito.Mockito.when(accRepo.findByContestId(1L)).thenReturn(List.of());

        com.contesthelper.model.ContestRoom cr = new com.contesthelper.model.ContestRoom();
        cr.setContestId(1L);
        cr.setRoomId(20L);
        org.mockito.Mockito.when(contestRooms.findByContestId(1L)).thenReturn(List.of(cr));

        com.contesthelper.model.Room room = new com.contesthelper.model.Room();
        room.setId(20L);
        room.setName("故障机房 404");
        org.mockito.Mockito.when(rooms.findById(20L)).thenReturn(java.util.Optional.of(room));

        com.contesthelper.model.Seat d1 = com.contesthelper.model.Seat.builder()
                .id(21L).roomId(20L).x(1).y(1).seatNo(1).disabled(true).disabledReason("黑屏").build();
        com.contesthelper.model.Seat d2 = com.contesthelper.model.Seat.builder()
                .id(22L).roomId(20L).x(2).y(1).seatNo(2).disabled(true).disabledReason("花屏").build();
        org.mockito.Mockito.when(seatsRepo.findByRoomIdOrderBySortOrder(20L)).thenReturn(List.of(d1, d2));

        SeatAssignmentService svc = new SeatAssignmentService(
                contests, regs, forms, groupMappings, contestRooms, rooms, seatsRepo, saRepo, accRepo);

        Map<String, Object> allDisRes = svc.assignSeatsForContest(1L, false, "sequential");
        assertEquals(0, allDisRes.get("assigned_count"));
        List<String> errs = (List<String>) allDisRes.get("errors");
        assertTrue(errs.stream().anyMatch(e -> e.contains("故障机房 404") && e.contains("故障禁用")),
                "应报告机房全故障禁用错误，实际=" + errs);

        // 改为 1 正常 + 1 故障，2 名选手 → 只分配 1 名正常座并报缺 1 座
        d1.setDisabled(false);
        d1.setDisabledReason(null);
        List<com.contesthelper.model.SeatAssignment> saved = new java.util.ArrayList<>();
        org.mockito.Mockito.when(saRepo.save(org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> {
            com.contesthelper.model.SeatAssignment sa = inv.getArgument(0);
            saved.add(sa);
            return sa;
        });

        Map<String, Object> partialRes = svc.assignSeatsForContest(1L, false, "sequential");
        assertEquals(1, partialRes.get("assigned_count"));
        assertEquals(List.of(21L), saved.stream().map(com.contesthelper.model.SeatAssignment::getSeatId).toList());
        List<String> partialErrs = (List<String>) partialRes.get("errors");
        assertTrue(partialErrs.stream().anyMatch(e -> e.contains("还需 1 个座位")),
                "应报告缺 1 座，实际=" + partialErrs);
    }
}

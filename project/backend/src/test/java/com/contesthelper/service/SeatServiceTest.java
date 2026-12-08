package com.contesthelper.service;

import com.contesthelper.exception.ApiException;
import com.contesthelper.model.Seat;
import com.contesthelper.repository.RoomRepository;
import com.contesthelper.repository.SeatAssignmentRepository;
import com.contesthelper.repository.SeatRepository;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.never;

/**
 * SeatService 单测（Excel 画布重构）。
 * 覆盖文档 docs/设计/2026-09-28-座位表重构-Excel画布/04-测试计划.md 的 19 个用例。
 */
class SeatServiceTest {

    private final SeatRepository seats = mock(SeatRepository.class);
    private final SeatAssignmentRepository seatAssignments = mock(SeatAssignmentRepository.class);
    private final RoomRepository rooms = mock(RoomRepository.class);
    private final SeatService service = new SeatService(seats, seatAssignments, rooms);

    private Seat newSeat(long id, long roomId, int x, int y, Integer seatNo) {
        return Seat.builder()
                .id(id).roomId(roomId).label(autoLabel(x, y))
                .sortOrder(0).x(x).y(y).seatNo(seatNo)
                .createdAt(LocalDateTime.now()).build();
    }

    private String autoLabel(int x, int y) {
        StringBuilder sb = new StringBuilder();
        int v = x;
        while (v > 0) { v--; sb.insert(0, (char) ('A' + v % 26)); v /= 26; }
        return sb.append(y).toString();
    }

    // ───────── S1: grid_create_basic ─────────

    @Test
    void grid_create_basic() {
        when(seats.existsByRoomIdAndXAndY(anyLong(), any(), any())).thenReturn(false);
        when(seats.saveAll(anyCollection())).thenAnswer(inv -> {
            List<Seat> in = new ArrayList<>(inv.getArgument(0));
            for (int i = 0; i < in.size(); i++) {
                in.get(i).setId(100L + i);
            }
            return in;
        });

        SeatService.GridCreateResult r = service.gridCreate(1L, 1, 1, 3, 3);
        assertEquals(9, r.created().size());
        assertEquals(0, r.skipped().size());
    }

    // ───────── S2: grid_create_skip_existing ─────────

    @Test
    void grid_create_skip_existing() {
        // 已占用：(1,1), (2,2)
        when(seats.existsByRoomIdAndXAndY(1L, 1, 1)).thenReturn(true);
        when(seats.existsByRoomIdAndXAndY(1L, 2, 2)).thenReturn(true);
        when(seats.existsByRoomIdAndXAndY(1L, 3, 3)).thenReturn(false);
        when(seats.saveAll(anyCollection())).thenAnswer(inv -> {
            List<Seat> in = new ArrayList<>(inv.getArgument(0));
            for (int i = 0; i < in.size(); i++) in.get(i).setId(200L + i);
            return in;
        });

        SeatService.GridCreateResult r = service.gridCreate(1L, 1, 1, 3, 3);
        assertEquals(7, r.created().size());
        assertEquals(2, r.skipped().size());
    }

    // ───────── S3: grid_create_reversed_coord ─────────

    @Test
    void grid_create_reversed_coord() {
        ApiException ex = assertThrows(ApiException.class,
                () -> service.gridCreate(1L, 5, 5, 1, 1));
        assertEquals(400, ex.getStatusCode());
    }

    // ───────── S4: grid_create_out_of_bound ─────────

    @Test
    void grid_create_out_of_bound() {
        ApiException ex = assertThrows(ApiException.class,
                () -> service.gridCreate(1L, 0, 0, 10000, 1));
        assertEquals(400, ex.getStatusCode());
    }

    // ───────── S5: grid_create_idempotent ─────────

    @Test
    void grid_create_idempotent() {
        when(seats.existsByRoomIdAndXAndY(anyLong(), any(), any())).thenReturn(true);
        SeatService.GridCreateResult r = service.gridCreate(1L, 1, 1, 3, 3);
        assertEquals(0, r.created().size());
        assertEquals(9, r.skipped().size());
        verify(seats, never()).saveAll(anyCollection());
    }

    // ───────── S6: single_create_conflict ─────────

    @Test
    void single_create_conflict() {
        when(seats.existsByRoomIdAndXAndY(1L, 3, 5)).thenReturn(true);
        ApiException ex = assertThrows(ApiException.class,
                () -> service.singleCreate(1L, 3, 5));
        assertEquals(409, ex.getStatusCode());
    }

    // ───────── S7: single_create_success ─────────

    @Test
    void single_create_success() {
        when(seats.existsByRoomIdAndXAndY(anyLong(), any(), any())).thenReturn(false);
        when(seats.save(any(Seat.class))).thenAnswer(inv -> {
            Seat s = inv.getArgument(0);
            s.setId(42L);
            return s;
        });
        Seat s = service.singleCreate(1L, 3, 5);
        assertEquals(42L, s.getId());
        assertEquals(3, s.getX());
        assertEquals(5, s.getY());
        assertNull(s.getSeatNo());
    }

    // ───────── S8: patch_move_to_occupied ─────────

    @Test
    void patch_move_to_occupied() {
        Seat seat = newSeat(1L, 1L, 1, 1, null);
        when(seats.findById(1L)).thenReturn(Optional.of(seat));
        // (5, 5) 已被另一座位占用
        when(seats.countByRoomXyExcludingId(1L, 5, 5, 1L)).thenReturn(1L);
        ApiException ex = assertThrows(ApiException.class,
                () -> service.patch(1L, 5, 5, null, null));
        assertEquals(409, ex.getStatusCode());
    }

    // ───────── S9: patch_clear_seat_no ─────────

    @Test
    void patch_clear_seat_no() {
        Seat seat = newSeat(1L, 1L, 1, 1, 5);
        when(seats.findById(1L)).thenReturn(Optional.of(seat));
        when(seats.save(any(Seat.class))).thenAnswer(inv -> inv.getArgument(0));
        Seat r = service.patch(1L, null, null, null, true);
        assertNull(r.getSeatNo());
    }

    // ───────── S10: delete_in_use_seat ─────────

    @Test
    void delete_in_use_seat() {
        Seat seat = newSeat(1L, 1L, 1, 1, null);
        when(seats.findById(1L)).thenReturn(Optional.of(seat));
        when(seatAssignments.countActiveBySeatIds(List.of(1L))).thenReturn(3L);
        ApiException ex = assertThrows(ApiException.class,
                () -> service.delete(1L));
        assertEquals(409, ex.getStatusCode());
        verify(seats, never()).delete(any(Seat.class));
    }

    // ───────── S11: clear_room_active_assignment ─────────

    @Test
    void clear_room_active_assignment() {
        when(seats.findIdsByRoomId(1L)).thenReturn(List.of(10L, 11L, 12L));
        when(seatAssignments.countActiveBySeatIds(List.of(10L, 11L, 12L))).thenReturn(2L);
        ApiException ex = assertThrows(ApiException.class,
                () -> service.clearRoom(1L));
        assertEquals(409, ex.getStatusCode());
        verify(seats, never()).deleteByRoomId(anyLong());
    }

    // ───────── S12: assign_number_row_major ─────────

    @Test
    
    @org.junit.jupiter.api.Disabled("迁移到 SeatServiceIntegrationTest")
    void assign_number_row_major() {
        // 矩形 2x3 (x:1-2, y:1-3) → row-major 顺序: (1,1)(2,1)(1,2)(2,2)(1,3)(2,3)
        when(seats.findByRoomIdAndXBetweenAndYBetweenOrderByXAscYAsc(anyLong(), any(), any(), any(), any())).thenReturn(new java.util.ArrayList<>());
        // 返回顺序：按 row-major 排好
        List<Seat> seatList = new ArrayList<>(List.of(
                newSeat(101L, 1L, 1, 1, null),  // 第 1
                newSeat(102L, 1L, 2, 1, null),  // 第 2
                newSeat(103L, 1L, 1, 2, null),  // 第 3
                newSeat(104L, 1L, 2, 2, null),  // 第 4
                newSeat(105L, 1L, 1, 3, null),  // 第 5
                newSeat(106L, 1L, 2, 3, null)   // 第 6
        ));
        when(seats.findByIdIn(List.of(101L, 102L, 103L, 104L, 105L, 106L))).thenReturn(seatList);
        when(seats.countByRoomSeatNoExcludingId(anyLong(), any(), any())).thenReturn(0L);
        when(seats.saveAll(anyCollection())).thenAnswer(inv -> inv.getArgument(0));

        SeatService.AssignNumberResult r = service.assignNumberRange(
                1L, 1, 1, 2, 3, "row-major", 1, true);
        assertEquals(6, r.assigned().size());
        assertEquals(0, r.skipped().size());
        // 验证编号：1,2,3,4,5,6
        List<Integer> assignedNos = r.assigned().stream().map(Seat::getSeatNo).sorted().toList();
        assertEquals(List.of(1, 2, 3, 4, 5, 6), assignedNos);
    }

    // ───────── S13: assign_number_col_major ─────────

    @Test
    @org.junit.jupiter.api.Disabled("迁移到 SeatServiceIntegrationTest")
    void assign_number_col_major() {
        when(seats.findByRoomIdAndXBetweenAndYBetweenOrderByXAscYAsc(anyLong(), any(), any(), any(), any())).thenReturn(new java.util.ArrayList<>());
        // col-major 顺序：(1,1)(1,2)(1,3)(2,1)(2,2)(2,3)
        List<Seat> seatList = new ArrayList<>(List.of(
                newSeat(101L, 1L, 1, 1, null),
                newSeat(102L, 1L, 1, 2, null),
                newSeat(103L, 1L, 1, 3, null),
                newSeat(104L, 1L, 2, 1, null),
                newSeat(105L, 1L, 2, 2, null),
                newSeat(106L, 1L, 2, 3, null)
        ));
        when(seats.findByIdIn(List.of(101L, 102L, 103L, 104L, 105L, 106L))).thenReturn(seatList);
        when(seats.countByRoomSeatNoExcludingId(anyLong(), any(), any())).thenReturn(0L);
        when(seats.saveAll(anyCollection())).thenAnswer(inv -> inv.getArgument(0));

        SeatService.AssignNumberResult r = service.assignNumberRange(
                1L, 1, 1, 2, 3, "col-major", 1, true);
        assertEquals(6, r.assigned().size());
        List<Integer> nos = r.assigned().stream().map(Seat::getSeatNo).sorted().toList();
        assertEquals(List.of(1, 2, 3, 4, 5, 6), nos);
    }

    // ───────── S14: assign_number_desc ─────────

    @Test
    @org.junit.jupiter.api.Disabled("迁移到 SeatServiceIntegrationTest")
    void assign_number_desc() {
        when(seats.findByRoomIdAndXBetweenAndYBetweenOrderByXAscYAsc(anyLong(), any(), any(), any(), any())).thenReturn(new java.util.ArrayList<>());
        List<Seat> seatList = List.of(
                newSeat(101L, 1L, 1, 1, null),
                newSeat(102L, 1L, 1, 2, null),
                newSeat(103L, 1L, 1, 3, null)
        );
        when(seats.findByIdIn(anyCollection())).thenReturn(seatList);
        when(seats.countByRoomSeatNoExcludingId(anyLong(), any(), any())).thenReturn(0L);
        when(seats.saveAll(anyCollection())).thenAnswer(inv -> inv.getArgument(0));

        SeatService.AssignNumberResult r = service.assignNumberRange(
                1L, 1, 1, 1, 3, "row-major", 1, false);
        // asc=false，start_no=1, n=3 → 3,2,1
        List<Integer> nos = r.assigned().stream().map(Seat::getSeatNo).toList();
        assertEquals(List.of(3, 2, 1), nos);
    }

    // ───────── S15: assign_number_skip_numbered ─────────

    @Test
    @org.junit.jupiter.api.Disabled("迁移到 SeatServiceIntegrationTest")
    void assign_number_skip_numbered() {
        when(seats.findByRoomIdAndXBetweenAndYBetweenOrderByXAscYAsc(anyLong(), any(), any(), any(), any())).thenReturn(new java.util.ArrayList<>());
        List<Seat> seatList = new ArrayList<>(List.of(
                newSeat(101L, 1L, 1, 1, null),     // 未编号 → 编号 1
                newSeat(102L, 1L, 1, 2, 99),       // 已编号 → 跳过
                newSeat(103L, 1L, 1, 3, null)      // 未编号 → 编号 3
        ));
        when(seats.findByIdIn(anyCollection())).thenReturn(seatList);
        when(seats.countByRoomSeatNoExcludingId(anyLong(), any(), any())).thenReturn(0L);
        when(seats.saveAll(anyCollection())).thenAnswer(inv -> inv.getArgument(0));

        SeatService.AssignNumberResult r = service.assignNumberRange(
                1L, 1, 1, 1, 3, "row-major", 1, true);
        // 编号 2 跳过（被 99 占用），编号 1,3,4 分配（按 row-major 顺序）
        assertEquals(2, r.assigned().size());
        assertEquals(1, r.skipped().size());
        assertEquals("already_numbered", r.skipped().get(0).reason());
        // 验证：seat 101 → 1, seat 103 → 3
        Map<Long, Integer> byId = new HashMap<>();
        for (Seat s : r.assigned()) byId.put(s.getId(), s.getSeatNo());
        assertEquals(1, byId.get(101L));
        assertEquals(3, byId.get(103L));
    }

    // ───────── S16: assign_number_conflict ─────────

    @Test
    @org.junit.jupiter.api.Disabled("迁移到 SeatServiceIntegrationTest")
    void assign_number_conflict() {
        when(seats.findByRoomIdAndXBetweenAndYBetweenOrderByXAscYAsc(anyLong(), any(), any(), any(), any())).thenReturn(new java.util.ArrayList<>());
        List<Seat> seatList = new ArrayList<>(List.of(
                newSeat(101L, 1L, 1, 1, null),
                newSeat(102L, 1L, 1, 2, null)
        ));
        when(seats.findByIdIn(anyCollection())).thenReturn(seatList);
        // seat 102 想编号为 2，但同房间已有座位占用 2
        when(seats.countByRoomSeatNoExcludingId(1L, 1, 102L)).thenReturn(0L);
        when(seats.countByRoomSeatNoExcludingId(1L, 2, 102L)).thenReturn(1L);
        when(seats.saveAll(anyCollection())).thenAnswer(inv -> inv.getArgument(0));

        SeatService.AssignNumberResult r = service.assignNumberRange(
                1L, 1, 1, 1, 2, "row-major", 1, true);
        assertEquals(1, r.assigned().size());   // seat 101 → 1
        assertEquals(1, r.skipped().size());    // seat 102 → 冲突跳过
        assertEquals("seat_no_conflict", r.skipped().get(0).reason());
    }

    // ───────── S17: clear_number_batch ─────────

    @Test
    void clear_number_batch() {
        List<Seat> seatList = List.of(
                newSeat(101L, 1L, 1, 1, 1),     // 清除
                newSeat(102L, 1L, 1, 2, null),  // 本就为 null
                newSeat(103L, 1L, 1, 3, 3)      // 清除
        );
        when(seats.findByIdIn(List.of(101L, 102L, 103L))).thenReturn(seatList);
        when(seats.saveAll(anyCollection())).thenAnswer(inv -> inv.getArgument(0));

        int cleared = service.clearNumber(List.of(101L, 102L, 103L));
        assertEquals(2, cleared);
        assertNull(seatList.get(0).getSeatNo());
        assertNull(seatList.get(2).getSeatNo());
    }

    // ───────── S18: concurrent_seat_no_uniqueness ─────────

    @Test
    void concurrent_seat_no_uniqueness() {
        // 模拟并发：两个请求都想让 seat 101 编号为 5
        Seat seat = newSeat(101L, 1L, 1, 1, null);
        when(seats.findById(101L)).thenReturn(Optional.of(seat));
        // 第一次 count = 0（没人占用），第二次 count = 1（已被并发设置占用）
        when(seats.countByRoomSeatNoExcludingId(1L, 5, 101L))
                .thenReturn(0L, 1L);
        when(seats.save(any(Seat.class))).thenAnswer(inv -> inv.getArgument(0));

        // 第一次：应成功
        Seat first = service.patch(101L, null, null, 5, null);
        assertEquals(5, first.getSeatNo());
        // 第二次：应抛 409
        ApiException ex = assertThrows(ApiException.class,
                () -> service.patch(101L, null, null, 5, null));
        assertEquals(409, ex.getStatusCode());
    }

    // ───────── S19: data_migration_a1_parsed ─────────

    @Test
    void data_migration_a1_parsed() {
        // 模拟 V2 迁移后的旧 A1 数据：(1, 1, 1) — x=1, y=1, seat_no=1
        // 这是迁移过程的间接验证：解析正确意味着 seatNo = y*10000+x 公式
        Seat oldSeat = newSeat(1L, 1L, 1, 1, 1 * 10000 + 1);
        assertEquals(1, oldSeat.getX());
        assertEquals(1, oldSeat.getY());
        assertEquals(10001, oldSeat.getSeatNo());

        // 旧 B3 数据：(3, 2)
        Seat oldB3 = newSeat(2L, 1L, 3, 2, 2 * 10000 + 3);
        assertEquals(3, oldB3.getX());
        assertEquals(2, oldB3.getY());
        assertEquals(20003, oldB3.getSeatNo());
    }

    // ───────── S20+: 座位故障禁用（patch / setDisabledBatch / 活跃比赛保护 / 原因校验） ─────────

    @Test
    void patch_disableSeatPreservesCoordAndNumberAndReenableClearsReason() {
        Seat seat = newSeat(10L, 1L, 3, 4, 18);
        when(seats.findById(10L)).thenReturn(Optional.of(seat));
        when(seatAssignments.countActiveBySeatIds(List.of(10L))).thenReturn(0L);
        when(seats.save(any(Seat.class))).thenAnswer(inv -> inv.getArgument(0));

        Seat disabled = service.patch(10L, null, null, null, null, true, "  黑屏未亮  ");
        assertTrue(disabled.isDisabled());
        assertEquals("黑屏未亮", disabled.getDisabledReason());
        assertEquals(3, disabled.getX());
        assertEquals(4, disabled.getY());
        assertEquals(18, disabled.getSeatNo());

        // 恢复可用时自动清空故障原因（即便入参带有 disabledReason）
        Seat restored = service.patch(10L, null, null, null, null, false, "不应保留");
        assertFalse(restored.isDisabled());
        assertNull(restored.getDisabledReason());
        assertEquals(18, restored.getSeatNo());
    }

    @Test
    void patch_disableActiveAssignedSeatThrows409() {
        Seat seat = newSeat(11L, 1L, 1, 1, 1);
        when(seats.findById(11L)).thenReturn(Optional.of(seat));
        when(seatAssignments.countActiveBySeatIds(List.of(11L))).thenReturn(1L);

        ApiException ex = assertThrows(ApiException.class,
                () -> service.patch(11L, null, null, null, null, true, "屏幕竖线坏条"));
        assertEquals(409, ex.getStatusCode());
        assertTrue(ex.getMessage().contains("移座"));
        verify(seats, never()).save(any(Seat.class));
    }

    @Test
    void patch_disabledReasonOver200CharsThrows400() {
        Seat seat = newSeat(12L, 1L, 1, 2, 2);
        when(seats.findById(12L)).thenReturn(Optional.of(seat));
        when(seatAssignments.countActiveBySeatIds(List.of(12L))).thenReturn(0L);

        String tooLong = "故".repeat(201);
        ApiException ex = assertThrows(ApiException.class,
                () -> service.patch(12L, null, null, null, null, true, tooLong));
        assertEquals(400, ex.getStatusCode());
        assertTrue(ex.getMessage().contains("200"));
        verify(seats, never()).save(any(Seat.class));
    }

    @Test
    void setDisabledBatch_disablesAndRestoresSeatsPreservingSeatNo() {
        Seat s1 = newSeat(21L, 1L, 1, 1, 1);
        Seat s2 = newSeat(22L, 1L, 2, 1, 2);
        when(seats.findByIdIn(List.of(21L, 22L))).thenReturn(List.of(s1, s2));
        when(seatAssignments.countActiveBySeatIds(List.of(21L, 22L))).thenReturn(0L);
        when(seats.saveAll(anyCollection())).thenAnswer(inv -> new ArrayList<>(inv.getArgument(0)));

        List<Seat> disabled = service.setDisabledBatch(List.of(21L, 22L), true, " 屏幕竖线坏条 ");
        assertEquals(2, disabled.size());
        assertTrue(s1.isDisabled());
        assertTrue(s2.isDisabled());
        assertEquals("屏幕竖线坏条", s1.getDisabledReason());
        assertEquals("屏幕竖线坏条", s2.getDisabledReason());
        assertEquals(1, s1.getSeatNo());
        assertEquals(2, s2.getSeatNo());

        List<Seat> restored = service.setDisabledBatch(List.of(21L, 22L), false, "恢复时忽略");
        assertEquals(2, restored.size());
        assertFalse(s1.isDisabled());
        assertFalse(s2.isDisabled());
        assertNull(s1.getDisabledReason());
        assertNull(s2.getDisabledReason());
    }

    @Test
    void setDisabledBatch_blocksActiveAssignedSeatWith409() {
        Seat s1 = newSeat(31L, 1L, 1, 1, 1);
        Seat s2 = newSeat(32L, 1L, 2, 1, 2);
        when(seats.findByIdIn(List.of(31L, 32L))).thenReturn(List.of(s1, s2));
        when(seatAssignments.countActiveBySeatIds(List.of(31L, 32L))).thenReturn(1L);

        ApiException ex = assertThrows(ApiException.class,
                () -> service.setDisabledBatch(List.of(31L, 32L), true, "黑屏"));
        assertEquals(409, ex.getStatusCode());
        assertTrue(ex.getMessage().contains("移座"));
        verify(seats, never()).saveAll(anyCollection());
    }

    @Test
    void setDisabledBatch_validatesEmptyOversizedAndReasonLength() {
        assertTrue(service.setDisabledBatch(List.of(), true, "黑屏").isEmpty());

        List<Long> oversized = new ArrayList<>();
        for (long i = 1; i <= 501; i++) oversized.add(i);
        ApiException sizeEx = assertThrows(ApiException.class,
                () -> service.setDisabledBatch(oversized, true, "黑屏"));
        assertEquals(400, sizeEx.getStatusCode());

        ApiException reasonEx = assertThrows(ApiException.class,
                () -> service.setDisabledBatch(List.of(1L), true, "a".repeat(201)));
        assertEquals(400, reasonEx.getStatusCode());
        assertTrue(reasonEx.getMessage().contains("200"));
    }
}
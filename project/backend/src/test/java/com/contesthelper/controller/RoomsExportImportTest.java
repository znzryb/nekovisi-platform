package com.contesthelper.controller;

import com.contesthelper.exception.ApiException;
import com.contesthelper.model.Room;
import com.contesthelper.model.Seat;
import com.contesthelper.repository.*;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 机房配置导入/导出（单个与多个机房、同名冲突策略、活跃比赛覆盖拦截）单元测试。
 */
class RoomsExportImportTest {

    @Test
    @DisplayName("导出单个与多个机房：保留完整 2D 坐标、编号与故障占位格（seat_no=null）")
    @SuppressWarnings("unchecked")
    void exportSingleAndMultipleRoomsPreservesLayoutAndFaultySeats() {
        var ctx = fixture();
        Room r1 = room(1L, "信息楼 401");
        Room r2 = room(2L, "信息楼 402");
        when(ctx.rooms.findAllById(List.of(1L))).thenReturn(List.of(r1));
        when(ctx.rooms.findAllByOrderByIdAsc()).thenReturn(List.of(r1, r2));
        when(ctx.seats.findByRoomIdOrderBySortOrder(1L)).thenReturn(List.of(
                seat(11L, 1L, 2, 1, null, "B1"),
                seat(10L, 1L, 1, 1, 1, "A1")));
        when(ctx.seats.findByRoomIdOrderBySortOrder(2L)).thenReturn(List.of(
                seat(20L, 2L, 1, 1, 1, "A1")));

        Map<String, Object> single = ctx.controller.exportRooms("1");
        assertEquals("nekovisi-rooms/1", single.get("schema"));
        List<Map<String, Object>> singleRooms = (List<Map<String, Object>>) single.get("rooms");
        assertEquals(1, singleRooms.size());
        assertEquals("信息楼 401", singleRooms.get(0).get("name"));
        List<Map<String, Object>> exportedSeats = (List<Map<String, Object>>) singleRooms.get(0).get("seats");
        assertEquals(2, exportedSeats.size());
        assertEquals(1, exportedSeats.get(0).get("x"));
        assertEquals(1, exportedSeats.get(0).get("seat_no"));
        assertEquals(2, exportedSeats.get(1).get("x"));
        assertNull(exportedSeats.get(1).get("seat_no"), "故障占位座需保留 seat_no=null");

        Map<String, Object> all = ctx.controller.exportRooms(null);
        assertEquals(2, ((List<?>) all.get("rooms")).size());
    }

    @Test
    @DisplayName("导入多机房：rename 自动重命名，skip 跳过同名，overwrite 在活跃比赛占用时拒绝覆盖")
    @SuppressWarnings("unchecked")
    void importSupportsRenameSkipAndProtectedOverwrite() {
        var ctx = fixture();
        Room existing = room(1L, "信息楼 401");
        when(ctx.rooms.findByName("信息楼 401")).thenReturn(Optional.of(existing));
        when(ctx.rooms.findByName("信息楼 401 (2)")).thenReturn(Optional.empty());
        when(ctx.rooms.findByName("新建机房")).thenReturn(Optional.empty());
        when(ctx.rooms.saveAndFlush(any(Room.class))).thenAnswer(inv -> {
            Room r = inv.getArgument(0);
            if (r.getId() == null) r.setId(99L);
            return r;
        });
        when(ctx.seats.findByRoomIdOrderBySortOrder(anyLong())).thenReturn(List.of());

        List<Map<String, Object>> roomsPayload = List.of(
                Map.of("name", "信息楼 401", "seats", List.of(Map.of("x", 1, "y", 1, "seat_no", 1))),
                Map.of("name", "新建机房", "seats", List.of(Map.of("x", 1, "y", 1, "seat_no", 1), Map.of("x", 2, "y", 1))));

        // 1. rename 策略：同名自动改名为 "信息楼 401 (2)"
        Map<String, Object> renamedRes = ctx.controller.importRooms(Map.of(
                "conflict_strategy", "rename",
                "rooms", roomsPayload));
        assertEquals(2, renamedRes.get("created_count"));
        assertEquals(0, ((List<?>) renamedRes.get("errors")).size());

        // 2. skip 策略：跳过同名
        Map<String, Object> skipRes = ctx.controller.importRooms(Map.of(
                "conflict_strategy", "skip",
                "rooms", roomsPayload));
        assertEquals(1, skipRes.get("created_count"));
        assertEquals(1, skipRes.get("skipped_count"));

        // 3. overwrite 策略：若同名机房被活跃比赛占用，拒绝覆盖并记录错误
        when(ctx.seats.findIdsByRoomId(1L)).thenReturn(List.of(10L));
        when(ctx.seatAssignments.countActiveBySeatIds(List.of(10L))).thenReturn(3L);
        Map<String, Object> overwriteBlocked = ctx.controller.importRooms(Map.of(
                "conflict_strategy", "overwrite",
                "rooms", List.of(Map.of("name", "信息楼 401", "seats", List.of(Map.of("x", 1, "y", 1, "seat_no", 1))))));
        assertEquals(0, overwriteBlocked.get("overwritten_count"));
        List<String> errs = (List<String>) overwriteBlocked.get("errors");
        assertEquals(1, errs.size());
        assertTrue(errs.get(0).contains("活跃比赛"));
    }

    @Test
    @DisplayName("导入校验：拦截重复坐标与重复座位编号")
    @SuppressWarnings("unchecked")
    void importRejectsDuplicateCoordsAndDuplicateSeatNumbers() {
        var ctx = fixture();
        Map<String, Object> res = ctx.controller.importRooms(Map.of(
                "conflict_strategy", "rename",
                "rooms", List.of(
                        Map.of("name", "重复坐标机房", "seats", List.of(
                                Map.of("x", 1, "y", 1, "seat_no", 1),
                                Map.of("x", 1, "y", 1, "seat_no", 2))),
                        Map.of("name", "重号机房", "seats", List.of(
                                Map.of("x", 1, "y", 1, "seat_no", 5),
                                Map.of("x", 2, "y", 1, "seat_no", 5))))));
        assertEquals(0, res.get("created_count"));
        List<String> errors = (List<String>) res.get("errors");
        assertEquals(2, errors.size());
        assertTrue(errors.get(0).contains("重复坐标"));
        assertTrue(errors.get(1).contains("重复座位编号"));
    }

    @Test
    @DisplayName("导出不存在的机房 ID 返回 404")
    void exportMissingRoomThrowsNotFound() {
        var ctx = fixture();
        when(ctx.rooms.findAllById(List.of(404L))).thenReturn(List.of());
        ApiException ex = assertThrows(ApiException.class, () -> ctx.controller.exportRooms("404"));
        assertEquals(404, ex.getStatusCode());
    }

    @Test
    @DisplayName("导出故障禁用座位：故障座保留 disabled/disabled_reason，正常座不输出多余字段")
    @SuppressWarnings("unchecked")
    void exportIncludesDisabledOnlyForFaultySeats() {
        var ctx = fixture();
        Room r = room(1L, "信息楼 301");
        when(ctx.rooms.findAllById(List.of(1L))).thenReturn(List.of(r));
        Seat normal = seat(10L, 1L, 1, 1, 1, "A1");
        Seat faultyWithReason = Seat.builder().id(11L).roomId(1L).x(2).y(1).seatNo(2).label("B1")
                .disabled(true).disabledReason("黑屏未亮").sortOrder(2).createdAt(LocalDateTime.now()).build();
        Seat faultyNoReason = Seat.builder().id(12L).roomId(1L).x(3).y(1).seatNo(3).label("C1")
                .disabled(true).disabledReason("   ").sortOrder(3).createdAt(LocalDateTime.now()).build();
        when(ctx.seats.findByRoomIdOrderBySortOrder(1L)).thenReturn(List.of(normal, faultyWithReason, faultyNoReason));

        Map<String, Object> exported = ctx.controller.exportRooms("1");
        List<Map<String, Object>> roomsList = (List<Map<String, Object>>) exported.get("rooms");
        List<Map<String, Object>> exportedSeats = (List<Map<String, Object>>) roomsList.get(0).get("seats");
        assertEquals(3, exportedSeats.size());

        // 正常座位不输出 disabled 与 disabled_reason
        assertFalse(exportedSeats.get(0).containsKey("disabled"));
        assertFalse(exportedSeats.get(0).containsKey("disabled_reason"));

        // 带原因的故障座位
        assertEquals(true, exportedSeats.get(1).get("disabled"));
        assertEquals("黑屏未亮", exportedSeats.get(1).get("disabled_reason"));
        assertEquals(2, exportedSeats.get(1).get("seat_no"));

        // 无原因（或空白原因）的故障座位只输出 disabled=true
        assertEquals(true, exportedSeats.get(2).get("disabled"));
        assertFalse(exportedSeats.get(2).containsKey("disabled_reason"));
    }

    @Test
    @DisplayName("导入机房：兼容老 JSON 无 disabled 字段，支持新字段，disabled=false 忽略原因，原因超 200 字拦截")
    @SuppressWarnings("unchecked")
    void importHandlesLegacyAndDisabledSeatsAndRejectsOverlongReason() {
        var ctx = fixture();
        when(ctx.rooms.findByName(anyString())).thenReturn(Optional.empty());
        when(ctx.rooms.saveAndFlush(any(Room.class))).thenAnswer(inv -> {
            Room r = inv.getArgument(0);
            if (r.getId() == null) r.setId(55L);
            return r;
        });
        List<Seat> savedSeats = new ArrayList<>();
        when(ctx.seats.saveAll(anyCollection())).thenAnswer(inv -> {
            savedSeats.clear();
            for (Object o : (Collection<?>) inv.getArgument(0)) {
                savedSeats.add((Seat) o);
            }
            return savedSeats;
        });
        when(ctx.seats.findByRoomIdOrderBySortOrder(55L)).thenAnswer(inv -> savedSeats);

        Map<String, Object> seatLegacy = Map.of("x", 1, "y", 1, "seat_no", 1);
        Map<String, Object> seatDisabled = Map.of("x", 2, "y", 1, "seat_no", 2, "disabled", true, "disabled_reason", "  屏幕竖线坏条  ");
        Map<String, Object> seatFalseWithReason = Map.of("x", 3, "y", 1, "seat_no", 3, "disabled", false, "disabled_reason", "应被忽略");
        Map<String, Object> seatOverlong = Map.of("x", 1, "y", 1, "seat_no", 1, "disabled", true, "disabled_reason", "坏".repeat(201));

        Map<String, Object> res = ctx.controller.importRooms(Map.of(
                "conflict_strategy", "rename",
                "rooms", List.of(
                        Map.of("name", "新老混合机房", "seats", List.of(seatLegacy, seatDisabled, seatFalseWithReason)),
                        Map.of("name", "超长原因机房", "seats", List.of(seatOverlong))
                )));

        assertEquals(1, res.get("created_count"));
        List<String> errors = (List<String>) res.get("errors");
        assertEquals(1, errors.size());
        assertTrue(errors.get(0).contains("超过 200 字"));

        assertEquals(3, savedSeats.size());
        assertFalse(savedSeats.get(0).isDisabled());
        assertNull(savedSeats.get(0).getDisabledReason());
        assertTrue(savedSeats.get(1).isDisabled());
        assertEquals("屏幕竖线坏条", savedSeats.get(1).getDisabledReason());
        assertEquals(2, savedSeats.get(1).getSeatNo());
        assertFalse(savedSeats.get(2).isDisabled());
        assertNull(savedSeats.get(2).getDisabledReason());

        // 返回的 RoomResponse 含 disabledCount / usableCount
        List<com.contesthelper.dto.RoomResponse> created = (List<com.contesthelper.dto.RoomResponse>) res.get("created");
        assertEquals(1, created.get(0).getDisabledCount());
        assertEquals(2, created.get(0).getUsableCount());
        assertTrue(created.get(0).isAssignable());
    }

    private record Fixture(RoomsController controller, RoomRepository rooms, SeatRepository seats,
                           SeatAssignmentRepository seatAssignments) {}

    private static Fixture fixture() {
        RoomRepository rooms = mock(RoomRepository.class);
        SeatRepository seats = mock(SeatRepository.class);
        ContestRoomRepository contestRooms = mock(ContestRoomRepository.class);
        ContestRepository contests = mock(ContestRepository.class);
        SeatAssignmentRepository seatAssignments = mock(SeatAssignmentRepository.class);
        GroupRoomMappingRepository groupMappings = mock(GroupRoomMappingRepository.class);
        return new Fixture(
                new RoomsController(rooms, seats, contestRooms, contests, seatAssignments, groupMappings),
                rooms, seats, seatAssignments);
    }

    private static Room room(Long id, String name) {
        Room r = new Room();
        r.setId(id);
        r.setName(name);
        r.setCreatedAt(LocalDateTime.now());
        r.setUpdatedAt(LocalDateTime.now());
        return r;
    }

    private static Seat seat(Long id, Long roomId, int x, int y, Integer no, String label) {
        return Seat.builder().id(id).roomId(roomId).x(x).y(y).seatNo(no).label(label)
                .sortOrder(1).createdAt(LocalDateTime.now()).build();
    }
}

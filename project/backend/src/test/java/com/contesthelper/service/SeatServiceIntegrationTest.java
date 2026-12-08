package com.contesthelper.service;

import com.contesthelper.ContestHelperApplication;
import com.contesthelper.controller.ContestsController;
import com.contesthelper.controller.RoomsController;
import com.contesthelper.controller.SeatsController;
import com.contesthelper.dto.RoomResponse;
import com.contesthelper.dto.SeatPatchRequest;
import com.contesthelper.dto.SeatResponse;
import com.contesthelper.dto.SetSeatsDisabledRequest;
import com.contesthelper.exception.ApiException;
import com.contesthelper.model.Contest;
import com.contesthelper.model.ContestRoom;
import com.contesthelper.model.Registration;
import com.contesthelper.model.RegistrationForm;
import com.contesthelper.model.Room;
import com.contesthelper.model.Seat;
import com.contesthelper.model.SeatAssignment;
import com.contesthelper.repository.ContestRepository;
import com.contesthelper.repository.ContestRoomRepository;
import com.contesthelper.repository.RegistrationFormRepository;
import com.contesthelper.repository.RegistrationRepository;
import com.contesthelper.repository.RoomRepository;
import com.contesthelper.repository.SeatAssignmentRepository;
import com.contesthelper.repository.SeatRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 集成测试：Service 与真实 Repository 协作。
 *
 * 目的：防止 Bug-1 类问题（Service 调用 Repository 时参数顺序错位）再次逃过单测。
 * 单测 mock Repository 不走 SQL，会错过参数错位。
 * 集成测试用真实 DB 触发 SQL，参数错位立刻表现为返回空/异常。
 *
 * <p><b>数据隔离</b>：全类标 {@code @Transactional}（且<b>不标</b> {@code @Commit}），
 * 每个用例造出来的机房（名字 {@code 集成测试机房-<8位UUID>}）与座位随事务回滚丢弃。
 * 曾有一个用例带 {@code @Commit}，把回滚反转成提交，每跑一次往 5432 库里永久写
 * 一个机房（历史累积 91 个）—— 已删除该注解：断言只依赖本事务内可见的状态，
 * 不需要落库之后回读，删掉后测试仍全绿即证明提交是多余的。
 *
 * <p>留下的数据：无。
 */
@SpringBootTest(classes = ContestHelperApplication.class)
@ActiveProfiles("test")
class SeatServiceIntegrationTest {

    @Autowired
    private SeatService seatService;

    @Autowired
    private RoomRepository roomRepository;

    @Autowired
    private SeatRepository seatRepository;

    @Autowired
    private SeatsController seatsController;

    @Autowired
    private RoomsController roomsController;

    @Autowired
    private ContestsController contestsController;

    @Autowired
    private ContestRepository contestRepository;

    @Autowired
    private ContestRoomRepository contestRoomRepository;

    @Autowired
    private RegistrationFormRepository formRepository;

    @Autowired
    private RegistrationRepository registrationRepository;

    @Autowired
    private SeatAssignmentRepository seatAssignmentRepository;

    private Room createTestRoom() {
        Room r = new Room();
        r.setName("集成测试机房-" + UUID.randomUUID().toString().substring(0, 8));
        r.setCreatedAt(java.time.LocalDateTime.now());
        r.setUpdatedAt(java.time.LocalDateTime.now());
        return roomRepository.save(r);
    }

    @Test
    @Transactional
    void assignNumberRange_shouldProcessAllSeatsInRect() {
        // 创建 5x5 网格
        Room room = createTestRoom();
        long roomId = room.getId();
        for (int y = 1; y <= 5; y++) {
            for (int x = 1; x <= 5; x++) {
                Seat s = new Seat();
                s.setRoomId(roomId);
                s.setX(x);
                s.setY(y);
                s.setLabel("T" + x + y);
                s.setSortOrder(0);
                s.setCreatedAt(java.time.LocalDateTime.now());
                seatRepository.save(s);
            }
        }

        // 调 Service 给整个 5x5 矩形编号
        SeatService.AssignNumberResult result = seatService.assignNumberRange(
                roomId, 1, 1, 5, 5, "row-major", 100, true);

        assertEquals(25, result.assigned().size(),
                "Bug-1 防护：Service 应返回 25 个座位（含端点），实际 = " + result.assigned().size());
        assertEquals(0, result.skipped().size(),
                "不应有 skipped，实际 = " + result.skipped().size());

        // 验证编号值
        Seat s11 = seatRepository.findByRoomIdOrderBySortOrder(roomId).stream()
                .filter(s -> s.getX() == 1 && s.getY() == 1).findFirst().orElseThrow();
        assertEquals(100, s11.getSeatNo(), "(1,1) 应被编号 100");
    }

    @Test
    @Transactional
    void assignNumberRange_colMajorDesc() {
        Room room = createTestRoom();
        long roomId = room.getId();
        for (int y = 1; y <= 3; y++) {
            for (int x = 1; x <= 3; x++) {
                Seat s = new Seat();
                s.setRoomId(roomId);
                s.setX(x);
                s.setY(y);
                s.setLabel("C" + x + y);
                s.setSortOrder(0);
                s.setCreatedAt(java.time.LocalDateTime.now());
                seatRepository.save(s);
            }
        }

        SeatService.AssignNumberResult result = seatService.assignNumberRange(
                roomId, 1, 1, 3, 3, "col-major", 1, false);

        assertEquals(9, result.assigned().size());
        // col-major desc 9 座：1+9-1=9, 9-1=8, 7, 6, 5, 4, 3, 2, 1
        Seat first = result.assigned().get(0);
        assertEquals(9, first.getSeatNo(), "col-major desc 首座 seat_no 应为 9");
    }

    @Test
    @Transactional
    void assignNumberRange_emptyRect() {
        Room room = createTestRoom();
        long roomId = room.getId();

        // 没座位，矩形查询应返回 0
        SeatService.AssignNumberResult result = seatService.assignNumberRange(
                roomId, 1, 1, 5, 5, "row-major", 1, true);

        assertEquals(0, result.assigned().size());
        assertEquals(0, result.skipped().size());
    }

    @Test
    @Transactional
    void clearNumber_shouldCountCleared() {
        Room room = createTestRoom();
        long roomId = room.getId();
        Seat s1 = new Seat();
        s1.setRoomId(roomId);
        s1.setX(1); s1.setY(1);
        s1.setLabel("K1");
        s1.setSortOrder(0);
        s1.setSeatNo(1);
        s1.setCreatedAt(java.time.LocalDateTime.now());
        seatRepository.save(s1);
        long id1 = s1.getId();

        Seat s2 = new Seat();
        s2.setRoomId(roomId);
        s2.setX(2); s2.setY(1);
        s2.setLabel("K2");
        s2.setSortOrder(0);
        s2.setSeatNo(2);
        s2.setCreatedAt(java.time.LocalDateTime.now());
        seatRepository.save(s2);
        long id2 = s2.getId();

        int cleared = seatService.clearNumber(java.util.List.of(id1, id2));
        assertEquals(2, cleared);

        // 验证已清
        Seat reloaded = seatRepository.findById(id1).orElseThrow();
        assertNull(reloaded.getSeatNo(), "编号应被清空");
    }

    @Test
    @Transactional
    @SuppressWarnings("unchecked")
    void seatDisabled_endToEndPersistenceControllerContractsAndActiveContestGuard() {
        Room room = createTestRoom();
        Long roomId = room.getId();

        Seat s1 = new Seat();
        s1.setRoomId(roomId);
        s1.setX(1); s1.setY(1);
        s1.setLabel("A1");
        s1.setSortOrder(1);
        s1.setSeatNo(1);
        s1.setCreatedAt(LocalDateTime.now());
        s1 = seatRepository.saveAndFlush(s1);

        Seat s2 = new Seat();
        s2.setRoomId(roomId);
        s2.setX(2); s2.setY(1);
        s2.setLabel("B1");
        s2.setSortOrder(2);
        s2.setSeatNo(2);
        s2.setCreatedAt(LocalDateTime.now());
        s2 = seatRepository.saveAndFlush(s2);
        final Long s2Id = s2.getId();

        // 1. POST /api/seats/set-disabled 禁用 s1，保留坐标与编号
        SetSeatsDisabledRequest disableReq = new SetSeatsDisabledRequest();
        disableReq.setSeatIds(List.of(s1.getId()));
        disableReq.setDisabled(true);
        disableReq.setDisabledReason("  黑屏未亮  ");
        Map<String, Object> setRes = seatsController.setDisabled(disableReq);
        assertEquals(1, setRes.get("count"));
        List<SeatResponse> updatedList = (List<SeatResponse>) setRes.get("updated");
        assertTrue(updatedList.get(0).isDisabled());
        assertEquals("黑屏未亮", updatedList.get(0).getDisabledReason());
        assertEquals(1, updatedList.get(0).getSeatNo());

        // 2. GET /api/rooms/ 反映 disabled_count=1, usable_count=1, assignable=true
        RoomResponse roomResp = roomsController.listRooms().stream()
                .filter(r -> roomId.equals(r.getId())).findFirst().orElseThrow();
        assertEquals(2, roomResp.getNumberedCount());
        assertEquals(1, roomResp.getDisabledCount());
        assertEquals(1, roomResp.getUsableCount());
        assertTrue(roomResp.isAssignable());
        assertNull(roomResp.getAssignableIssue());

        // 3. 关联未归档比赛并给 s2 分配选手
        RegistrationForm form = new RegistrationForm();
        form.setName("集成测试表-" + UUID.randomUUID().toString().substring(0, 8));
        form.setFields(List.of());
        form.setSourceGroups(Map.of());
        form.setStarredGroups(List.of());
        form.setCreatedAt(LocalDateTime.now());
        form.setUpdatedAt(LocalDateTime.now());
        form = formRepository.saveAndFlush(form);

        Registration reg = new Registration();
        reg.setFormId(form.getId());
        reg.setSource("默认");
        reg.setData(Map.of("姓名", "张三"));
        reg.setCreatedAt(LocalDateTime.now());
        reg.setUpdatedAt(LocalDateTime.now());
        reg = registrationRepository.saveAndFlush(reg);

        Contest contest = new Contest();
        contest.setName("集成测试赛-" + UUID.randomUUID().toString().substring(0, 8));
        contest.setPrefix("t" + UUID.randomUUID().toString().substring(0, 6));
        contest.setStatus("preparing");
        contest.setFormId(form.getId());
        contest.setPasswordLength(10);
        contest.setPenaltyTime(20);
        contest.setIsPublic(true);
        contest.setExportFields(List.of());
        contest.setCreatedAt(LocalDateTime.now());
        contest.setUpdatedAt(LocalDateTime.now());
        contest = contestRepository.saveAndFlush(contest);

        ContestRoom cr = new ContestRoom();
        cr.setContestId(contest.getId());
        cr.setRoomId(roomId);
        contestRoomRepository.saveAndFlush(cr);

        SeatAssignment sa = SeatAssignment.builder()
                .contestId(contest.getId())
                .registrationId(reg.getId())
                .seatId(s2.getId())
                .createdAt(LocalDateTime.now())
                .build();
        seatAssignmentRepository.saveAndFlush(sa);

        // 4. GET /api/contests/{id}/seat-assignments & export-check: total_seats 仅计可用座(1), disabled_count=1
        Map<String, Object> assignResp = contestsController.getSeatAssignments(contest.getId());
        List<Map<String, Object>> contestRoomsList = (List<Map<String, Object>>) assignResp.get("rooms");
        assertEquals(1, contestRoomsList.size());
        assertEquals(1L, ((Number) contestRoomsList.get(0).get("total_seats")).longValue());
        assertEquals(1L, ((Number) contestRoomsList.get(0).get("disabled_count")).longValue());
        List<Map<String, Object>> layoutSeats = (List<Map<String, Object>>) contestRoomsList.get(0).get("seats");
        Map<String, Object> layoutS1 = layoutSeats.stream()
                .filter(m -> ((Number) m.get("seat_no")).intValue() == 1).findFirst().orElseThrow();
        assertEquals(true, layoutS1.get("disabled"));
        assertEquals("黑屏未亮", layoutS1.get("disabled_reason"));

        Map<String, Object> exportCheck = contestsController.checkExportReadiness(contest.getId());
        List<Map<String, Object>> roomStats = (List<Map<String, Object>>) exportCheck.get("room_stats");
        assertEquals(1L, ((Number) roomStats.get(0).get("total_seats")).longValue());

        // 5. 活跃比赛保护（真实 SQL countActiveBySeatIds）：3 条写入路径禁用已分配的 s2 均抛 409
        SetSeatsDisabledRequest blockBatch = new SetSeatsDisabledRequest();
        blockBatch.setSeatIds(List.of(s2.getId()));
        blockBatch.setDisabled(true);
        blockBatch.setDisabledReason("屏幕竖线坏条");
        ApiException batchEx = assertThrows(ApiException.class, () -> seatsController.setDisabled(blockBatch));
        assertEquals(409, batchEx.getStatusCode());

        SeatPatchRequest blockPatch = new SeatPatchRequest();
        blockPatch.setDisabled(true);
        blockPatch.setDisabledReason("屏幕竖线坏条");
        ApiException patchEx = assertThrows(ApiException.class, () -> seatsController.patch(s2Id, blockPatch));
        assertEquals(409, patchEx.getStatusCode());

        ApiException upsertEx = assertThrows(ApiException.class, () -> seatService.batchUpsert(
                roomId, List.of(new SeatService.SeatUpsertItem(2, 1, 2, true, "屏幕竖线坏条"))));
        assertEquals(409, upsertEx.getStatusCode());

        // 6. 比赛归档（status=archived）后不再阻止标记 s2 故障禁用，且机房变为 all_disabled
        contest.setStatus("archived");
        contestRepository.saveAndFlush(contest);
        Map<String, Object> afterArchiveRes = seatsController.setDisabled(blockBatch);
        assertEquals(1, afterArchiveRes.get("count"));

        RoomResponse allDisabledResp = roomsController.listRooms().stream()
                .filter(r -> roomId.equals(r.getId())).findFirst().orElseThrow();
        assertFalse(allDisabledResp.isAssignable());
        assertEquals("all_disabled", allDisabledResp.getAssignableIssue());
        assertEquals(2, allDisabledResp.getDisabledCount());
        assertEquals(0, allDisabledResp.getUsableCount());

        // 7. PATCH 恢复 s1 可用自动清空原因
        SeatPatchRequest restoreReq = new SeatPatchRequest();
        restoreReq.setDisabled(false);
        restoreReq.setDisabledReason("应被清空");
        Map<String, Object> patchRestored = seatsController.patch(s1.getId(), restoreReq);
        SeatResponse restoredDto = (SeatResponse) patchRestored.get("seat");
        assertFalse(restoredDto.isDisabled());
        assertNull(restoredDto.getDisabledReason());

        // 8. LiveTrackerDataset.RoomSeatItem 4 参旧构造与 6 参新构造兼容
        LiveTrackerDataset.RoomSeatItem legacyItem = new LiveTrackerDataset.RoomSeatItem(1L, 1, 1, 1);
        assertFalse(legacyItem.disabled());
        assertNull(legacyItem.disabledReason());
        LiveTrackerDataset.RoomSeatItem disabledItem = new LiveTrackerDataset.RoomSeatItem(2L, 2, 1, 2, true, "黑屏未亮");
        assertTrue(disabledItem.disabled());
        assertEquals("黑屏未亮", disabledItem.disabledReason());
    }
}
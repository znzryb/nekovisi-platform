package com.contesthelper.service;

import com.contesthelper.exception.ApiException;
import com.contesthelper.model.*;
import com.contesthelper.repository.*;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 手动座位分配（落座 / 移座 / 互换 / 撤座）与账号推送状态联动回归测试。
 */
class ManualSeatAssignmentTest {

    @Test
    @DisplayName("未分配选手手动落座空座：创建分配、绑定账号并将已推账号标记 pending")
    void manualAssignUnassignedToEmptySeat() {
        var ctx = fixture("running");
        ContestAccount acc = ContestAccount.builder()
                .id(100L).contestId(1L).registrationId(10L).accountType("contest")
                .username("c001").password("pw").displayName("A").pushStatus("pushed")
                .createdAt(LocalDateTime.now()).build();
        when(ctx.seatAssignments.findByContestIdAndRegistrationId(1L, 10L)).thenReturn(Optional.empty());
        when(ctx.seatAssignments.findByContestIdAndSeatId(1L, 201L)).thenReturn(Optional.empty());
        when(ctx.seatAssignments.saveAndFlush(any(SeatAssignment.class))).thenAnswer(inv -> {
            SeatAssignment sa = inv.getArgument(0);
            sa.setId(500L);
            return sa;
        });
        when(ctx.contestAccounts.findByContestIdAndRegistrationIdIn(1L, List.of(10L))).thenReturn(List.of(acc));

        Map<String, Object> res = ctx.service.manualAssignOrSwap(1L, 10L, 201L, true);

        assertEquals("assigned", res.get("action"));
        assertEquals(1, res.get("accounts_marked_pending"));
        assertEquals(500L, acc.getSeatAssignmentId());
        assertEquals("pending", acc.getPushStatus());
    }

    @Test
    @DisplayName("两名已落座选手互换座位：通过 null 过渡安全交换并同时标记双方已推账号 pending")
    void manualSwapTwoSeatedParticipants() {
        var ctx = fixture("running");
        SeatAssignment saA = SeatAssignment.builder().id(501L).contestId(1L).registrationId(10L).seatId(201L).createdAt(LocalDateTime.now()).build();
        SeatAssignment saB = SeatAssignment.builder().id(502L).contestId(1L).registrationId(11L).seatId(202L).createdAt(LocalDateTime.now()).build();
        ContestAccount accA = ContestAccount.builder().id(101L).contestId(1L).registrationId(10L).seatAssignmentId(501L)
                .accountType("contest").username("c001").password("pw").displayName("A").pushStatus("pushed").createdAt(LocalDateTime.now()).build();
        ContestAccount accB = ContestAccount.builder().id(102L).contestId(1L).registrationId(11L).seatAssignmentId(502L)
                .accountType("contest").username("c002").password("pw").displayName("B").pushStatus("pushed").createdAt(LocalDateTime.now()).build();

        when(ctx.seatAssignments.findByContestIdAndRegistrationId(1L, 10L)).thenReturn(Optional.of(saA));
        when(ctx.seatAssignments.findByContestIdAndSeatId(1L, 202L)).thenReturn(Optional.of(saB));
        when(ctx.seatAssignments.saveAndFlush(any(SeatAssignment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(ctx.contestAccounts.findByContestIdAndRegistrationIdIn(1L, List.of(10L))).thenReturn(List.of(accA));
        when(ctx.contestAccounts.findByContestIdAndRegistrationIdIn(1L, List.of(11L))).thenReturn(List.of(accB));

        Map<String, Object> res = ctx.service.manualAssignOrSwap(1L, 10L, 202L, true);

        assertEquals("swapped", res.get("action"));
        assertEquals(202L, saA.getSeatId());
        assertEquals(201L, saB.getSeatId());
        assertEquals(2, res.get("accounts_marked_pending"));
        assertEquals("pending", accA.getPushStatus());
        assertEquals("pending", accB.getPushStatus());

        InOrder order = inOrder(ctx.seatAssignments);
        order.verify(ctx.seatAssignments, times(3)).saveAndFlush(any(SeatAssignment.class));
    }

    @Test
    @DisplayName("未分配选手不可覆盖已占座位；故障占位座和未关联机房均被拒绝")
    void manualAssignValidatesOccupancySeatNumberAndContestRoom() {
        var ctx = fixture("preparing");
        SeatAssignment occupied = SeatAssignment.builder().id(502L).contestId(1L).registrationId(11L).seatId(202L).createdAt(LocalDateTime.now()).build();
        when(ctx.seatAssignments.findByContestIdAndRegistrationId(1L, 10L)).thenReturn(Optional.empty());
        when(ctx.seatAssignments.findByContestIdAndSeatId(1L, 202L)).thenReturn(Optional.of(occupied));

        ApiException occEx = assertThrows(ApiException.class,
                () -> ctx.service.manualAssignOrSwap(1L, 10L, 202L, true));
        assertEquals(409, occEx.getStatusCode());

        // 故障/未编号占位座
        Seat faulty = Seat.builder().id(299L).roomId(100L).x(1).y(1).seatNo(null).label("X").build();
        when(ctx.seats.findById(299L)).thenReturn(Optional.of(faulty));
        ApiException faultyEx = assertThrows(ApiException.class,
                () -> ctx.service.manualAssignOrSwap(1L, 10L, 299L, true));
        assertEquals(400, faultyEx.getStatusCode());

        // 非当前比赛机房
        Seat foreignSeat = Seat.builder().id(300L).roomId(999L).x(1).y(1).seatNo(1).label("1").build();
        when(ctx.seats.findById(300L)).thenReturn(Optional.of(foreignSeat));
        ApiException foreignEx = assertThrows(ApiException.class,
                () -> ctx.service.manualAssignOrSwap(1L, 10L, 300L, true));
        assertEquals(400, foreignEx.getStatusCode());
    }

    @Test
    @DisplayName("手动落座/移座/互换到故障禁用座位：一律拦截 400 且提示包含故障原因")
    void manualAssignMoveAndSwapRejectsDisabledSeatWithReason() {
        var ctx = fixture("running");
        Seat disabledWithReason = Seat.builder()
                .id(250L).roomId(100L).x(3).y(1).seatNo(5).label("C1")
                .disabled(true).disabledReason("黑屏未亮").build();
        Seat disabledWithoutReason = Seat.builder()
                .id(251L).roomId(100L).x(4).y(1).seatNo(6).label("D1")
                .disabled(true).disabledReason(null).build();
        when(ctx.seats.findById(250L)).thenReturn(Optional.of(disabledWithReason));
        when(ctx.seats.findById(251L)).thenReturn(Optional.of(disabledWithoutReason));

        // 1. 未分配选手试图指定到带原因的故障座
        ApiException exWithReason = assertThrows(ApiException.class,
                () -> ctx.service.manualAssignOrSwap(1L, 10L, 250L, true));
        assertEquals(400, exWithReason.getStatusCode());
        assertTrue(exWithReason.getMessage().contains("故障禁用"));
        assertTrue(exWithReason.getMessage().contains("黑屏未亮"));

        // 2. 未分配选手试图指定到无原因的故障座（不应出现空括号）
        ApiException exWithoutReason = assertThrows(ApiException.class,
                () -> ctx.service.manualAssignOrSwap(1L, 10L, 251L, true));
        assertEquals(400, exWithoutReason.getStatusCode());
        assertTrue(exWithoutReason.getMessage().contains("故障禁用"));
        assertFalse(exWithoutReason.getMessage().contains("（）"));

        // 3. 已落座选手试图移座到故障座
        SeatAssignment existing = SeatAssignment.builder()
                .id(501L).contestId(1L).registrationId(10L).seatId(201L).createdAt(LocalDateTime.now()).build();
        when(ctx.seatAssignments.findByContestIdAndRegistrationId(1L, 10L)).thenReturn(Optional.of(existing));
        ApiException moveEx = assertThrows(ApiException.class,
                () -> ctx.service.manualAssignOrSwap(1L, 10L, 250L, true));
        assertEquals(400, moveEx.getStatusCode());
        assertTrue(moveEx.getMessage().contains("黑屏未亮"));
        assertEquals(201L, existing.getSeatId());
        verify(ctx.seatAssignments, never()).saveAndFlush(any(SeatAssignment.class));
    }

    @Test
    @DisplayName("撤座守卫：赛中已推送选手禁止撤空，赛中未推或赛前允许撤座并解绑账号")
    void unassignRespectsRunningPushedGuard() {
        var runningCtx = fixture("running");
        SeatAssignment sa = SeatAssignment.builder().id(501L).contestId(1L).registrationId(10L).seatId(201L).createdAt(LocalDateTime.now()).build();
        ContestAccount pushedAcc = ContestAccount.builder().id(101L).contestId(1L).registrationId(10L).seatAssignmentId(501L)
                .accountType("contest").username("c001").password("pw").displayName("A").pushStatus("pushed").createdAt(LocalDateTime.now()).build();
        when(runningCtx.seatAssignments.findByContestIdAndId(1L, 501L)).thenReturn(Optional.of(sa));
        when(runningCtx.contestAccounts.findByContestIdAndRegistrationIdIn(1L, List.of(10L))).thenReturn(List.of(pushedAcc));

        ApiException runningEx = assertThrows(ApiException.class, () -> runningCtx.service.unassignSeat(1L, 501L));
        assertEquals(409, runningEx.getStatusCode());

        // 赛前状态允许撤座，并解绑 + 标记 pending
        var prepCtx = fixture("preparing");
        ContestAccount prepPushed = ContestAccount.builder().id(101L).contestId(1L).registrationId(10L).seatAssignmentId(501L)
                .accountType("contest").username("c001").password("pw").displayName("A").pushStatus("pushed").createdAt(LocalDateTime.now()).build();
        when(prepCtx.seatAssignments.findByContestIdAndId(1L, 501L)).thenReturn(Optional.of(sa));
        when(prepCtx.contestAccounts.findByContestIdAndRegistrationIdIn(1L, List.of(10L))).thenReturn(List.of(prepPushed));

        Map<String, Object> res = prepCtx.service.unassignSeat(1L, 501L);
        assertEquals(true, res.get("ok"));
        assertNull(prepPushed.getSeatAssignmentId());
        assertEquals("pending", prepPushed.getPushStatus());
        verify(prepCtx.seatAssignments).delete(sa);
    }

    private record Fixture(SeatAssignmentService service,
                           ContestRepository contests,
                           RegistrationRepository registrations,
                           SeatRepository seats,
                           SeatAssignmentRepository seatAssignments,
                           ContestAccountRepository contestAccounts) {
    }

    private static Fixture fixture(String contestStatus) {
        ContestRepository contests = mock(ContestRepository.class);
        RegistrationRepository registrations = mock(RegistrationRepository.class);
        RegistrationFormRepository forms = mock(RegistrationFormRepository.class);
        GroupRoomMappingRepository groupMappings = mock(GroupRoomMappingRepository.class);
        ContestRoomRepository contestRooms = mock(ContestRoomRepository.class);
        RoomRepository rooms = mock(RoomRepository.class);
        SeatRepository seats = mock(SeatRepository.class);
        SeatAssignmentRepository seatAssignments = mock(SeatAssignmentRepository.class);
        ContestAccountRepository contestAccounts = mock(ContestAccountRepository.class);

        Contest c = new Contest();
        c.setId(1L);
        c.setFormId(2L);
        c.setStatus(contestStatus);
        when(contests.findLockedById(1L)).thenReturn(Optional.of(c));

        Registration r1 = new Registration();
        r1.setId(10L);
        r1.setFormId(2L);
        when(registrations.findById(10L)).thenReturn(Optional.of(r1));

        ContestRoom cr = new ContestRoom();
        cr.setContestId(1L);
        cr.setRoomId(100L);
        when(contestRooms.findByContestId(1L)).thenReturn(List.of(cr));

        Seat s1 = Seat.builder().id(201L).roomId(100L).x(1).y(1).seatNo(1).label("1").build();
        Seat s2 = Seat.builder().id(202L).roomId(100L).x(2).y(1).seatNo(2).label("2").build();
        when(seats.findById(201L)).thenReturn(Optional.of(s1));
        when(seats.findById(202L)).thenReturn(Optional.of(s2));

        SeatAssignmentService service = new SeatAssignmentService(
                contests, registrations, forms, groupMappings, contestRooms, rooms, seats, seatAssignments, contestAccounts);
        return new Fixture(service, contests, registrations, seats, seatAssignments, contestAccounts);
    }
}

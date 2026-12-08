/**
 * SeatService.batchUpsert 集成测试
 *
 * 用 @SpringBootTest 真实 DB（in-memory H2 或 postgres 容器）
 */
package com.contesthelper.service;

import com.contesthelper.model.Room;
import com.contesthelper.repository.RoomRepository;
import com.contesthelper.repository.SeatRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class BatchUpsertIntegrationTest {

    @Autowired SeatService seatService;
    @Autowired SeatRepository seats;
    @Autowired RoomRepository rooms;

    private Long roomId;

    @BeforeEach
    void setUp() {
        Room r = new Room();
        r.setName("batch-up-test-" + System.nanoTime());
        r.setCreatedAt(java.time.LocalDateTime.now());
        r.setUpdatedAt(java.time.LocalDateTime.now());
        rooms.save(r);
        this.roomId = r.getId();
    }

    @Test
    void createNewSeats_savesAll() {
        var items = List.of(
            new SeatService.SeatUpsertItem(1, 1, null),
            new SeatService.SeatUpsertItem(2, 1, null),
            new SeatService.SeatUpsertItem(1, 2, 100),
            new SeatService.SeatUpsertItem(2, 2, 101)
        );
        var r = seatService.batchUpsert(roomId, items);
        assertThat(r.created()).hasSize(4);
        assertThat(r.updated()).isEmpty();
        assertThat(r.skipped()).isEmpty();

        // DB 持久化
        var saved = seats.findByRoomIdOrderByYAscXAsc(roomId);
        assertThat(saved).hasSize(4);
        // 检查编号
        assertThat(saved.stream().filter(s -> s.getSeatNo() != null).count()).isEqualTo(2);
    }

    @Test
    void updateExistingSeat_changesSeatNo() {
        // 先创建一个座位
        seats.save(makeSeat(1, 1, null));
        seats.flush();

        var items = List.of(new SeatService.SeatUpsertItem(1, 1, 999));
        var r = seatService.batchUpsert(roomId, items);
        assertThat(r.created()).isEmpty();
        assertThat(r.updated()).hasSize(1);
        assertThat(r.skipped()).isEmpty();

        var saved = seats.findByRoomIdOrderByYAscXAsc(roomId).get(0);
        assertThat(saved.getSeatNo()).isEqualTo(999);
    }

    @Test
    void seatNoConflict_isAllowed() {
        // 重号在批次1 已放开：V4 删除 uq_seats_seat_no，UI 用琥珀色高亮但允许写入。
        // 比赛分配层（SeatAssignmentService）会检测到机房存在重号并整体跳过该机房。
        seats.save(makeSeat(1, 1, 100));
        seats.save(makeSeat(2, 1, null));
        seats.flush();

        // 给 (2,1) 赋 100：重号允许落库
        var items = List.of(new SeatService.SeatUpsertItem(2, 1, 100));
        var r = seatService.batchUpsert(roomId, items);
        assertThat(r.created()).isEmpty();
        assertThat(r.updated()).hasSize(1);
        assertThat(r.skipped()).isEmpty();

        // 两个座位都是 100
        var saved = seats.findByRoomIdOrderByYAscXAsc(roomId);
        var s21 = saved.stream().filter(s -> s.getX() == 2 && s.getY() == 1).findFirst().orElseThrow();
        assertThat(s21.getSeatNo()).isEqualTo(100);
    }

    @Test
    void clearSeatNo_passesNull() {
        seats.save(makeSeat(1, 1, 100));
        seats.flush();

        var items = List.of(new SeatService.SeatUpsertItem(1, 1, null));
        var r = seatService.batchUpsert(roomId, items);
        assertThat(r.updated()).hasSize(1);
        var saved = seats.findByRoomIdOrderByYAscXAsc(roomId).get(0);
        assertThat(saved.getSeatNo()).isNull();
    }

    @Test
    void mixedBatch_handlesAllTypes() {
        // 预存 (1,1) = 100
        seats.save(makeSeat(1, 1, 100));
        seats.flush();

        // batch: (1,1) 改 null + (2,1) 创建 200 + (1,2) 创建 null
        var items = List.of(
            new SeatService.SeatUpsertItem(1, 1, null),
            new SeatService.SeatUpsertItem(2, 1, 200),
            new SeatService.SeatUpsertItem(1, 2, null)
        );
        var r = seatService.batchUpsert(roomId, items);
        assertThat(r.updated()).hasSize(1);  // (1,1)
        assertThat(r.created()).hasSize(2);  // (2,1)(1,2)
        assertThat(r.skipped()).isEmpty();

        var saved = seats.findByRoomIdOrderByYAscXAsc(roomId);
        assertThat(saved).hasSize(3);
    }

    @Test
    void invalidCoords_areSkipped() {
        // 坐标范围放宽到 -9999..9999，只有越界才非法
        var items = List.of(
            new SeatService.SeatUpsertItem(-10000, 1, null), // x 越界非法
            new SeatService.SeatUpsertItem(1, -10000, null), // y 越界非法
            new SeatService.SeatUpsertItem(10000, 1, null),  // x 越界非法
            new SeatService.SeatUpsertItem(1, 1, null)       // 合法
        );
        var r = seatService.batchUpsert(roomId, items);
        assertThat(r.created()).hasSize(1);
        assertThat(r.skipped()).hasSize(3);
        assertThat(r.skipped().stream().allMatch(s -> "invalid_coordinates".equals(s.reason()))).isTrue();
    }

    @Test
    void emptyItems_returnsEmptyResult() {
        var r = seatService.batchUpsert(roomId, List.of());
        assertThat(r.created()).isEmpty();
        assertThat(r.updated()).isEmpty();
        assertThat(r.skipped()).isEmpty();
    }

    @Test
    void oversizedBatch_throwsBadRequest() {
        var items = new java.util.ArrayList<SeatService.SeatUpsertItem>();
        for (int i = 0; i < 501; i++) items.add(new SeatService.SeatUpsertItem(i + 1, 1, null));
        try {
            seatService.batchUpsert(roomId, items);
            assertThat(false).as("应该抛 ApiException").isTrue();
        } catch (com.contesthelper.exception.ApiException e) {
            assertThat(e.getMessage()).contains("500");
        }
    }

    @Test
    void disabledFields_createUpdatePreserveAndClearReason() {
        // 1. 新建：disabled=true 保留 trimmed 原因；disabled=false 忽略原因
        var createItems = List.of(
            new SeatService.SeatUpsertItem(1, 1, 10, true, "  黑屏未亮  "),
            new SeatService.SeatUpsertItem(2, 1, 11, false, "应被忽略")
        );
        var r1 = seatService.batchUpsert(roomId, createItems);
        assertThat(r1.created()).hasSize(2);
        seats.flush();

        var s1 = seats.findByRoomIdAndXAndY(roomId, 1, 1).orElseThrow();
        var s2 = seats.findByRoomIdAndXAndY(roomId, 2, 1).orElseThrow();
        assertThat(s1.isDisabled()).isTrue();
        assertThat(s1.getDisabledReason()).isEqualTo("黑屏未亮");
        assertThat(s1.getSeatNo()).isEqualTo(10);
        assertThat(s2.isDisabled()).isFalse();
        assertThat(s2.getDisabledReason()).isNull();

        // 2. 兼容旧 3 参（disabled=null, disabledReason=null）：改编号时保留原 disabled 状态与原因
        var r2 = seatService.batchUpsert(roomId, List.of(new SeatService.SeatUpsertItem(1, 1, 20)));
        assertThat(r2.updated()).hasSize(1);
        seats.flush();
        var s1AfterNoChange = seats.findByRoomIdAndXAndY(roomId, 1, 1).orElseThrow();
        assertThat(s1AfterNoChange.getSeatNo()).isEqualTo(20);
        assertThat(s1AfterNoChange.isDisabled()).isTrue();
        assertThat(s1AfterNoChange.getDisabledReason()).isEqualTo("黑屏未亮");

        // 3. 保持 disabled=true 并传空串 "" 清空故障原因
        var r3 = seatService.batchUpsert(roomId, List.of(new SeatService.SeatUpsertItem(1, 1, 20, true, "   ")));
        assertThat(r3.updated()).hasSize(1);
        seats.flush();
        var s1AfterClearReason = seats.findByRoomIdAndXAndY(roomId, 1, 1).orElseThrow();
        assertThat(s1AfterClearReason.isDisabled()).isTrue();
        assertThat(s1AfterClearReason.getDisabledReason()).isNull();

        // 4. 恢复可用（disabled=false）自动清空原因
        seatService.batchUpsert(roomId, List.of(new SeatService.SeatUpsertItem(1, 1, 20, true, "花屏")));
        seats.flush();
        var r4 = seatService.batchUpsert(roomId, List.of(new SeatService.SeatUpsertItem(1, 1, 20, false, "恢复时忽略")));
        assertThat(r4.updated()).hasSize(1);
        seats.flush();
        var s1Restored = seats.findByRoomIdAndXAndY(roomId, 1, 1).orElseThrow();
        assertThat(s1Restored.isDisabled()).isFalse();
        assertThat(s1Restored.getDisabledReason()).isNull();

        // 5. 故障原因超过 200 字拒绝 400
        try {
            seatService.batchUpsert(roomId, List.of(new SeatService.SeatUpsertItem(2, 1, 11, true, "坏".repeat(201))));
            assertThat(false).as("超 200 字原因应抛 400").isTrue();
        } catch (com.contesthelper.exception.ApiException e) {
            assertThat(e.getStatusCode()).isEqualTo(400);
            assertThat(e.getMessage()).contains("200");
        }
    }

    private com.contesthelper.model.Seat makeSeat(int x, int y, Integer seatNo) {
        var s = new com.contesthelper.model.Seat();
        s.setRoomId(roomId);
        s.setX(x);
        s.setY(y);
        s.setLabel("A" + x);
        s.setSortOrder(0);
        s.setSeatNo(seatNo);
        s.setCreatedAt(java.time.LocalDateTime.now());
        return s;
    }
}

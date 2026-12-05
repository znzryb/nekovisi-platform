package com.contesthelper.service;

import com.contesthelper.model.LiveTrackerSession;
import com.contesthelper.model.LiveTrackerTask;
import com.contesthelper.repository.LiveTrackerPushLogRepository;
import com.contesthelper.repository.LiveTrackerSessionRepository;
import com.contesthelper.repository.LiveTrackerTaskRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 集成测试：验证 PostgreSQL 持久化、幂等对账、重判撤销/异常标记与群指令防撞单闭环。
 */
@SpringBootTest
class LiveTrackerReconcileIntegrationTest {

    @Autowired
    private LiveTrackerService trackerService;
    @Autowired
    private LiveTrackerSessionRepository sessionRepo;
    @Autowired
    private LiveTrackerTaskRepository taskRepo;
    @Autowired
    private LiveTrackerPushLogRepository pushLogRepo;

    private final List<Long> createdSessionIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (Long id : createdSessionIds) {
            try {
                trackerService.deleteSession(id);
            } catch (Exception ignored) {
            }
        }
        createdSessionIds.clear();
    }

    private LiveTrackerSession createDirectSession(String catchupMode) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        Map<String, Object> botCfg = LiveTrackerRuleEngine.defaultBotConfig();
        botCfg.put("onebot_webhook_secret", "test-secret-123");
        botCfg.put("default_group_id", "888888");
        LiveTrackerSession s = LiveTrackerSession.builder()
                .title("__TEST_LIVE_TRACKER__")
                .sourceType("oj_direct")
                .mode("live")
                .catchupMode(catchupMode)
                .rulesConfig(LiveTrackerRuleEngine.defaultFreshmen2026Rules())
                .botConfig(botCfg)
                .createdAt(now)
                .updatedAt(now)
                .build();
        s = sessionRepo.save(s);
        createdSessionIds.add(s.getId());
        return s;
    }

    @Test
    void reconcileHandlesIdempotencyRejudgeAndBidirectionalAntiCollision() {
        LiveTrackerSession s = createDirectSession("all");

        List<LiveTrackerDataset.ProblemItem> probs = List.of(
                new LiveTrackerDataset.ProblemItem("pA", "A", "题A", "#f59e0b"),
                new LiveTrackerDataset.ProblemItem("pB", "B", "题B", "#3b82f6")
        );
        List<LiveTrackerDataset.TeamItem> teams = List.of(
                new LiveTrackerDataset.TeamItem("t1", "队伍一", "u1", "东华", "本校", false, false,
                        null, "141", null, 1, null, null, "141 #001"),
                new LiveTrackerDataset.TeamItem("t2", "队伍二", "u2", "东华", "本校", false, false,
                        null, "141", null, 2, null, null, "141 #002")
        );

        // 第 1 次同步：t1 拿 A 首 A，t2 拿 B 首 A
        LiveTrackerDataset ds1 = new LiveTrackerDataset("测试赛", "oj_direct", 14400, 20, null, false, 300, null,
                probs, teams, List.of(
                new LiveTrackerDataset.SubmissionItem("10", "t1", "pA", 100, "AC", true, false),
                new LiveTrackerDataset.SubmissionItem("11", "t2", "pB", 150, "AC", true, false)
        ), List.of());

        LiveTrackerService.ReconcileSummary r1 = trackerService.reconcileTasks(s, ds1);
        assertEquals(2, r1.created());

        // 重复同步必须完全幂等
        LiveTrackerService.ReconcileSummary r1Again = trackerService.reconcileTasks(s, ds1);
        assertEquals(0, r1Again.created());
        assertEquals(0, r1Again.cancelled());

        List<LiveTrackerTask> list1 = taskRepo.findBySessionIdOrderBySeqNoAsc(s.getId());
        assertEquals(2, list1.size());
        LiveTrackerTask taskA = list1.get(0); // seq 1, t1 pA
        LiveTrackerTask taskB = list1.get(1); // seq 2, t2 pB

        // 模拟群指令：志愿者甲认领 #1，志愿者乙再次认领 #1 应被拦截防撞单！
        Map<String, Object> claim1 = trackerService.simulateInboundCommand(s.getId(), Map.of(
                "message", "接 1", "sender_name", "志愿者甲", "sender_qq", "1001"
        ));
        assertEquals(true, claim1.get("changed"));

        Map<String, Object> claimConflict = trackerService.simulateInboundCommand(s.getId(), Map.of(
                "message", "接 1", "sender_name", "志愿者乙", "sender_qq", "1002"
        ));
        assertEquals(false, claimConflict.get("changed"));
        assertTrue(String.valueOf(claimConflict.get("ack_message")).contains("撞单"));

        // 将 #2（t2 拿 B 首 A）先标记送达
        trackerService.applyTaskAction(s.getId(), taskB.getId(), "deliver", "志愿者丙", "1003");

        // 第 2 次同步模拟重判：
        // - t1 的 pA 被重判为 WA，t2 在 120s 成为新 A 首 A -> #1（配送中未送达）应自动 cancelled，同时为 t2 生成 #3
        // - t2 的 pB 被重判为 WA -> #2（已送达）应保持 delivered 但挂上 rejudgeAnomaly=true
        LiveTrackerDataset ds2 = new LiveTrackerDataset("测试赛", "oj_direct", 14400, 20, null, false, 400, null,
                probs, teams, List.of(
                new LiveTrackerDataset.SubmissionItem("10", "t1", "pA", 100, "WA", false, true),
                new LiveTrackerDataset.SubmissionItem("12", "t2", "pA", 120, "AC", true, false),
                new LiveTrackerDataset.SubmissionItem("11", "t2", "pB", 150, "WA", false, true)
        ), List.of());

        LiveTrackerService.ReconcileSummary r2 = trackerService.reconcileTasks(s, ds2);
        assertEquals(1, r2.created());
        assertEquals(1, r2.cancelled());
        assertEquals(1, r2.anomalies());

        LiveTrackerTask updatedA = taskRepo.findById(taskA.getId()).orElseThrow();
        assertEquals("cancelled", updatedA.getStatus());
        assertNotNull(updatedA.getCancelReason());

        LiveTrackerTask updatedB = taskRepo.findById(taskB.getId()).orElseThrow();
        assertEquals("delivered", updatedB.getStatus());
        assertTrue(Boolean.TRUE.equals(updatedB.getRejudgeAnomaly()));

        // 验证 CSV / Excel 导出均能生成非空字节流
        assertTrue(trackerService.exportTasksCsv(s.getId()).length > 20);
        assertTrue(trackerService.exportTasksExcel(s.getId()).length > 100);
        assertFalse(pushLogRepo.findTop200BySessionIdOrderByCreatedAtDescIdDesc(s.getId()).isEmpty());
    }

    @Test
    void newOnlyCatchupSkipsHistoricalTasksAndTracksSubsequentOnes() {
        LiveTrackerSession s = createDirectSession("new_only");
        List<LiveTrackerDataset.ProblemItem> probs = List.of(
                new LiveTrackerDataset.ProblemItem("pA", "A", "题A", "#f59e0b"),
                new LiveTrackerDataset.ProblemItem("pB", "B", "题B", "#3b82f6")
        );
        List<LiveTrackerDataset.TeamItem> teams = List.of(
                new LiveTrackerDataset.TeamItem("t1", "队伍一", "u1", "东华", "本校", false, false,
                        null, "141", null, 1, null, null, "141 #001")
        );

        // 接入时已有 200s 的历史 A 首 A，应跳过不建任务
        LiveTrackerDataset dsInit = new LiveTrackerDataset("进行中比赛", "oj_direct", 14400, 20, null, false, 200, null,
                probs, teams, List.of(
                new LiveTrackerDataset.SubmissionItem("1", "t1", "pA", 200, "AC", true, false)
        ), List.of());
        LiveTrackerService.ReconcileSummary rInit = trackerService.reconcileTasks(s, dsInit);
        assertEquals(0, rInit.created());
        assertEquals(200, sessionRepo.findById(s.getId()).orElseThrow().getBaselineTimeSec());

        // 随后在 350s 新增 B 首 A，应只创建 B 首 A
        LiveTrackerDataset dsNext = new LiveTrackerDataset("进行中比赛", "oj_direct", 14400, 20, null, false, 350, null,
                probs, teams, List.of(
                new LiveTrackerDataset.SubmissionItem("1", "t1", "pA", 200, "AC", true, false),
                new LiveTrackerDataset.SubmissionItem("2", "t1", "pB", 350, "AC", true, false)
        ), List.of());
        LiveTrackerService.ReconcileSummary rNext = trackerService.reconcileTasks(s, dsNext);
        assertEquals(1, rNext.created());
        List<LiveTrackerTask> tasksAfter = taskRepo.findBySessionIdOrderBySeqNoAsc(s.getId());
        assertEquals(1, tasksAfter.size());
        assertEquals("pB", tasksAfter.get(0).getProblemId());
    }

    @Test
    @SuppressWarnings("unchecked")
    void pullBatchStaysInSingleRoomSortedBySeatAndDeliverAllListsEveryTask() {
        LiveTrackerSession s = createDirectSession("all");
        List<LiveTrackerDataset.ProblemItem> probs = List.of(
                new LiveTrackerDataset.ProblemItem("pA", "A", "题A", "#f59e0b"),
                new LiveTrackerDataset.ProblemItem("pB", "B", "题B", "#3b82f6"),
                new LiveTrackerDataset.ProblemItem("pC", "C", "题C", "#10b981")
        );
        List<LiveTrackerDataset.TeamItem> teams = List.of(
                new LiveTrackerDataset.TeamItem("t1", "甲一", "u1", "东华", "本校", false, false,
                        1L, "242", 1L, 35, null, null, "242 #035"),
                new LiveTrackerDataset.TeamItem("t2", "甲二", "u2", "东华", "本校", false, false,
                        1L, "242", 2L, 8, null, null, "242 #008"),
                new LiveTrackerDataset.TeamItem("t3", "甲三", "u3", "东华", "本校", false, false,
                        1L, "242", 3L, 21, null, null, "242 #021"),
                new LiveTrackerDataset.TeamItem("t4", "乙一", "u4", "东华", "本校", false, false,
                        2L, "141", 4L, 5, null, null, "141 #005"),
                new LiveTrackerDataset.TeamItem("t5", "乙二", "u5", "东华", "本校", false, false,
                        2L, "141", 5L, 12, null, null, "141 #012")
        );
        List<LiveTrackerDataset.SubmissionItem> subs = new ArrayList<>();
        int subId = 1;
        // 5 位选手全部过 A/B/C（各触发 1 个棒棒糖，加上 A/B/C 3 个首 A）
        int baseTime = 100;
        for (LiveTrackerDataset.TeamItem tm : teams) {
            for (LiveTrackerDataset.ProblemItem p : probs) {
                subs.add(new LiveTrackerDataset.SubmissionItem(
                        String.valueOf(subId++), tm.id(), p.id(), baseTime, "AC", true, false));
                baseTime += 10;
            }
        }
        LiveTrackerDataset ds = new LiveTrackerDataset("领单测试赛", "oj_direct", 14400, 20, null, false, 600, null,
                probs, teams, subs, List.of());

        LiveTrackerService.ReconcileSummary summary = trackerService.reconcileTasks(s, ds);
        // 3 个首 A + 5 个棒棒糖 = 8 任务
        assertEquals(8, summary.created());

        // 1. 志愿者小张发「领 242 2」-> 应只给 242 机房 2 单，且按座位号升序排序，绝不混入 141
        Map<String, Object> pull1 = trackerService.simulateInboundCommand(s.getId(), Map.of(
                "message", "领 242 2", "sender_name", "小张", "sender_qq", "2001"
        ));
        assertEquals(true, pull1.get("changed"));
        assertEquals("242", pull1.get("room"));
        assertEquals(2, pull1.get("count"));
        List<LiveTrackerTask> batch1 = (List<LiveTrackerTask>) pull1.get("tasks");
        assertTrue(batch1.stream().allMatch(t -> "242".equals(t.getRoomName())));
        assertTrue(batch1.get(0).getSeatNo() <= batch1.get(1).getSeatNo());

        // 2. 小张手里还有 2 单未核销，再发「领 242」-> 领走 242 剩余 1 单，并且提示共有 3 单、发「完」全部核销
        Map<String, Object> pull2 = trackerService.simulateInboundCommand(s.getId(), Map.of(
                "message", "领 242", "sender_name", "小张", "sender_qq", "2001"
        ));
        assertEquals(true, pull2.get("changed"));
        assertEquals(1, pull2.get("count"));
        String pull2Msg = String.valueOf(pull2.get("ack_message"));
        assertTrue(pull2Msg.contains("共有 3 单"));
        assertTrue(pull2Msg.contains("全部核销"));

        // 3. 另一位志愿者小李直接发「领」（不带房号）-> 242 已空，应自动领走 141 的 2 单，绝不撞单
        Map<String, Object> pull3 = trackerService.simulateInboundCommand(s.getId(), Map.of(
                "message", "领", "sender_name", "小李", "sender_qq", "2002"
        ));
        assertEquals(true, pull3.get("changed"));
        assertEquals("141", pull3.get("room"));
        assertEquals(2, pull3.get("count"));

        // 4. 小张发「完」-> 一次性核销其名下全部 3 单，且回执中逐条列出 3 个任务编号；小李的 2 单不受影响
        Map<String, Object> doneZhang = trackerService.simulateInboundCommand(s.getId(), Map.of(
                "message", "完", "sender_name", "小张", "sender_qq", "2001"
        ));
        assertEquals(true, doneZhang.get("changed"));
        assertEquals(3, doneZhang.get("count"));
        String doneMsg = String.valueOf(doneZhang.get("ack_message"));
        assertTrue(doneMsg.contains("甲一"));
        assertTrue(doneMsg.contains("甲二"));
        assertTrue(doneMsg.contains("甲三"));

        long stillClaimed = taskRepo.findBySessionIdAndStatusOrderBySeqNoAsc(s.getId(), "claimed").size();
        assertEquals(2, stillClaimed);

        // 5. 发「待发」查看剩余进度（棒棒糖 0 单，首 A 仍有 3 单，配送中 2 单）
        Map<String, Object> statusRes = trackerService.simulateInboundCommand(s.getId(), Map.of(
                "message", "待发", "sender_name", "小李", "sender_qq", "2002"
        ));
        String statusMsg = String.valueOf(statusRes.get("ack_message"));
        assertTrue(statusMsg.contains("待领棒棒糖/常规物资：0 单"));
        assertTrue(statusMsg.contains("待认领首 A 气球（3）"));
        assertTrue(statusMsg.contains("当前配送中：2 单"));

        // 6. 小李发「退」-> 退回名下 2 单到待领队列
        Map<String, Object> unclaimLi = trackerService.simulateInboundCommand(s.getId(), Map.of(
                "message", "退", "sender_name", "小李", "sender_qq", "2002"
        ));
        assertEquals(true, unclaimLi.get("changed"));
        assertEquals(2, unclaimLi.get("count"));
    }
}

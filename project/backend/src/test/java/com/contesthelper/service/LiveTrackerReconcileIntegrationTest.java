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
}

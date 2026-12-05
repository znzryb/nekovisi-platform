package com.contesthelper.service;

import com.contesthelper.config.AppProperties;
import com.contesthelper.exception.ApiException;
import com.contesthelper.model.LiveTrackerPushLog;
import com.contesthelper.model.LiveTrackerSession;
import com.contesthelper.model.LiveTrackerTask;
import com.contesthelper.repository.LiveTrackerPushLogRepository;
import com.contesthelper.repository.LiveTrackerSessionRepository;
import com.contesthelper.repository.LiveTrackerTaskRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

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
    @Autowired
    private AppProperties appProperties;
    @Autowired
    private ObjectMapper objectMapper;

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

    // ==================== 嵌入式 Mock OneBot 服务与辅助构造 ====================

    private record SentGroupMsg(long groupId, String message, String returnedMessageId) {
    }

    private record EmojiLikeReq(long messageId, String emojiId, boolean set) {
    }

    private final class FakeOneBotServer implements AutoCloseable {
        private final HttpServer server;
        private final AtomicLong nextMsgId = new AtomicLong(50000L);
        private final List<SentGroupMsg> sentMessages = new CopyOnWriteArrayList<>();
        private final List<EmojiLikeReq> emojiActions = new CopyOnWriteArrayList<>();

        @SuppressWarnings("unchecked")
        FakeOneBotServer() throws IOException {
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.createContext("/send_group_msg", exchange -> {
                String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, Object> payload = objectMapper.readValue(raw, Map.class);
                long gid = ((Number) payload.get("group_id")).longValue();
                String msg = String.valueOf(payload.get("message"));
                long mid = nextMsgId.incrementAndGet();
                sentMessages.add(new SentGroupMsg(gid, msg, String.valueOf(mid)));
                byte[] resp = ("{\"status\":\"ok\",\"retcode\":0,\"data\":{\"message_id\":" + mid + "}}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (var os = exchange.getResponseBody()) {
                    os.write(resp);
                }
            });
            this.server.createContext("/set_msg_emoji_like", exchange -> {
                String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, Object> payload = objectMapper.readValue(raw, Map.class);
                long mid = ((Number) payload.get("message_id")).longValue();
                String emojiId = String.valueOf(payload.get("emoji_id"));
                boolean set = Boolean.TRUE.equals(payload.get("set"));
                emojiActions.add(new EmojiLikeReq(mid, emojiId, set));
                byte[] resp = "{\"status\":\"ok\",\"retcode\":0,\"data\":{}}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (var os = exchange.getResponseBody()) {
                    os.write(resp);
                }
            });
            this.server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        List<SentGroupMsg> sentMessages() {
            return sentMessages;
        }

        List<EmojiLikeReq> emojiActions() {
            return emojiActions;
        }

        void clear() {
            sentMessages.clear();
            emojiActions.clear();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    /** 构造模拟历史遗留 DB 会话的规则配置：把 rule-lollipop (milestone) 的 notify_enabled 强行设为 true。 */
    private List<Map<String, Object>> legacyRulesWithLollipopNotifyEnabled() {
        List<Map<String, Object>> rules = LiveTrackerRuleEngine.defaultFreshmen2026Rules();
        for (Map<String, Object> r : rules) {
            if ("milestone".equals(r.get("type"))) {
                r.put("notify_enabled", true);
            }
        }
        return rules;
    }

    private LiveTrackerSession createSessionWithBot(String mode,
                                                    List<Map<String, Object>> rules,
                                                    Map<String, Object> botOverrides) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        Map<String, Object> botCfg = LiveTrackerRuleEngine.defaultBotConfig();
        botCfg.put("onebot_webhook_secret", "test-secret-123");
        botCfg.put("default_group_id", "888888");
        botCfg.put("test_group_id", "999999");
        if (botOverrides != null) {
            botCfg.putAll(botOverrides);
        }
        LiveTrackerSession s = LiveTrackerSession.builder()
                .title("__TEST_LIVE_TRACKER__")
                .sourceType("rollcall_slot")
                .mode(mode)
                .catchupMode("all")
                .rulesConfig(rules)
                .botConfig(botCfg)
                .createdAt(now)
                .updatedAt(now)
                .build();
        s = sessionRepo.save(s);
        createdSessionIds.add(s.getId());
        return s;
    }

    private void writeDatasetCache(Long sessionId, LiveTrackerDataset ds) throws IOException {
        Path path = Paths.get(appProperties.getDataDir(), "live-tracker", "session-" + sessionId, "dataset.json");
        Files.createDirectories(path.getParent());
        Files.writeString(path, objectMapper.writeValueAsString(ds), StandardCharsets.UTF_8);
    }

    private LiveTrackerDataset buildParityDataset() {
        List<LiveTrackerDataset.ProblemItem> probs = List.of(
                new LiveTrackerDataset.ProblemItem("pA", "A", "题A", "#f59e0b"),
                new LiveTrackerDataset.ProblemItem("pB", "B", "题B", "#3b82f6"),
                new LiveTrackerDataset.ProblemItem("pC", "C", "题C", "#10b981")
        );
        List<LiveTrackerDataset.TeamItem> teams = List.of(
                new LiveTrackerDataset.TeamItem("t1", "队一", "u1", "东华", "本校", false, false,
                        1L, "242", 1L, 10, null, null, "242 #010"),
                new LiveTrackerDataset.TeamItem("t2", "队二", "u2", "东华", "本校", false, false,
                        1L, "242", 2L, 4, null, null, "242 #004"),
                new LiveTrackerDataset.TeamItem("t3", "队三", "u3", "东华", "本校", false, false,
                        2L, "141", 3L, 7, null, null, "141 #007")
        );
        List<LiveTrackerDataset.SubmissionItem> subs = List.of(
                new LiveTrackerDataset.SubmissionItem("1", "t1", "pA", 100, "AC", true, false),
                new LiveTrackerDataset.SubmissionItem("2", "t1", "pB", 200, "AC", true, false),
                new LiveTrackerDataset.SubmissionItem("3", "t1", "pC", 300, "AC", true, false),
                new LiveTrackerDataset.SubmissionItem("4", "t2", "pA", 360, "AC", true, false),
                new LiveTrackerDataset.SubmissionItem("5", "t2", "pB", 380, "AC", true, false),
                new LiveTrackerDataset.SubmissionItem("6", "t2", "pC", 400, "AC", true, false),
                new LiveTrackerDataset.SubmissionItem("7", "t3", "pA", 420, "AC", true, false),
                new LiveTrackerDataset.SubmissionItem("8", "t3", "pB", 440, "AC", true, false),
                new LiveTrackerDataset.SubmissionItem("9", "t3", "pC", 450, "AC", true, false)
        );
        return new LiveTrackerDataset("2026萌新演练赛", "rollcall_slot", 14400, 20, null, false, 600, null,
                probs, teams, subs, List.of());
    }

    private byte[] buildOneBotGroupMsgJson(long groupId, long userId, String card, String message) throws Exception {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("post_type", "message");
        ev.put("message_type", "group");
        ev.put("group_id", groupId);
        ev.put("user_id", userId);
        ev.put("sender", Map.of("card", card, "nickname", card));
        ev.put("message", message);
        return objectMapper.writeValueAsBytes(ev);
    }

    // ==================== 1. 硬约束：棒棒糖永不自动推群（含遗留配置 & 重判恢复） ====================

    @Test
    @SuppressWarnings("unchecked")
    void liveReconcileNeverAutoPushesLollipopsEvenWhenLegacyRuleHasNotifyEnabledTrue() throws Exception {
        try (FakeOneBotServer oneBot = new FakeOneBotServer()) {
            LiveTrackerSession s = createSessionWithBot("live", legacyRulesWithLollipopNotifyEnabled(), Map.of(
                    "onebot_enabled", true,
                    "onebot_http_url", oneBot.baseUrl(),
                    "default_group_id", "888888",
                    "test_group_id", "999999"
            ));

            LiveTrackerDataset ds = buildParityDataset();
            LiveTrackerService.ReconcileSummary summary = trackerService.reconcileTasks(s, ds);
            // 3 个首 A + 3 个棒棒糖 = 6 任务全部落库
            assertEquals(6, summary.created());

            // 严格验证：即使遗留会话里 rule-lollipop 的 notify_enabled = true，也只能推送 3 条首 A！
            assertEquals(3, oneBot.sentMessages().size(),
                    "实时模式绝对不能把棒棒糖推送到 QQ 群，实际推送: " + oneBot.sentMessages());
            for (SentGroupMsg m : oneBot.sentMessages()) {
                assertEquals(888888L, m.groupId(), "实时模式应发往正式群 888888");
                assertFalse(m.message().startsWith("【历史演练】"), "实时模式不应带演练前缀");
                assertTrue(m.message().contains("首 A"), m.message());
                assertFalse(m.message().contains("棒棒糖") || m.message().contains("🍭"),
                        "出站消息不应包含棒棒糖任务: " + m.message());
                assertTrue(m.message().contains("「已送 "), m.message());
                assertFalse(m.message().contains("「完"), m.message());
            }

            List<LiveTrackerTask> persisted = taskRepo.findBySessionIdOrderBySeqNoAsc(s.getId());
            List<LiveTrackerTask> fbs = persisted.stream().filter(t -> "first_blood".equals(t.getRuleType())).toList();
            List<LiveTrackerTask> mss = persisted.stream().filter(t -> "milestone".equals(t.getRuleType())).toList();
            assertEquals(3, fbs.size());
            assertEquals(3, mss.size());
            for (LiveTrackerTask fb : fbs) {
                assertTrue(Boolean.TRUE.equals(fb.getNotified()));
                assertEquals("888888", fb.getBotGroupId());
                assertNotNull(fb.getBotMessageId());
            }
            for (LiveTrackerTask ms : mss) {
                assertEquals("pending", ms.getStatus());
                assertFalse(Boolean.TRUE.equals(ms.getNotified()), "棒棒糖任务 notified 必须保持 false");
                assertNull(ms.getBotMessageId());
            }

            // push_logs 中绝无任何归属 milestone 的 new_task 记录
            Set<Long> msIds = new HashSet<>(mss.stream().map(LiveTrackerTask::getId).toList());
            List<LiveTrackerPushLog> logs = pushLogRepo.findTop200BySessionIdOrderByCreatedAtDescIdDesc(s.getId());
            assertTrue(logs.stream().noneMatch(l -> "new_task".equals(l.getEventType()) && msIds.contains(l.getTaskId())));

            // 重判分支：t3 第 3 题 AC -> WA（撤销棒棒糖）再恢复 AC -> 恢复为 pending 时同样绝不自动推群！
            List<LiveTrackerDataset.SubmissionItem> subsWithT3Wa = ds.submissions().stream()
                    .map(sub -> "9".equals(sub.id())
                            ? new LiveTrackerDataset.SubmissionItem("9", "t3", "pC", 450, "WA", false, true)
                            : sub)
                    .toList();
            LiveTrackerDataset dsWa = new LiveTrackerDataset(ds.contestName(), ds.sourceType(), ds.durationSec(),
                    ds.penaltyTime(), ds.startedAt(), ds.frozen(), ds.contestTimeSec(), ds.syncedAt(),
                    ds.problems(), ds.teams(), subsWithT3Wa, ds.rooms());
            LiveTrackerService.ReconcileSummary rCancel = trackerService.reconcileTasks(s, dsWa);
            assertEquals(1, rCancel.cancelled());
            // 棒棒糖未曾推送，撤销也不应往群里发 rejudge_cancel
            assertEquals(3, oneBot.sentMessages().size());

            LiveTrackerService.ReconcileSummary rRestore = trackerService.reconcileTasks(s, ds);
            assertEquals(0, rRestore.created());
            assertEquals(3, oneBot.sentMessages().size(), "棒棒糖重判恢复后同样绝不能自动推群");

            // 志愿者发「领 242」应顺利领走 242 的 2 条静默入库棒棒糖（按座号 004 -> 010），再发「已送」全核销
            Map<String, Object> pullRes = trackerService.simulateInboundCommand(s.getId(), Map.of(
                    "message", "领 242", "sender_name", "志愿者甲", "sender_qq", "3001"
            ));
            assertEquals(true, pullRes.get("changed"));
            assertEquals(2, pullRes.get("count"));
            List<LiveTrackerTask> pulled = (List<LiveTrackerTask>) pullRes.get("tasks");
            assertEquals(List.of(4, 10), pulled.stream().map(LiveTrackerTask::getSeatNo).toList());
            assertTrue(pulled.stream().allMatch(t -> "milestone".equals(t.getRuleType())));
            String pullAck = String.valueOf(pullRes.get("ack_message"));
            assertTrue(pullAck.contains("「已送」"), pullAck);
            assertFalse(pullAck.contains("「完"), pullAck);

            Map<String, Object> deliverRes = trackerService.simulateInboundCommand(s.getId(), Map.of(
                    "message", "已送", "sender_name", "志愿者甲", "sender_qq", "3001"
            ));
            assertEquals(true, deliverRes.get("changed"));
            assertEquals(2, deliverRes.get("count"));
        }
    }

    // ==================== 2. 回放与实时 100% 引擎一致性 ====================

    @Test
    void advanceReplaySkipsWhenSilentEmergencyStoppedOrNonReplayMode() throws Exception {
        try (FakeOneBotServer oneBot = new FakeOneBotServer()) {
            LiveTrackerDataset ds = buildParityDataset();

            // 2a. replay_send_mode = silent：不建任务、不推群
            LiveTrackerSession silentReplay = createSessionWithBot("replay", legacyRulesWithLollipopNotifyEnabled(), Map.of(
                    "onebot_enabled", true,
                    "onebot_http_url", oneBot.baseUrl(),
                    "replay_send_mode", "silent"
            ));
            writeDatasetCache(silentReplay.getId(), ds);

            Map<String, Object> rSilent = trackerService.advanceReplay(silentReplay.getId(), 600);
            assertEquals(true, rSilent.get("ok"));
            assertEquals(true, rSilent.get("skipped"));
            assertEquals("replay_silent", rSilent.get("reason"));
            assertTrue(taskRepo.findBySessionIdOrderBySeqNoAsc(silentReplay.getId()).isEmpty());
            assertTrue(oneBot.sentMessages().isEmpty());
            assertTrue(pushLogRepo.findTop200BySessionIdOrderByCreatedAtDescIdDesc(silentReplay.getId()).isEmpty());

            // 2b. emergency_stopped = true：拒绝推进、不建任务、不推群
            LiveTrackerSession stoppedReplay = createSessionWithBot("replay", legacyRulesWithLollipopNotifyEnabled(), Map.of(
                    "onebot_enabled", true,
                    "onebot_http_url", oneBot.baseUrl(),
                    "replay_send_mode", "test_group_throttled",
                    "emergency_stopped", true
            ));
            writeDatasetCache(stoppedReplay.getId(), ds);

            Map<String, Object> rStopped = trackerService.advanceReplay(stoppedReplay.getId(), 600);
            assertEquals(false, rStopped.get("ok"));
            assertEquals(true, rStopped.get("skipped"));
            assertEquals("emergency_stopped", rStopped.get("reason"));
            assertTrue(taskRepo.findBySessionIdOrderBySeqNoAsc(stoppedReplay.getId()).isEmpty());
            assertTrue(oneBot.sentMessages().isEmpty());

            // 2c. 非 replay 会话调用 advanceReplay -> 直接跳过
            LiveTrackerSession liveSession = createSessionWithBot("live", legacyRulesWithLollipopNotifyEnabled(), Map.of(
                    "onebot_enabled", true,
                    "onebot_http_url", oneBot.baseUrl(),
                    "replay_send_mode", "test_group_throttled"
            ));
            writeDatasetCache(liveSession.getId(), ds);

            Map<String, Object> rLive = trackerService.advanceReplay(liveSession.getId(), 600);
            assertEquals(true, rLive.get("ok"));
            assertEquals(true, rLive.get("skipped"));
            assertEquals("not_replay_mode", rLive.get("reason"));
            assertTrue(taskRepo.findBySessionIdOrderBySeqNoAsc(liveSession.getId()).isEmpty());
            assertTrue(oneBot.sentMessages().isEmpty());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void advanceReplayMatchesLiveEnginePushesOnlyFirstBloodToTestGroupIsIdempotentAndSupportsVolunteerFlow() throws Exception {
        try (FakeOneBotServer oneBot = new FakeOneBotServer()) {
            LiveTrackerSession s = createSessionWithBot("replay", legacyRulesWithLollipopNotifyEnabled(), Map.of(
                    "onebot_enabled", true,
                    "onebot_http_url", oneBot.baseUrl(),
                    "onebot_webhook_secret", "replay-wh-secret",
                    "replay_send_mode", "test_group_throttled",
                    "default_group_id", "888888",
                    "test_group_id", "999999",
                    "room_group_routes", List.of(Map.of("room_pattern", "242", "group_id", "888242")),
                    "backlog_remind_enabled", false,
                    "overdue_remind_enabled", false
            ));
            writeDatasetCache(s.getId(), buildParityDataset());

            // Step 1: 游标推至 150s -> 仅 A 题首 A 触发，只推测试群 999999 且带【历史演练】前缀
            Map<String, Object> r150 = trackerService.advanceReplay(s.getId(), 150);
            assertEquals(true, r150.get("ok"));
            assertEquals(1, r150.get("created"));
            assertEquals(0, r150.get("cancelled"));
            assertEquals(1, oneBot.sentMessages().size());
            SentGroupMsg fbA = oneBot.sentMessages().get(0);
            assertEquals(999999L, fbA.groupId(), "回放模式必须发测试群 999999，绝不能命中正式群或分群路由");
            assertTrue(fbA.message().startsWith("【历史演练】"), fbA.message());
            assertTrue(fbA.message().contains("首 A"), fbA.message());
            assertTrue(fbA.message().contains("「已送 1」"), fbA.message());
            assertFalse(fbA.message().contains("「完"), fbA.message());

            // Step 2: 同游标重复调用 -> 严格幂等，不重复推群
            Map<String, Object> r150Again = trackerService.advanceReplay(s.getId(), 150);
            assertEquals(0, r150Again.get("created"));
            assertEquals(0, r150Again.get("cancelled"));
            assertEquals(1, oneBot.sentMessages().size());

            // Step 3: 往回拖时间轴到 50s -> 不产生伪造的 rejudge_cancel，不撤销已有任务
            Map<String, Object> rBack50 = trackerService.advanceReplay(s.getId(), 50);
            assertEquals(0, rBack50.get("created"));
            assertEquals(0, rBack50.get("cancelled"));
            assertEquals(1, oneBot.sentMessages().size());
            LiveTrackerTask task1 = taskRepo.findBySessionIdAndSeqNo(s.getId(), 1).orElseThrow();
            assertEquals("pending", task1.getStatus());
            assertNull(task1.getCancelReason());

            // Step 4: 推进到 500s -> 再建 B/C 首 A + 3 个棒棒糖（共 6 任务）；
            // 即使遗留规则把棒棒糖 notify_enabled=true，也只再推 B/C 2 条首 A，总推送数为 3！
            Map<String, Object> r500 = trackerService.advanceReplay(s.getId(), 500);
            assertEquals(5, r500.get("created"));
            assertEquals(0, r500.get("cancelled"));
            assertEquals(3, oneBot.sentMessages().size(),
                    "回放模式同样严禁自动推送棒棒糖，应仅有 3 条首 A 推送，实际: " + oneBot.sentMessages());
            for (SentGroupMsg m : oneBot.sentMessages()) {
                assertEquals(999999L, m.groupId());
                assertTrue(m.message().startsWith("【历史演练】"));
                assertFalse(m.message().contains("棒棒糖") || m.message().contains("🍭"), m.message());
            }

            List<LiveTrackerTask> allTasks = taskRepo.findBySessionIdOrderBySeqNoAsc(s.getId());
            assertEquals(6, allTasks.size());
            List<LiveTrackerTask> msTasks = allTasks.stream().filter(t -> "milestone".equals(t.getRuleType())).toList();
            assertEquals(3, msTasks.size());
            assertTrue(msTasks.stream().allMatch(t -> "pending".equals(t.getStatus()) && !Boolean.TRUE.equals(t.getNotified())));

            // Step 5: 通过真实 OneBot Webhook 从测试群 999999 执行「待发」「领 242」「已送」「接 1」「已送 1」
            oneBot.clear();

            Map<String, Object> statusOut = trackerService.handleOneBotWebhook(
                    s.getId(),
                    buildOneBotGroupMsgJson(999999L, 4001L, "演练志愿者", "待发"),
                    null, "Bearer replay-wh-secret", null);
            assertEquals(true, statusOut.get("handled"));
            String statusAck = String.valueOf(statusOut.get("ack_message"));
            assertTrue(statusAck.contains("待领棒棒糖/常规物资：共 3 单"), statusAck);
            assertTrue(statusAck.contains("待认领首 A 气球（3）"), statusAck);
            assertTrue(statusAck.contains("「已送」"), statusAck);
            assertFalse(statusAck.contains("「完"), statusAck);

            Map<String, Object> pullOut = trackerService.handleOneBotWebhook(
                    s.getId(),
                    buildOneBotGroupMsgJson(999999L, 4001L, "演练志愿者", "领 242"),
                    null, "Bearer replay-wh-secret", null);
            assertEquals(true, pullOut.get("changed"));
            assertEquals("242", pullOut.get("room"));
            assertEquals(2, pullOut.get("count"));
            List<LiveTrackerTask> pulled = (List<LiveTrackerTask>) pullOut.get("tasks");
            assertEquals(List.of(4, 10), pulled.stream().map(LiveTrackerTask::getSeatNo).toList());
            assertTrue(oneBot.emojiActions().stream().anyMatch(e -> "124".equals(e.emojiId()) && e.set()),
                    "领单成功后应给批次消息贴上 👌(124) 表态");

            Map<String, Object> deliverAllOut = trackerService.handleOneBotWebhook(
                    s.getId(),
                    buildOneBotGroupMsgJson(999999L, 4001L, "演练志愿者", "已送"),
                    null, "Bearer replay-wh-secret", null);
            assertEquals(true, deliverAllOut.get("changed"));
            assertEquals(2, deliverAllOut.get("count"));
            assertTrue(oneBot.emojiActions().stream().anyMatch(e -> "9989".equals(e.emojiId()) && e.set()),
                    "「已送」全核销后应把批次消息表态切换为 ✅(9989)");

            Map<String, Object> claimFb = trackerService.handleOneBotWebhook(
                    s.getId(),
                    buildOneBotGroupMsgJson(999999L, 4002L, "首A志愿者", "接 1"),
                    null, "Bearer replay-wh-secret", null);
            assertEquals(true, claimFb.get("changed"));
            Map<String, Object> deliverFb = trackerService.handleOneBotWebhook(
                    s.getId(),
                    buildOneBotGroupMsgJson(999999L, 4002L, "首A志愿者", "已送 1"),
                    null, "Bearer replay-wh-secret", null);
            assertEquals(true, deliverFb.get("changed"));

            // Step 6: 已核销后把时间轴拖回 0s -> 不撤销、不打 rejudgeAnomaly 异常角标
            oneBot.clear();
            Map<String, Object> rZero = trackerService.advanceReplay(s.getId(), 0);
            assertEquals(0, rZero.get("created"));
            assertEquals(0, rZero.get("cancelled"));
            assertTrue(oneBot.sentMessages().isEmpty());
            LiveTrackerTask deliveredFb = taskRepo.findBySessionIdAndSeqNo(s.getId(), 1).orElseThrow();
            assertEquals("delivered", deliveredFb.getStatus());
            assertFalse(Boolean.TRUE.equals(deliveredFb.getRejudgeAnomaly()));
        }
    }

    @Test
    void checkRemindersParityBetweenLiveAndReplaySilentVsThrottled() throws Exception {
        try (FakeOneBotServer oneBot = new FakeOneBotServer()) {
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

            // 1. 回放会话（初始 silent）：有 2 条待领棒棒糖 + 1 条已认领超时 15 分钟的任务
            LiveTrackerSession replaySession = createSessionWithBot("replay", LiveTrackerRuleEngine.defaultFreshmen2026Rules(), Map.ofEntries(
                    Map.entry("onebot_enabled", true),
                    Map.entry("onebot_http_url", oneBot.baseUrl()),
                    Map.entry("default_group_id", "888888"),
                    Map.entry("test_group_id", "999999"),
                    Map.entry("replay_send_mode", "silent"),
                    Map.entry("backlog_remind_enabled", true),
                    Map.entry("backlog_remind_count", 2),
                    Map.entry("backlog_remind_minutes", 3),
                    Map.entry("backlog_remind_cooldown_sec", 120),
                    Map.entry("overdue_remind_enabled", true),
                    Map.entry("overdue_remind_minutes", 5)
            ));
            seedReminderTasks(replaySession.getId(), now);

            // silent 模式下必须完全静默
            trackerService.checkReminders(replaySession.getId());
            assertTrue(oneBot.sentMessages().isEmpty(), "replay_send_mode=silent 时 checkReminders 不应发任何消息");

            // 开启 test_group_throttled -> 必须同时发出积压提醒 + 超时提醒，且目标群严格为测试群 999999 并带【历史演练】前缀
            Map<String, Object> updatedCfg = new LinkedHashMap<>(replaySession.getBotConfig());
            updatedCfg.put("replay_send_mode", "test_group_throttled");
            replaySession.setBotConfig(updatedCfg);
            sessionRepo.save(replaySession);

            trackerService.checkReminders(replaySession.getId());
            assertEquals(2, oneBot.sentMessages().size(), "开启回放发送后应发出积压+超时共 2 条提醒: " + oneBot.sentMessages());
            for (SentGroupMsg m : oneBot.sentMessages()) {
                assertEquals(999999L, m.groupId(), "回放提醒必须发往测试群 999999，绝不发往正式群 888888");
                assertTrue(m.message().startsWith("【历史演练】"), m.message());
            }
            assertTrue(oneBot.sentMessages().stream().anyMatch(m -> m.message().contains("棒棒糖待发提醒")));
            SentGroupMsg replayOverdue = oneBot.sentMessages().stream()
                    .filter(m -> m.message().contains("配送进度确认"))
                    .findFirst().orElseThrow();
            assertTrue(replayOverdue.message().contains("「已送」"), replayOverdue.message());
            assertFalse(replayOverdue.message().contains("「完"), replayOverdue.message());

            // 立刻再次调用 checkReminders -> 冷却期与去重表拦截，不重复刷屏
            trackerService.checkReminders(replaySession.getId());
            assertEquals(2, oneBot.sentMessages().size());

            // 2. 实时会话（完全相同的数据与阈值）-> 应发往正式群 888888，且不带【历史演练】前缀
            oneBot.clear();
            LiveTrackerSession liveSession = createSessionWithBot("live", LiveTrackerRuleEngine.defaultFreshmen2026Rules(), Map.of(
                    "onebot_enabled", true,
                    "onebot_http_url", oneBot.baseUrl(),
                    "default_group_id", "888888",
                    "test_group_id", "999999",
                    "backlog_remind_enabled", true,
                    "backlog_remind_count", 2,
                    "backlog_remind_minutes", 3,
                    "backlog_remind_cooldown_sec", 120,
                    "overdue_remind_enabled", true,
                    "overdue_remind_minutes", 5
            ));
            seedReminderTasks(liveSession.getId(), now);

            trackerService.checkReminders(liveSession.getId());
            assertEquals(2, oneBot.sentMessages().size(), "实时模式应发出积压+超时共 2 条提醒");
            for (SentGroupMsg m : oneBot.sentMessages()) {
                assertEquals(888888L, m.groupId(), "实时模式提醒必须发往正式群 888888");
                assertFalse(m.message().startsWith("【历史演练】"), "实时模式提醒不应带演练前缀: " + m.message());
            }
            SentGroupMsg liveOverdue = oneBot.sentMessages().stream()
                    .filter(m -> m.message().contains("配送进度确认"))
                    .findFirst().orElseThrow();
            assertTrue(liveOverdue.message().contains("「已送」"), liveOverdue.message());
            assertFalse(liveOverdue.message().contains("「完"), liveOverdue.message());

            // 3. advanceReplay 在同一次调用内自动触发 checkReminders：推进到 500s 产生 3 个棒棒糖（242 有 2 单达到阈值 2），
            //    应发出 3 条首 A + 1 条积压轻提醒 = 4 条消息，且全部指向测试群 999999 并带【历史演练】前缀
            oneBot.clear();
            LiveTrackerSession advanceRemindSession = createSessionWithBot("replay", legacyRulesWithLollipopNotifyEnabled(), Map.ofEntries(
                    Map.entry("onebot_enabled", true),
                    Map.entry("onebot_http_url", oneBot.baseUrl()),
                    Map.entry("default_group_id", "888888"),
                    Map.entry("test_group_id", "999999"),
                    Map.entry("replay_send_mode", "test_group_throttled"),
                    Map.entry("backlog_remind_enabled", true),
                    Map.entry("backlog_remind_count", 2),
                    Map.entry("backlog_remind_minutes", 3),
                    Map.entry("backlog_remind_cooldown_sec", 120),
                    Map.entry("overdue_remind_enabled", false)
            ));
            writeDatasetCache(advanceRemindSession.getId(), buildParityDataset());

            Map<String, Object> advOut = trackerService.advanceReplay(advanceRemindSession.getId(), 500);
            assertEquals(true, advOut.get("ok"));
            assertEquals(6, advOut.get("created"));
            assertEquals(4, oneBot.sentMessages().size(),
                    "advanceReplay 应发 3 条首 A + 1 条积压提醒（绝不逐条推棒棒糖）: " + oneBot.sentMessages());
            assertTrue(oneBot.sentMessages().stream().allMatch(m -> m.groupId() == 999999L && m.message().startsWith("【历史演练】")));
            assertEquals(3, oneBot.sentMessages().stream().filter(m -> m.message().contains("首 A")).count());
            assertEquals(1, oneBot.sentMessages().stream().filter(m -> m.message().contains("棒棒糖待发提醒")).count());
        }
    }

    private void seedReminderTasks(Long sessionId, LocalDateTime now) {
        taskRepo.saveAll(List.of(
                LiveTrackerTask.builder()
                        .sessionId(sessionId).seqNo(1).dedupeKey("ms:seed:1")
                        .ruleId("rule-lollipop").ruleType("milestone").title("过题棒棒糖 · 第 3 题（C）")
                        .itemLabel("水果味棒棒糖 ×1").milestoneCount(3)
                        .teamId("t1").teamName("队一").roomName("242").seatNo(1).locationText("242 #001")
                        .triggerTimeSec(300).status("pending").rejudgeAnomaly(false).notified(false)
                        .createdAt(now.minusMinutes(6)).updatedAt(now.minusMinutes(6)).build(),
                LiveTrackerTask.builder()
                        .sessionId(sessionId).seqNo(2).dedupeKey("ms:seed:2")
                        .ruleId("rule-lollipop").ruleType("milestone").title("过题棒棒糖 · 第 3 题（C）")
                        .itemLabel("水果味棒棒糖 ×1").milestoneCount(3)
                        .teamId("t2").teamName("队二").roomName("242").seatNo(2).locationText("242 #002")
                        .triggerTimeSec(310).status("pending").rejudgeAnomaly(false).notified(false)
                        .createdAt(now.minusMinutes(5)).updatedAt(now.minusMinutes(5)).build(),
                LiveTrackerTask.builder()
                        .sessionId(sessionId).seqNo(3).dedupeKey("ms:seed:3")
                        .ruleId("rule-lollipop").ruleType("milestone").title("过题棒棒糖 · 第 3 题（C）")
                        .itemLabel("水果味棒棒糖 ×1").milestoneCount(3)
                        .teamId("t3").teamName("队三").roomName("141").seatNo(3).locationText("141 #003")
                        .triggerTimeSec(320).status("claimed").claimedBy("超时志愿者").claimedByQq("5001")
                        .claimedAt(now.minusMinutes(15)).rejudgeAnomaly(false).notified(true)
                        .createdAt(now.minusMinutes(18)).updatedAt(now.minusMinutes(15)).build()
        ));
    }

    // ==================== 3. 话术统一性：全链路提示「已送」，绝不回归「完」 ====================

    @Test
    void copyConsistencyAcrossTestNotificationInvalidCommandAndMaxClaimWarning() throws Exception {
        try (FakeOneBotServer oneBot = new FakeOneBotServer()) {
            LiveTrackerSession s = createSessionWithBot("live", LiveTrackerRuleEngine.defaultFreshmen2026Rules(), Map.of(
                    "onebot_enabled", true,
                    "onebot_http_url", oneBot.baseUrl(),
                    "default_group_id", "888888",
                    "test_group_id", "999999",
                    "pull_max_per_volunteer", 1
            ));

            // 1. 测试消息默认文案
            Map<String, Object> testOut = trackerService.sendTestNotification(s.getId(), Map.of("use_test_group", true));
            assertEquals(true, testOut.get("ok"));
            assertEquals(1, oneBot.sentMessages().size());
            String testMsg = oneBot.sentMessages().get(0).message();
            assertTrue(testMsg.contains("「已送」"), testMsg);
            assertTrue(testMsg.contains("「已送 编号」"), testMsg);
            assertFalse(testMsg.contains("「完"), "测试就绪文案不应再提示「完」: " + testMsg);

            // 2. 模拟指令无法识别时的报错提示
            ApiException ex = assertThrows(ApiException.class, () ->
                    trackerService.simulateInboundCommand(s.getId(), Map.of(
                            "message", "随便聊聊不是指令", "sender_name", "甲", "sender_qq", "6001"
                    )));
            assertTrue(ex.getMessage().contains("「已送」"), ex.getMessage());
            assertTrue(ex.getMessage().contains("「已送 1」"), ex.getMessage());
            assertFalse(ex.getMessage().contains("「完"), "报错提示不应再提示「完」: " + ex.getMessage());

            // 3. 单人在途达上限时再次「领」的拦截提示
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            taskRepo.save(LiveTrackerTask.builder()
                    .sessionId(s.getId()).seqNo(1).dedupeKey("ms:cap:1")
                    .ruleId("rule-lollipop").ruleType("milestone").title("过题棒棒糖 · 第 3 题")
                    .itemLabel("水果味棒棒糖 ×1").milestoneCount(3)
                    .teamId("t1").teamName("队一").roomName("242").seatNo(1).locationText("242 #001")
                    .triggerTimeSec(100).status("claimed").claimedBy("满载志愿者").claimedByQq("6002")
                    .claimedAt(now).rejudgeAnomaly(false).notified(false)
                    .createdAt(now).updatedAt(now).build());

            Map<String, Object> capOut = trackerService.simulateInboundCommand(s.getId(), Map.of(
                    "message", "领", "sender_name", "满载志愿者", "sender_qq", "6002"
            ));
            assertEquals(false, capOut.get("changed"));
            String capAck = String.valueOf(capOut.get("ack_message"));
            assertTrue(capAck.contains("发「已送」核销"), capAck);
            assertFalse(capAck.contains("「完"), "上限警告不应再提示「完」: " + capAck);
        }
    }

    @Test
    void replayAndTestModeNeverLeakToDefaultProductionGroupWhenTestGroupEmpty() throws Exception {
        try (FakeOneBotServer oneBot = new FakeOneBotServer()) {
            LiveTrackerSession replaySession = createSessionWithBot("replay", legacyRulesWithLollipopNotifyEnabled(), Map.of(
                    "onebot_enabled", true,
                    "onebot_http_url", oneBot.baseUrl(),
                    "onebot_webhook_secret", "leak-guard-secret",
                    "default_group_id", "888888",
                    "test_group_id", "",
                    "replay_send_mode", "test_group_throttled",
                    "backlog_remind_enabled", true,
                    "backlog_remind_count", 1,
                    "overdue_remind_enabled", true,
                    "overdue_remind_minutes", 2
            ));
            writeDatasetCache(replaySession.getId(), buildParityDataset());

            // 1. sendTestNotification(use_test_group=true) 必须拦截，0 条发往正式群 888888
            Map<String, Object> testRes = trackerService.sendTestNotification(replaySession.getId(), Map.of("use_test_group", true));
            assertEquals(false, testRes.get("ok"));

            // 2. advanceReplay 必须拦截，0 条发往正式群 888888
            Map<String, Object> advRes = trackerService.advanceReplay(replaySession.getId(), 500);
            assertEquals(false, advRes.get("ok"));
            assertEquals("test_group_not_configured", advRes.get("reason"));

            // 3. pushReplaySample 必须拦截，0 条发往正式群 888888
            Map<String, Object> pushRes = trackerService.pushReplaySample(replaySession.getId(), Map.of(
                    "real_send", true, "push_to_group", true, "seq_no", 1,
                    "rule_type", "first_blood", "title", "首 A", "item_label", "气球",
                    "team_name", "甲队", "trigger_time_sec", 100
            ));
            assertEquals(false, pushRes.get("ok"));

            // 4. checkReminders 在回放模式且空 test_group_id 时必须静默不发正式群
            LocalDateTime old = LocalDateTime.now(ZoneOffset.UTC).minusMinutes(20);
            taskRepo.save(LiveTrackerTask.builder()
                    .sessionId(replaySession.getId()).seqNo(1).dedupeKey("ms:leak:1")
                    .ruleId("rule-lollipop").ruleType("milestone").title("过题棒棒糖")
                    .itemLabel("水果味棒棒糖 ×1").milestoneCount(3)
                    .teamId("t1").teamName("队一").roomName("242").seatNo(1).locationText("242 #001")
                    .triggerTimeSec(100).status("pending")
                    .rejudgeAnomaly(false).notified(false).createdAt(old).updatedAt(old).build());
            trackerService.checkReminders(replaySession.getId());

            // 5. 正式群 888888 发来的入站群指令（如「领」「待发」）严禁被回放会话截获并回复到 888888
            byte[] webhookBody = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(Map.of(
                    "post_type", "message", "message_type", "group",
                    "group_id", 888888L, "user_id", 7001L,
                    "sender", Map.of("nickname", "正式群志愿者"), "message", "领"
            ));
            Map<String, Object> whRes = trackerService.handleOneBotWebhook(
                    replaySession.getId(), webhookBody, null, "Bearer leak-guard-secret", null);
            assertEquals(false, whRes.get("handled"), "回放会话绝不能响应来自正式群 888888 的指令");

            // 总断言：整个过程中发往正式群 888888（或任何群）的出站消息数必须严格为 0！
            assertTrue(oneBot.sentMessages().isEmpty(),
                    "test_group_id 为空时绝不能向正式群泄漏任何消息，实际发出: " + oneBot.sentMessages());
        }
    }
}

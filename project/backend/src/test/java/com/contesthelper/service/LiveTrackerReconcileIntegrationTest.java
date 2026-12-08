package com.contesthelper.service;

import com.contesthelper.config.AppProperties;
import com.contesthelper.controller.LiveTrackerController;
import com.contesthelper.exception.ApiException;
import com.contesthelper.exception.GlobalExceptionHandler;
import com.contesthelper.model.LiveTrackerPushLog;
import com.contesthelper.model.LiveTrackerRoomVolunteer;
import com.contesthelper.model.LiveTrackerSession;
import com.contesthelper.model.LiveTrackerTask;
import com.contesthelper.repository.LiveTrackerPushLogRepository;
import com.contesthelper.repository.LiveTrackerRoomVolunteerRepository;
import com.contesthelper.repository.LiveTrackerSessionRepository;
import com.contesthelper.repository.LiveTrackerTaskRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiPredicate;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 集成测试：验证 PostgreSQL 持久化、幂等对账、主动推送与下线领单、
 * 志愿者分机房多对多绑定与 OneBot v11 真实 @、表情表态切换序列/兜底/重试、
 * 实时与回放双模式一致性、防回退文案与测试群硬隔离。
 */
@SpringBootTest
class LiveTrackerReconcileIntegrationTest {

    @Autowired
    private LiveTrackerService trackerService;
    @Autowired
    private LiveTrackerController trackerController;
    @Autowired
    private LiveTrackerSessionRepository sessionRepo;
    @Autowired
    private LiveTrackerTaskRepository taskRepo;
    @Autowired
    private LiveTrackerPushLogRepository pushLogRepo;
    @Autowired
    private LiveTrackerRoomVolunteerRepository roomVolunteerRepo;
    @Autowired
    private AppProperties appProperties;
    @Autowired
    private ObjectMapper objectMapper;

    private MockMvc mockMvc;
    private final List<Long> createdSessionIds = new ArrayList<>();

    @BeforeEach
    void setup() {
        trackerService.setEmojiSwitchDelayMs(0L);
        trackerService.setEmojiRetryDelayMs(0L);
        this.mockMvc = MockMvcBuilders.standaloneSetup(trackerController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                .build();
    }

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

    private List<Map<String, Object>> rulesWithLollipopNotifyDisabled() {
        List<Map<String, Object>> rules = LiveTrackerRuleEngine.defaultFreshmen2026Rules();
        for (Map<String, Object> r : rules) {
            if ("milestone".equals(r.get("type"))) {
                r.put("notify_enabled", false);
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

    // ==================== 嵌入式 Mock OneBot 服务（完整校验 at/text 消息段与表情表态重试） ====================

    private record SentGroupMsg(
            long groupId,
            Object rawMessage,
            String message,
            List<String> atQqs,
            String returnedMessageId
    ) {
        boolean isSegmentArray() {
            return rawMessage instanceof List<?>;
        }
    }

    private record EmojiLikeReq(long messageId, String emojiId, boolean set) {
    }

    private final class FakeOneBotServer implements AutoCloseable {
        private final HttpServer server;
        private final AtomicLong nextMsgId = new AtomicLong(50000L);
        private final List<SentGroupMsg> sentMessages = new CopyOnWriteArrayList<>();
        private final List<EmojiLikeReq> emojiActions = new CopyOnWriteArrayList<>();
        private volatile BiPredicate<String, Boolean> emojiFailPredicate = null;
        private final AtomicInteger emojiRemainingFailures = new AtomicInteger(0);

        @SuppressWarnings("unchecked")
        FakeOneBotServer() throws IOException {
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.createContext("/send_group_msg", exchange -> {
                String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, Object> payload = objectMapper.readValue(raw, Map.class);
                long gid = ((Number) payload.get("group_id")).longValue();
                Object rawMsg = payload.get("message");
                List<String> atQqs = new ArrayList<>();
                StringBuilder textBuf = new StringBuilder();
                String bodyText;
                if (rawMsg instanceof List<?> segs) {
                    for (Object segObj : segs) {
                        if (!(segObj instanceof Map<?, ?> seg)) continue;
                        String type = String.valueOf(seg.get("type"));
                        Map<String, Object> data = seg.get("data") instanceof Map<?, ?> m
                                ? (Map<String, Object>) m : Map.of();
                        if ("at".equals(type) && data.get("qq") != null) {
                            atQqs.add(String.valueOf(data.get("qq")));
                        } else if ("text".equals(type) && data.get("text") != null) {
                            textBuf.append(data.get("text"));
                        }
                    }
                    // 去掉 at 消息段之间的空格与换行分隔符，提取真实正文
                    bodyText = textBuf.toString().replaceFirst("^[ \\t\\r\\n]+", "");
                } else {
                    bodyText = rawMsg == null ? "" : String.valueOf(rawMsg);
                }
                long mid = nextMsgId.incrementAndGet();
                sentMessages.add(new SentGroupMsg(gid, rawMsg, bodyText, List.copyOf(atQqs), String.valueOf(mid)));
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

                boolean shouldFail = false;
                BiPredicate<String, Boolean> pred = emojiFailPredicate;
                if (pred != null && pred.test(emojiId, set) && emojiRemainingFailures.getAndUpdate(v -> Math.max(0, v - 1)) > 0) {
                    shouldFail = true;
                }
                byte[] resp = (shouldFail
                        ? "{\"status\":\"failed\",\"retcode\":1200,\"message\":\"rate limited\"}"
                        : "{\"status\":\"ok\",\"retcode\":0,\"data\":{}}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                try (var os = exchange.getResponseBody()) {
                    os.write(resp);
                }
            });
            this.server.start();
        }

        void failNextEmojiLike(String emojiId, boolean set, int times) {
            this.emojiFailPredicate = (id, s) -> Objects.equals(id, emojiId) && Objects.equals(s, set);
            this.emojiRemainingFailures.set(times);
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
            emojiFailPredicate = null;
            emojiRemainingFailures.set(0);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    // ==================== 1. 幂等对账、重判异常与防撞单 ====================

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

        // 模拟群指令：志愿者甲认领 #1，志愿者乙再次认领 #1 应被拦截防撞单
        Map<String, Object> claim1 = trackerService.simulateInboundCommand(s.getId(), Map.of(
                "message", "接 1", "sender_name", "志愿者甲", "sender_qq", "100001"
        ));
        assertEquals(true, claim1.get("changed"));

        Map<String, Object> claimConflict = trackerService.simulateInboundCommand(s.getId(), Map.of(
                "message", "接 1", "sender_name", "志愿者乙", "sender_qq", "100002"
        ));
        assertEquals(false, claimConflict.get("changed"));
        assertTrue(String.valueOf(claimConflict.get("ack_message")).contains("撞单"));

        // 将 #2（t2 拿 B 首 A）先标记送达
        trackerService.applyTaskAction(s.getId(), taskB.getId(), "deliver", "志愿者丙", "100003");

        // 第 2 次同步模拟重判：
        // - t1 的 pA 被重判为 WA，t2 在 120s 成为新 A 首 A -> #1（配送中未送达）自动 cancelled，同时为 t2 生成 #3
        // - t2 的 pB 被重判为 WA -> #2（已送达）保持 delivered 但挂上 rejudgeAnomaly=true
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

        LiveTrackerDataset dsInit = new LiveTrackerDataset("进行中比赛", "oj_direct", 14400, 20, null, false, 200, null,
                probs, teams, List.of(
                new LiveTrackerDataset.SubmissionItem("1", "t1", "pA", 200, "AC", true, false)
        ), List.of());
        LiveTrackerService.ReconcileSummary rInit = trackerService.reconcileTasks(s, dsInit);
        assertEquals(0, rInit.created());
        assertEquals(200, sessionRepo.findById(s.getId()).orElseThrow().getBaselineTimeSec());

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

    // ==================== 2. 主动推送（首 A + 棒棒糖）、notify_enabled 开关与彻底下线「领」单 ====================

    @Test
    void activePushDispatchesBothFirstBloodAndLollipopHonorsNotifyDisabledAndRejectsLegacyPull() throws Exception {
        try (FakeOneBotServer oneBot = new FakeOneBotServer()) {
            // 2a. 默认规则：首 A 与棒棒糖 notify_enabled 均为 true -> 6 条任务全部主动推送到正式群 888888
            LiveTrackerSession s = createSessionWithBot("live", LiveTrackerRuleEngine.defaultFreshmen2026Rules(), Map.of(
                    "onebot_enabled", true,
                    "onebot_http_url", oneBot.baseUrl(),
                    "onebot_webhook_secret", "active-secret",
                    "default_group_id", "888888",
                    "test_group_id", "999999"
            ));

            LiveTrackerDataset ds = buildParityDataset();
            LiveTrackerService.ReconcileSummary summary = trackerService.reconcileTasks(s, ds);
            assertEquals(6, summary.created());
            assertEquals(6, oneBot.sentMessages().size(),
                    "默认规则下 3 条首 A + 3 条棒棒糖均应自动推送到群: " + oneBot.sentMessages());

            long fbSent = oneBot.sentMessages().stream().filter(m -> m.message().contains("首 A")).count();
            long msSent = oneBot.sentMessages().stream().filter(m -> m.message().contains("棒棒糖") && m.message().contains("🍭")).count();
            assertEquals(3, fbSent);
            assertEquals(3, msSent);
            for (SentGroupMsg m : oneBot.sentMessages()) {
                assertEquals(888888L, m.groupId());
                assertFalse(m.message().startsWith("【历史演练】"));
                assertTrue(m.message().contains("「已送 "), m.message());
                assertTrue(m.message().contains("👌=配送中 · 👍=已送达"), m.message());
                assertFalse(m.message().contains("「完"), m.message());
                assertFalse(m.message().contains("发「领」") || m.message().contains("发『领』"), m.message());
            }

            List<LiveTrackerTask> allTasks = taskRepo.findBySessionIdOrderBySeqNoAsc(s.getId());
            assertEquals(6, allTasks.size());
            assertTrue(allTasks.stream().allMatch(t -> Boolean.TRUE.equals(t.getNotified()) && t.getBotMessageId() != null));

            // 彻底下线「领」单：通过 Webhook 发送「领」「领单」「领 242」均返回 handled=false (not_a_command)
            for (String legacyCmd : List.of("领", "领单", "领 242", "领242")) {
                Map<String, Object> wh = trackerService.handleOneBotWebhook(
                        s.getId(),
                        buildOneBotGroupMsgJson(888888L, 300001L, "志愿者甲", legacyCmd),
                        null, "Bearer active-secret", null);
                assertEquals(false, wh.get("handled"), "旧指令必须彻底忽略: " + legacyCmd);
                assertEquals("not_a_command", wh.get("reason"));
            }

            // 既有指令全部保留并正常流转：接 1、接 2 -> 待发 -> 退 2 -> 已送（全核销）-> 引用回复接/已送
            oneBot.clear();
            Map<String, Object> c1 = trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 300001L, "志愿者甲", "接 1"),
                    null, "Bearer active-secret", null);
            assertEquals(true, c1.get("changed"));
            Map<String, Object> c2 = trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 300001L, "志愿者甲", "接 2"),
                    null, "Bearer active-secret", null);
            assertEquals(true, c2.get("changed"));

            Map<String, Object> u2 = trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 300001L, "志愿者甲", "退 2"),
                    null, "Bearer active-secret", null);
            assertEquals(true, u2.get("changed"));
            assertEquals("pending", taskRepo.findBySessionIdAndSeqNo(s.getId(), 2).orElseThrow().getStatus());

            Map<String, Object> deliverAll = trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 300001L, "志愿者甲", "已送"),
                    null, "Bearer active-secret", null);
            assertEquals(true, deliverAll.get("changed"));
            assertEquals(1, deliverAll.get("count"));
            assertEquals("delivered", taskRepo.findBySessionIdAndSeqNo(s.getId(), 1).orElseThrow().getStatus());

            // 引用回复某条棒棒糖消息：回复「接」再回复「已送」
            LiveTrackerTask msTask = allTasks.stream().filter(t -> "milestone".equals(t.getRuleType())).findFirst().orElseThrow();
            Map<String, Object> refClaim = trackerService.handleOneBotWebhook(
                    s.getId(),
                    buildOneBotGroupMsgJson(888888L, 300002L, "志愿者乙", "[CQ:reply,id=" + msTask.getBotMessageId() + "] 接"),
                    null, "Bearer active-secret", null);
            assertEquals(true, refClaim.get("changed"));
            Map<String, Object> refDeliver = trackerService.handleOneBotWebhook(
                    s.getId(),
                    buildOneBotGroupMsgJson(888888L, 300002L, "志愿者乙", "[CQ:reply,id=" + msTask.getBotMessageId() + "] 已送"),
                    null, "Bearer active-secret", null);
            assertEquals(true, refDeliver.get("changed"));
            assertEquals("delivered", taskRepo.findById(msTask.getId()).orElseThrow().getStatus());

            // 2b. 当显式将棒棒糖 notify_enabled=false 时：仅首 A 推群，棒棒糖静默入库不推群
            oneBot.clear();
            LiveTrackerSession sMutedMs = createSessionWithBot("live", rulesWithLollipopNotifyDisabled(), Map.of(
                    "onebot_enabled", true,
                    "onebot_http_url", oneBot.baseUrl(),
                    "default_group_id", "888888"
            ));
            LiveTrackerService.ReconcileSummary mutedSummary = trackerService.reconcileTasks(sMutedMs, ds);
            assertEquals(6, mutedSummary.created());
            assertEquals(3, oneBot.sentMessages().size(), "棒棒糖 notify_enabled=false 时应仅推送 3 条首 A");
            assertTrue(oneBot.sentMessages().stream().noneMatch(m -> m.message().contains("棒棒糖")));
            List<LiveTrackerTask> mutedMsTasks = taskRepo.findBySessionIdOrderBySeqNoAsc(sMutedMs.getId()).stream()
                    .filter(t -> "milestone".equals(t.getRuleType())).toList();
            assertEquals(3, mutedMsTasks.size());
            assertTrue(mutedMsTasks.stream().allMatch(t -> !Boolean.TRUE.equals(t.getNotified())));
        }
    }

    // ==================== 3. 志愿者分机房多对多绑定、OneBot 真实 @、生命周期与 REST CRUD ====================

    @Test
    @SuppressWarnings("unchecked")
    void roomVolunteerBindingMatchingMentionsRejudgePriorityLifecycleAndRestCrud() throws Exception {
        try (FakeOneBotServer oneBot = new FakeOneBotServer()) {
            LiveTrackerSession s = createSessionWithBot("live", LiveTrackerRuleEngine.defaultFreshmen2026Rules(), Map.of(
                    "onebot_enabled", true,
                    "onebot_http_url", oneBot.baseUrl(),
                    "onebot_webhook_secret", "vol-secret",
                    "default_group_id", "888888",
                    "test_group_id", "999999"
            ));

            // 1. 先导入前绑定（尚未写 dataset 缓存）：志愿者甲直发 "242"，志愿者乙发 "我在 1号学院楼 242"，志愿者丙发 "141"
            Map<String, Object> bindA = trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 100001L, "志愿者甲", "242"),
                    null, "Bearer vol-secret", null);
            assertEquals(true, bindA.get("handled"));
            assertEquals("bind_rooms", bindA.get("action"));
            assertEquals(List.of("242"), bindA.get("bound_rooms"));

            Map<String, Object> bindB = trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 100002L, "志愿者乙", "我在 1号学院楼 242"),
                    null, "Bearer vol-secret", null);
            assertEquals(true, bindB.get("handled"));

            Map<String, Object> bindC = trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 100003L, "志愿者丙", "141"),
                    null, "Bearer vol-secret", null);
            assertEquals(true, bindC.get("handled"));

            // 查询值班表
            Map<String, Object> dutyRes = trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 100001L, "志愿者甲", "值班"),
                    null, "Bearer vol-secret", null);
            assertEquals("duty_list", dutyRes.get("action"));
            String dutyAck = String.valueOf(dutyRes.get("ack_message"));
            assertTrue(dutyAck.contains("志愿者甲") && dutyAck.contains("志愿者乙") && dutyAck.contains("志愿者丙"), dutyAck);

            // 2. 随后导入包含 3 个机房（1号学院楼 242、1号学院楼 1141、未分配座位）的数据集并触发任务：
            //    - 1号学院楼 242 #012 -> 同时 @ 志愿者甲(100001) 与 志愿者乙(100002)（先绑 242 后导座位表仍能双向命中！）
            //    - 1号学院楼 1141 #005 -> 绝不能被 141 的志愿者丙误命中，无 @ 且带无人值守轻提示
            //    - 未分配座位 -> 无 @ 且带无人值守轻提示
            oneBot.clear();
            List<LiveTrackerDataset.ProblemItem> probs = List.of(
                    new LiveTrackerDataset.ProblemItem("pA", "A", "题A", "#f59e0b"),
                    new LiveTrackerDataset.ProblemItem("pB", "B", "题B", "#3b82f6"),
                    new LiveTrackerDataset.ProblemItem("pC", "C", "题C", "#10b981")
            );
            List<LiveTrackerDataset.TeamItem> teams = List.of(
                    new LiveTrackerDataset.TeamItem("t1", "242队", "u1", "东华", "本校", false, false,
                            1L, "1号学院楼 242", 1L, 12, null, null, "1号学院楼 242 #012"),
                    new LiveTrackerDataset.TeamItem("t2", "1141队", "u2", "东华", "本校", false, false,
                            2L, "1号学院楼 1141", 2L, 5, null, null, "1号学院楼 1141 #005"),
                    new LiveTrackerDataset.TeamItem("t3", "无座队", "u3", "东华", "本校", false, false,
                            null, null, null, null, null, null, "")
            );
            LiveTrackerDataset ds = new LiveTrackerDataset("房号匹配赛", "rollcall_slot", 14400, 20, null, false, 600, null,
                    probs, teams, List.of(
                    new LiveTrackerDataset.SubmissionItem("1", "t1", "pA", 100, "AC", true, false),
                    new LiveTrackerDataset.SubmissionItem("2", "t2", "pB", 120, "AC", true, false),
                    new LiveTrackerDataset.SubmissionItem("3", "t3", "pC", 140, "AC", true, false)
            ), List.of());
            writeDatasetCache(s.getId(), ds);

            LiveTrackerService.ReconcileSummary r1 = trackerService.reconcileTasks(s, ds);
            assertEquals(3, r1.created());
            assertEquals(3, oneBot.sentMessages().size());

            // 校验 1号学院楼 242 消息：OneBot v11 消息段数组，同时 @ 100001 与 100002（按 roomKey ASC 排序，"1号学院楼 242" 在 "242" 之前）
            SentGroupMsg msg242 = oneBot.sentMessages().get(0);
            assertTrue(msg242.isSegmentArray(), "有绑定志愿者时必须发送 OneBot v11 消息段数组");
            assertEquals(List.of("100002", "100001"), msg242.atQqs(), "一房多人必须同时 @ 全部志愿者");
            List<Map<String, Object>> segs242 = (List<Map<String, Object>>) msg242.rawMessage();
            assertEquals(5, segs242.size());
            assertEquals("at", segs242.get(0).get("type"));
            assertEquals(Map.of("qq", "100002"), segs242.get(0).get("data"));
            assertEquals("text", segs242.get(1).get("type"));
            assertEquals(Map.of("text", " "), segs242.get(1).get("data"));
            assertEquals("at", segs242.get(2).get("type"));
            assertEquals(Map.of("qq", "100001"), segs242.get(2).get("data"));
            assertEquals("text", segs242.get(3).get("type"));
            assertEquals(Map.of("text", "\n"), segs242.get(3).get("data"));
            assertEquals("text", segs242.get(4).get("type"));
            assertTrue(msg242.message().contains("值守：志愿者乙、志愿者甲"), msg242.message());
            assertFalse(msg242.message().contains("⚠️ 该机房暂无绑定志愿者"), msg242.message());

            // 校验 1号学院楼 1141 消息：141 绝不误匹配 1141，纯文本无 @，底部带轻提示
            SentGroupMsg msg1141 = oneBot.sentMessages().get(1);
            assertFalse(msg1141.isSegmentArray(), "1141 无人绑定（141 不应误匹配）时不应发 at 消息段");
            assertTrue(msg1141.atQqs().isEmpty());
            assertTrue(msg1141.message().contains("⚠️ 该机房暂无绑定志愿者"), msg1141.message());

            // 校验未分配座位消息：纯文本无 @，底部带轻提示
            SentGroupMsg msgNoSeat = oneBot.sentMessages().get(2);
            assertFalse(msgNoSeat.isSegmentArray());
            assertTrue(msgNoSeat.atQqs().isEmpty());
            assertTrue(msgNoSeat.message().contains("⚠️ 该机房暂无绑定志愿者"), msgNoSeat.message());

            // 验证 push_logs 记录了可读 @ 标记
            List<LiveTrackerPushLog> logs = pushLogRepo.findTop200BySessionIdOrderByCreatedAtDescIdDesc(s.getId());
            assertTrue(logs.stream().anyMatch(l -> "new_task".equals(l.getEventType())
                    && l.getMessage().contains("@志愿者乙 @志愿者甲")
                    && l.getMessage().contains("[AT:100002,100001]")));

            // 3. 重判撤销 @ 优先级：
            //    - 新增一单在 242 机房且被志愿者丁(100004)认领 -> 重判撤销优先 @ 原认领人 100004（而非 242 机房志愿者）
            //    - 242 机房原 #1 无人认领 -> 重判撤销回退 @ 242 机房志愿者 100001 & 100002
            LiveTrackerDataset dsWithD = new LiveTrackerDataset("房号匹配赛", "rollcall_slot", 14400, 20, null, false, 600, null,
                    List.of(probs.get(0), probs.get(1), probs.get(2), new LiveTrackerDataset.ProblemItem("pD", "D", "题D", "#ef4444")),
                    teams, List.of(
                    new LiveTrackerDataset.SubmissionItem("1", "t1", "pA", 100, "AC", true, false),
                    new LiveTrackerDataset.SubmissionItem("2", "t2", "pB", 120, "AC", true, false),
                    new LiveTrackerDataset.SubmissionItem("3", "t3", "pC", 140, "AC", true, false),
                    new LiveTrackerDataset.SubmissionItem("4", "t1", "pD", 160, "AC", true, false)
            ), List.of());
            trackerService.reconcileTasks(s, dsWithD);
            LiveTrackerTask taskD = taskRepo.findBySessionIdOrderBySeqNoAsc(s.getId()).stream()
                    .filter(t -> "pD".equals(t.getProblemId())).findFirst().orElseThrow();
            trackerService.applyTaskAction(s.getId(), taskD.getId(), "claim", "认领人丁", "100004");

            oneBot.clear();
            LiveTrackerDataset dsRejudge = new LiveTrackerDataset("房号匹配赛", "rollcall_slot", 14400, 20, null, false, 600, null,
                    List.of(probs.get(0), probs.get(1), probs.get(2), new LiveTrackerDataset.ProblemItem("pD", "D", "题D", "#ef4444")),
                    teams, List.of(
                    new LiveTrackerDataset.SubmissionItem("1", "t1", "pA", 100, "WA", false, true),
                    new LiveTrackerDataset.SubmissionItem("2", "t2", "pB", 120, "AC", true, false),
                    new LiveTrackerDataset.SubmissionItem("3", "t3", "pC", 140, "AC", true, false),
                    new LiveTrackerDataset.SubmissionItem("4", "t1", "pD", 160, "WA", false, true)
            ), List.of());
            LiveTrackerService.ReconcileSummary rCancel = trackerService.reconcileTasks(s, dsRejudge);
            assertEquals(2, rCancel.cancelled());
            assertEquals(2, oneBot.sentMessages().size());
            SentGroupMsg cancelUnclaimed = oneBot.sentMessages().stream()
                    .filter(m -> m.message().contains("A 题")).findFirst().orElseThrow();
            assertEquals(List.of("100002", "100001"), cancelUnclaimed.atQqs(), "未认领任务重判撤销应 @ 机房值守志愿者");
            SentGroupMsg cancelClaimed = oneBot.sentMessages().stream()
                    .filter(m -> m.message().contains("D 题")).findFirst().orElseThrow();
            assertEquals(List.of("100004"), cancelClaimed.atQqs(), "已认领任务重判撤销应优先 @ 原认领人");

            // 4. 单人换房覆盖 + 一次发多房兼管 + 局部解绑 + 全量解绑
            Map<String, Object> switchMulti = trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 100001L, "志愿者甲", "141 142"),
                    null, "Bearer vol-secret", null);
            assertEquals(List.of("141", "142"), switchMulti.get("bound_rooms"));
            List<String> roomsOfA = roomVolunteerRepo.findBySessionIdAndVolunteerQq(s.getId(), "100001").stream()
                    .map(LiveTrackerRoomVolunteer::getRoomKey).sorted().toList();
            assertEquals(List.of("141", "142"), roomsOfA, "换房发多房应覆盖旧 242 并同时绑定 141 与 142");

            Map<String, Object> partialUnbind = trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 100001L, "志愿者甲", "解绑 141"),
                    null, "Bearer vol-secret", null);
            assertEquals(List.of("141"), partialUnbind.get("removed_rooms"));
            assertEquals(List.of("142"), partialUnbind.get("remaining_rooms"));

            Map<String, Object> fullUnbind = trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 100001L, "志愿者甲", "解绑"),
                    null, "Bearer vol-secret", null);
            assertEquals(List.of("142"), fullUnbind.get("removed_rooms"));
            assertTrue(roomVolunteerRepo.findBySessionIdAndVolunteerQq(s.getId(), "100001").isEmpty());
            // 志愿者乙的绑定不受影响
            assertEquals(1, roomVolunteerRepo.findBySessionIdAndVolunteerQq(s.getId(), "100002").size());

            // 5. resetTasks 保留机房志愿者绑定
            int volCountBeforeReset = roomVolunteerRepo.findBySessionIdOrderByRoomKeyAscUpdatedAtAsc(s.getId()).size();
            assertTrue(volCountBeforeReset >= 2);
            trackerService.resetTasks(s.getId(), false);
            assertTrue(taskRepo.findBySessionIdOrderBySeqNoAsc(s.getId()).isEmpty());
            assertEquals(volCountBeforeReset,
                    roomVolunteerRepo.findBySessionIdOrderByRoomKeyAscUpdatedAtAsc(s.getId()).size(),
                    "resetTasks 必须保留机房志愿者绑定关系");

            // 6. 管理员 REST CRUD API 验证（GET/POST/DELETE room-volunteers + presets）
            mockMvc.perform(get("/api/live-tracker/presets"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.default_bot_config.replay_send_mode").value("test_group_throttled"))
                    .andExpect(jsonPath("$.default_bot_config.emoji_claimed_id").value("124"))
                    .andExpect(jsonPath("$.default_bot_config.emoji_delivered_id").value("76"))
                    .andExpect(jsonPath("$.freshmen_2026_rules[1].notify_enabled").value(true));

            String upsertBody = objectMapper.writeValueAsString(Map.of(
                    "room_key", "242",
                    "volunteer_qq", "200009",
                    "volunteer_name", "管理员加的同学",
                    "replace_existing", false
            ));
            String postResp = mockMvc.perform(post("/api/live-tracker/sessions/{id}/room-volunteers", s.getId())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(upsertBody))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.ok").value(true))
                    .andExpect(jsonPath("$.bound_rooms[0]").value("1号学院楼 242"))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            Map<String, Object> postMap = objectMapper.readValue(postResp, Map.class);
            List<Map<String, Object>> createdItems = (List<Map<String, Object>>) postMap.get("items");
            long addedId = ((Number) createdItems.get(0).get("id")).longValue();

            mockMvc.perform(get("/api/live-tracker/sessions/{id}/room-volunteers", s.getId()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[?(@.volunteer_qq=='200009')].volunteer_name").value("管理员加的同学"));

            mockMvc.perform(get("/api/live-tracker/sessions/{id}", s.getId()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.room_volunteers").isArray());

            mockMvc.perform(delete("/api/live-tracker/sessions/{id}/room-volunteers/{vid}", s.getId(), addedId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.ok").value(true))
                    .andExpect(jsonPath("$.deleted_id").value(addedId));

            mockMvc.perform(delete("/api/live-tracker/sessions/{id}/room-volunteers", s.getId()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.ok").value(true))
                    .andExpect(jsonPath("$.room_volunteers").isEmpty());

            // 7. deleteSession 级联清理所有机房志愿者绑定
            trackerService.upsertRoomVolunteers(s.getId(), Map.of(
                    "room_key", "242", "volunteer_qq", "200010", "volunteer_name", "待清理"));
            assertEquals(1, roomVolunteerRepo.findBySessionIdOrderByRoomKeyAscUpdatedAtAsc(s.getId()).size());
            Long deletedId = s.getId();
            trackerService.deleteSession(deletedId);
            createdSessionIds.remove(deletedId);
            assertTrue(roomVolunteerRepo.findBySessionIdOrderByRoomKeyAscUpdatedAtAsc(deletedId).isEmpty(),
                    "deleteSession 必须彻底清理机房志愿者绑定记录");
        }
    }

    @Test
    void roomVolunteerAdminQqValidationAndOverlongCardSafeTruncation() throws Exception {
        try (FakeOneBotServer oneBot = new FakeOneBotServer()) {
            LiveTrackerSession s = createSessionWithBot("live", LiveTrackerRuleEngine.defaultFreshmen2026Rules(), Map.of(
                    "onebot_enabled", true,
                    "onebot_http_url", oneBot.baseUrl(),
                    "onebot_webhook_secret", "trunc-secret",
                    "default_group_id", "888888"
            ));

            // 1. 管理员手绑非数字 / 过短 / 超长 QQ 均返回 400 Bad Request
            for (String invalidQq : List.of("abc", "123", "1234", "1234567890123456", "10001a", "  ")) {
                String body = objectMapper.writeValueAsString(Map.of(
                        "room_key", "242",
                        "volunteer_qq", invalidQq,
                        "volunteer_name", "非法QQ测试"
                ));
                mockMvc.perform(post("/api/live-tracker/sessions/{id}/room-volunteers", s.getId())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                        .andExpect(status().isBadRequest());
            }
            assertTrue(roomVolunteerRepo.findBySessionIdOrderByRoomKeyAscUpdatedAtAsc(s.getId()).isEmpty());

            // 2. 超长群名片（>120 字符）群内绑定房间：不触发 DB 500，安全截断为 120 字符落库
            String overlongCard = "东华志愿者超长名片".repeat(20); // 180 chars > 120
            assertTrue(overlongCard.length() > 120);
            Map<String, Object> bindOut = trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 800001L, overlongCard, "242"),
                    null, "Bearer trunc-secret", null);
            assertEquals(true, bindOut.get("handled"));
            List<LiveTrackerRoomVolunteer> savedByBot = roomVolunteerRepo.findBySessionIdAndVolunteerQq(s.getId(), "800001");
            assertEquals(1, savedByBot.size());
            assertEquals(120, savedByBot.get(0).getVolunteerName().length(), "超长群名片应安全截断至 120 字符");
            assertEquals(overlongCard.substring(0, 120), savedByBot.get(0).getVolunteerName());

            // 3. 管理员 REST 接口传入超长昵称与超长房名：同样安全截断不报 500
            String overlongAdminName = "管理昵称".repeat(40); // 160 chars
            String adminBody = objectMapper.writeValueAsString(Map.of(
                    "room_key", "141",
                    "volunteer_qq", "800002",
                    "volunteer_name", overlongAdminName
            ));
            mockMvc.perform(post("/api/live-tracker/sessions/{id}/room-volunteers", s.getId())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(adminBody))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.ok").value(true));
            List<LiveTrackerRoomVolunteer> savedByAdmin = roomVolunteerRepo.findBySessionIdAndVolunteerQq(s.getId(), "800002");
            assertEquals(1, savedByAdmin.size());
            assertEquals(120, savedByAdmin.get(0).getVolunteerName().length());
        }
    }

    // ==================== 4. QQ 表情表态切换精确序列、旧 9989 兜底 76 与失败重试 ====================

    @Test
    void emojiReactionSwitchExactSequenceLegacy9989FallbackRetryAndUnclaimWithdrawal() throws Exception {
        try (FakeOneBotServer oneBot = new FakeOneBotServer()) {
            // 故意写入旧配置 emoji_delivered_id="9989"，验证运行时自动兜底为 QQ 原生系统表情 "76"
            LiveTrackerSession s = createSessionWithBot("live", LiveTrackerRuleEngine.defaultFreshmen2026Rules(), Map.of(
                    "onebot_enabled", true,
                    "onebot_http_url", oneBot.baseUrl(),
                    "onebot_webhook_secret", "emoji-secret",
                    "default_group_id", "888888",
                    "emoji_react_enabled", true,
                    "emoji_claimed_id", "124",
                    "emoji_delivered_id", "9989"
            ));

            LiveTrackerDataset ds = new LiveTrackerDataset("表情测试赛", "rollcall_slot", 14400, 20, null, false, 600, null,
                    List.of(new LiveTrackerDataset.ProblemItem("pA", "A", "题A", "#f59e0b")),
                    List.of(new LiveTrackerDataset.TeamItem("t1", "队一", "u1", "东华", "本校", false, false,
                            1L, "242", 1L, 1, null, null, "242 #001")),
                    List.of(new LiveTrackerDataset.SubmissionItem("1", "t1", "pA", 100, "AC", true, false)),
                    List.of());

            trackerService.reconcileTasks(s, ds);
            LiveTrackerTask task = taskRepo.findBySessionIdAndSeqNo(s.getId(), 1).orElseThrow();
            assertNotNull(task.getBotMessageId());
            long msgId = Long.parseLong(task.getBotMessageId());
            assertTrue(oneBot.emojiActions().isEmpty(), "刚推送待认领消息不应贴任何表情");

            // Step 1: 新推送首次认领 -> 不发冗余 set=false，直接贴 124 (true)
            trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 500001L, "小王", "接 1"),
                    null, "Bearer emoji-secret", null);
            assertEquals(
                    List.of(new EmojiLikeReq(msgId, "124", true)),
                    oneBot.emojiActions(),
                    "新推送首次认领绝不能发冗余 set=false，必须直接贴 124"
            );

            // Step 2: 认领 -> 已送 -> 严格先撤 124 (false)，再贴 76 (true)（而非 9989）
            oneBot.clear();
            trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 500001L, "小王", "已送 1"),
                    null, "Bearer emoji-secret", null);
            assertEquals(
                    List.of(
                            new EmojiLikeReq(msgId, "124", false),
                            new EmojiLikeReq(msgId, "76", true)
                    ),
                    oneBot.emojiActions(),
                    "认领->已送必须先撤 124 再贴兜底后的原生表情 76"
            );

            // Step 3: 撤销已送回待认领 -> 仅撤 76 (false)
            oneBot.clear();
            trackerService.applyTaskAction(s.getId(), task.getId(), "undo_deliver", "管理员", null);
            assertEquals(
                    List.of(new EmojiLikeReq(msgId, "76", false)),
                    oneBot.emojiActions(),
                    "已送->待认领必须撤除 76 表态"
            );

            // Step 4: 贴新表情失败时自动轻重试 1 次（认领 -> 已送时第 1 次贴 76 返回 retcode=1200，重试 1 次成功）
            oneBot.clear();
            trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 500001L, "小王", "接 1"),
                    null, "Bearer emoji-secret", null);
            assertEquals(List.of(new EmojiLikeReq(msgId, "124", true)), oneBot.emojiActions());

            oneBot.clear();
            oneBot.failNextEmojiLike("76", true, 1);
            trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 500001L, "小王", "已送 1"),
                    null, "Bearer emoji-secret", null);
            assertEquals(
                    List.of(
                            new EmojiLikeReq(msgId, "124", false),
                            new EmojiLikeReq(msgId, "76", true),
                            new EmojiLikeReq(msgId, "76", true)
                    ),
                    oneBot.emojiActions(),
                    "首次贴 76 失败后必须自动轻重试 1 次"
            );

            // Step 5: 再次认领后「退 1」-> 精确撤除 124 (false)
            trackerService.applyTaskAction(s.getId(), task.getId(), "undo_deliver", "管理员", null);
            trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 500001L, "小王", "接 1"),
                    null, "Bearer emoji-secret", null);
            oneBot.clear();
            trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 500001L, "小王", "退 1"),
                    null, "Bearer emoji-secret", null);
            assertEquals(
                    List.of(new EmojiLikeReq(msgId, "124", false)),
                    oneBot.emojiActions(),
                    "退回任务必须撤除 124 表态"
            );

            // Step 6: 撤旧(124,false)成功但贴新(76,true)两次均失败 -> 缓存须清空为 ""，
            //         后续退回不发冗余 124,false，且重新认领(target=124)不会被旧缓存误跳过，必须真实发出 [124, true]！
            trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 500001L, "小王", "接 1"),
                    null, "Bearer emoji-secret", null);
            oneBot.clear();
            oneBot.failNextEmojiLike("76", true, 2);
            trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 500001L, "小王", "已送 1"),
                    null, "Bearer emoji-secret", null);
            assertEquals(
                    List.of(
                            new EmojiLikeReq(msgId, "124", false),
                            new EmojiLikeReq(msgId, "76", true),
                            new EmojiLikeReq(msgId, "76", true)
                    ),
                    oneBot.emojiActions(),
                    "撤 124 成功后连续两次贴 76 均失败应被完整记录"
            );

            // 退回为 pending：因缓存已正确清空为 ""，不应再发冗余的 124,false
            oneBot.clear();
            trackerService.applyTaskAction(s.getId(), task.getId(), "undo_deliver", "管理员", null);
            assertTrue(oneBot.emojiActions().isEmpty(),
                    "缓存已置空为无表态，退回 pending 时不应发冗余撤除请求: " + oneBot.emojiActions());

            // 重新认领(target=124)：绝不能被旧缓存 124 误跳过，必须真实发出 [124, true]
            oneBot.clear();
            trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(888888L, 500001L, "小王", "接 1"),
                    null, "Bearer emoji-secret", null);
            assertEquals(
                    List.of(new EmojiLikeReq(msgId, "124", true)),
                    oneBot.emojiActions(),
                    "撤旧成功且贴新两次失败后，重新认领必须真实补贴 124，绝不能被旧缓存误跳过"
            );
        }
    }

    // ==================== 5. 回放与实时双模式一致性 & 老会话缺失 replay_send_mode 兼容 ====================

    @Test
    void advanceReplaySkipsWhenSilentEmergencyStoppedOrNonReplayModeAndDefaultsToEnabledWhenMissing() throws Exception {
        try (FakeOneBotServer oneBot = new FakeOneBotServer()) {
            LiveTrackerDataset ds = buildParityDataset();

            // 5a. replay_send_mode = silent：不建任务、不推群
            LiveTrackerSession silentReplay = createSessionWithBot("replay", LiveTrackerRuleEngine.defaultFreshmen2026Rules(), Map.of(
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

            // 5b. emergency_stopped = true：拒绝推进、不建任务、不推群
            LiveTrackerSession stoppedReplay = createSessionWithBot("replay", LiveTrackerRuleEngine.defaultFreshmen2026Rules(), Map.of(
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
            assertTrue(oneBot.sentMessages().isEmpty());

            // 5c. 非 replay 会话调用 advanceReplay -> 直接跳过
            LiveTrackerSession liveSession = createSessionWithBot("live", LiveTrackerRuleEngine.defaultFreshmen2026Rules(), Map.of(
                    "onebot_enabled", true,
                    "onebot_http_url", oneBot.baseUrl()
            ));
            writeDatasetCache(liveSession.getId(), ds);

            Map<String, Object> rLive = trackerService.advanceReplay(liveSession.getId(), 600);
            assertEquals(true, rLive.get("ok"));
            assertEquals(true, rLive.get("skipped"));
            assertEquals("not_replay_mode", rLive.get("reason"));

            // 5d. 老会话 bot_config 缺失 replay_send_mode 字段 -> 运行时兜底默认开启测试群发送
            Map<String, Object> legacyBotCfg = new LinkedHashMap<>();
            legacyBotCfg.put("onebot_enabled", true);
            legacyBotCfg.put("onebot_http_url", oneBot.baseUrl());
            legacyBotCfg.put("default_group_id", "888888");
            legacyBotCfg.put("test_group_id", "999999");
            legacyBotCfg.put("backlog_remind_enabled", false);
            legacyBotCfg.put("overdue_remind_enabled", false);
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            LiveTrackerSession legacyReplay = sessionRepo.save(LiveTrackerSession.builder()
                    .title("__TEST_LEGACY_REPLAY__")
                    .sourceType("rollcall_slot")
                    .mode("replay")
                    .catchupMode("all")
                    .rulesConfig(LiveTrackerRuleEngine.defaultFreshmen2026Rules())
                    .botConfig(legacyBotCfg)
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
            createdSessionIds.add(legacyReplay.getId());
            writeDatasetCache(legacyReplay.getId(), ds);

            Map<String, Object> rLegacy = trackerService.advanceReplay(legacyReplay.getId(), 150);
            assertEquals(true, rLegacy.get("ok"));
            assertEquals(1, rLegacy.get("created"));
            assertEquals(1, oneBot.sentMessages().size());
            assertEquals(999999L, oneBot.sentMessages().get(0).groupId());
            assertTrue(oneBot.sentMessages().get(0).message().startsWith("【历史演练】"));
        }
    }

    @Test
    void advanceReplayMatchesLiveEnginePushesFirstBloodAndLollipopWithMentionsToTestGroup() throws Exception {
        try (FakeOneBotServer oneBot = new FakeOneBotServer()) {
            LiveTrackerSession s = createSessionWithBot("replay", LiveTrackerRuleEngine.defaultFreshmen2026Rules(), Map.of(
                    "onebot_enabled", true,
                    "onebot_http_url", oneBot.baseUrl(),
                    "onebot_webhook_secret", "replay-wh-secret",
                    "default_group_id", "888888",
                    "test_group_id", "999999",
                    "room_group_routes", List.of(Map.of("room_pattern", "242", "group_id", "888242")),
                    "backlog_remind_enabled", false,
                    "overdue_remind_enabled", false
            ));
            writeDatasetCache(s.getId(), buildParityDataset());

            // 测试群志愿者先发 "242" 绑定值守
            Map<String, Object> bindOut = trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(999999L, 400001L, "演练志愿者", "242"),
                    null, "Bearer replay-wh-secret", null);
            assertEquals(true, bindOut.get("handled"));
            assertEquals("bind_rooms", bindOut.get("action"));
            oneBot.clear();

            // Step 1: 游标推至 150s -> A 首 A（242 机房）推测试群 999999，带【历史演练】前缀并 @ 400001
            Map<String, Object> r150 = trackerService.advanceReplay(s.getId(), 150);
            assertEquals(true, r150.get("ok"));
            assertEquals(1, r150.get("created"));
            assertEquals(0, r150.get("cancelled"));
            assertEquals(1, oneBot.sentMessages().size());
            SentGroupMsg fbA = oneBot.sentMessages().get(0);
            assertEquals(999999L, fbA.groupId(), "回放模式必须发测试群 999999，绝不能命中正式群或分群路由");
            assertEquals(List.of("400001"), fbA.atQqs());
            assertTrue(fbA.message().startsWith("【历史演练】"), fbA.message());
            assertTrue(fbA.message().contains("首 A"), fbA.message());
            assertTrue(fbA.message().contains("「已送 1」"), fbA.message());
            assertTrue(fbA.message().contains("👌=配送中 · 👍=已送达"), fbA.message());

            // Step 2: 同游标重复调用 -> 严格幂等
            Map<String, Object> r150Again = trackerService.advanceReplay(s.getId(), 150);
            assertEquals(0, r150Again.get("created"));
            assertEquals(1, oneBot.sentMessages().size());

            // Step 3: 往回拖时间轴到 50s -> 不撤销已有任务
            Map<String, Object> rBack50 = trackerService.advanceReplay(s.getId(), 50);
            assertEquals(0, rBack50.get("created"));
            assertEquals(0, rBack50.get("cancelled"));
            assertEquals(1, oneBot.sentMessages().size());

            // Step 4: 推进到 500s -> B/C 首 A + 3 个棒棒糖全部推测试群（共 6 条推送）
            Map<String, Object> r500 = trackerService.advanceReplay(s.getId(), 500);
            assertEquals(5, r500.get("created"));
            assertEquals(6, oneBot.sentMessages().size(),
                    "回放模式与实时模式一致，默认 3 条首 A + 3 条棒棒糖均推往测试群");
            assertTrue(oneBot.sentMessages().stream().allMatch(m -> m.groupId() == 999999L && m.message().startsWith("【历史演练】")));
            assertEquals(3, oneBot.sentMessages().stream().filter(m -> m.message().contains("棒棒糖")).count());

            // Step 5: 测试群执行「待发」「接 1」「已送 1」验证表情表态 124 -> 76
            oneBot.clear();
            Map<String, Object> statusOut = trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(999999L, 400001L, "演练志愿者", "待发"),
                    null, "Bearer replay-wh-secret", null);
            assertEquals(true, statusOut.get("handled"));
            String statusAck = String.valueOf(statusOut.get("ack_message"));
            assertTrue(statusAck.contains("待认领棒棒糖/常规物资：共 3 单"), statusAck);
            assertTrue(statusAck.contains("待认领首 A 气球（3）"), statusAck);
            assertFalse(statusAck.contains("发「领」") || statusAck.contains("发『领』"), statusAck);

            trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(999999L, 400001L, "演练志愿者", "接 1"),
                    null, "Bearer replay-wh-secret", null);
            trackerService.handleOneBotWebhook(
                    s.getId(), buildOneBotGroupMsgJson(999999L, 400001L, "演练志愿者", "已送 1"),
                    null, "Bearer replay-wh-secret", null);

            LiveTrackerTask deliveredFb = taskRepo.findBySessionIdAndSeqNo(s.getId(), 1).orElseThrow();
            assertEquals("delivered", deliveredFb.getStatus());
            long msg1Id = Long.parseLong(deliveredFb.getBotMessageId());
            assertEquals(
                    List.of(
                            new EmojiLikeReq(msg1Id, "124", true),
                            new EmojiLikeReq(msg1Id, "124", false),
                            new EmojiLikeReq(msg1Id, "76", true)
                    ),
                    oneBot.emojiActions()
            );

            // Step 6: 拖回 0s 不产生伪重判异常
            oneBot.clear();
            Map<String, Object> rZero = trackerService.advanceReplay(s.getId(), 0);
            assertEquals(0, rZero.get("created"));
            assertEquals(0, rZero.get("cancelled"));
            assertTrue(oneBot.sentMessages().isEmpty());
            assertFalse(Boolean.TRUE.equals(taskRepo.findBySessionIdAndSeqNo(s.getId(), 1).orElseThrow().getRejudgeAnomaly()));
        }
    }

    // ==================== 6. 积压提醒（按机房 @）与在途超时提醒（@ claimedByQq） ====================

    @Test
    void checkRemindersParityAndMentionsBetweenLiveAndReplay() throws Exception {
        try (FakeOneBotServer oneBot = new FakeOneBotServer()) {
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

            // 1. 回放会话（初始 silent -> 静默；切换 test_group_throttled -> 测试群发提醒并精准 @）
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
            // 242 机房有 2 单积压，绑定志愿者 600001；141 机房无积压任务，绑定 600002（不应在积压提醒中被误 @）
            trackerService.upsertRoomVolunteers(replaySession.getId(), Map.of(
                    "room_key", "242", "volunteer_qq", "600001", "volunteer_name", "242值守员"));
            trackerService.upsertRoomVolunteers(replaySession.getId(), Map.of(
                    "room_key", "141", "volunteer_qq", "600002", "volunteer_name", "141值守员"));

            // silent 模式完全静默
            trackerService.checkReminders(replaySession.getId());
            assertTrue(oneBot.sentMessages().isEmpty());

            // 切回 test_group_throttled
            Map<String, Object> updatedCfg = new LinkedHashMap<>(replaySession.getBotConfig());
            updatedCfg.put("replay_send_mode", "test_group_throttled");
            replaySession.setBotConfig(updatedCfg);
            sessionRepo.save(replaySession);

            trackerService.checkReminders(replaySession.getId());
            assertEquals(2, oneBot.sentMessages().size());
            for (SentGroupMsg m : oneBot.sentMessages()) {
                assertEquals(999999L, m.groupId());
                assertTrue(m.message().startsWith("【历史演练】"), m.message());
            }

            SentGroupMsg replayBacklog = oneBot.sentMessages().stream()
                    .filter(m -> m.message().contains("待认领任务积压提醒"))
                    .findFirst().orElseThrow();
            assertEquals(List.of("600001"), replayBacklog.atQqs(), "积压提醒应按机房精准 @ 积压机房的志愿者");
            assertTrue(replayBacklog.message().contains("👌=配送中 · 👍=已送达"), replayBacklog.message());
            assertFalse(replayBacklog.message().contains("发「领」") || replayBacklog.message().contains("发『领』"), replayBacklog.message());

            SentGroupMsg replayOverdue = oneBot.sentMessages().stream()
                    .filter(m -> m.message().contains("配送进度确认"))
                    .findFirst().orElseThrow();
            assertEquals(List.of("500001"), replayOverdue.atQqs(), "在途超时提醒必须直接 @ 认领人 claimedByQq");
            assertTrue(replayOverdue.message().contains("「已送」"), replayOverdue.message());
            assertFalse(replayOverdue.message().contains("「完"), replayOverdue.message());

            // 冷却期拦截不重复刷屏
            trackerService.checkReminders(replaySession.getId());
            assertEquals(2, oneBot.sentMessages().size());

            // 2. 实时会话 -> 发往正式群 888888，不带【历史演练】前缀，同样精准 @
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
            trackerService.upsertRoomVolunteers(liveSession.getId(), Map.of(
                    "room_key", "242", "volunteer_qq", "600001", "volunteer_name", "242值守员"));

            trackerService.checkReminders(liveSession.getId());
            assertEquals(2, oneBot.sentMessages().size());
            for (SentGroupMsg m : oneBot.sentMessages()) {
                assertEquals(888888L, m.groupId());
                assertFalse(m.message().startsWith("【历史演练】"));
            }
            SentGroupMsg liveBacklog = oneBot.sentMessages().stream()
                    .filter(m -> m.message().contains("待认领任务积压提醒"))
                    .findFirst().orElseThrow();
            assertEquals(List.of("600001"), liveBacklog.atQqs());
            SentGroupMsg liveOverdue = oneBot.sentMessages().stream()
                    .filter(m -> m.message().contains("配送进度确认"))
                    .findFirst().orElseThrow();
            assertEquals(List.of("500001"), liveOverdue.atQqs());
        }
    }

    private void seedReminderTasks(Long sessionId, LocalDateTime now) {
        taskRepo.saveAll(List.of(
                LiveTrackerTask.builder()
                        .sessionId(sessionId).seqNo(1).dedupeKey("ms:seed:1")
                        .ruleId("rule-lollipop").ruleType("milestone").title("过题棒棒糖 · 第 3 题（C）")
                        .itemLabel("水果味棒棒糖 ×1").milestoneCount(3)
                        .teamId("t1").teamName("队一").roomName("242").seatNo(1).locationText("242 #001")
                        .triggerTimeSec(300).status("pending").rejudgeAnomaly(false).notified(true)
                        .createdAt(now.minusMinutes(6)).updatedAt(now.minusMinutes(6)).build(),
                LiveTrackerTask.builder()
                        .sessionId(sessionId).seqNo(2).dedupeKey("ms:seed:2")
                        .ruleId("rule-lollipop").ruleType("milestone").title("过题棒棒糖 · 第 3 题（C）")
                        .itemLabel("水果味棒棒糖 ×1").milestoneCount(3)
                        .teamId("t2").teamName("队二").roomName("242").seatNo(2).locationText("242 #002")
                        .triggerTimeSec(310).status("pending").rejudgeAnomaly(false).notified(true)
                        .createdAt(now.minusMinutes(5)).updatedAt(now.minusMinutes(5)).build(),
                LiveTrackerTask.builder()
                        .sessionId(sessionId).seqNo(3).dedupeKey("ms:seed:3")
                        .ruleId("rule-lollipop").ruleType("milestone").title("过题棒棒糖 · 第 3 题（C）")
                        .itemLabel("水果味棒棒糖 ×1").milestoneCount(3)
                        .teamId("t3").teamName("队三").roomName("141").seatNo(3).locationText("141 #003")
                        .triggerTimeSec(320).status("claimed").claimedBy("超时志愿者").claimedByQq("500001")
                        .claimedAt(now.minusMinutes(15)).rejudgeAnomaly(false).notified(true)
                        .createdAt(now.minusMinutes(18)).updatedAt(now.minusMinutes(15)).build()
        ));
    }

    // ==================== 7. 话术统一性 & 回放测试群硬隔离 ====================

    @Test
    void copyConsistencyAcrossTestNotificationAndInvalidCommand() throws Exception {
        try (FakeOneBotServer oneBot = new FakeOneBotServer()) {
            LiveTrackerSession s = createSessionWithBot("live", LiveTrackerRuleEngine.defaultFreshmen2026Rules(), Map.of(
                    "onebot_enabled", true,
                    "onebot_http_url", oneBot.baseUrl(),
                    "default_group_id", "888888",
                    "test_group_id", "999999"
            ));

            // 1. 测试消息默认文案：含「已送」「👍=已送达」与房号绑定指引，绝不含「完」/「领」/「✅=已送达」
            Map<String, Object> testOut = trackerService.sendTestNotification(s.getId(), Map.of("use_test_group", true));
            assertEquals(true, testOut.get("ok"));
            assertEquals(1, oneBot.sentMessages().size());
            String testMsg = oneBot.sentMessages().get(0).message();
            assertTrue(testMsg.contains("「已送」"), testMsg);
            assertTrue(testMsg.contains("「已送 编号」"), testMsg);
            assertTrue(testMsg.contains("👌=配送中 · 👍=已送达"), testMsg);
            assertTrue(testMsg.contains("242"), testMsg);
            assertFalse(testMsg.contains("「完"), testMsg);
            assertFalse(testMsg.contains("发「领」") || testMsg.contains("发『领』") || testMsg.contains("「领"), testMsg);
            assertFalse(testMsg.contains("✅=已送达"), testMsg);

            // 2. 模拟指令无法识别（包括已下线的「领」）时的报错提示
            for (String invalid : List.of("随便聊聊不是指令", "领", "领 242")) {
                ApiException ex = assertThrows(ApiException.class, () ->
                        trackerService.simulateInboundCommand(s.getId(), Map.of(
                                "message", invalid, "sender_name", "甲", "sender_qq", "600001"
                        )));
                assertTrue(ex.getMessage().contains("「已送」"), ex.getMessage());
                assertTrue(ex.getMessage().contains("「242」"), ex.getMessage());
                assertFalse(ex.getMessage().contains("「完"), ex.getMessage());
                assertFalse(ex.getMessage().contains("「领"), ex.getMessage());
            }
        }
    }

    @Test
    void replayAndTestModeNeverLeakToOrInterceptDefaultProductionGroup() throws Exception {
        try (FakeOneBotServer oneBot = new FakeOneBotServer()) {
            // 1. test_group_id 为空时：任何回放/测试操作绝不能回退发往正式群 888888
            LiveTrackerSession replayEmptyTestGroup = createSessionWithBot("replay", LiveTrackerRuleEngine.defaultFreshmen2026Rules(), Map.of(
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
            writeDatasetCache(replayEmptyTestGroup.getId(), buildParityDataset());

            Map<String, Object> testRes = trackerService.sendTestNotification(replayEmptyTestGroup.getId(), Map.of("use_test_group", true));
            assertEquals(false, testRes.get("ok"));

            Map<String, Object> advRes = trackerService.advanceReplay(replayEmptyTestGroup.getId(), 500);
            assertEquals(false, advRes.get("ok"));
            assertEquals("test_group_not_configured", advRes.get("reason"));

            Map<String, Object> pushRes = trackerService.pushReplaySample(replayEmptyTestGroup.getId(), Map.of(
                    "real_send", true, "push_to_group", true, "seq_no", 1,
                    "rule_type", "first_blood", "title", "首 A", "item_label", "气球",
                    "team_name", "甲队", "trigger_time_sec", 100
            ));
            assertEquals(false, pushRes.get("ok"));

            LocalDateTime old = LocalDateTime.now(ZoneOffset.UTC).minusMinutes(20);
            taskRepo.save(LiveTrackerTask.builder()
                    .sessionId(replayEmptyTestGroup.getId()).seqNo(1).dedupeKey("ms:leak:1")
                    .ruleId("rule-lollipop").ruleType("milestone").title("过题棒棒糖")
                    .itemLabel("水果味棒棒糖 ×1").milestoneCount(3)
                    .teamId("t1").teamName("队一").roomName("242").seatNo(1).locationText("242 #001")
                    .triggerTimeSec(100).status("pending")
                    .rejudgeAnomaly(false).notified(false).createdAt(old).updatedAt(old).build());
            trackerService.checkReminders(replayEmptyTestGroup.getId());

            // 2. 即使配置了 test_group_id=999999，回放会话也绝不能截获或响应正式群 888888 发来的任何指令（242/待发/值班/接 1）
            LiveTrackerSession replayWithTestGroup = createSessionWithBot("replay", LiveTrackerRuleEngine.defaultFreshmen2026Rules(), Map.of(
                    "onebot_enabled", true,
                    "onebot_http_url", oneBot.baseUrl(),
                    "onebot_webhook_secret", "leak-guard-secret-2",
                    "default_group_id", "888888",
                    "test_group_id", "999999",
                    "replay_send_mode", "test_group_throttled"
            ));
            taskRepo.save(LiveTrackerTask.builder()
                    .sessionId(replayWithTestGroup.getId()).seqNo(1).dedupeKey("fb:leak:1")
                    .ruleId("rule-first-blood").ruleType("first_blood").title("首 A")
                    .itemLabel("气球").teamId("t1").teamName("队一").roomName("242").seatNo(1).locationText("242 #001")
                    .triggerTimeSec(100).status("pending").rejudgeAnomaly(false).notified(true)
                    .createdAt(old).updatedAt(old).build());

            for (String prodCmd : List.of("242", "待发", "值班", "接 1")) {
                Map<String, Object> wh1 = trackerService.handleOneBotWebhook(
                        replayEmptyTestGroup.getId(),
                        buildOneBotGroupMsgJson(888888L, 700001L, "正式群志愿者", prodCmd),
                        null, "Bearer leak-guard-secret", null);
                assertEquals(false, wh1.get("handled"), "空测试群回放会话绝不能拦截正式群指令: " + prodCmd);

                Map<String, Object> wh2 = trackerService.handleOneBotWebhook(
                        replayWithTestGroup.getId(),
                        buildOneBotGroupMsgJson(888888L, 700001L, "正式群志愿者", prodCmd),
                        null, "Bearer leak-guard-secret-2", null);
                assertEquals(false, wh2.get("handled"), "已配测试群的回放会话同样绝不能拦截正式群指令: " + prodCmd);
            }
            assertTrue(roomVolunteerRepo.findBySessionIdOrderByRoomKeyAscUpdatedAtAsc(replayWithTestGroup.getId()).isEmpty(),
                    "正式群发 242 绝不能写入回放会话的志愿者绑定表");

            // 总断言：整个过程中发往正式群 888888（或任何群）的出站消息数必须严格为 0
            assertTrue(oneBot.sentMessages().isEmpty(),
                    "测试群隔离测试过程中绝不能向任何群泄漏消息，实际发出: " + oneBot.sentMessages());
        }
    }
}

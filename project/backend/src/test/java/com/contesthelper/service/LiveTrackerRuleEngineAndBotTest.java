package com.contesthelper.service;

import com.contesthelper.model.LiveTrackerPushLog;
import com.contesthelper.model.LiveTrackerSession;
import com.contesthelper.model.LiveTrackerTask;
import com.contesthelper.repository.LiveTrackerPushLogRepository;
import com.contesthelper.repository.LiveTrackerSessionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class LiveTrackerRuleEngineAndBotTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private LiveTrackerDataset sampleDataset() {
        List<LiveTrackerDataset.ProblemItem> problems = List.of(
                new LiveTrackerDataset.ProblemItem("pA", "A", "标签栏", "#f59e0b"),
                new LiveTrackerDataset.ProblemItem("pB", "B", "彩带", "#3b82f6"),
                new LiveTrackerDataset.ProblemItem("pC", "C", "期末复习", "#10b981"),
                new LiveTrackerDataset.ProblemItem("pD", "D", "左门右门", "#ef4444")
        );
        List<LiveTrackerDataset.TeamItem> teams = List.of(
                new LiveTrackerDataset.TeamItem("t1", "打星大神", "star01", "东华大学", "打星组", true, false,
                        1L, "141", 10L, 1, 0, 0, "141 #001"),
                new LiveTrackerDataset.TeamItem("t2", "正式萌新", "fresh01", "东华大学", "东华本校", false, false,
                        1L, "141", 11L, 12, 1, 0, "141 #012"),
                new LiveTrackerDataset.TeamItem("t3", "外校选手", "guest01", "复旦大学", "外校组", false, false,
                        2L, "242", 20L, 5, 0, 1, "242 #005"),
                new LiveTrackerDataset.TeamItem("t4", "隐藏测试队", "tester", "System", "System", false, true,
                        null, null, null, null, null, null, "")
        );
        List<LiveTrackerDataset.SubmissionItem> subs = List.of(
                // 隐藏队不应触发任何任务
                new LiveTrackerDataset.SubmissionItem("1", "t4", "pA", 10, "AC", true, false),
                // 打星队最早 A 了 A 题
                new LiveTrackerDataset.SubmissionItem("2", "t1", "pA", 120, "AC", true, false),
                // 正式队 t2 随后 A 了 A 题（重复交 A 不应重复计数）
                new LiveTrackerDataset.SubmissionItem("3", "t2", "pA", 180, "AC", true, false),
                new LiveTrackerDataset.SubmissionItem("4", "t2", "pA", 200, "AC", true, false),
                // 正式队 t2 又 A 了 B 题、C 题（第 3 题触发棒棒糖）
                new LiveTrackerDataset.SubmissionItem("5", "t2", "pB", 300, "AC", true, false),
                new LiveTrackerDataset.SubmissionItem("6", "t2", "pC", 450, "AC", true, false),
                // 外校队 t3 同秒 A 了 B 题（submission_id 7 > 5，故 t2 为 B 首 A）
                new LiveTrackerDataset.SubmissionItem("7", "t3", "pB", 300, "AC", true, false),
                // WA 不计
                new LiveTrackerDataset.SubmissionItem("8", "t3", "pD", 400, "WA", false, true)
        );
        return new LiveTrackerDataset("2026萌新赛", "contest", 14400, 20, null, false, 600, null,
                problems, teams, subs, List.of());
    }

    private static Map<String, Object> groupEvent(String message) {
        return Map.of(
                "post_type", "message",
                "message_type", "group",
                "group_id", 123456L,
                "user_id", 100001L,
                "sender", Map.of("nickname", "志愿者甲"),
                "message", message
        );
    }

    @Test
    void defaultFreshmenPresetIncludesStarredForFirstBloodAndMilestones() {
        List<Map<String, Object>> rules = LiveTrackerRuleEngine.defaultFreshmen2026Rules();
        List<LiveTrackerRuleEngine.DesiredTask> desired = LiveTrackerRuleEngine.evaluate(sampleDataset(), rules, null);

        // 首 A：pA -> t1（打星队包含！），pB -> t2（同秒 id=5 < id=7），pC -> t2；棒棒糖：t2 第 3 题（pC）
        long fbCount = desired.stream().filter(d -> "first_blood".equals(d.ruleType())).count();
        long msCount = desired.stream().filter(d -> "milestone".equals(d.ruleType())).count();
        assertEquals(3, fbCount);
        assertEquals(1, msCount);

        LiveTrackerRuleEngine.DesiredTask fbA = desired.stream()
                .filter(d -> "first_blood".equals(d.ruleType()) && "pA".equals(d.problemId()))
                .findFirst().orElseThrow();
        assertEquals("t1", fbA.teamId());
        assertTrue(fbA.teamStarred());
        assertTrue(fbA.notifyEnabled());

        LiveTrackerRuleEngine.DesiredTask fbB = desired.stream()
                .filter(d -> "first_blood".equals(d.ruleType()) && "pB".equals(d.problemId()))
                .findFirst().orElseThrow();
        assertEquals("t2", fbB.teamId());

        LiveTrackerRuleEngine.DesiredTask ms3 = desired.stream()
                .filter(d -> "milestone".equals(d.ruleType()))
                .findFirst().orElseThrow();
        assertEquals("t2", ms3.teamId());
        assertEquals(3, ms3.milestoneCount());
        assertEquals("pC", ms3.problemId());
        assertTrue(ms3.notifyEnabled(), "默认棒棒糖任务应开启主动推送");
    }

    @Test
    void defaultFreshmenPresetAndBotConfigEnableActivePushReplayTestSendAndNativeEmojis() {
        List<Map<String, Object>> rules = LiveTrackerRuleEngine.defaultFreshmen2026Rules();
        Map<String, Object> fb = rules.stream().filter(r -> "first_blood".equals(r.get("type"))).findFirst().orElseThrow();
        Map<String, Object> ms = rules.stream().filter(r -> "milestone".equals(r.get("type"))).findFirst().orElseThrow();
        Map<String, Object> pb = rules.stream().filter(r -> "problem_balloon".equals(r.get("type"))).findFirst().orElseThrow();

        assertEquals(Boolean.TRUE, fb.get("notify_enabled"));
        assertEquals(Boolean.TRUE, ms.get("notify_enabled"));
        assertEquals(Boolean.FALSE, pb.get("enabled"));
        assertEquals(Boolean.FALSE, pb.get("notify_enabled"));

        Map<String, Object> botCfg = LiveTrackerRuleEngine.defaultBotConfig();
        assertEquals("test_group_throttled", botCfg.get("replay_send_mode"));
        assertEquals("124", botCfg.get("emoji_claimed_id"));
        assertEquals("76", botCfg.get("emoji_delivered_id"));
    }

    @Test
    void groupScopedFirstBloodAndStarredExclusionWork() {
        List<Map<String, Object>> rules = LiveTrackerRuleEngine.defaultFreshmen2026Rules();
        rules.get(0).put("first_blood_scope", "group");
        rules.get(0).put("include_starred", false);

        List<LiveTrackerRuleEngine.DesiredTask> desired = LiveTrackerRuleEngine.evaluate(sampleDataset(), rules, null);
        List<LiveTrackerRuleEngine.DesiredTask> fbs = desired.stream()
                .filter(d -> "first_blood".equals(d.ruleType()))
                .toList();

        // 排除打星组后：东华本校组(pA/pB/pC -> t2)，外校组(pB -> t3)，共 4 条
        assertEquals(4, fbs.size());
        assertTrue(fbs.stream().noneMatch(d -> "t1".equals(d.teamId())));
        assertTrue(fbs.stream().anyMatch(d -> "t3".equals(d.teamId()) && "pB".equals(d.problemId())));
    }

    @Test
    void timelineMaxTimeSecFiltersFutureEvents() {
        List<Map<String, Object>> rules = LiveTrackerRuleEngine.defaultFreshmen2026Rules();
        // t=250 时只有 t1 过了 pA，t2 只过了 pA，还没到 300s 的 B 首 A 和 450s 的棒棒糖
        List<LiveTrackerRuleEngine.DesiredTask> at250 = LiveTrackerRuleEngine.evaluate(sampleDataset(), rules, 250);
        assertEquals(1, at250.size());
        assertEquals("first_blood", at250.get(0).ruleType());
        assertEquals("pA", at250.get(0).problemId());
    }

    @Test
    void shouldAutoPushTaskRespectsNotifyEnabledAcrossAllRuleTypes() {
        assertTrue(LiveTrackerService.shouldAutoPushTask("first_blood", true));
        assertFalse(LiveTrackerService.shouldAutoPushTask("first_blood", false));
        assertTrue(LiveTrackerService.shouldAutoPushTask("milestone", true));
        assertFalse(LiveTrackerService.shouldAutoPushTask("milestone", false));
        assertTrue(LiveTrackerService.shouldAutoPushTask("problem_balloon", true));
        assertFalse(LiveTrackerService.shouldAutoPushTask("problem_balloon", false));
    }

    @Test
    void resolveDeliveredEmojiIdFallsBackFromLegacy9989AndBlankToNative76() {
        assertEquals("76", LiveTrackerService.resolveDeliveredEmojiId(null));
        assertEquals("76", LiveTrackerService.resolveDeliveredEmojiId(Map.of()));
        assertEquals("76", LiveTrackerService.resolveDeliveredEmojiId(Map.of("emoji_delivered_id", "")));
        assertEquals("76", LiveTrackerService.resolveDeliveredEmojiId(Map.of("emoji_delivered_id", "   ")));
        assertEquals("76", LiveTrackerService.resolveDeliveredEmojiId(Map.of("emoji_delivered_id", "9989")));
        assertEquals("76", LiveTrackerService.resolveDeliveredEmojiId(Map.of("emoji_delivered_id", "76")));
        assertEquals("66", LiveTrackerService.resolveDeliveredEmojiId(Map.of("emoji_delivered_id", "66")));
    }

    @Test
    void oneBotCommandParsingAndSecretVerification() {
        LiveTrackerBotService bot = new LiveTrackerBotService(null, MAPPER);

        // 1. CQ 码引用回复 + 无编号短语（接 / 已送 / 退）
        Map<String, Object> replyEv = Map.of(
                "post_type", "message",
                "message_type", "group",
                "group_id", 123456L,
                "user_id", 8888L,
                "sender", Map.of("card", "志愿者小李", "nickname", "小李"),
                "message", "[CQ:reply,id=90001] 已送"
        );
        LiveTrackerBotService.ParsedCommand cmd1 = bot.parseOneBotEvent(replyEv);
        assertNotNull(cmd1);
        assertEquals("deliver", cmd1.action());
        assertEquals("90001", cmd1.replyMessageId());
        assertNull(cmd1.seqNo());
        assertEquals("志愿者小李", cmd1.senderName());

        LiveTrackerBotService.ParsedCommand replyClaim = bot.parseOneBotEvent(groupEvent("[CQ:reply,id=90002] 接"));
        assertNotNull(replyClaim);
        assertEquals("claim", replyClaim.action());
        assertEquals("90002", replyClaim.replyMessageId());

        LiveTrackerBotService.ParsedCommand replyUnclaim = bot.parseOneBotEvent(groupEvent("[CQ:reply,id=90003] 退"));
        assertNotNull(replyUnclaim);
        assertEquals("unclaim", replyUnclaim.action());
        assertEquals("90003", replyUnclaim.replyMessageId());

        // 2. 数组段格式短指令
        Map<String, Object> arrEv = Map.of(
                "post_type", "message",
                "message_type", "group",
                "group_id", 123456L,
                "user_id", 7777L,
                "sender", Map.of("nickname", "张三"),
                "message", List.of(Map.of("type", "text", "data", Map.of("text", "接 #12")))
        );
        LiveTrackerBotService.ParsedCommand cmd2 = bot.parseOneBotEvent(arrEv);
        assertNotNull(cmd2);
        assertEquals("claim", cmd2.action());
        assertEquals(12, cmd2.seqNo());

        // 3. 倒装指令 & 退回指令
        LiveTrackerBotService.ParsedCommand cmd3 = bot.parseOneBotEvent(groupEvent("12 退回"));
        assertNotNull(cmd3);
        assertEquals("unclaim", cmd3.action());
        assertEquals(12, cmd3.seqNo());

        // 4. HMAC-SHA1 验签与 Bearer 校验
        byte[] raw = "{\"post_type\":\"message\"}".getBytes(StandardCharsets.UTF_8);
        String sig = "sha1=" + LiveTrackerBotService.hmacSha1Hex("my-secret", raw);
        assertTrue(bot.verifyWebhookSecret("my-secret", raw, sig, null, null));
        assertTrue(bot.verifyWebhookSecret("my-secret", raw, null, "Bearer my-secret", null));
        assertFalse(bot.verifyWebhookSecret("my-secret", raw, "sha1=deadbeef", null, null));
        assertFalse(bot.verifyWebhookSecret("", raw, sig, "Bearer my-secret", "my-secret"));

        // 5. 机房分群路由与位置正则兜底
        Map<String, Object> botCfg = new LinkedHashMap<>();
        botCfg.put("default_group_id", "10000");
        botCfg.put("test_group_id", "99999");
        botCfg.put("room_group_routes", List.of(
                Map.of("room_pattern", "141", "group_id", "10141"),
                Map.of("room_pattern", "242", "group_id", "10242")
        ));
        assertEquals("10141", bot.resolveTargetGroupId(botCfg, "1号学院楼 141", "1号学院楼 141 #012", false));
        assertEquals("10000", bot.resolveTargetGroupId(botCfg, "1号学院楼 358", "1号学院楼 358 #005", false));
        assertEquals("99999", bot.resolveTargetGroupId(botCfg, "1号学院楼 141", "1号学院楼 141 #012", true));

        LiveTrackerService.ExtractedLocation loc = LiveTrackerService.extractFallbackLocation(
                "", "2026JinMa-141-009", "张三", "(\\d{3})[-#_\\s]+(\\d{1,3})");
        assertEquals("141", loc.roomName());
        assertEquals(9, loc.seatNo());
        assertEquals("141 #009", loc.locationText());

        // 6. 全局快捷指令保持有效：已送 / 完 / 退 / 待发
        LiveTrackerBotService.ParsedCommand deliverAll = bot.parseOneBotEvent(groupEvent("完"));
        assertNotNull(deliverAll);
        assertEquals("deliver_all", deliverAll.action());

        LiveTrackerBotService.ParsedCommand deliverOne = bot.parseOneBotEvent(groupEvent("完 18"));
        assertNotNull(deliverOne);
        assertEquals("deliver", deliverOne.action());
        assertEquals(18, deliverOne.seqNo());

        LiveTrackerBotService.ParsedCommand unclaimAll = bot.parseOneBotEvent(groupEvent("退"));
        assertNotNull(unclaimAll);
        assertEquals("unclaim_all", unclaimAll.action());

        LiveTrackerBotService.ParsedCommand statusCmd = bot.parseOneBotEvent(groupEvent("待发"));
        assertNotNull(statusCmd);
        assertEquals("status", statusCmd.action());
    }

    @Test
    void parseRoomVolunteerCommandsPositiveAndNegativeBoundaries() {
        LiveTrackerBotService bot = new LiveTrackerBotService(null, MAPPER);

        // 1. 纯房号直发（单房 / 带后缀 / 多房空格或顿号 / 带楼栋名）
        Map<String, List<String>> bindCases = new LinkedHashMap<>();
        bindCases.put("242", List.of("242"));
        bindCases.put("242房", List.of("242"));
        bindCases.put("242号机房", List.of("242"));
        bindCases.put("141 142", List.of("141", "142"));
        bindCases.put("141、142", List.of("141", "142"));
        bindCases.put("141,142", List.of("141", "142"));
        bindCases.put("1号学院楼 242", List.of("1号学院楼 242"));
        bindCases.put("1号学院楼 242房", List.of("1号学院楼 242"));
        bindCases.put("141房 142", List.of("141", "142"));
        // 2. 显式指令绑定
        bindCases.put("我在 242", List.of("242"));
        bindCases.put("我在242", List.of("242"));
        bindCases.put("我在 A242", List.of("A242"));
        bindCases.put("绑定 242", List.of("242"));
        bindCases.put("绑定 1号学院楼 242", List.of("1号学院楼 242"));
        bindCases.put("值守 242", List.of("242"));
        bindCases.put("房间 242", List.of("242"));
        bindCases.put("机房 242", List.of("242"));
        bindCases.put("绑定 141 142", List.of("141", "142"));
        bindCases.put("绑定 141、142", List.of("141", "142"));
        bindCases.put("我在 1号学院楼 242", List.of("1号学院楼 242"));
        bindCases.put("负责 141和142", List.of("141", "142"));

        for (Map.Entry<String, List<String>> e : bindCases.entrySet()) {
            LiveTrackerBotService.ParsedCommand cmd = bot.parseOneBotEvent(groupEvent(e.getKey()));
            assertNotNull(cmd, "应识别为绑定指令: " + e.getKey());
            assertEquals("bind_rooms", cmd.action(), "动作应为 bind_rooms: " + e.getKey());
            assertEquals(e.getValue(), cmd.roomTokens(), "解析机房列表不匹配: " + e.getKey());
        }

        // 3. 解绑指令（全部解绑 + 按机房局部解绑）
        for (String text : List.of("解绑", "取消绑定", "退出值守", "下班", "取消值守")) {
            LiveTrackerBotService.ParsedCommand cmd = bot.parseOneBotEvent(groupEvent(text));
            assertNotNull(cmd, "应识别为全量解绑: " + text);
            assertEquals("unbind_rooms", cmd.action(), text);
            assertTrue(cmd.roomTokens().isEmpty(), "无参解绑 roomTokens 应为空: " + text);
        }
        Map<String, List<String>> partialUnbindCases = new LinkedHashMap<>();
        partialUnbindCases.put("解绑 242", List.of("242"));
        partialUnbindCases.put("解绑242", List.of("242"));
        partialUnbindCases.put("解绑 141 142", List.of("141", "142"));
        partialUnbindCases.put("取消绑定 1号学院楼 242", List.of("1号学院楼 242"));
        for (Map.Entry<String, List<String>> e : partialUnbindCases.entrySet()) {
            LiveTrackerBotService.ParsedCommand cmd = bot.parseOneBotEvent(groupEvent(e.getKey()));
            assertNotNull(cmd, "应识别为局部解绑: " + e.getKey());
            assertEquals("unbind_rooms", cmd.action(), e.getKey());
            assertEquals(e.getValue(), cmd.roomTokens(), e.getKey());
        }

        // 4. 值班表查询指令
        for (String text : List.of("值班", "值班表", "房间", "值守", "值守表", "机房", "绑定表", "谁在", "duty")) {
            LiveTrackerBotService.ParsedCommand cmd = bot.parseOneBotEvent(groupEvent(text));
            assertNotNull(cmd, "应识别为值班表查询: " + text);
            assertEquals("duty_list", cmd.action(), text);
        }

        // 5. 严格负例：1~2 位纯数字、已下线的「领」单指令、日常闲聊（含带前缀+楼栋词/房号词的闲聊）均绝不能误触发！
        List<String> negatives = List.of(
                "1", "12", "99", "1 2", "12 34", "绑定 12", "我在 9",
                "领", "领单", "领 242", "领242", "领 242机房 5", "领 3",
                "我在吃饭", "下班了", "房间里好热", "领导好", "ok", "收到", "好的", "我在路上", "解绑 12",
                "我在机房门口", "我在考场外", "我在242门口等外卖", "负责考场卫生"
        );
        for (String text : negatives) {
            LiveTrackerBotService.ParsedCommand cmd = bot.parseOneBotEvent(groupEvent(text));
            assertNull(cmd, "负例绝不应被解析为任何指令: 「" + text + "」，实际解析: " + cmd);
        }
    }

    @Test
    void roomNumberExtractionNormalizationAndBidirectionalMatchingBoundaries() {
        // 1. 提取 3~4 位核心房号：截断 # 后座位号，不误提 012，不把 1141 截成 141
        assertEquals("141", LiveTrackerBotService.extractRoomNumber("1号学院楼 141 #012"));
        assertEquals("242", LiveTrackerBotService.extractRoomNumber("1号学院楼 242"));
        assertEquals("242", LiveTrackerBotService.extractRoomNumber("242 #005"));
        assertEquals("1141", LiveTrackerBotService.extractRoomNumber("1号学院楼 1141 #012"));
        assertEquals("1141", LiveTrackerBotService.extractRoomNumber("1141"));
        assertNull(LiveTrackerBotService.extractRoomNumber("未分配座位"));
        assertNull(LiveTrackerBotService.extractRoomNumber("12"));

        // 2. 双向规范匹配：242 <-> 1号学院楼 242，141 绝不误匹配 1141
        assertTrue(LiveTrackerBotService.roomKeysMatch("242", "1号学院楼 242"));
        assertTrue(LiveTrackerBotService.roomKeysMatch("1号学院楼 242", "242"));
        assertTrue(LiveTrackerBotService.roomKeysMatch("242房", "1号学院楼 242 #012"));
        assertTrue(LiveTrackerBotService.roomKeysMatch("141", "1号学院楼 141 #012"));

        assertFalse(LiveTrackerBotService.roomKeysMatch("141", "1141"));
        assertFalse(LiveTrackerBotService.roomKeysMatch("141", "1号学院楼 1141"));
        assertFalse(LiveTrackerBotService.roomKeysMatch("1141", "1号学院楼 141"));
        assertFalse(LiveTrackerBotService.roomKeysMatch("141", "242"));
        assertFalse(LiveTrackerBotService.roomKeysMatch("141", "未分配机房"));
        assertFalse(LiveTrackerBotService.roomKeysMatch("未分配座位", "未分配座位"));

        // 3. 结合会话已知机房规范化（优先精确匹配，其次核心房号边界匹配，未导入座位表保留原 token）
        List<String> knownRooms = List.of("1号学院楼 1141", "1号学院楼 141", "1号学院楼 242");
        assertEquals("1号学院楼 242", LiveTrackerBotService.normalizeRoomKeyForSession("242", knownRooms));
        assertEquals("1号学院楼 141", LiveTrackerBotService.normalizeRoomKeyForSession("141", knownRooms));
        assertEquals("1号学院楼 1141", LiveTrackerBotService.normalizeRoomKeyForSession("1141", knownRooms));
        assertEquals("141", LiveTrackerBotService.normalizeRoomKeyForSession("141", List.of("1号学院楼 1141")));
        assertEquals("242", LiveTrackerBotService.normalizeRoomKeyForSession("242房", List.of()));
    }

    @Test
    @SuppressWarnings("unchecked")
    void sendOneBotGroupMessageBuildsStandardAtSegmentsFiltersInvalidQqsAndLogsMentions() throws Exception {
        List<Map<String, Object>> capturedPayloads = Collections.synchronizedList(new ArrayList<>());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/send_group_msg", exchange -> {
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            capturedPayloads.add(MAPPER.readValue(raw, Map.class));
            byte[] resp = "{\"status\":\"ok\",\"retcode\":0,\"data\":{\"message_id\":77701}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (var os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();
        try {
            LiveTrackerPushLogRepository mockLogs = mock(LiveTrackerPushLogRepository.class);
            when(mockLogs.save(any())).thenAnswer(inv -> inv.getArgument(0));
            LiveTrackerBotService bot = new LiveTrackerBotService(mockLogs, MAPPER);

            Map<String, Object> cfg = Map.of(
                    "onebot_http_url", "http://127.0.0.1:" + server.getAddress().getPort(),
                    "onebot_access_token", ""
            );

            // 1. 合法 QQ 去重保序 + 非法非数字/过短 QQ 严格过滤
            List<String> sanitized = LiveTrackerBotService.sanitizeMentionQqs(
                    Arrays.asList("100001", "not_a_qq", "1234", "100002", "100001", "  ", null, "100002 "));
            assertEquals(List.of("100001", "100002"), sanitized);

            LiveTrackerBotService.PushOutcome out1 = bot.sendOneBotGroupMessage(
                    1L, cfg, null, "new_task", "999999", "任务正文内容",
                    List.of("100001", "abc", "123", "100002", "100001"),
                    List.of("志愿者甲", "志愿者乙"));
            assertTrue(out1.ok());
            assertEquals("77701", out1.remoteMessageId());

            Map<String, Object> payload1 = capturedPayloads.get(0);
            assertEquals(999999L, ((Number) payload1.get("group_id")).longValue());
            assertInstanceOf(List.class, payload1.get("message"), "存在合法 QQ 时必须使用 OneBot v11 消息段数组");
            List<Map<String, Object>> segments = (List<Map<String, Object>>) payload1.get("message");
            assertEquals(5, segments.size());
            assertEquals("at", segments.get(0).get("type"));
            assertEquals(Map.of("qq", "100001"), segments.get(0).get("data"));
            assertEquals("text", segments.get(1).get("type"));
            assertEquals(Map.of("text", " "), segments.get(1).get("data"));
            assertEquals("at", segments.get(2).get("type"));
            assertEquals(Map.of("qq", "100002"), segments.get(2).get("data"));
            assertEquals("text", segments.get(3).get("type"));
            assertEquals(Map.of("text", "\n"), segments.get(3).get("data"));
            assertEquals("text", segments.get(4).get("type"));
            assertEquals(Map.of("text", "任务正文内容"), segments.get(4).get("data"));

            // 2. 全部是非法 QQ 时退化为纯文本字符串，不发送任何 at 消息段
            LiveTrackerBotService.PushOutcome out2 = bot.sendOneBotGroupMessage(
                    1L, cfg, null, "new_task", "999999", "无合法QQ正文",
                    List.of("bad_qq", "999"), List.of());
            assertTrue(out2.ok());
            Map<String, Object> payload2 = capturedPayloads.get(1);
            assertEquals("无合法QQ正文", payload2.get("message"));

            // 3. message == null 且带 mentionQqs 时防 NPE（正常发送空正文 text 段）
            LiveTrackerBotService.PushOutcome out3 = assertDoesNotThrow(() -> bot.sendOneBotGroupMessage(
                    1L, cfg, null, "new_task", "999999", null,
                    List.of("100001"), List.of("志愿者甲")));
            assertTrue(out3.ok());
            Map<String, Object> payload3 = capturedPayloads.get(2);
            assertInstanceOf(List.class, payload3.get("message"));
            List<Map<String, Object>> segs3 = (List<Map<String, Object>>) payload3.get("message");
            assertEquals(3, segs3.size());
            assertEquals(Map.of("qq", "100001"), segs3.get(0).get("data"));
            assertEquals(Map.of("text", "\n"), segs3.get(1).get("data"));
            assertEquals(Map.of("text", ""), segs3.get(2).get("data"));

            // 4. 验证 push_logs 记录了可读 @ 信息与 [AT:...]
            ArgumentCaptor<LiveTrackerPushLog> logCaptor = ArgumentCaptor.forClass(LiveTrackerPushLog.class);
            verify(mockLogs, times(3)).save(logCaptor.capture());
            String loggedMsg1 = logCaptor.getAllValues().get(0).getMessage();
            assertTrue(loggedMsg1.contains("@志愿者甲 @志愿者乙"), loggedMsg1);
            assertTrue(loggedMsg1.contains("[AT:100001,100002]"), loggedMsg1);
            assertTrue(loggedMsg1.contains("任务正文内容"), loggedMsg1);
            assertEquals("无合法QQ正文", logCaptor.getAllValues().get(1).getMessage());
            assertTrue(logCaptor.getAllValues().get(2).getMessage().contains("[AT:100001]"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void setMessageEmojiLikeSendsExactNapCatPayloadAndHandlesNegativeMessageId() throws Exception {
        List<String> capturedBodies = Collections.synchronizedList(new ArrayList<>());
        List<String> capturedAuth = Collections.synchronizedList(new ArrayList<>());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/set_msg_emoji_like", exchange -> {
            capturedAuth.add(exchange.getRequestHeaders().getFirst("Authorization"));
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            capturedBodies.add(body);
            byte[] resp = "{\"status\":\"ok\",\"retcode\":0,\"data\":{}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (var os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            LiveTrackerBotService bot = new LiveTrackerBotService(null, MAPPER);
            Map<String, Object> cfg = new LinkedHashMap<>();
            cfg.put("onebot_enabled", true);
            cfg.put("emoji_react_enabled", true);
            cfg.put("onebot_http_url", "http://127.0.0.1:" + port);
            cfg.put("onebot_access_token", "tok123");

            assertTrue(bot.setMessageEmojiLike(cfg, "-1430394283", "124", true));
            assertTrue(bot.setMessageEmojiLike(cfg, "-1430394283", "124", false));
            assertTrue(bot.setMessageEmojiLike(cfg, "-1430394283", "76", true));

            assertEquals(3, capturedBodies.size());
            assertEquals("Bearer tok123", capturedAuth.get(0));
            assertTrue(capturedBodies.get(0).contains("\"message_id\":-1430394283"));
            assertTrue(capturedBodies.get(0).contains("\"emoji_id\":\"124\""));
            assertTrue(capturedBodies.get(0).contains("\"set\":true"));
            assertTrue(capturedBodies.get(1).contains("\"set\":false"));
            assertTrue(capturedBodies.get(2).contains("\"emoji_id\":\"76\""));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void formattedMessagesUseYiSongAndThumbsUpLegendWithoutLegacyWanOrPullCopy() {
        LiveTrackerBotService bot = new LiveTrackerBotService(null, MAPPER);

        LiveTrackerTask fbTask = LiveTrackerTask.builder()
                .seqNo(7)
                .ruleType("first_blood")
                .title("首 A 气球 · A 题")
                .itemLabel("16寸金色字母气球 A")
                .problemLabel("A")
                .teamName("正式萌新")
                .teamOrg("东华大学")
                .teamGroup("东华本校")
                .teamStarred(false)
                .roomName("242")
                .seatNo(12)
                .locationText("242 #012")
                .triggerTimeSec(325)
                .build();

        LiveTrackerTask msTask = LiveTrackerTask.builder()
                .seqNo(8)
                .ruleType("milestone")
                .title("过题棒棒糖 · 第 3 题（C）")
                .itemLabel("水果味棒棒糖 ×1")
                .problemLabel("C")
                .milestoneCount(3)
                .teamName("外校选手")
                .roomName("242")
                .seatNo(18)
                .locationText("242 #018")
                .triggerTimeSec(600)
                .build();

        // 1. 有值守志愿者的新任务消息：展示值守人，不显示无人绑定轻提示，图例含 👍=已送达
        String boundTaskMsg = bot.formatNewTaskMessage(fbTask, List.of("志愿者甲", "志愿者乙"));
        assertTrue(boundTaskMsg.contains("值守：志愿者甲、志愿者乙"), boundTaskMsg);
        assertTrue(boundTaskMsg.contains("「接 7」"), boundTaskMsg);
        assertTrue(boundTaskMsg.contains("「已送 7」"), boundTaskMsg);
        assertTrue(boundTaskMsg.contains("「接」「已送」"), boundTaskMsg);
        assertTrue(boundTaskMsg.contains("👌=配送中 · 👍=已送达"), boundTaskMsg);
        assertFalse(boundTaskMsg.contains("⚠️ 该机房暂无绑定志愿者"), boundTaskMsg);

        // 2. 无人绑定机房的新任务消息：底部带轻提示
        String unboundTaskMsg = bot.formatNewTaskMessage(msTask, List.of());
        assertFalse(unboundTaskMsg.contains("值守："), unboundTaskMsg);
        assertTrue(unboundTaskMsg.contains("⚠️ 该机房暂无绑定志愿者"), unboundTaskMsg);
        assertTrue(unboundTaskMsg.contains("👌=配送中 · 👍=已送达"), unboundTaskMsg);

        Map<String, List<LiveTrackerTask>> pendingByRoom = new LinkedHashMap<>();
        pendingByRoom.put("242", List.of(msTask));
        String statusMsg = bot.formatQueueStatusMessage(pendingByRoom, List.of(fbTask), 2);
        assertTrue(statusMsg.contains("送完发「已送」全核销"), statusMsg);

        String backlogMsg = bot.formatBacklogRemindMessage(pendingByRoom, Map.of("242", 5L), Map.of("242", List.of("志愿者甲")));
        assertTrue(backlogMsg.contains("送完发「已送」核销"), backlogMsg);
        assertTrue(backlogMsg.contains("👌=配送中 · 👍=已送达"), backlogMsg);
        assertTrue(backlogMsg.contains("值守：志愿者甲"), backlogMsg);

        String overdueMsg = bot.formatOverdueRemindMessage("小张", List.of(msTask), 10);
        assertTrue(overdueMsg.contains("请发「已送」核销"), overdueMsg);

        String deliverAllMsg = bot.formatDeliverAllMessage("小张", List.of(msTask));
        String unclaimAllMsg = bot.formatUnclaimAllMessage("小张", List.of(msTask));
        String bindMsg = bot.formatBindRoomsMessage("小张", List.of("1号学院楼 242"));
        String dutyMsg = bot.formatDutyListMessage(Map.of("1号学院楼 242", List.of("小张")));

        // 全链路防回退：绝不含旧「完」提示、绝不含发「领」/发『领』残留、绝不含 ✅=已送达
        for (String msg : List.of(boundTaskMsg, unboundTaskMsg, statusMsg, backlogMsg, overdueMsg,
                deliverAllMsg, unclaimAllMsg, bindMsg, dutyMsg)) {
            assertFalse(msg.contains("「完"), "不应再提示「完」: " + msg);
            assertFalse(msg.contains("发「领」") || msg.contains("发『领』") || msg.contains("「领"),
                    "不应残留「领」单引导文案: " + msg);
            assertFalse(msg.contains("✅=已送达"), "表态图例不应残留 ✅=已送达: " + msg);
        }
    }

    @Test
    void parseOneBotEventAcceptsBothYiSongAndWanAliases() {
        LiveTrackerBotService bot = new LiveTrackerBotService(null, MAPPER);

        // 全局全核销：已送 / 已送达 / 完 / 完成
        for (String text : List.of("已送", "已送达", "完", "完成")) {
            LiveTrackerBotService.ParsedCommand cmd = bot.parseOneBotEvent(groupEvent(text));
            assertNotNull(cmd, "应识别全核销指令: " + text);
            assertEquals("deliver_all", cmd.action(), "指令动作应为 deliver_all: " + text);
            assertNull(cmd.seqNo());
        }

        // 带编号单条核销（正装 + #号 + 倒装）：已送 / 完 均须兼容
        for (String text : List.of("已送 12", "已送 #12", "12 已送", "完 12", "完 #12", "12 完")) {
            LiveTrackerBotService.ParsedCommand cmd = bot.parseOneBotEvent(groupEvent(text));
            assertNotNull(cmd, "应识别单条核销指令: " + text);
            assertEquals("deliver", cmd.action(), "指令动作应为 deliver: " + text);
            assertEquals(12, cmd.seqNo(), "编号应为 12: " + text);
        }

        // 引用回复无编号短语：已送 / 完 均须兼容
        for (String text : List.of("[CQ:reply,id=90001] 已送", "[CQ:reply,id=90001] 完")) {
            LiveTrackerBotService.ParsedCommand cmd = bot.parseOneBotEvent(groupEvent(text));
            assertNotNull(cmd, "应识别引用核销指令: " + text);
            assertEquals("deliver", cmd.action());
            assertEquals("90001", cmd.replyMessageId());
            assertNull(cmd.seqNo());
        }
    }

    @Test
    void schedulerTickRunsCheckRemindersForThrottledAndLegacyMissingModeReplaySessions() {
        LiveTrackerSessionRepository mockRepo = mock(LiveTrackerSessionRepository.class);
        LiveTrackerService mockService = mock(LiveTrackerService.class);

        LiveTrackerSession silentReplay = LiveTrackerSession.builder()
                .id(101L)
                .mode("replay")
                .botConfig(Map.of("replay_send_mode", "silent"))
                .build();
        LiveTrackerSession throttledReplay = LiveTrackerSession.builder()
                .id(102L)
                .mode("replay")
                .botConfig(Map.of("replay_send_mode", "test_group_throttled"))
                .build();
        LiveTrackerSession legacyMissingModeReplay = LiveTrackerSession.builder()
                .id(103L)
                .mode("replay")
                .botConfig(Map.of("onebot_enabled", true, "test_group_id", "999999"))
                .build();
        LiveTrackerSession emergencyStoppedReplay = LiveTrackerSession.builder()
                .id(104L)
                .mode("replay")
                .botConfig(Map.of("replay_send_mode", "test_group_throttled", "emergency_stopped", true))
                .build();
        LiveTrackerSession nullCfgReplay = LiveTrackerSession.builder()
                .id(105L)
                .mode("replay")
                .botConfig(null)
                .build();

        when(mockRepo.findByModeAndAutoRefreshEnabledTrue("live")).thenReturn(List.of());
        when(mockRepo.findByMode("replay")).thenReturn(List.of(
                silentReplay, throttledReplay, legacyMissingModeReplay, emergencyStoppedReplay, nullCfgReplay));

        LiveTrackerScheduler scheduler = new LiveTrackerScheduler(mockRepo, mockService);
        scheduler.tick();

        verify(mockService, times(1)).checkReminders(102L);
        verify(mockService, times(1)).checkReminders(103L);
        verify(mockService, never()).checkReminders(101L);
        verify(mockService, never()).checkReminders(104L);
        verify(mockService, never()).checkReminders(105L);
        verify(mockService, never()).syncSession(anyLong(), anyBoolean());
    }

    @Test
    void resolveTargetGroupIdNeverFallsBackToDefaultGroupInTestModeAndSupportsNegativeReplyId() {
        LiveTrackerBotService bot = new LiveTrackerBotService(null, MAPPER);

        // 空 test_group_id + 非空 default_group_id：useTestGroup=true 严禁回退发往正式群
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("default_group_id", "888888");
        cfg.put("test_group_id", "");
        assertEquals("", bot.resolveTargetGroupId(cfg, "242", "242 #001", true));
        assertEquals("888888", bot.resolveTargetGroupId(cfg, "242", "242 #001", false));

        // 负数 message_id 引用回复（NTQQ/NapCat 有符号 32 位消息 ID）
        LiveTrackerBotService.ParsedCommand negReply = bot.parseOneBotEvent(
                groupEvent("[CQ:reply,id=-2147483001] 已送"));
        assertNotNull(negReply);
        assertEquals("deliver", negReply.action());
        assertEquals("-2147483001", negReply.replyMessageId());
    }
}

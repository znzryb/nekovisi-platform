package com.contesthelper.service;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class LiveTrackerRuleEngineAndBotTest {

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
    void oneBotCommandParsingAndSecretVerification() {
        LiveTrackerBotService bot = new LiveTrackerBotService(null, new com.fasterxml.jackson.databind.ObjectMapper());

        // 1. CQ 码引用回复 + 无编号短语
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
        Map<String, Object> unclaimEv = Map.of(
                "post_type", "message",
                "message_type", "group",
                "group_id", 123456L,
                "user_id", 7777L,
                "sender", Map.of("nickname", "张三"),
                "message", "12 退回"
        );
        LiveTrackerBotService.ParsedCommand cmd3 = bot.parseOneBotEvent(unclaimEv);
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

        // 6. 按需领单（领 / 领242 / 领 242 5 / 领5）、全核销（完）、全退回（退）、待发（待发），且不误触普通聊天
        LiveTrackerBotService.ParsedCommand pullBare = bot.parseOneBotEvent(Map.of(
                "post_type", "message", "message_type", "group",
                "group_id", 123456L, "user_id", 1111L, "sender", Map.of("nickname", "甲"), "message", "领"));
        assertNotNull(pullBare);
        assertEquals("pull", pullBare.action());
        assertNull(pullBare.roomFilter());
        assertNull(pullBare.pullCount());

        LiveTrackerBotService.ParsedCommand pullRoom = bot.parseOneBotEvent(Map.of(
                "post_type", "message", "message_type", "group",
                "group_id", 123456L, "user_id", 1111L, "sender", Map.of("nickname", "甲"), "message", "领242"));
        assertNotNull(pullRoom);
        assertEquals("pull", pullRoom.action());
        assertEquals("242", pullRoom.roomFilter());
        assertNull(pullRoom.pullCount());

        LiveTrackerBotService.ParsedCommand pullRoomCount = bot.parseOneBotEvent(Map.of(
                "post_type", "message", "message_type", "group",
                "group_id", 123456L, "user_id", 1111L, "sender", Map.of("nickname", "甲"), "message", "领 242机房 5"));
        assertNotNull(pullRoomCount);
        assertEquals("pull", pullRoomCount.action());
        assertEquals("242", pullRoomCount.roomFilter());
        assertEquals(5, pullRoomCount.pullCount());

        LiveTrackerBotService.ParsedCommand pullCountOnly = bot.parseOneBotEvent(Map.of(
                "post_type", "message", "message_type", "group",
                "group_id", 123456L, "user_id", 1111L, "sender", Map.of("nickname", "甲"), "message", "领 3"));
        assertNotNull(pullCountOnly);
        assertEquals("pull", pullCountOnly.action());
        assertNull(pullCountOnly.roomFilter());
        assertEquals(3, pullCountOnly.pullCount());

        LiveTrackerBotService.ParsedCommand deliverAll = bot.parseOneBotEvent(Map.of(
                "post_type", "message", "message_type", "group",
                "group_id", 123456L, "user_id", 1111L, "sender", Map.of("nickname", "甲"), "message", "完"));
        assertNotNull(deliverAll);
        assertEquals("deliver_all", deliverAll.action());

        LiveTrackerBotService.ParsedCommand deliverOne = bot.parseOneBotEvent(Map.of(
                "post_type", "message", "message_type", "group",
                "group_id", 123456L, "user_id", 1111L, "sender", Map.of("nickname", "甲"), "message", "完 18"));
        assertNotNull(deliverOne);
        assertEquals("deliver", deliverOne.action());
        assertEquals(18, deliverOne.seqNo());

        LiveTrackerBotService.ParsedCommand unclaimAll = bot.parseOneBotEvent(Map.of(
                "post_type", "message", "message_type", "group",
                "group_id", 123456L, "user_id", 1111L, "sender", Map.of("nickname", "甲"), "message", "退"));
        assertNotNull(unclaimAll);
        assertEquals("unclaim_all", unclaimAll.action());

        LiveTrackerBotService.ParsedCommand statusCmd = bot.parseOneBotEvent(Map.of(
                "post_type", "message", "message_type", "group",
                "group_id", 123456L, "user_id", 1111L, "sender", Map.of("nickname", "甲"), "message", "待发"));
        assertNotNull(statusCmd);
        assertEquals("status", statusCmd.action());

        // 普通闲聊不应误触发指令
        assertNull(bot.parseOneBotEvent(Map.of(
                "post_type", "message", "message_type", "group",
                "group_id", 123456L, "user_id", 1111L, "sender", Map.of("nickname", "甲"), "message", "领导好")));
        assertNull(bot.parseOneBotEvent(Map.of(
                "post_type", "message", "message_type", "group",
                "group_id", 123456L, "user_id", 1111L, "sender", Map.of("nickname", "甲"), "message", "ok")));
    }

    @Test
    void defaultFreshmenPresetUsesTieredPushFirstBloodOnLollipopPull() {
        List<Map<String, Object>> rules = LiveTrackerRuleEngine.defaultFreshmen2026Rules();
        Map<String, Object> fb = rules.stream().filter(r -> "first_blood".equals(r.get("type"))).findFirst().orElseThrow();
        Map<String, Object> ms = rules.stream().filter(r -> "milestone".equals(r.get("type"))).findFirst().orElseThrow();
        assertEquals(Boolean.TRUE, fb.get("notify_enabled"));
        assertEquals(Boolean.FALSE, ms.get("notify_enabled"));
    }

    @Test
    void setMessageEmojiLikeSendsExactNapCatPayloadAndHandlesNegativeMessageId() throws Exception {
        List<String> capturedBodies = Collections.synchronizedList(new ArrayList<>());
        List<String> capturedAuth = Collections.synchronizedList(new ArrayList<>());
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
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
            LiveTrackerBotService bot = new LiveTrackerBotService(null, new com.fasterxml.jackson.databind.ObjectMapper());
            Map<String, Object> cfg = new LinkedHashMap<>();
            cfg.put("onebot_enabled", true);
            cfg.put("emoji_react_enabled", true);
            cfg.put("onebot_http_url", "http://127.0.0.1:" + port);
            cfg.put("onebot_access_token", "tok123");

            assertTrue(bot.setMessageEmojiLike(cfg, "-1430394283", "124", true));
            assertTrue(bot.setMessageEmojiLike(cfg, "-1430394283", "124", false));
            assertTrue(bot.setMessageEmojiLike(cfg, "-1430394283", "9989", true));

            assertEquals(3, capturedBodies.size());
            assertEquals("Bearer tok123", capturedAuth.get(0));
            assertTrue(capturedBodies.get(0).contains("\"message_id\":-1430394283"));
            assertTrue(capturedBodies.get(0).contains("\"emoji_id\":\"124\""));
            assertTrue(capturedBodies.get(0).contains("\"set\":true"));
            assertTrue(capturedBodies.get(1).contains("\"set\":false"));
            assertTrue(capturedBodies.get(2).contains("\"emoji_id\":\"9989\""));
        } finally {
            server.stop(0);
        }
    }
}

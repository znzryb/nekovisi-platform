package com.contesthelper.service;

import com.contesthelper.model.LiveTrackerPushLog;
import com.contesthelper.model.LiveTrackerSession;
import com.contesthelper.model.LiveTrackerTask;
import com.contesthelper.repository.LiveTrackerPushLogRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 实时追踪通知与双向 QQ 机器人（OneBot v11）+ 通用群 Webhook 服务。
 *
 * <ul>
 *   <li>OneBot v11 发送：HTTP POST {@code {baseUrl}/send_group_msg}，记录返回 {@code message_id} 支持引用回复反查</li>
 *   <li>OneBot v11 接收：解析 HTTP Post 事件上报（兼容 CQ 码与数组段格式），验签 {@code X-Signature: sha1=...} 或 Bearer/query secret</li>
 *   <li>机房分群路由：按 {@code room_group_routes} 匹配机房名/位置文本，未命中回退 {@code default_group_id}</li>
 *   <li>备选通道：支持企业微信 / 钉钉 / 飞书 / 通用 JSON Webhook 单向推送</li>
 * </ul>
 */
@Service
public class LiveTrackerBotService {

    private static final Logger log = LoggerFactory.getLogger(LiveTrackerBotService.class);

    private static final Pattern CQ_REPLY_PATTERN = Pattern.compile("\\[CQ:reply,[^\\]]*id=(-?\\d+)[^\\]]*]");
    private static final Pattern CQ_TAG_STRIP = Pattern.compile("\\[CQ:[^\\]]+]");

    // 短指令：接 12 / 接单 #12 / 认领 12 / 送 12 / 已送 12 / 完成 12 / 退 12 / 退回 12
    private static final Pattern CMD_CLAIM_PREFIX = Pattern.compile("^(?:接单|接|认领|领|我去|我送|claim)\\s*#?(\\d+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_DELIVER_PREFIX = Pattern.compile("^(?:已送达|已送|送达|送|完成|核销|搞定|done|ok)\\s*#?(\\d+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_UNCLAIM_PREFIX = Pattern.compile("^(?:退回|退单|退|取消认领|释放|unclaim)\\s*#?(\\d+)$", Pattern.CASE_INSENSITIVE);

    // 倒装指令：#12 接 / 12 已送 / 12 退回
    private static final Pattern CMD_CLAIM_SUFFIX = Pattern.compile("^#?(\\d+)\\s*(?:接单|接|认领|领|我去|我送|claim)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_DELIVER_SUFFIX = Pattern.compile("^#?(\\d+)\\s*(?:已送达|已送|送达|送|完成|核销|搞定|done|ok)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_UNCLAIM_SUFFIX = Pattern.compile("^#?(\\d+)\\s*(?:退回|退单|退|取消认领|释放|unclaim)$", Pattern.CASE_INSENSITIVE);

    // 引用回复时的无编号短语
    private static final Pattern REPLY_CLAIM = Pattern.compile("^(?:接单|接|认领|领|我去|我送|我来|claim|1)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern REPLY_DELIVER = Pattern.compile("^(?:已送达|已送|送达|送|送到|完成|核销|搞定|已发|done|ok|2)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern REPLY_UNCLAIM = Pattern.compile("^(?:退回|退单|退|取消认领|释放|不去了|unclaim)$", Pattern.CASE_INSENSITIVE);

    private final LiveTrackerPushLogRepository pushLogs;
    private final ObjectMapper mapper;
    private final HttpClient httpClient;

    public LiveTrackerBotService(LiveTrackerPushLogRepository pushLogs, ObjectMapper mapper) {
        this.pushLogs = pushLogs;
        this.mapper = mapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    public record ParsedCommand(
            String action,          // claim | deliver | unclaim
            Integer seqNo,          // 非引用指令的短序号
            String replyMessageId,  // 引用回复对应的机器人 message_id
            String groupId,
            String senderName,
            String senderQq,
            String rawText
    ) {
    }

    public record PushOutcome(
            boolean ok,
            String channel,
            String target,
            String remoteMessageId,
            String errorMessage
    ) {
    }

    /** 查询 OneBot 在线状态、登录账号及已加入的 QQ 群列表（供前端下拉直接选群）。 */
    @SuppressWarnings("unchecked")
    public Map<String, Object> fetchOneBotStatusAndGroups(Map<String, Object> cfg) {
        Map<String, Object> out = new LinkedHashMap<>();
        String baseUrl = cfg == null ? "" : strOrEmpty(cfg.get("onebot_http_url")).trim().replaceAll("/+$", "");
        String token = cfg == null ? "" : strOrEmpty(cfg.get("onebot_access_token")).trim();
        out.put("enabled", cfg != null && boolVal(cfg.get("onebot_enabled"), false));
        out.put("http_url", baseUrl);
        out.put("online", false);
        out.put("groups", List.of());

        if (baseUrl.isEmpty()) {
            out.put("error", "未配置 OneBot HTTP 地址");
            return out;
        }
        try {
            Map<String, Object> statusResp = callOneBotApi(baseUrl, token, "/get_status", Map.of());
            Map<String, Object> statusData = statusResp.get("data") instanceof Map<?, ?> m
                    ? (Map<String, Object>) m : Map.of();
            boolean online = boolVal(statusData.get("online"), false) && boolVal(statusData.get("good"), true);
            out.put("online", online);

            try {
                Map<String, Object> loginResp = callOneBotApi(baseUrl, token, "/get_login_info", Map.of());
                if (loginResp.get("data") instanceof Map<?, ?> lm) {
                    out.put("user_id", strOrEmpty(lm.get("user_id")));
                    out.put("nickname", strOrEmpty(lm.get("nickname")));
                }
            } catch (Exception ignored) {
            }

            try {
                Map<String, Object> groupResp = callOneBotApi(baseUrl, token, "/get_group_list", Map.of());
                List<Map<String, Object>> groups = new ArrayList<>();
                if (groupResp.get("data") instanceof List<?> rawList) {
                    for (Object item : rawList) {
                        if (!(item instanceof Map<?, ?> gm)) continue;
                        Map<String, Object> g = new LinkedHashMap<>();
                        g.put("group_id", strOrEmpty(gm.get("group_id")));
                        g.put("group_name", strOrEmpty(gm.get("group_name")));
                        g.put("member_count", gm.get("member_count"));
                        groups.add(g);
                    }
                }
                out.put("groups", groups);
            } catch (Exception ignored) {
            }
            return out;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            out.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            return out;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> callOneBotApi(String baseUrl, String token, String path, Map<String, Object> payload)
            throws Exception {
        String json = mapper.writeValueAsString(payload == null ? Map.of() : payload);
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
        if (token != null && !token.isEmpty()) {
            reqBuilder.header("Authorization", "Bearer " + token);
        }
        HttpResponse<String> resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("OneBot HTTP " + resp.statusCode());
        }
        return mapper.readValue(resp.body(), Map.class);
    }

    // ==================== 格式化消息 ====================

    public String formatNewTaskMessage(LiveTrackerTask task) {
        String icon = switch (strOrEmpty(task.getRuleType())) {
            case "first_blood" -> "🎈";
            case "milestone" -> "🍭";
            default -> "🎈";
        };
        String loc = buildLocationDisplay(task);
        String teamLine = task.getTeamName();
        List<String> tags = new ArrayList<>();
        if (task.getTeamOrg() != null && !task.getTeamOrg().isBlank()) tags.add(task.getTeamOrg());
        if (task.getTeamGroup() != null && !task.getTeamGroup().isBlank()) tags.add(task.getTeamGroup());
        if (Boolean.TRUE.equals(task.getTeamStarred())) tags.add("打星");
        if (!tags.isEmpty()) {
            teamLine = teamLine + "（" + String.join(" · ", tags) + "）";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(icon).append("【").append(task.getTitle()).append("】任务 #").append(task.getSeqNo()).append('\n');
        sb.append("物资：").append(task.getItemLabel()).append('\n');
        sb.append("位置：").append(loc).append('\n');
        sb.append("选手：").append(teamLine).append('\n');
        sb.append("时间：").append(formatRelTime(task.getTriggerTimeSec())).append('\n');
        sb.append("👉 群内回复「接 ").append(task.getSeqNo()).append("」认领，「已送 ").append(task.getSeqNo())
                .append("」核销（或直接引用本条回复「接」「已送」）");
        return sb.toString();
    }

    public String formatCancelMessage(LiveTrackerTask task, String reason) {
        return "⚠️【重判更正 · 撤销通知】任务 #" + task.getSeqNo() + "\n"
                + "原任务：" + task.getTitle() + "（" + task.getTeamName() + " · " + buildLocationDisplay(task) + "）\n"
                + "原因：" + (reason == null || reason.isBlank() ? "DOMjudge 重判导致该任务失效" : reason) + "\n"
                + "👉 请停止派发该任务（若已认领请放回物资）";
    }

    public static String buildLocationDisplay(LiveTrackerTask task) {
        if (task.getLocationText() != null && !task.getLocationText().isBlank()) {
            return task.getLocationText();
        }
        if (task.getRoomName() != null && !task.getRoomName().isBlank()) {
            if (task.getSeatNo() != null) {
                return task.getRoomName() + " #" + String.format("%03d", task.getSeatNo());
            }
            return task.getRoomName();
        }
        return "未分配座位";
    }

    public static String formatRelTime(int sec) {
        int s = Math.max(0, sec);
        int h = s / 3600;
        int m = (s % 3600) / 60;
        int rem = s % 60;
        return String.format("%02d:%02d:%02d", h, m, rem);
    }

    // ==================== 路由与发送 ====================

    /** 根据任务机房/位置解析目标 QQ 群号（优先匹配分群路由，否则回退默认群或测试群）。 */
    @SuppressWarnings("unchecked")
    public String resolveTargetGroupId(Map<String, Object> botConfig, String roomName, String locationText, boolean useTestGroup) {
        if (botConfig == null) return "";
        if (useTestGroup) {
            String testGroup = strOrEmpty(botConfig.get("test_group_id")).trim();
            if (!testGroup.isEmpty()) return testGroup;
            return strOrEmpty(botConfig.get("default_group_id")).trim();
        }
        String candidate = ((roomName == null ? "" : roomName) + " " + (locationText == null ? "" : locationText)).trim();
        if (!candidate.isEmpty() && botConfig.get("room_group_routes") instanceof List<?> routes) {
            for (Object item : routes) {
                if (!(item instanceof Map<?, ?> m)) continue;
                String pattern = strOrEmpty(m.get("room_pattern")).trim();
                String groupId = strOrEmpty(m.get("group_id")).trim();
                if (pattern.isEmpty() || groupId.isEmpty()) continue;
                try {
                    if (candidate.toLowerCase(Locale.ROOT).contains(pattern.toLowerCase(Locale.ROOT))
                            || Pattern.compile(pattern, Pattern.CASE_INSENSITIVE).matcher(candidate).find()) {
                        return groupId;
                    }
                } catch (Exception ignored) {
                    if (candidate.toLowerCase(Locale.ROOT).contains(pattern.toLowerCase(Locale.ROOT))) {
                        return groupId;
                    }
                }
            }
        }
        return strOrEmpty(botConfig.get("default_group_id")).trim();
    }

    /** 推送一条任务消息（或重判撤销消息），按配置走 OneBot 与/或 Webhook，并写入 push_logs。 */
    public PushOutcome pushTaskNotification(LiveTrackerSession session,
                                            LiveTrackerTask task,
                                            String eventType,
                                            String message,
                                            boolean useTestGroup,
                                            boolean simulateOnly) {
        Map<String, Object> cfg = session.getBotConfig() == null ? Map.of() : session.getBotConfig();
        if (simulateOnly) {
            String target = resolveTargetGroupId(cfg, task == null ? null : task.getRoomName(),
                    task == null ? null : task.getLocationText(), true);
            saveLog(session.getId(), task, "simulated", eventType,
                    target.isEmpty() ? "模拟演练" : ("模拟→群 " + target), message, "simulated", null, null);
            return new PushOutcome(true, "simulated", target, null, null);
        }

        boolean onebotEnabled = boolVal(cfg.get("onebot_enabled"), false);
        boolean webhookEnabled = boolVal(cfg.get("webhook_enabled"), false);
        PushOutcome primary = null;

        if (onebotEnabled) {
            String groupId = resolveTargetGroupId(cfg,
                    task == null ? null : task.getRoomName(),
                    task == null ? null : task.getLocationText(),
                    useTestGroup);
            if (!groupId.isEmpty()) {
                primary = sendOneBotGroupMessage(session.getId(), cfg, task, eventType, groupId, message);
            } else {
                saveLog(session.getId(), task, "onebot", eventType, "未配置群号", message,
                        "failed", "未配置默认群号或测试群号", null);
                primary = new PushOutcome(false, "onebot", "", null, "未配置默认群号或测试群号");
            }
        }

        if (webhookEnabled) {
            PushOutcome wh = sendWebhookMessage(session.getId(), cfg, task, eventType, message);
            if (primary == null) {
                primary = wh;
            }
        }

        if (primary == null) {
            saveLog(session.getId(), task, "simulated", eventType, "未启用外部通道", message,
                    "simulated", null, null);
            return new PushOutcome(true, "simulated", "", null, null);
        }
        return primary;
    }

    /** 直接向指定 QQ 群发回执/测试消息（通过 OneBot v11 HTTP API）。 */
    @SuppressWarnings("unchecked")
    public PushOutcome sendOneBotGroupMessage(Long sessionId,
                                              Map<String, Object> cfg,
                                              LiveTrackerTask task,
                                              String eventType,
                                              String groupId,
                                              String message) {
        String baseUrl = strOrEmpty(cfg.get("onebot_http_url")).trim().replaceAll("/+$", "");
        String token = strOrEmpty(cfg.get("onebot_access_token")).trim();
        if (baseUrl.isEmpty()) {
            saveLog(sessionId, task, "onebot", eventType, groupId, message, "failed", "未配置 OneBot HTTP 地址", null);
            return new PushOutcome(false, "onebot", groupId, null, "未配置 OneBot HTTP 地址");
        }
        try {
            long gid = Long.parseLong(groupId.trim());
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("group_id", gid);
            payload.put("message", message);
            String json = mapper.writeValueAsString(payload);

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/send_group_msg"))
                    .timeout(Duration.ofSeconds(8))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
            if (!token.isEmpty()) {
                reqBuilder.header("Authorization", "Bearer " + token);
            }

            HttpResponse<String> resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                String remoteMsgId = null;
                String statusStr = "sent";
                String err = null;
                try {
                    Map<String, Object> body = mapper.readValue(resp.body(), Map.class);
                    Object retcode = body.get("retcode");
                    if (retcode instanceof Number n && n.intValue() != 0) {
                        statusStr = "failed";
                        err = "OneBot retcode=" + n.intValue() + " " + strOrEmpty(body.get("message"));
                    } else if (body.get("data") instanceof Map<?, ?> dataMap && dataMap.get("message_id") != null) {
                        remoteMsgId = String.valueOf(dataMap.get("message_id"));
                    }
                } catch (Exception ignored) {
                    // 某些兼容端返回非标准 JSON 时按 HTTP 2xx 处理
                }
                saveLog(sessionId, task, "onebot", eventType, groupId, message, statusStr, err, remoteMsgId);
                return new PushOutcome("sent".equals(statusStr), "onebot", groupId, remoteMsgId, err);
            }
            String err = "HTTP " + resp.statusCode();
            saveLog(sessionId, task, "onebot", eventType, groupId, message, "failed", err, null);
            return new PushOutcome(false, "onebot", groupId, null, err);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            String err = e.getClass().getSimpleName() + ": " + strOrEmpty(e.getMessage());
            log.warn("OneBot 推送失败 (session={}, group={}): {}", sessionId, groupId, err);
            saveLog(sessionId, task, "onebot", eventType, groupId, message, "failed", err, null);
            return new PushOutcome(false, "onebot", groupId, null, err);
        }
    }

    public PushOutcome sendWebhookMessage(Long sessionId,
                                          Map<String, Object> cfg,
                                          LiveTrackerTask task,
                                          String eventType,
                                          String message) {
        String url = strOrEmpty(cfg.get("webhook_url")).trim();
        String type = strOrEmpty(cfg.get("webhook_type")).trim().toLowerCase(Locale.ROOT);
        if (url.isEmpty()) {
            saveLog(sessionId, task, "webhook", eventType, type, message, "failed", "未配置 Webhook URL", null);
            return new PushOutcome(false, "webhook", type, null, "未配置 Webhook URL");
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            switch (type) {
                case "feishu" -> {
                    payload.put("msg_type", "text");
                    payload.put("content", Map.of("text", message));
                }
                case "dingtalk" -> {
                    payload.put("msgtype", "text");
                    payload.put("text", Map.of("content", message));
                }
                case "wecom" -> {
                    payload.put("msgtype", "text");
                    payload.put("text", Map.of("content", message));
                }
                default -> {
                    payload.put("event", eventType);
                    payload.put("text", message);
                    if (task != null) {
                        payload.put("task_seq_no", task.getSeqNo());
                        payload.put("team_name", task.getTeamName());
                        payload.put("location", buildLocationDisplay(task));
                    }
                }
            }
            String json = mapper.writeValueAsString(payload);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(8))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            boolean ok = resp.statusCode() >= 200 && resp.statusCode() < 300;
            String err = ok ? null : ("HTTP " + resp.statusCode());
            saveLog(sessionId, task, "webhook", eventType, type.isEmpty() ? "webhook" : type, message,
                    ok ? "sent" : "failed", err, null);
            return new PushOutcome(ok, "webhook", type, null, err);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            String err = e.getClass().getSimpleName() + ": " + strOrEmpty(e.getMessage());
            saveLog(sessionId, task, "webhook", eventType, type, message, "failed", err, null);
            return new PushOutcome(false, "webhook", type, null, err);
        }
    }

    // ==================== OneBot v11 入站回调校验与解析 ====================

    /**
     * 校验 OneBot v11 HTTP Post 上报鉴权：
     * 支持标准 {@code X-Signature: sha1=<hmac>}、{@code Authorization: Bearer <secret>}、或 query {@code secret}。
     */
    public boolean verifyWebhookSecret(String expectedSecret,
                                       byte[] rawBody,
                                       String xSignature,
                                       String authHeader,
                                       String querySecret) {
        if (expectedSecret == null || expectedSecret.isBlank()) {
            return false;
        }
        String secret = expectedSecret.trim();
        if (xSignature != null && xSignature.startsWith("sha1=")) {
            String providedHex = xSignature.substring(5).trim().toLowerCase(Locale.ROOT);
            String computed = hmacSha1Hex(secret, rawBody == null ? new byte[0] : rawBody);
            if (constantTimeEquals(computed, providedHex)) {
                return true;
            }
        }
        if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String token = authHeader.substring(7).trim();
            if (constantTimeEquals(secret, token)) {
                return true;
            }
        }
        if (querySecret != null && !querySecret.isBlank()) {
            return constantTimeEquals(secret, querySecret.trim());
        }
        return false;
    }

    /** 解析 OneBot v11 群消息事件为认领/送达/退回指令；非指令消息返回 null。 */
    @SuppressWarnings("unchecked")
    public ParsedCommand parseOneBotEvent(Map<String, Object> event) {
        if (event == null) return null;
        if (!"message".equals(strOrEmpty(event.get("post_type")))) return null;
        if (!"group".equals(strOrEmpty(event.get("message_type")))) return null;

        String groupId = event.get("group_id") == null ? "" : String.valueOf(event.get("group_id")).trim();
        String senderQq = event.get("user_id") == null ? "" : String.valueOf(event.get("user_id")).trim();
        String senderName = senderQq;
        if (event.get("sender") instanceof Map<?, ?> sender) {
            String card = strOrEmpty(sender.get("card")).trim();
            String nick = strOrEmpty(sender.get("nickname")).trim();
            if (!card.isEmpty()) senderName = card;
            else if (!nick.isEmpty()) senderName = nick;
        }

        String replyMsgId = null;
        StringBuilder textBuf = new StringBuilder();
        Object msgObj = event.get("message");
        if (msgObj instanceof List<?> segments) {
            for (Object segObj : segments) {
                if (!(segObj instanceof Map<?, ?> seg)) continue;
                String segType = strOrEmpty(seg.get("type"));
                Map<String, Object> data = seg.get("data") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                if ("reply".equals(segType) && data.get("id") != null) {
                    replyMsgId = String.valueOf(data.get("id")).trim();
                } else if ("text".equals(segType)) {
                    textBuf.append(strOrEmpty(data.get("text")));
                }
            }
        } else {
            String raw = strOrEmpty(msgObj);
            if (raw.isEmpty()) {
                raw = strOrEmpty(event.get("raw_message"));
            }
            Matcher rm = CQ_REPLY_PATTERN.matcher(raw);
            if (rm.find()) {
                replyMsgId = rm.group(1);
            }
            textBuf.append(CQ_TAG_STRIP.matcher(raw).replaceAll(" "));
        }

        String cleanText = textBuf.toString().trim().replaceAll("\\s+", " ");
        if (cleanText.isEmpty()) return null;

        // 1. 优先匹配显式带任务编号的指令（无论是否带引用）
        Integer seq = matchNumber(CMD_CLAIM_PREFIX, cleanText);
        if (seq == null) seq = matchNumber(CMD_CLAIM_SUFFIX, cleanText);
        if (seq != null) {
            return new ParsedCommand("claim", seq, replyMsgId, groupId, senderName, senderQq, cleanText);
        }
        seq = matchNumber(CMD_DELIVER_PREFIX, cleanText);
        if (seq == null) seq = matchNumber(CMD_DELIVER_SUFFIX, cleanText);
        if (seq != null) {
            return new ParsedCommand("deliver", seq, replyMsgId, groupId, senderName, senderQq, cleanText);
        }
        seq = matchNumber(CMD_UNCLAIM_PREFIX, cleanText);
        if (seq == null) seq = matchNumber(CMD_UNCLAIM_SUFFIX, cleanText);
        if (seq != null) {
            return new ParsedCommand("unclaim", seq, replyMsgId, groupId, senderName, senderQq, cleanText);
        }

        // 2. 若为引用回复机器人消息，支持无编号短语「接」「已送」「退回」
        if (replyMsgId != null && !replyMsgId.isBlank()) {
            if (REPLY_CLAIM.matcher(cleanText).matches()) {
                return new ParsedCommand("claim", null, replyMsgId, groupId, senderName, senderQq, cleanText);
            }
            if (REPLY_DELIVER.matcher(cleanText).matches()) {
                return new ParsedCommand("deliver", null, replyMsgId, groupId, senderName, senderQq, cleanText);
            }
            if (REPLY_UNCLAIM.matcher(cleanText).matches()) {
                return new ParsedCommand("unclaim", null, replyMsgId, groupId, senderName, senderQq, cleanText);
            }
        }
        return null;
    }

    private static Integer matchNumber(Pattern p, String text) {
        Matcher m = p.matcher(text);
        if (!m.matches()) return null;
        try {
            int n = Integer.parseInt(m.group(1));
            return n > 0 ? n : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void saveLog(Long sessionId, LiveTrackerTask task, String channel, String eventType,
                         String target, String message, String status, String errorMessage, String remoteMessageId) {
        LiveTrackerPushLog entity = LiveTrackerPushLog.builder()
                .sessionId(sessionId)
                .taskId(task == null ? null : task.getId())
                .taskSeqNo(task == null ? null : task.getSeqNo())
                .channel(channel)
                .eventType(eventType)
                .target(truncate(target, 200))
                .message(message == null ? "" : message)
                .status(status)
                .errorMessage(truncate(errorMessage, 1000))
                .remoteMessageId(truncate(remoteMessageId, 100))
                .createdAt(LocalDateTime.now(ZoneOffset.UTC))
                .build();
        pushLogs.save(entity);
    }

    static String hmacSha1Hex(String secret, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
            byte[] digest = mac.doFinal(body);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String strOrEmpty(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static boolean boolVal(Object o, boolean def) {
        if (o == null) return def;
        if (o instanceof Boolean b) return b;
        return "true".equalsIgnoreCase(String.valueOf(o).trim());
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}

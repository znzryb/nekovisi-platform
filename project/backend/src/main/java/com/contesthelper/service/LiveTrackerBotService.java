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

    // 短指令（带明确编号）：接 12 / 接单 #12 / 认领 12 / 完 12 / 已送 12 / 退 12 / 退回 12
    // 注意：保留「领 / 领单」专用于按需批量拉取（如 领 / 领 242 / 领 5），避免与单号认领冲突
    private static final Pattern CMD_CLAIM_PREFIX = Pattern.compile("^(?:接单|接|认领|我去|我送|claim)\\s*#?(\\d+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_DELIVER_PREFIX = Pattern.compile("^(?:已送达|已送|送达|送|完成|完|核销|搞定|done|ok)\\s*#?(\\d+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_UNCLAIM_PREFIX = Pattern.compile("^(?:退回|退单|退|取消认领|释放|unclaim)\\s*#?(\\d+)$", Pattern.CASE_INSENSITIVE);

    // 倒装指令：#12 接 / 12 完 / 12 已送 / 12 退回
    private static final Pattern CMD_CLAIM_SUFFIX = Pattern.compile("^#?(\\d+)\\s*(?:接单|接|认领|我去|我送|claim)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_DELIVER_SUFFIX = Pattern.compile("^#?(\\d+)\\s*(?:已送达|已送|送达|送|完成|完|核销|搞定|done|ok)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_UNCLAIM_SUFFIX = Pattern.compile("^#?(\\d+)\\s*(?:退回|退单|退|取消认领|释放|unclaim)$", Pattern.CASE_INSENSITIVE);

    // 按需拉取领单指令：领 / 领单 / 领242 / 领 242 / 领5 / 领 5 / 领 242 5
    private static final Pattern CMD_PULL_BARE = Pattern.compile("^(?:领单|领|来单|拿单|pull)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_PULL_COMPACT = Pattern.compile("^(?:领单|领|来单|拿单|pull)(\\d{1,4})(?:机房|房间|房|根|个|单)?(?:\\s+(\\d{1,2})(?:根|个|单)?)?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_PULL_SPACED = Pattern.compile("^(?:领单|领|来单|拿单|pull)\\s+([A-Za-z0-9\\u4e00-\\u9fa5_-]{1,12})(?:\\s+(\\d{1,2})(?:根|个|单)?)?$", Pattern.CASE_INSENSITIVE);

    // 无编号快捷指令（非引用回复）：完（全核销）、退（全退回）、待发（查各机房积压）
    private static final Pattern CMD_DELIVER_ALL = Pattern.compile("^(?:完|完成|已送|已送达|送达|送到|全部送达|全部完成|核销|搞定|done)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_UNCLAIM_ALL = Pattern.compile("^(?:退|退回|退单|全部退回|取消认领|释放)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_STATUS = Pattern.compile("^(?:待发|待领|队列|看|余量|积压|进度|status|queue)$", Pattern.CASE_INSENSITIVE);

    // 引用回复时的无编号短语
    private static final Pattern REPLY_CLAIM = Pattern.compile("^(?:接单|接|认领|领|我去|我送|我来|claim|1)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern REPLY_DELIVER = Pattern.compile("^(?:已送达|已送|送达|送|送到|完成|完|核销|搞定|已发|done|ok|2)$", Pattern.CASE_INSENSITIVE);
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
            String action,          // claim | deliver | unclaim | pull | deliver_all | unclaim_all | status
            Integer seqNo,          // 非引用单条指令的短序号
            String replyMessageId,  // 引用回复对应的机器人 message_id
            String roomFilter,      // 领单指定机房关键词（如 242）
            Integer pullCount,      // 领单指定数量（1..6）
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
                .append("」核销（或直接引用本条回复「接」「已送」）\n");
        sb.append("🏷️ 下方小图标：空白=待认领 · 👌=配送中 · ✅=已送达");
        return sb.toString();
    }

    public String formatPullBatchMessage(String volunteerName,
                                         String roomDisplay,
                                         List<LiveTrackerTask> batch,
                                         int previousClaimedCount) {
        int totalNow = previousClaimedCount + batch.size();
        StringBuilder sb = new StringBuilder();
        sb.append("🍭【领单成功 · ").append(roomDisplay).append("】共 ").append(batch.size())
                .append(" 单（按座位顺路）· 配送人：").append(volunteerName).append('\n');
        for (LiveTrackerTask t : batch) {
            sb.append("• #").append(t.getSeqNo())
                    .append("  ").append(buildLocationDisplay(t))
                    .append("  ").append(t.getTeamName())
                    .append("（").append(t.getItemLabel());
            if (t.getMilestoneCount() != null) {
                sb.append(" · 第").append(t.getMilestoneCount()).append("题");
            } else if (t.getProblemLabel() != null && !t.getProblemLabel().isBlank()) {
                sb.append(" · ").append(t.getProblemLabel()).append("题");
            }
            sb.append("）\n");
        }
        if (previousClaimedCount > 0) {
            sb.append("⚠️ 提示：加上之前未核销的 ").append(previousClaimedCount)
                    .append(" 单，你手头当前共有 ").append(totalNow)
                    .append(" 单在途；回复「已送」将一次性全部核销！\n");
        }
        sb.append("👉 全部送完回复「已送」一键核销（也可「已送 编号」单核销、「退 编号」单退回）\n");
        sb.append("🏷️ 下方小图标：👌=配送中 · ✅=已送达");
        return sb.toString();
    }

    public String formatDeliverAllMessage(String volunteerName, List<LiveTrackerTask> deliveredTasks) {
        StringBuilder sb = new StringBuilder();
        sb.append("🎉 ").append(volunteerName).append(" 已核销全部 ").append(deliveredTasks.size()).append(" 单：\n");
        for (LiveTrackerTask t : deliveredTasks) {
            sb.append("• #").append(t.getSeqNo())
                    .append("  ").append(buildLocationDisplay(t))
                    .append("  ").append(t.getTeamName())
                    .append("（").append(t.getTitle()).append("）\n");
        }
        sb.append("👉 辛苦啦！空闲时可继续发「领」或「待发」查看剩余");
        return sb.toString();
    }

    public String formatUnclaimAllMessage(String volunteerName, List<LiveTrackerTask> unclaimedTasks) {
        StringBuilder sb = new StringBuilder();
        sb.append("↩️ ").append(volunteerName).append(" 已退回名下全部 ").append(unclaimedTasks.size()).append(" 单至待领队列：\n");
        for (LiveTrackerTask t : unclaimedTasks) {
            sb.append("• #").append(t.getSeqNo())
                    .append("  ").append(buildLocationDisplay(t))
                    .append("  ").append(t.getTeamName()).append('\n');
        }
        sb.append("👉 其他同学可发「领」接手配送");
        return sb.toString();
    }

    public String formatQueueStatusMessage(Map<String, List<LiveTrackerTask>> pendingByRoom,
                                           List<LiveTrackerTask> pendingFirstBlood,
                                           int claimedCount) {
        int totalPendingPull = pendingByRoom.values().stream().mapToInt(List::size).sum();
        StringBuilder sb = new StringBuilder();
        sb.append("📊【当前物资派发进度】\n");
        if (totalPendingPull == 0) {
            sb.append("🍭 待领棒棒糖/常规物资：0 单（全清！）\n");
        } else {
            sb.append("🍭 待领棒棒糖/常规物资：共 ").append(totalPendingPull).append(" 单\n");
            for (Map.Entry<String, List<LiveTrackerTask>> e : pendingByRoom.entrySet()) {
                sb.append("  • ").append(e.getKey()).append("：").append(e.getValue().size()).append(" 单\n");
            }
        }
        if (!pendingFirstBlood.isEmpty()) {
            List<String> fbTags = pendingFirstBlood.stream()
                    .map(t -> "#" + t.getSeqNo() + "(" + strOrEmpty(t.getProblemLabel()) + "题·" + buildLocationDisplay(t) + ")")
                    .toList();
            sb.append("🎈 待认领首 A 气球（").append(pendingFirstBlood.size()).append("）：")
                    .append(String.join("、", fbTags)).append('\n');
        }
        sb.append("🏃 当前配送中：").append(claimedCount).append(" 单\n");
        sb.append("👉 领糖发「领」或「领 房号」，送完发「已送」全核销；首 A 发「接 编号」");
        return sb.toString();
    }

    public String formatBacklogRemindMessage(Map<String, List<LiveTrackerTask>> pendingByRoom,
                                             Map<String, Long> oldestMinutesByRoom) {
        int total = pendingByRoom.values().stream().mapToInt(List::size).sum();
        String sampleRoom = pendingByRoom.keySet().stream().findFirst().orElse("242");
        StringBuilder sb = new StringBuilder();
        sb.append("🔔【棒棒糖待发提醒】当前共有 ").append(total).append(" 单待领：\n");
        for (Map.Entry<String, List<LiveTrackerTask>> e : pendingByRoom.entrySet()) {
            long waitMin = oldestMinutesByRoom.getOrDefault(e.getKey(), 0L);
            sb.append("• ").append(e.getKey()).append("：").append(e.getValue().size()).append(" 单");
            if (waitMin > 0) {
                sb.append("（最早已等 ").append(waitMin).append(" 分钟）");
            }
            sb.append('\n');
        }
        sb.append("👉 有空请发「领」（自动派最急机房）或「领 ").append(sampleRoom).append("」领取一批\n");
        sb.append("🏷️ 状态小图标：👌=配送中 · ✅=已送达");
        return sb.toString();
    }

    public String formatOverdueRemindMessage(String volunteerName, List<LiveTrackerTask> overdueTasks, int minutesThreshold) {
        List<String> tags = overdueTasks.stream()
                .map(t -> "#" + t.getSeqNo() + "(" + buildLocationDisplay(t) + ")")
                .toList();
        return "⏰【配送进度确认】" + volunteerName + " 手头有 " + overdueTasks.size()
                + " 单已认领超过 " + minutesThreshold + " 分钟：" + String.join("、", tags) + "\n"
                + "👉 如已送达请发「已送」核销；如暂无法配送请发「退」释放给其他同学";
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

    /** 根据任务机房/位置解析目标 QQ 群号（测试/回放模式严格只走 test_group_id，严禁回退正式群）。 */
    @SuppressWarnings("unchecked")
    public String resolveTargetGroupId(Map<String, Object> botConfig, String roomName, String locationText, boolean useTestGroup) {
        if (botConfig == null) return "";
        if (useTestGroup) {
            return strOrEmpty(botConfig.get("test_group_id")).trim();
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
                String errMsg = useTestGroup
                        ? "未配置测试发送群，为防止误发正式志愿者群已拦截"
                        : "未配置默认群号或分群路由";
                saveLog(session.getId(), task, "onebot", eventType, "未配置群号", message,
                        "failed", errMsg, null);
                primary = new PushOutcome(false, "onebot", "", null, errMsg);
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

    /**
     * 调用 NapCat / OneBot v11 扩展接口 {@code /set_msg_emoji_like} 给指定群消息贴上或撤除表情表态小图标。
     * 优雅降级：任何异常或非 0 retcode 均仅记 debug/warn 日志，不阻塞业务状态流转。
     */
    public boolean setMessageEmojiLike(Map<String, Object> cfg, String messageId, String emojiId, boolean set) {
        if (cfg == null || !boolVal(cfg.get("onebot_enabled"), false)) return false;
        if (!boolVal(cfg.get("emoji_react_enabled"), true)) return false;
        if (messageId == null || messageId.isBlank() || emojiId == null || emojiId.isBlank()) return false;

        String baseUrl = strOrEmpty(cfg.get("onebot_http_url")).trim().replaceAll("/+$", "");
        String token = strOrEmpty(cfg.get("onebot_access_token")).trim();
        if (baseUrl.isEmpty()) return false;

        try {
            long msgId = Long.parseLong(messageId.trim());
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("message_id", msgId);
            payload.put("emoji_id", emojiId.trim());
            payload.put("set", set);
            Map<String, Object> resp = callOneBotApi(baseUrl, token, "/set_msg_emoji_like", payload);
            Object retcode = resp.get("retcode");
            if (retcode instanceof Number n && n.intValue() != 0) {
                log.warn("set_msg_emoji_like 非零返回 (msg={}, emoji={}, set={}): retcode={}, msg={}",
                        msgId, emojiId, set, n.intValue(), resp.get("message"));
                return false;
            }
            return true;
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("set_msg_emoji_like 调用失败 (msg={}, emoji={}, set={}): {}",
                    messageId, emojiId, set, e.getMessage());
            return false;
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

        // 1. 优先匹配显式带任务编号的单条指令（无论是否带引用）
        Integer seq = matchNumber(CMD_CLAIM_PREFIX, cleanText);
        if (seq == null) seq = matchNumber(CMD_CLAIM_SUFFIX, cleanText);
        if (seq != null) {
            return new ParsedCommand("claim", seq, replyMsgId, null, null, groupId, senderName, senderQq, cleanText);
        }
        seq = matchNumber(CMD_DELIVER_PREFIX, cleanText);
        if (seq == null) seq = matchNumber(CMD_DELIVER_SUFFIX, cleanText);
        if (seq != null) {
            return new ParsedCommand("deliver", seq, replyMsgId, null, null, groupId, senderName, senderQq, cleanText);
        }
        seq = matchNumber(CMD_UNCLAIM_PREFIX, cleanText);
        if (seq == null) seq = matchNumber(CMD_UNCLAIM_SUFFIX, cleanText);
        if (seq != null) {
            return new ParsedCommand("unclaim", seq, replyMsgId, null, null, groupId, senderName, senderQq, cleanText);
        }

        // 2. 若为引用回复机器人消息，支持无编号短语「接」「完/已送」「退回」
        if (replyMsgId != null && !replyMsgId.isBlank()) {
            if (REPLY_CLAIM.matcher(cleanText).matches()) {
                return new ParsedCommand("claim", null, replyMsgId, null, null, groupId, senderName, senderQq, cleanText);
            }
            if (REPLY_DELIVER.matcher(cleanText).matches()) {
                return new ParsedCommand("deliver", null, replyMsgId, null, null, groupId, senderName, senderQq, cleanText);
            }
            if (REPLY_UNCLAIM.matcher(cleanText).matches()) {
                return new ParsedCommand("unclaim", null, replyMsgId, null, null, groupId, senderName, senderQq, cleanText);
            }
        }

        // 3. 按需批量拉取领单指令：领 / 领242 / 领 242 / 领5 / 领 242 5
        ParsedCommand pullCmd = tryParsePullCommand(cleanText, replyMsgId, groupId, senderName, senderQq);
        if (pullCmd != null) {
            return pullCmd;
        }

        // 4. 无引用无编号的全局快捷指令：完（名下全核销）、退（名下全退回）、待发（查队列）
        if (CMD_DELIVER_ALL.matcher(cleanText).matches()) {
            return new ParsedCommand("deliver_all", null, null, null, null, groupId, senderName, senderQq, cleanText);
        }
        if (CMD_UNCLAIM_ALL.matcher(cleanText).matches()) {
            return new ParsedCommand("unclaim_all", null, null, null, null, groupId, senderName, senderQq, cleanText);
        }
        if (CMD_STATUS.matcher(cleanText).matches()) {
            return new ParsedCommand("status", null, null, null, null, groupId, senderName, senderQq, cleanText);
        }
        return null;
    }

    private ParsedCommand tryParsePullCommand(String cleanText,
                                              String replyMsgId,
                                              String groupId,
                                              String senderName,
                                              String senderQq) {
        if (CMD_PULL_BARE.matcher(cleanText).matches()) {
            return new ParsedCommand("pull", null, replyMsgId, null, null, groupId, senderName, senderQq, cleanText);
        }
        Matcher m = CMD_PULL_COMPACT.matcher(cleanText);
        boolean matched = m.matches();
        if (!matched) {
            m = CMD_PULL_SPACED.matcher(cleanText);
            matched = m.matches();
        }
        if (!matched) {
            return null;
        }
        String arg1 = m.group(1) == null ? "" : m.group(1).trim();
        String arg2 = m.group(2) == null ? "" : m.group(2).trim();
        String roomFilter = null;
        Integer count = null;

        if (!arg2.isEmpty()) {
            roomFilter = normalizeRoomArg(arg1);
            count = parsePositiveInt(arg2);
        } else if (!arg1.isEmpty()) {
            Integer num = parsePositiveInt(arg1);
            if (num != null && num >= 1 && num <= 10) {
                count = num;
            } else {
                roomFilter = normalizeRoomArg(arg1);
            }
        }
        if (count != null) {
            count = Math.max(1, Math.min(6, count));
        }
        return new ParsedCommand("pull", null, replyMsgId, roomFilter, count, groupId, senderName, senderQq, cleanText);
    }

    private static String normalizeRoomArg(String raw) {
        if (raw == null) return null;
        String s = raw.trim().replaceAll("^(?:机房|房间|房)", "").replaceAll("(?:机房|房间|房)$", "").trim();
        return s.isEmpty() ? raw.trim() : s;
    }

    private static Integer parsePositiveInt(String s) {
        if (s == null || !s.matches("^\\d+$")) return null;
        try {
            int n = Integer.parseInt(s);
            return n > 0 ? n : null;
        } catch (NumberFormatException e) {
            return null;
        }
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

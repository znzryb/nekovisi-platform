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
    private static final Pattern CMD_CLAIM_PREFIX = Pattern.compile("^(?:接单|接|认领|我去|我送|claim)\\s*#?(\\d+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_DELIVER_PREFIX = Pattern.compile("^(?:已送达|已送|送达|送|完成|完|核销|搞定|done|ok)\\s*#?(\\d+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_UNCLAIM_PREFIX = Pattern.compile("^(?:退回|退单|退|取消认领|释放|unclaim)\\s*#?(\\d+)$", Pattern.CASE_INSENSITIVE);

    // 倒装指令：#12 接 / 12 完 / 12 已送 / 12 退回
    private static final Pattern CMD_CLAIM_SUFFIX = Pattern.compile("^#?(\\d+)\\s*(?:接单|接|认领|我去|我送|claim)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_DELIVER_SUFFIX = Pattern.compile("^#?(\\d+)\\s*(?:已送达|已送|送达|送|完成|完|核销|搞定|done|ok)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_UNCLAIM_SUFFIX = Pattern.compile("^#?(\\d+)\\s*(?:退回|退单|退|取消认领|释放|unclaim)$", Pattern.CASE_INSENSITIVE);

    // 志愿者分机房值守绑定 / 解绑 / 值班表查询指令
    private static final Pattern CMD_DUTY_LIST = Pattern.compile("^(?:值班表|值班|值守表|值守|房间|机房|绑定表|谁在|duty)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_UNBIND_BARE = Pattern.compile("^(?:解绑|取消绑定|退出值守|下班|离开机房|取消值守)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_UNBIND_ARGS = Pattern.compile("^(?:解绑|取消绑定|退出值守|下班|离开机房|取消值守)(?:\\s*[:：]\\s*|\\s+)(.+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_UNBIND_COMPACT = Pattern.compile("^(?:解绑|取消绑定|退出值守|取消值守)(\\d{3,4}(?:号机房|号房间|号教室|号房|机房|房间|教室|考场|房|号)?)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_BIND_PREFIX = Pattern.compile("^(?:我在|绑定|值守|负责|房间|机房|房)\\s*[:：]?\\s*(.+)$", Pattern.CASE_INSENSITIVE);

    private static final Pattern BARE_ROOM_NUMBER_TOKEN = Pattern.compile("^\\d{3,4}(?:号机房|号房间|号教室|号房|机房|房间|教室|考场|房|号)?$");
    private static final Pattern ALPHA_ROOM_TOKEN = Pattern.compile("^[A-Za-z]{1,4}[-_]?\\d{3,4}(?:号机房|号房间|号教室|号房|机房|房间|教室|考场|房|号)?$");
    private static final Pattern BUILDING_ROOM_TOKEN = Pattern.compile("^(?:[\\u4e00-\\u9fa5A-Za-z0-9]{0,12}(?:楼|栋|馆|区|院|中心|机房|房间|教室|考场))\\s*\\d{3,4}(?:号机房|号房间|号教室|号房|机房|房间|教室|考场|房|号)?$");
    private static final Pattern CORE_ROOM_NUMBER = Pattern.compile("(?<!\\d)(\\d{3,4})(?!\\d)");
    private static final Pattern VALID_QQ_PATTERN = Pattern.compile("^\\d{5,15}$");

    // 无编号快捷指令（非引用回复）：已送/完（全核销）、退（全退回）、待发（查进度）
    private static final Pattern CMD_DELIVER_ALL = Pattern.compile("^(?:完|完成|已送|已送达|送达|送到|全部送达|全部完成|核销|搞定|done)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_UNCLAIM_ALL = Pattern.compile("^(?:退|退回|退单|全部退回|取消认领|释放)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CMD_STATUS = Pattern.compile("^(?:待发|待领|队列|看|余量|积压|进度|status|queue)$", Pattern.CASE_INSENSITIVE);

    // 引用回复时的无编号短语
    private static final Pattern REPLY_CLAIM = Pattern.compile("^(?:接单|接|认领|我去|我送|我来|claim|1)$", Pattern.CASE_INSENSITIVE);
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
            String action,          // claim | deliver | unclaim | deliver_all | unclaim_all | status | bind_rooms | unbind_rooms | duty_list
            Integer seqNo,          // 非引用单条指令的短序号
            String replyMessageId,  // 引用回复对应的机器人 message_id
            List<String> roomTokens,// bind_rooms / unbind_rooms 解析出的机房 token 列表
            String groupId,
            String senderName,
            String senderQq,
            String rawText
    ) {
        public ParsedCommand {
            roomTokens = roomTokens == null ? List.of() : List.copyOf(roomTokens);
        }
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
        return formatNewTaskMessage(task, List.of());
    }

    public String formatNewTaskMessage(LiveTrackerTask task, List<String> dutyVolunteerNames) {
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
        List<String> cleanDutyNames = dutyVolunteerNames == null ? List.of() : dutyVolunteerNames.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();

        StringBuilder sb = new StringBuilder();
        sb.append(icon).append("【").append(task.getTitle()).append("】任务 #").append(task.getSeqNo()).append('\n');
        sb.append("物资：").append(task.getItemLabel()).append('\n');
        sb.append("位置：").append(loc).append('\n');
        sb.append("选手：").append(teamLine).append('\n');
        sb.append("时间：").append(formatRelTime(task.getTriggerTimeSec())).append('\n');
        if (!cleanDutyNames.isEmpty()) {
            sb.append("值守：").append(String.join("、", cleanDutyNames)).append('\n');
        }
        sb.append("👉 群内回复「接 ").append(task.getSeqNo()).append("」认领，「已送 ").append(task.getSeqNo())
                .append("」核销（或直接引用本条回复「接」「已送」）\n");
        sb.append("🏷️ 下方小图标：空白=待认领 · 👌=配送中 · 👍=已送达");
        if (cleanDutyNames.isEmpty()) {
            sb.append("\n⚠️ 该机房暂无绑定志愿者，可回复房号绑定或直接「接 ").append(task.getSeqNo()).append("」");
        }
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
        sb.append("👉 辛苦啦！可发「待发」查看当前待派发任务");
        return sb.toString();
    }

    public String formatUnclaimAllMessage(String volunteerName, List<LiveTrackerTask> unclaimedTasks) {
        StringBuilder sb = new StringBuilder();
        sb.append("↩️ ").append(volunteerName).append(" 已退回名下全部 ").append(unclaimedTasks.size()).append(" 单至待认领队列：\n");
        for (LiveTrackerTask t : unclaimedTasks) {
            sb.append("• #").append(t.getSeqNo())
                    .append("  ").append(buildLocationDisplay(t))
                    .append("  ").append(t.getTeamName()).append('\n');
        }
        sb.append("👉 其他同学可发「接 编号」接手配送");
        return sb.toString();
    }

    public String formatQueueStatusMessage(Map<String, List<LiveTrackerTask>> pendingByRoom,
                                           List<LiveTrackerTask> pendingFirstBlood,
                                           int claimedCount) {
        int totalPendingRegular = pendingByRoom.values().stream().mapToInt(List::size).sum();
        StringBuilder sb = new StringBuilder();
        sb.append("📊【当前物资派发进度】\n");
        if (totalPendingRegular == 0) {
            sb.append("🍭 待认领棒棒糖/常规物资：0 单（全清！）\n");
        } else {
            sb.append("🍭 待认领棒棒糖/常规物资：共 ").append(totalPendingRegular).append(" 单\n");
            for (Map.Entry<String, List<LiveTrackerTask>> e : pendingByRoom.entrySet()) {
                List<String> seqs = e.getValue().stream().limit(5).map(t -> "#" + t.getSeqNo()).toList();
                sb.append("  • ").append(e.getKey()).append("：").append(e.getValue().size()).append(" 单");
                if (!seqs.isEmpty()) {
                    sb.append("（").append(String.join("、", seqs))
                            .append(e.getValue().size() > 5 ? " 等" : "").append("）");
                }
                sb.append('\n');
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
        sb.append("👉 回复「接 编号」认领，送完发「已送」全核销；发房号（如「242」）可绑定值守机房，发「值班」查值守表");
        return sb.toString();
    }

    public String formatBacklogRemindMessage(Map<String, List<LiveTrackerTask>> pendingByRoom,
                                             Map<String, Long> oldestMinutesByRoom) {
        return formatBacklogRemindMessage(pendingByRoom, oldestMinutesByRoom, Map.of());
    }

    public String formatBacklogRemindMessage(Map<String, List<LiveTrackerTask>> pendingByRoom,
                                             Map<String, Long> oldestMinutesByRoom,
                                             Map<String, List<String>> volunteersByRoom) {
        int total = pendingByRoom.values().stream().mapToInt(List::size).sum();
        StringBuilder sb = new StringBuilder();
        sb.append("🔔【待认领任务积压提醒】当前共有 ").append(total).append(" 单待认领：\n");
        for (Map.Entry<String, List<LiveTrackerTask>> e : pendingByRoom.entrySet()) {
            long waitMin = oldestMinutesByRoom.getOrDefault(e.getKey(), 0L);
            List<String> seqTags = e.getValue().stream().limit(5).map(t -> "#" + t.getSeqNo()).toList();
            List<String> vols = volunteersByRoom == null ? List.of() : volunteersByRoom.getOrDefault(e.getKey(), List.of());
            sb.append("• ").append(e.getKey()).append("：").append(e.getValue().size()).append(" 单");
            List<String> extras = new ArrayList<>();
            if (waitMin > 0) {
                extras.add("最早已等 " + waitMin + " 分钟");
            }
            if (!seqTags.isEmpty()) {
                extras.add("任务 " + String.join("、", seqTags) + (e.getValue().size() > 5 ? " 等" : ""));
            }
            if (!vols.isEmpty()) {
                extras.add("值守：" + String.join("、", vols));
            }
            if (!extras.isEmpty()) {
                sb.append("（").append(String.join(" · ", extras)).append("）");
            }
            sb.append('\n');
        }
        sb.append("👉 请对应机房志愿者回复「接 编号」认领，送完发「已送」核销\n");
        sb.append("🏷️ 下方小图标：空白=待认领 · 👌=配送中 · 👍=已送达");
        return sb.toString();
    }

    public String formatBindRoomsMessage(String volunteerName, List<String> boundRooms) {
        String roomDisplay = String.join("、", boundRooms);
        return "✅ 已为 " + volunteerName + " 绑定值守机房：" + roomDisplay
                + "（后续该机房新任务将自动 @ 你；换房请直接发新房号，退出请发「解绑」）";
    }

    public String formatUnbindRoomsMessage(String volunteerName, List<String> removedRooms, List<String> remainingRooms) {
        if (removedRooms == null || removedRooms.isEmpty()) {
            return "ℹ️ " + volunteerName + " 当前未绑定对应值守机房";
        }
        String removed = String.join("、", removedRooms);
        if (remainingRooms == null || remainingRooms.isEmpty()) {
            return "↩️ 已解除 " + volunteerName + " 的机房绑定（已移除：" + removed + "）";
        }
        return "↩️ 已解除 " + volunteerName + " 的部分机房绑定（已移除：" + removed
                + "；当前仍值守：" + String.join("、", remainingRooms) + "）";
    }

    public String formatDutyListMessage(Map<String, List<String>> volunteersByRoom) {
        StringBuilder sb = new StringBuilder();
        sb.append("📋【当前机房值守志愿者】\n");
        if (volunteersByRoom == null || volunteersByRoom.isEmpty()) {
            sb.append("暂无已绑定志愿者\n");
            sb.append("👉 群内直接发送房号（如「242」或「141 142」）即可绑定值守机房，新任务将自动 @ 你");
            return sb.toString();
        }
        for (Map.Entry<String, List<String>> e : volunteersByRoom.entrySet()) {
            sb.append("• ").append(e.getKey()).append("：").append(String.join("、", e.getValue())).append('\n');
        }
        sb.append("👉 发送新房号可换房，一次发多个（如「141 142」）可兼管，发「解绑」退出值守");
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
        return pushTaskNotification(session, task, eventType, message, useTestGroup, simulateOnly, List.of(), List.of());
    }

    /** 推送一条任务消息（支持可选 QQ 真实 @ 列表），按配置走 OneBot 与/或 Webhook，并写入 push_logs。 */
    public PushOutcome pushTaskNotification(LiveTrackerSession session,
                                            LiveTrackerTask task,
                                            String eventType,
                                            String message,
                                            boolean useTestGroup,
                                            boolean simulateOnly,
                                            List<String> mentionQqs,
                                            List<String> mentionNames) {
        Map<String, Object> cfg = session.getBotConfig() == null ? Map.of() : session.getBotConfig();
        String textWithMentionNames = prependReadableMentions(message, mentionNames, List.of());

        if (simulateOnly) {
            String target = resolveTargetGroupId(cfg, task == null ? null : task.getRoomName(),
                    task == null ? null : task.getLocationText(), true);
            saveLog(session.getId(), task, "simulated", eventType,
                    target.isEmpty() ? "模拟演练" : ("模拟→群 " + target), textWithMentionNames, "simulated", null, null);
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
                primary = sendOneBotGroupMessage(session.getId(), cfg, task, eventType, groupId, message, mentionQqs, mentionNames);
            } else {
                String errMsg = useTestGroup
                        ? "未配置测试发送群，为防止误发正式志愿者群已拦截"
                        : "未配置默认群号或分群路由";
                String logMsg = prependReadableMentions(message, mentionNames, sanitizeMentionQqs(mentionQqs));
                saveLog(session.getId(), task, "onebot", eventType, "未配置群号", logMsg,
                        "failed", errMsg, null);
                primary = new PushOutcome(false, "onebot", "", null, errMsg);
            }
        }

        if (webhookEnabled) {
            PushOutcome wh = sendWebhookMessage(session.getId(), cfg, task, eventType, textWithMentionNames);
            if (primary == null) {
                primary = wh;
            }
        }

        if (primary == null) {
            saveLog(session.getId(), task, "simulated", eventType, "未启用外部通道", textWithMentionNames,
                    "simulated", null, null);
            return new PushOutcome(true, "simulated", "", null, null);
        }
        return primary;
    }

    /** 直接向指定 QQ 群发回执/测试消息（通过 OneBot v11 HTTP API，无 @）。 */
    public PushOutcome sendOneBotGroupMessage(Long sessionId,
                                              Map<String, Object> cfg,
                                              LiveTrackerTask task,
                                              String eventType,
                                              String groupId,
                                              String message) {
        return sendOneBotGroupMessage(sessionId, cfg, task, eventType, groupId, message, List.of(), List.of());
    }

    /** 直接向指定 QQ 群发消息（支持 OneBot v11 标准 at 消息段数组真实 @ 指定志愿者）。 */
    @SuppressWarnings("unchecked")
    public PushOutcome sendOneBotGroupMessage(Long sessionId,
                                              Map<String, Object> cfg,
                                              LiveTrackerTask task,
                                              String eventType,
                                              String groupId,
                                              String message,
                                              List<String> mentionQqs,
                                              List<String> mentionNames) {
        List<String> validQqs = sanitizeMentionQqs(mentionQqs);
        String logMessage = prependReadableMentions(message, mentionNames, validQqs);

        String baseUrl = strOrEmpty(cfg.get("onebot_http_url")).trim().replaceAll("/+$", "");
        String token = strOrEmpty(cfg.get("onebot_access_token")).trim();
        if (baseUrl.isEmpty()) {
            saveLog(sessionId, task, "onebot", eventType, groupId, logMessage, "failed", "未配置 OneBot HTTP 地址", null);
            return new PushOutcome(false, "onebot", groupId, null, "未配置 OneBot HTTP 地址");
        }
        try {
            long gid = Long.parseLong(groupId.trim());
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("group_id", gid);
            String safeMessage = message == null ? "" : message;
            if (!validQqs.isEmpty()) {
                List<Map<String, Object>> segments = new ArrayList<>();
                for (int i = 0; i < validQqs.size(); i++) {
                    segments.add(Map.of("type", "at", "data", Map.of("qq", validQqs.get(i))));
                    segments.add(Map.of("type", "text", "data", Map.of("text", i < validQqs.size() - 1 ? " " : "\n")));
                }
                segments.add(Map.of("type", "text", "data", Map.of("text", safeMessage)));
                payload.put("message", segments);
            } else {
                payload.put("message", safeMessage);
            }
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
                saveLog(sessionId, task, "onebot", eventType, groupId, logMessage, statusStr, err, remoteMsgId);
                return new PushOutcome("sent".equals(statusStr), "onebot", groupId, remoteMsgId, err);
            }
            String err = "HTTP " + resp.statusCode();
            saveLog(sessionId, task, "onebot", eventType, groupId, logMessage, "failed", err, null);
            return new PushOutcome(false, "onebot", groupId, null, err);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            String err = e.getClass().getSimpleName() + ": " + strOrEmpty(e.getMessage());
            log.warn("OneBot 推送失败 (session={}, group={}): {}", sessionId, groupId, err);
            saveLog(sessionId, task, "onebot", eventType, groupId, logMessage, "failed", err, null);
            return new PushOutcome(false, "onebot", groupId, null, err);
        }
    }

    /** 校验单个 QQ 号是否为合法的 5~15 位纯数字。 */
    public static boolean isValidQq(String qq) {
        return qq != null && VALID_QQ_PATTERN.matcher(qq.trim()).matches();
    }

    /** 过滤并去重合法 QQ 号（5~15 位纯数字），用于 OneBot v11 at 消息段。 */
    public static List<String> sanitizeMentionQqs(Collection<String> rawQqs) {
        if (rawQqs == null || rawQqs.isEmpty()) return List.of();
        LinkedHashSet<String> valid = new LinkedHashSet<>();
        for (String q : rawQqs) {
            if (q == null) continue;
            String trimmed = q.trim();
            if (VALID_QQ_PATTERN.matcher(trimmed).matches()) {
                valid.add(trimmed);
            }
        }
        return new ArrayList<>(valid);
    }

    private static String prependReadableMentions(String message, List<String> mentionNames, List<String> validQqs) {
        List<String> cleanNames = mentionNames == null ? List.of() : mentionNames.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
        List<String> cleanQqs = validQqs == null ? List.of() : validQqs;
        if (cleanNames.isEmpty() && cleanQqs.isEmpty()) {
            return message;
        }
        StringBuilder prefix = new StringBuilder();
        if (!cleanNames.isEmpty()) {
            for (int i = 0; i < cleanNames.size(); i++) {
                if (i > 0) prefix.append(' ');
                prefix.append('@').append(cleanNames.get(i));
            }
        }
        if (!cleanQqs.isEmpty()) {
            if (prefix.length() > 0) prefix.append(' ');
            prefix.append("[AT:").append(String.join(",", cleanQqs)).append(']');
        }
        return prefix.append('\n').append(message == null ? "" : message).toString();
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
            return new ParsedCommand("claim", seq, replyMsgId, List.of(), groupId, senderName, senderQq, cleanText);
        }
        seq = matchNumber(CMD_DELIVER_PREFIX, cleanText);
        if (seq == null) seq = matchNumber(CMD_DELIVER_SUFFIX, cleanText);
        if (seq != null) {
            return new ParsedCommand("deliver", seq, replyMsgId, List.of(), groupId, senderName, senderQq, cleanText);
        }
        seq = matchNumber(CMD_UNCLAIM_PREFIX, cleanText);
        if (seq == null) seq = matchNumber(CMD_UNCLAIM_SUFFIX, cleanText);
        if (seq != null) {
            return new ParsedCommand("unclaim", seq, replyMsgId, List.of(), groupId, senderName, senderQq, cleanText);
        }

        // 2. 若为引用回复机器人消息，支持无编号短语「接」「已送/完」「退回」
        if (replyMsgId != null && !replyMsgId.isBlank()) {
            if (REPLY_CLAIM.matcher(cleanText).matches()) {
                return new ParsedCommand("claim", null, replyMsgId, List.of(), groupId, senderName, senderQq, cleanText);
            }
            if (REPLY_DELIVER.matcher(cleanText).matches()) {
                return new ParsedCommand("deliver", null, replyMsgId, List.of(), groupId, senderName, senderQq, cleanText);
            }
            if (REPLY_UNCLAIM.matcher(cleanText).matches()) {
                return new ParsedCommand("unclaim", null, replyMsgId, List.of(), groupId, senderName, senderQq, cleanText);
            }
        }

        // 3. 志愿者分机房绑定 / 解绑 / 值班表查询指令
        ParsedCommand roomCmd = tryParseRoomVolunteerCommand(cleanText, groupId, senderName, senderQq);
        if (roomCmd != null) {
            return roomCmd;
        }

        // 4. 无引用无编号的全局快捷指令：已送/完（名下全核销）、退（名下全退回）、待发（查进度）
        if (CMD_DELIVER_ALL.matcher(cleanText).matches()) {
            return new ParsedCommand("deliver_all", null, null, List.of(), groupId, senderName, senderQq, cleanText);
        }
        if (CMD_UNCLAIM_ALL.matcher(cleanText).matches()) {
            return new ParsedCommand("unclaim_all", null, null, List.of(), groupId, senderName, senderQq, cleanText);
        }
        if (CMD_STATUS.matcher(cleanText).matches()) {
            return new ParsedCommand("status", null, null, List.of(), groupId, senderName, senderQq, cleanText);
        }
        return null;
    }

    private ParsedCommand tryParseRoomVolunteerCommand(String cleanText,
                                                       String groupId,
                                                       String senderName,
                                                       String senderQq) {
        // 3a. 值班表查询（先于显式前缀绑定，防止「值守」「房间」「机房」冲突）
        if (CMD_DUTY_LIST.matcher(cleanText).matches()) {
            return new ParsedCommand("duty_list", null, null, List.of(), groupId, senderName, senderQq, cleanText);
        }

        // 3b. 解绑（无参数表示全部解绑；带参数表示按机房局部解绑）
        if (CMD_UNBIND_BARE.matcher(cleanText).matches()) {
            return new ParsedCommand("unbind_rooms", null, null, List.of(), groupId, senderName, senderQq, cleanText);
        }
        Matcher unbindCompact = CMD_UNBIND_COMPACT.matcher(cleanText);
        if (unbindCompact.matches()) {
            List<String> tokens = splitRoomTokens(unbindCompact.group(1), false);
            if (!tokens.isEmpty()) {
                return new ParsedCommand("unbind_rooms", null, null, tokens, groupId, senderName, senderQq, cleanText);
            }
        }
        Matcher unbindArgs = CMD_UNBIND_ARGS.matcher(cleanText);
        if (unbindArgs.matches()) {
            List<String> tokens = splitRoomTokens(unbindArgs.group(1), false);
            if (!tokens.isEmpty()) {
                return new ParsedCommand("unbind_rooms", null, null, tokens, groupId, senderName, senderQq, cleanText);
            }
            return null;
        }

        // 3c. 显式前缀绑定：我在 242 / 绑定 141 142 / 值守 1号学院楼 242
        Matcher bindPrefix = CMD_BIND_PREFIX.matcher(cleanText);
        if (bindPrefix.matches()) {
            List<String> tokens = splitRoomTokens(bindPrefix.group(1), false);
            if (!tokens.isEmpty()) {
                return new ParsedCommand("bind_rooms", null, null, tokens, groupId, senderName, senderQq, cleanText);
            }
            return null;
        }

        // 3d. 纯房号直发：242 / 242房 / 141 142 / 141、142 / 1号学院楼 242（严禁把 1~2 位纯数字识别为房号）
        List<String> bareTokens = splitRoomTokens(cleanText, true);
        if (!bareTokens.isEmpty()) {
            return new ParsedCommand("bind_rooms", null, null, bareTokens, groupId, senderName, senderQq, cleanText);
        }
        return null;
    }

    /**
     * 拆解多个机房 token，支持带空格的楼栋房号（如 "1号学院楼 242"），最多返回 10 个去重后的标准化 token。
     */
    public static List<String> splitRoomTokens(String rawArgs, boolean strictBareOnly) {
        if (rawArgs == null || rawArgs.isBlank()) return List.of();
        String normalized = rawArgs.trim().replaceAll("\\s+", " ");
        // 保护“楼栋/机房词 + 空格 + 3~4位房号”内部的空格（如 "1号学院楼 242"、"机房 242"），同时不粘连 "141房 142"
        String protectedText = normalized.replaceAll(
                "(?:(?<=[楼栋区馆中心院室])|(?<=机房|房间|考场|教室))\\s+(?=\\d{3,4}(?:号机房|号房间|号教室|号房|机房|房间|教室|考场|房|号)?(?:[\\s,，、/;；+&]|$))",
                "\u0001");
        String splitRegex = strictBareOnly
                ? "[\\s,，、/;；+&]+"
                : "[\\s,，、/;；+&]+|(?<=\\d)\\s*[和与跟]\\s*(?=\\d)";
        String[] parts = protectedText.split(splitRegex);
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String rawPart : parts) {
            if (rawPart == null || rawPart.isBlank()) continue;
            String part = rawPart.replace('\u0001', ' ').trim();
            if (part.isEmpty()) continue;

            if (strictBareOnly) {
                if (!BARE_ROOM_NUMBER_TOKEN.matcher(part).matches()
                        && !BUILDING_ROOM_TOKEN.matcher(part).matches()) {
                    return List.of();
                }
            } else {
                // 显式前缀下同样收紧：必须包含有效 3~4 位房号且不含多余闲聊后缀
                // 防止「我在机房门口」「我在考场外」「我在242门口等外卖」等闲聊整句被误判为 bind_rooms
                boolean validRoomToken = BARE_ROOM_NUMBER_TOKEN.matcher(part).matches()
                        || ALPHA_ROOM_TOKEN.matcher(part).matches()
                        || BUILDING_ROOM_TOKEN.matcher(part).matches();
                if (!validRoomToken) {
                    return List.of();
                }
            }

            String cleaned = cleanRoomToken(part);
            if (!cleaned.isEmpty()) {
                out.add(cleaned);
                if (out.size() >= 10) break;
            }
        }
        return new ArrayList<>(out);
    }

    /** 清理单个房号 token 尾部的无意义后缀（号/房/机房/房间/教室/考场），保留楼栋前缀。 */
    public static String cleanRoomToken(String raw) {
        if (raw == null) return "";
        String s = raw.trim().replaceAll("\\s+", " ");
        s = s.replaceAll("^(?:机房|房间|房)(?=\\s*\\d)", "").trim();
        s = s.replaceAll("(?:号机房|号房间|号教室|号房|机房|房间|教室|考场|房|号)$", "").trim();
        return s.replaceAll("\\s+", " ");
    }

    /**
     * 提取机房名中的 3~4 位核心房号（先截断 # 后的座位号，使用数字边界避免 141 误匹配 1141）。
     */
    public static String extractRoomNumber(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        int hashIdx = s.indexOf('#');
        if (hashIdx >= 0) {
            s = s.substring(0, hashIdx).trim();
        }
        Matcher m = CORE_ROOM_NUMBER.matcher(s);
        String last = null;
        while (m.find()) {
            last = m.group(1);
        }
        return last;
    }

    /**
     * 将输入机房 token 结合会话已知机房列表规范化：
     * 优先精确匹配，其次按 3~4 位核心房号边界匹配（如 "242" -> "1号学院楼 242"），未命中保留清理后的 token。
     */
    public static String normalizeRoomKeyForSession(String rawToken, Collection<String> knownRooms) {
        String cleaned = cleanRoomToken(rawToken);
        if (cleaned.isEmpty()) return "";
        if (knownRooms == null || knownRooms.isEmpty()) return cleaned;

        String cleanedCompact = cleaned.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        for (String known : knownRooms) {
            if (known == null || known.isBlank()) continue;
            String kTrim = known.trim();
            if (kTrim.equalsIgnoreCase(cleaned)
                    || kTrim.replaceAll("\\s+", "").toLowerCase(Locale.ROOT).equals(cleanedCompact)) {
                return kTrim;
            }
        }

        String tokenNum = extractRoomNumber(cleaned);
        if (tokenNum != null) {
            for (String known : knownRooms) {
                if (known == null || known.isBlank()) continue;
                String knownNum = extractRoomNumber(known);
                if (tokenNum.equals(knownNum)) {
                    return known.trim();
                }
            }
        } else {
            List<String> partialMatches = new ArrayList<>();
            for (String known : knownRooms) {
                if (known == null || known.isBlank()) continue;
                if (known.toLowerCase(Locale.ROOT).contains(cleaned.toLowerCase(Locale.ROOT))) {
                    partialMatches.add(known.trim());
                }
            }
            if (partialMatches.size() == 1) {
                return partialMatches.get(0);
            }
        }
        return cleaned;
    }

    /**
     * 双向机房规范匹配：精确相等 OR 双方提取出的 3~4 位核心房号相等（141 绝不误匹配 1141）。
     */
    public static boolean roomKeysMatch(String roomA, String roomB) {
        if (roomA == null || roomB == null) return false;
        String a = cleanRoomToken(roomA);
        String b = cleanRoomToken(roomB);
        if (a.isEmpty() || b.isEmpty()) return false;
        if ("未分配机房".equals(a) || "未分配座位".equals(a) || "未分配机房".equals(b) || "未分配座位".equals(b)) {
            return false;
        }
        if (a.equalsIgnoreCase(b)
                || a.replaceAll("\\s+", "").equalsIgnoreCase(b.replaceAll("\\s+", ""))) {
            return true;
        }
        String numA = extractRoomNumber(a);
        String numB = extractRoomNumber(b);
        return numA != null && numA.equals(numB);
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

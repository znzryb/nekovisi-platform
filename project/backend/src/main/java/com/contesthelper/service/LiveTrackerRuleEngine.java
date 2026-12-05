package com.contesthelper.service;

import java.util.*;

/**
 * 纯函数式实时追踪任务规则引擎：
 * 给定标准化数据集（问题、队伍、有效提交）与规则列表，确定性生成期望的派发任务清单。
 *
 * <p>与前端 {@code liveTrackerEngine.ts} 保持 100% 一致语义：
 * <ul>
 *   <li>每支队伍每道题只取最早一条 AC（按 timeSec ASC，同秒按 submissionId 数值/字典序 ASC）</li>
 *   <li>支持 {@code first_blood}（全场唯一或按组别，独立开关打星队，默认包含打星队）</li>
 *   <li>支持 {@code milestone}（每满 N 题循环触发或指定题数列表，跨档自动逐条补齐，默认包含打星队）</li>
 *   <li>支持 {@code problem_balloon}（普通每题气球，供常规 ICPC 赛按需开启）</li>
 *   <li>封榜不影响规则触发（始终基于全量已判提交）</li>
 * </ul>
 */
public final class LiveTrackerRuleEngine {

    private LiveTrackerRuleEngine() {
    }

    public record DesiredTask(
            String dedupeKey,
            String ruleId,
            String ruleType,
            String title,
            String itemLabel,
            String problemId,
            String problemLabel,
            String problemColor,
            Integer milestoneCount,
            String teamId,
            String teamName,
            String teamOrg,
            String teamGroup,
            boolean teamStarred,
            Long roomId,
            String roomName,
            Long seatId,
            Integer seatNo,
            Integer seatX,
            Integer seatY,
            String locationText,
            String submissionId,
            int triggerTimeSec,
            boolean notifyEnabled
    ) {
    }

    /** 2026 东华萌新赛默认规则预设：首 A 金色字母气球（含打星）+ 每过 3 题棒棒糖（含打星，库存 200） */
    public static List<Map<String, Object>> defaultFreshmen2026Rules() {
        List<Map<String, Object>> rules = new ArrayList<>();

        Map<String, Object> fb = new LinkedHashMap<>();
        fb.put("id", "rule-first-blood");
        fb.put("type", "first_blood");
        fb.put("name", "首 A 气球");
        fb.put("enabled", true);
        fb.put("item_label", "16寸金色字母气球");
        fb.put("first_blood_scope", "global");
        fb.put("include_starred", true);
        fb.put("notify_enabled", true);
        rules.add(fb);

        Map<String, Object> ms = new LinkedHashMap<>();
        ms.put("id", "rule-lollipop");
        ms.put("type", "milestone");
        ms.put("name", "过题棒棒糖");
        ms.put("enabled", true);
        ms.put("item_label", "水果味棒棒糖 ×1");
        ms.put("milestone_mode", "every_n");
        ms.put("milestone_step", 3);
        ms.put("milestone_targets", List.of(3, 6, 9));
        ms.put("stock_limit", 200);
        ms.put("include_starred", true);
        // 棒棒糖默认静默入库排队，不逐条刷群，由志愿者在群里发「领」按机房批量顺路拉取
        ms.put("notify_enabled", false);
        rules.add(ms);

        Map<String, Object> pb = new LinkedHashMap<>();
        pb.put("id", "rule-problem-balloon");
        pb.put("type", "problem_balloon");
        pb.put("name", "每题普通气球");
        pb.put("enabled", false);
        pb.put("item_label", "题目对应色气球");
        pb.put("include_starred", true);
        pb.put("notify_enabled", false);
        rules.add(pb);

        return rules;
    }

    /** 默认机器人配置 */
    public static Map<String, Object> defaultBotConfig() {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("onebot_enabled", false);
        cfg.put("onebot_http_url", "http://127.0.0.1:3000");
        cfg.put("onebot_access_token", "");
        cfg.put("onebot_webhook_secret", "");
        cfg.put("default_group_id", "");
        cfg.put("test_group_id", "");
        cfg.put("room_group_routes", new ArrayList<>());
        cfg.put("replay_send_mode", "silent");
        cfg.put("replay_throttle_ms", 1500);
        cfg.put("reply_ack_enabled", true);
        // 按需领单（Pull）& 表态状态图标 & 积压/超时轻提醒配置
        cfg.put("pull_batch_size", 4);
        cfg.put("pull_max_per_volunteer", 8);
        cfg.put("emoji_react_enabled", true);
        cfg.put("emoji_claimed_id", "124");
        cfg.put("emoji_delivered_id", "9989");
        cfg.put("backlog_remind_enabled", true);
        cfg.put("backlog_remind_minutes", 3);
        cfg.put("backlog_remind_count", 5);
        cfg.put("backlog_remind_cooldown_sec", 120);
        cfg.put("overdue_remind_enabled", true);
        cfg.put("overdue_remind_minutes", 10);
        cfg.put("webhook_enabled", false);
        cfg.put("webhook_type", "wecom");
        cfg.put("webhook_url", "");
        cfg.put("webhook_secret", "");
        cfg.put("location_regex", "(\\d{3})[-#_\\s]+(\\d{1,3})");
        cfg.put("sound_enabled", true);
        return cfg;
    }

    /**
     * 计算截止到 {@code maxTimeSec}（为 null 表示不限制）的期望任务清单。
     */
    public static List<DesiredTask> evaluate(LiveTrackerDataset dataset,
                                             List<Map<String, Object>> rules,
                                             Integer maxTimeSec) {
        if (dataset == null || rules == null || rules.isEmpty()) {
            return List.of();
        }
        Map<String, LiveTrackerDataset.ProblemItem> probMap = new LinkedHashMap<>();
        if (dataset.problems() != null) {
            for (LiveTrackerDataset.ProblemItem p : dataset.problems()) {
                probMap.put(p.id(), p);
            }
        }
        Map<String, LiveTrackerDataset.TeamItem> teamMap = new LinkedHashMap<>();
        if (dataset.teams() != null) {
            for (LiveTrackerDataset.TeamItem t : dataset.teams()) {
                teamMap.put(t.id(), t);
            }
        }

        // 1. 过滤有效 AC 并按 (timeSec, submissionId) 升序排序
        List<LiveTrackerDataset.SubmissionItem> acSubs = new ArrayList<>();
        if (dataset.submissions() != null) {
            for (LiveTrackerDataset.SubmissionItem s : dataset.submissions()) {
                if (!s.solved()) continue;
                if (s.timeSec() < 0) continue;
                if (maxTimeSec != null && s.timeSec() > maxTimeSec) continue;
                LiveTrackerDataset.TeamItem team = teamMap.get(s.teamId());
                if (team == null || team.hidden()) continue;
                if (!probMap.containsKey(s.problemId())) continue;
                acSubs.add(s);
            }
        }
        acSubs.sort(LiveTrackerRuleEngine::compareSub);

        // 2. 每支队伍每道题只保留最早一次 AC
        Map<String, LiveTrackerDataset.SubmissionItem> firstAcPerTeamProb = new LinkedHashMap<>();
        Map<String, List<LiveTrackerDataset.SubmissionItem>> teamAcList = new LinkedHashMap<>();
        for (LiveTrackerDataset.SubmissionItem s : acSubs) {
            String key = s.teamId() + "\u0000" + s.problemId();
            if (!firstAcPerTeamProb.containsKey(key)) {
                firstAcPerTeamProb.put(key, s);
                teamAcList.computeIfAbsent(s.teamId(), k -> new ArrayList<>()).add(s);
            }
        }

        List<DesiredTask> desired = new ArrayList<>();

        for (Map<String, Object> rule : rules) {
            if (!boolVal(rule.get("enabled"), false)) {
                continue;
            }
            String ruleId = strOr(rule.get("id"), "rule");
            String ruleType = strOr(rule.get("type"), "").trim().toLowerCase(Locale.ROOT);
            String ruleName = strOr(rule.get("name"), ruleType);
            String itemLabel = strOr(rule.get("item_label"), ruleName);
            boolean includeStarred = boolVal(rule.get("include_starred"), true);
            boolean notifyEnabled = boolVal(rule.get("notify_enabled"), true);

            switch (ruleType) {
                case "first_blood" -> {
                    String scope = strOr(rule.get("first_blood_scope"), "global").trim().toLowerCase(Locale.ROOT);
                    // scopeKey + problemId -> earliest AC submission
                    Map<String, LiveTrackerDataset.SubmissionItem> winners = new LinkedHashMap<>();
                    for (LiveTrackerDataset.SubmissionItem s : firstAcPerTeamProb.values()) {
                        LiveTrackerDataset.TeamItem team = teamMap.get(s.teamId());
                        if (team == null || (!includeStarred && team.starred())) continue;
                        String scopeKey = "group".equals(scope)
                                ? (team.group() != null && !team.group().isBlank() ? team.group().trim() : "未分组")
                                : "global";
                        String winKey = scopeKey + "\u0000" + s.problemId();
                        winners.putIfAbsent(winKey, s);
                    }
                    for (Map.Entry<String, LiveTrackerDataset.SubmissionItem> e : winners.entrySet()) {
                        String[] parts = e.getKey().split("\u0000", 2);
                        String scopeKey = parts[0];
                        LiveTrackerDataset.SubmissionItem sub = e.getValue();
                        LiveTrackerDataset.TeamItem team = teamMap.get(sub.teamId());
                        LiveTrackerDataset.ProblemItem prob = probMap.get(sub.problemId());
                        if (team == null || prob == null) continue;
                        String dedupeKey = "fb:" + ruleId + ":" + scopeKey + ":" + prob.id() + ":" + team.id();
                        String titlePrefix = "group".equals(scope) ? (ruleName + "（" + scopeKey + "）") : ruleName;
                        String title = titlePrefix + " · " + prob.label() + " 题";
                        String resolvedItem = itemLabel.contains(prob.label())
                                ? itemLabel
                                : (itemLabel + " " + prob.label());
                        desired.add(buildTask(dedupeKey, ruleId, "first_blood", title, resolvedItem,
                                prob, null, team, sub, notifyEnabled));
                    }
                }
                case "milestone" -> {
                    String mode = strOr(rule.get("milestone_mode"), "every_n").trim().toLowerCase(Locale.ROOT);
                    int step = Math.max(1, intVal(rule.get("milestone_step"), 3));
                    Set<Integer> explicitTargets = parseIntSet(rule.get("milestone_targets"));

                    for (Map.Entry<String, List<LiveTrackerDataset.SubmissionItem>> e : teamAcList.entrySet()) {
                        LiveTrackerDataset.TeamItem team = teamMap.get(e.getKey());
                        if (team == null || (!includeStarred && team.starred())) continue;
                        List<LiveTrackerDataset.SubmissionItem> solves = e.getValue();
                        for (int idx = 0; idx < solves.size(); idx++) {
                            int solvedCount = idx + 1;
                            boolean hit = "explicit".equals(mode)
                                    ? explicitTargets.contains(solvedCount)
                                    : (solvedCount % step == 0);
                            if (!hit) continue;
                            LiveTrackerDataset.SubmissionItem sub = solves.get(idx);
                            LiveTrackerDataset.ProblemItem prob = probMap.get(sub.problemId());
                            if (prob == null) continue;
                            String dedupeKey = "ms:" + ruleId + ":" + team.id() + ":" + solvedCount;
                            String title = ruleName + " · 第 " + solvedCount + " 题（" + prob.label() + "）";
                            desired.add(buildTask(dedupeKey, ruleId, "milestone", title, itemLabel,
                                    prob, solvedCount, team, sub, notifyEnabled));
                        }
                    }
                }
                case "problem_balloon" -> {
                    for (LiveTrackerDataset.SubmissionItem sub : firstAcPerTeamProb.values()) {
                        LiveTrackerDataset.TeamItem team = teamMap.get(sub.teamId());
                        LiveTrackerDataset.ProblemItem prob = probMap.get(sub.problemId());
                        if (team == null || prob == null) continue;
                        if (!includeStarred && team.starred()) continue;
                        String dedupeKey = "pb:" + ruleId + ":" + team.id() + ":" + prob.id();
                        String title = ruleName + " · " + prob.label() + " 题";
                        String resolvedItem = itemLabel + "（" + prob.label() + "）";
                        desired.add(buildTask(dedupeKey, ruleId, "problem_balloon", title, resolvedItem,
                                prob, null, team, sub, notifyEnabled));
                    }
                }
                default -> {
                    // 未知规则类型忽略
                }
            }
        }

        desired.sort(Comparator.comparingInt(DesiredTask::triggerTimeSec)
                .thenComparing(t -> "first_blood".equals(t.ruleType()) ? 0 : ("milestone".equals(t.ruleType()) ? 1 : 2))
                .thenComparing(DesiredTask::dedupeKey));
        return desired;
    }

    /** 返回某条 first_blood 任务对应的“归属槽位键”（不含 teamId），用于检测首 A 易主。 */
    public static String firstBloodSlotKey(String dedupeKey) {
        if (dedupeKey == null || !dedupeKey.startsWith("fb:")) return null;
        int lastColon = dedupeKey.lastIndexOf(':');
        return lastColon > 3 ? dedupeKey.substring(0, lastColon) : dedupeKey;
    }

    private static DesiredTask buildTask(String dedupeKey,
                                         String ruleId,
                                         String ruleType,
                                         String title,
                                         String itemLabel,
                                         LiveTrackerDataset.ProblemItem prob,
                                         Integer milestoneCount,
                                         LiveTrackerDataset.TeamItem team,
                                         LiveTrackerDataset.SubmissionItem sub,
                                         boolean notifyEnabled) {
        return new DesiredTask(
                dedupeKey,
                ruleId,
                ruleType,
                title,
                itemLabel,
                prob.id(),
                prob.label(),
                prob.color(),
                milestoneCount,
                team.id(),
                team.name(),
                team.org(),
                team.group(),
                team.starred(),
                team.roomId(),
                team.roomName(),
                team.seatId(),
                team.seatNo(),
                team.seatX(),
                team.seatY(),
                team.locationText(),
                sub.id(),
                sub.timeSec(),
                notifyEnabled
        );
    }

    public static int compareSub(LiveTrackerDataset.SubmissionItem a, LiveTrackerDataset.SubmissionItem b) {
        int c = Integer.compare(a.timeSec(), b.timeSec());
        if (c != 0) return c;
        Long na = tryParseLong(a.id());
        Long nb = tryParseLong(b.id());
        if (na != null && nb != null) {
            return Long.compare(na, nb);
        }
        return String.valueOf(a.id()).compareTo(String.valueOf(b.id()));
    }

    private static Long tryParseLong(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean boolVal(Object o, boolean def) {
        if (o == null) return def;
        if (o instanceof Boolean b) return b;
        return "true".equalsIgnoreCase(String.valueOf(o).trim());
    }

    private static int intVal(Object o, int def) {
        if (o == null) return def;
        if (o instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String strOr(Object o, String def) {
        if (o == null) return def;
        String s = String.valueOf(o);
        return s.isBlank() ? def : s;
    }

    private static Set<Integer> parseIntSet(Object o) {
        Set<Integer> out = new LinkedHashSet<>();
        if (o instanceof Collection<?> col) {
            for (Object item : col) {
                int v = intVal(item, -1);
                if (v > 0) out.add(v);
            }
        } else if (o instanceof String s && !s.isBlank()) {
            for (String part : s.split("[,，\\s]+")) {
                int v = intVal(part, -1);
                if (v > 0) out.add(v);
            }
        }
        return out;
    }
}

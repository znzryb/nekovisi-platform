package com.contesthelper.service;

import com.contesthelper.exception.ApiException;
import java.util.*;

/** Independent quotas for each medal, shared by every scoreboard consumer. */
public final class MedalPolicy {
    private MedalPolicy() {}

    /** 构建单个正式组的默认百分比配额（金 10% / 银 20% / 铜 30%，上限 0 表示不封顶）。 */
    public static Map<String, Object> defaultGroupConfig() {
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("gold", 10);
        g.put("gold_max", 0);
        g.put("silver", 20);
        g.put("silver_max", 0);
        g.put("bronze", 30);
        g.put("bronze_max", 0);
        return g;
    }

    /**
     * 统一默认奖牌配置（单一真源）：
     * - 当存在 >= 2 个有效非打星正式组时，默认按组别独立评奖（每组 10% / 20% / 30%）；
     * - 否则（无分组或仅 1 个正式组）默认全局统一评奖（10% / 20% / 30%）。
     */
    public static Map<String, Object> defaultConfig(Collection<String> officialGroups) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", "percent");
        m.put("gold", 10);
        m.put("silver", 20);
        m.put("bronze", 30);

        List<String> cleaned = sanitizeGroupNames(officialGroups);
        if (cleaned.size() > 1) {
            Map<String, Object> groups = new LinkedHashMap<>();
            for (String group : cleaned) {
                groups.put(group, defaultGroupConfig());
            }
            m.put("groups", groups);
        }
        return m;
    }

    /**
     * 规范化奖牌配置副本：深拷贝 groups，若 groups 为空 Map 则移除该空键，
     * 避免把空 groups 误判为分组评奖。
     */
    public static Map<String, Object> normalizeConfig(Map<String, Object> config) {
        if (config == null || config.isEmpty()) {
            return null;
        }
        Map<String, Object> copy = new LinkedHashMap<>(config);
        Object rawGroups = copy.get("groups");
        if (rawGroups instanceof Map<?, ?> map) {
            if (map.isEmpty()) {
                copy.remove("groups");
            } else {
                Map<String, Object> normalizedGroups = new LinkedHashMap<>();
                for (var entry : map.entrySet()) {
                    if (entry.getKey() == null) {
                        continue;
                    }
                    String key = String.valueOf(entry.getKey()).trim();
                    if (key.isEmpty()) {
                        continue;
                    }
                    if (entry.getValue() instanceof Map<?, ?> local) {
                        Map<String, Object> localCopy = new LinkedHashMap<>();
                        for (var le : local.entrySet()) {
                            if (le.getKey() != null) {
                                localCopy.put(String.valueOf(le.getKey()), le.getValue());
                            }
                        }
                        normalizedGroups.put(key, localCopy);
                    }
                }
                if (normalizedGroups.isEmpty()) {
                    copy.remove("groups");
                } else {
                    copy.put("groups", normalizedGroups);
                }
            }
        } else if (rawGroups == null) {
            copy.remove("groups");
        }
        return copy.isEmpty() ? null : copy;
    }

    /**
     * 解析实际生效的奖牌配置：
     * - 用户已显式配置（非 null 且非空 Map）→ 严格尊重显式配置（无论是显式全局还是显式分组）；
     * - 未配置（null 或空 Map）→ 按正式组复用默认分组策略（>=2 个正式组自动分组，否则全局）。
     */
    public static Map<String, Object> resolveEffectiveConfig(Map<String, Object> configured,
                                                             Collection<String> officialGroups) {
        Map<String, Object> normalized = normalizeConfig(configured);
        if (normalized != null) {
            return normalized;
        }
        return defaultConfig(officialGroups);
    }

    /** 从榜单行中提取非打星且非空的正式组名（去重保序）。 */
    public static List<String> extractOfficialGroupsFromRows(List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (Map<String, Object> row : rows) {
            if (row == null || Boolean.TRUE.equals(row.get("starred"))) {
                continue;
            }
            Object raw = row.get("group");
            if (raw != null) {
                String g = String.valueOf(raw).trim();
                if (!g.isEmpty()) {
                    out.add(g);
                }
            }
        }
        return new ArrayList<>(out);
    }

    /** 规范化比较两份奖牌配置是否语义等价（忽略数字装箱类型差异如 Integer vs Long）。 */
    public static boolean configsEqual(Map<String, Object> a, Map<String, Object> b) {
        Map<String, Object> na = normalizeConfig(a);
        Map<String, Object> nb = normalizeConfig(b);
        if (na == null && nb == null) {
            return true;
        }
        if (na == null || nb == null) {
            return false;
        }
        return Objects.equals(canonicalValue(na), canonicalValue(nb));
    }

    private static Object canonicalValue(Object v) {
        if (v instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isFinite(d) && d == Math.rint(d) && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE) {
                return n.longValue();
            }
            return d;
        }
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new TreeMap<>();
            for (var e : m.entrySet()) {
                if (e.getKey() != null) {
                    out.put(String.valueOf(e.getKey()), canonicalValue(e.getValue()));
                }
            }
            return out;
        }
        if (v instanceof List<?> l) {
            List<Object> out = new ArrayList<>(l.size());
            for (Object item : l) {
                out.add(canonicalValue(item));
            }
            return out;
        }
        return v;
    }

    private static List<String> sanitizeGroupNames(Collection<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String g : raw) {
            if (g != null && !g.isBlank()) {
                out.add(g.trim());
            }
        }
        return new ArrayList<>(out);
    }

    public static List<Map<String, Object>> calculate(List<Map<String, Object>> rows, Map<String, Object> config) {
        if (rows == null || rows.isEmpty()) {
            return new ArrayList<>();
        }
        Map<String, Object> policy = resolveEffectiveConfig(config, extractOfficialGroupsFromRows(rows));
        boolean percent = !"count".equals(policy.get("mode"));
        Map<?, ?> groups = policy.get("groups") instanceof Map<?, ?> map ? map : Map.of();
        Map<String, List<Integer>> buckets = new LinkedHashMap<>();
        List<Map<String, Object>> output = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> row = new LinkedHashMap<>(rows.get(i));
            row.put("medal", null);
            output.add(row);
            if (Boolean.TRUE.equals(row.get("starred"))) {
                continue;
            }
            Object rawGroup = row.get("group");
            String group = rawGroup == null ? "" : String.valueOf(rawGroup).trim();
            if (number(row.get("rank"), 0) > 0 && number(row.get("num_solved"), 0) > 0
                    && (groups.isEmpty() || groups.containsKey(group))) {
                buckets.computeIfAbsent(groups.isEmpty() ? "" : group, key -> new ArrayList<>()).add(i);
            }
        }
        for (var entry : buckets.entrySet()) {
            List<Integer> indices = entry.getValue();
            indices.sort(Comparator.comparingInt(i -> number(rows.get(i).get("rank"), 0)));
            Map<?, ?> local = groups.get(entry.getKey()) instanceof Map<?, ?> map ? map : Map.of();
            int position = 0;
            for (String medal : List.of("gold", "silver", "bronze")) {
                int fallback = medal.equals("gold") ? 10 : medal.equals("silver") ? 20 : 30;
                int quota = number(local.get(medal), number(policy.get(medal), fallback));
                int count = percent ? (int) Math.ceil(indices.size() * quota / 100.0) : quota;
                int max = number(local.get(medal + "_max"), 0);
                if (max > 0) count = Math.min(count, max);
                for (int n = 0; n < Math.max(0, count) && position < indices.size(); n++) {
                    output.get(indices.get(position++)).put("medal", medal);
                }
            }
        }
        return output;
    }

    public static void validate(Map<String, Object> policy) {
        if (policy == null) {
            throw ApiException.badRequest("奖牌配置不能为空");
        }
        if (policy.get("mode") != null && !List.of("percent", "count").contains(policy.get("mode"))) {
            throw ApiException.badRequest("奖牌模式必须为 percent 或 count");
        }
        boolean percent = !"count".equals(policy.get("mode"));
        validateQuota(policy, policy, percent);
        if (policy.get("groups") != null && !(policy.get("groups") instanceof Map<?, ?>)) {
            throw ApiException.badRequest("groups 必须是组名到奖项配置的对象");
        }
        if (policy.get("groups") instanceof Map<?, ?> groups) {
            for (var entry : groups.entrySet()) {
                if (String.valueOf(entry.getKey()).isBlank() || !(entry.getValue() instanceof Map<?, ?> local)) {
                    throw ApiException.badRequest("组别奖项配置无效");
                }
                validateQuota(local, policy, percent);
            }
        }
    }

    private static void validateQuota(Map<?, ?> config, Map<?, ?> fallback, boolean percent) {
        int total = 0;
        for (String medal : List.of("gold", "silver", "bronze")) {
            Object value = config.containsKey(medal) ? config.get(medal) : fallback.get(medal);
            int quota = number(value, 0);
            if (!(value instanceof Number n) || n.doubleValue() != quota || quota < 0 || quota > (percent ? 100 : 10000)) {
                throw ApiException.badRequest("奖牌名额必须是范围内的非负整数");
            }
            Object limit = config.get(medal + "_max");
            if (limit != null && (!(limit instanceof Number cap) || cap.doubleValue() != cap.intValue() || cap.intValue() < 0 || cap.intValue() > 10000)) {
                throw ApiException.badRequest("奖牌上限必须是 0 到 10000 的整数");
            }
            total += quota;
        }
        if (percent && total > 100) throw ApiException.badRequest("各奖级独立比例之和不能超过 100%");
    }

    private static int number(Object value, int fallback) {
        return value instanceof Number n ? n.intValue() : fallback;
    }
}

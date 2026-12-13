package com.contesthelper.service;

import com.contesthelper.config.AppProperties;
import com.contesthelper.exception.ApiException;
import com.contesthelper.model.Contest;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * 比赛独立「最新榜单」本地持久化存储与生命周期自动更新配置服务。
 *
 * <p>存储路径：{@code <dataDir>/<contestId>/scoreboard/}（含 {@code latest.json} 与 {@code meta.json}），
 * 与 {@code resolver/}（滚榜草稿）及 {@code archive/}（不可变归档）完全解耦，
 * 删除比赛时由 {@code cleanupContestFiles} 一并清理。
 */
@Service
public class ContestScoreboardStoreService {

    private static final Logger log = LoggerFactory.getLogger(ContestScoreboardStoreService.class);

    public static final String LATEST_FILE = "latest.json";
    public static final String META_FILE = "meta.json";
    public static final int DEFAULT_INTERVAL_SEC = 30;
    public static final int MIN_INTERVAL_SEC = 15;
    public static final int MAX_INTERVAL_SEC = 3600;

    private static final DateTimeFormatter TS_FORMAT = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private final AppProperties props;
    private final ObjectMapper mapper;
    private final ConcurrentHashMap<Long, Object> contestLocks = new ConcurrentHashMap<>();

    public ContestScoreboardStoreService(AppProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
    }

    public record StoredScoreboard(Map<String, Object> scoreboard, Map<String, Object> meta) {
    }

    public static boolean hasOjBinding(Contest contest) {
        return contest != null
                && contest.getOjConfigId() != null
                && contest.getOjContestId() != null
                && !contest.getOjContestId().isBlank();
    }

    private Object lockFor(Long contestId) {
        return contestLocks.computeIfAbsent(contestId, k -> new Object());
    }

    public Path getScoreboardDir(Long contestId) {
        return props.dataDirPath().resolve(String.valueOf(contestId)).resolve("scoreboard");
    }

    private Path latestPath(Long contestId) {
        return getScoreboardDir(contestId).resolve(LATEST_FILE);
    }

    private Path metaPath(Long contestId) {
        return getScoreboardDir(contestId).resolve(META_FILE);
    }

    /**
     * 原子写入最新榜单并更新元数据。
     * 注意：任何拉取失败绝不调用本方法覆盖旧文件。
     */
    public Map<String, Object> saveLatest(Long contestId,
                                          Map<String, Object> scoreboard,
                                          String source,
                                          Set<String> submittedTeamIds) {
        if (contestId == null || scoreboard == null) {
            throw new IllegalArgumentException("contestId 和 scoreboard 不能为空");
        }
        synchronized (lockFor(contestId)) {
            String nowTs = nowIso();
            boolean hasPending = computeHasPending(scoreboard);
            Map<String, Object> ojState = extractOjState(scoreboard);
            List<String> submittedList = resolveSubmittedTeamIds(scoreboard, submittedTeamIds);

            try {
                atomicWriteText(latestPath(contestId),
                        mapper.writerWithDefaultPrettyPrinter().writeValueAsString(scoreboard));
            } catch (IOException e) {
                throw new RuntimeException("序列化最新榜单失败", e);
            }

            Map<String, Object> meta = readMetaUnlocked(contestId);
            meta.put("fetched_at", nowTs);
            meta.put("source", source == null || source.isBlank() ? "oj_live" : source);
            meta.put("oj_state", ojState);
            meta.put("has_pending", hasPending);
            meta.put("submitted_team_ids", submittedList);
            meta.put("last_attempt_at", nowTs);
            meta.put("last_attempt_ok", true);
            meta.put("last_error", null);

            writeMetaUnlocked(contestId, meta);
            return new LinkedHashMap<>(meta);
        }
    }

    /**
     * 在单次锁临界区内原地更新最新榜单（例如仅重算奖牌/分组字段），
     * 只原子覆写 {@code latest.json}，严禁篡改 {@code meta.json} 中的
     * {@code fetched_at / last_attempt_at / last_attempt_ok / last_error / source} 抓取与故障语义。
     */
    public boolean rewriteLatestScoreboardInPlace(Long contestId, Consumer<Map<String, Object>> mutator) {
        if (contestId == null || mutator == null) {
            return false;
        }
        synchronized (lockFor(contestId)) {
            Path lp = latestPath(contestId);
            if (!Files.isRegularFile(lp)) {
                return false;
            }
            try {
                Map<String, Object> scoreboard = mapper.readValue(
                        Files.readString(lp, StandardCharsets.UTF_8),
                        new TypeReference<Map<String, Object>>() { });
                Map<String, Object> copy = new LinkedHashMap<>(scoreboard);
                mutator.accept(copy);
                atomicWriteText(lp, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(copy));
                return true;
            } catch (IOException e) {
                throw new RuntimeException("原地更新最新榜单失败", e);
            }
        }
    }

    /** 读取已持久化的最新榜单与元数据；不存在或损坏时返回 Optional.empty()。 */
    public Optional<StoredScoreboard> loadLatest(Long contestId) {
        if (contestId == null) {
            return Optional.empty();
        }
        synchronized (lockFor(contestId)) {
            Path lp = latestPath(contestId);
            if (!Files.isRegularFile(lp)) {
                return Optional.empty();
            }
            try {
                Map<String, Object> scoreboard = mapper.readValue(
                        Files.readString(lp, StandardCharsets.UTF_8),
                        new TypeReference<Map<String, Object>>() { });
                Map<String, Object> meta = readMetaUnlocked(contestId);
                return Optional.of(new StoredScoreboard(scoreboard, meta));
            } catch (Exception e) {
                log.warn("读取比赛 {} 最新榜单缓存失败: {}", contestId, e.getMessage());
                return Optional.empty();
            }
        }
    }

    /** 仅更新最近一次拉取失败状态，绝不改动 latest.json 与 fetched_at。 */
    public void recordAttemptFailure(Long contestId, String error) {
        if (contestId == null) {
            return;
        }
        synchronized (lockFor(contestId)) {
            Map<String, Object> meta = readMetaUnlocked(contestId);
            meta.put("last_attempt_at", nowIso());
            meta.put("last_attempt_ok", false);
            meta.put("last_error", truncate(error, 500));
            try {
                writeMetaUnlocked(contestId, meta);
            } catch (Exception e) {
                log.warn("记录比赛 {} 榜单拉取失败状态写盘异常: {}", contestId, e.getMessage());
            }
        }
    }

    /** 返回前端所需的 auto_refresh 状态字典。 */
    public Map<String, Object> getAutoRefreshStatus(Contest contest, boolean delegatedToLiveTracker) {
        if (contest == null) {
            return Map.of();
        }
        Map<String, Object> meta;
        synchronized (lockFor(contest.getId())) {
            meta = readMetaUnlocked(contest.getId());
        }
        boolean enabled = isEffectiveAutoRefreshEnabled(contest, meta);
        int intervalSec = effectiveIntervalSec(meta);
        String stoppedReason = effectiveStoppedReason(contest, meta);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        out.put("interval_sec", intervalSec);
        out.put("auto_stopped_reason", stoppedReason);
        out.put("last_attempt_at", meta.get("last_attempt_at"));
        out.put("last_attempt_ok", meta.get("last_attempt_ok"));
        out.put("last_error", meta.get("last_error"));
        out.put("delegated_to_live_tracker", delegatedToLiveTracker && enabled);
        return out;
    }

    /** 返回 latest_store 摘要信息（供 /scoreboard/cache 展示）。 */
    public Map<String, Object> getLatestSummary(Long contestId) {
        if (contestId == null) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("exists", false);
            empty.put("fetched_at", null);
            empty.put("source", null);
            empty.put("has_pending", false);
            return empty;
        }
        synchronized (lockFor(contestId)) {
            boolean exists = Files.isRegularFile(latestPath(contestId));
            Map<String, Object> meta = readMetaUnlocked(contestId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("exists", exists);
            out.put("fetched_at", exists ? meta.get("fetched_at") : null);
            out.put("source", exists ? meta.get("source") : null);
            out.put("has_pending", exists && boolVal(meta.get("has_pending"), false));
            return out;
        }
    }

    /** 更新自动更新开关与轮询间隔。 */
    public Map<String, Object> updateAutoRefreshConfig(Contest contest, Boolean enabled, Integer intervalSec) {
        if (contest == null) {
            throw ApiException.notFound("比赛不存在");
        }
        String status = contest.getStatus();
        if ("archiving".equals(status) || "archived".equals(status)) {
            throw ApiException.badRequest("归档中或已归档的比赛不支持修改自动更新配置");
        }
        if (Boolean.TRUE.equals(enabled)) {
            if (!hasOjBinding(contest)) {
                throw ApiException.badRequest("比赛未关联 OJ，无法开启后台自动更新");
            }
            if ("finished".equals(status)) {
                throw ApiException.badRequest("已结束的比赛无法开启后台自动更新，请使用手动刷新");
            }
        }

        synchronized (lockFor(contest.getId())) {
            Map<String, Object> meta = readMetaUnlocked(contest.getId());
            if (enabled != null) {
                meta.put("auto_refresh_enabled", enabled);
                meta.put("auto_refresh_explicitly_set", true);
                if (Boolean.TRUE.equals(enabled)) {
                    meta.put("auto_stopped_reason", null);
                }
            }
            if (intervalSec != null) {
                meta.put("auto_refresh_interval_sec", clampInterval(intervalSec));
            }
            writeMetaUnlocked(contest.getId(), meta);
            return new LinkedHashMap<>(meta);
        }
    }

    /**
     * 检查比赛与榜单是否达到终态；若达到则自动停止后台自动更新并记录原因。
     *
     * @return 若触发了自动停机则返回原因字符串，否则返回 null
     */
    public String evaluateAndAutoStopIfTerminal(Contest contest, Map<String, Object> scoreboard) {
        if (contest == null) {
            return null;
        }
        String reason = detectTerminalReason(contest, scoreboard);
        if (reason == null) {
            return null;
        }
        synchronized (lockFor(contest.getId())) {
            Map<String, Object> meta = readMetaUnlocked(contest.getId());
            Boolean currentEnabled = asNullableBool(meta.get("auto_refresh_enabled"));
            String currentReason = strOrNull(meta.get("auto_stopped_reason"));
            if (Boolean.FALSE.equals(currentEnabled) && Objects.equals(currentReason, reason)) {
                return reason;
            }
            meta.put("auto_refresh_enabled", false);
            meta.put("auto_stopped_reason", reason);
            writeMetaUnlocked(contest.getId(), meta);
            return reason;
        }
    }

    /**
     * 比赛状态切换回调：
     * - 切到 running 且有 OJ：若用户未显式设置/关闭过，则自动开启并清除旧停机原因；
     * - 切到 finished / archiving / archived：自动关闭并记录停机原因。
     */
    public void onContestStatusChanged(Contest contest, String newStatus) {
        if (contest == null || newStatus == null) {
            return;
        }
        synchronized (lockFor(contest.getId())) {
            Map<String, Object> meta = readMetaUnlocked(contest.getId());
            if ("running".equals(newStatus)) {
                if (hasOjBinding(contest)) {
                    boolean explicitlySet = boolVal(meta.get("auto_refresh_explicitly_set"), false);
                    if (!explicitlySet) {
                        meta.put("auto_refresh_enabled", true);
                        meta.put("auto_stopped_reason", null);
                        writeMetaUnlocked(contest.getId(), meta);
                    } else if ("contest_status_finished".equals(strOrNull(meta.get("auto_stopped_reason")))) {
                        meta.put("auto_stopped_reason", null);
                        writeMetaUnlocked(contest.getId(), meta);
                    }
                }
            } else if ("finished".equals(newStatus)) {
                meta.put("auto_refresh_enabled", false);
                meta.put("auto_stopped_reason", "contest_status_finished");
                writeMetaUnlocked(contest.getId(), meta);
            } else if ("archiving".equals(newStatus) || "archived".equals(newStatus)) {
                meta.put("auto_refresh_enabled", false);
                meta.put("auto_stopped_reason", "contest_archived");
                writeMetaUnlocked(contest.getId(), meta);
            }
        }
    }

    /** 判断比赛当前是否到期需要后台自动刷新榜单。 */
    public boolean isDueForAutoRefresh(Contest contest, Instant now) {
        if (contest == null || !hasOjBinding(contest)) {
            return false;
        }
        if (isTerminalLocalStatus(contest.getStatus())) {
            return false;
        }
        Map<String, Object> meta;
        synchronized (lockFor(contest.getId())) {
            meta = readMetaUnlocked(contest.getId());
        }
        if (!isEffectiveAutoRefreshEnabled(contest, meta)) {
            return false;
        }
        int intervalSec = effectiveIntervalSec(meta);
        String lastRef = strOrNull(meta.get("last_attempt_at"));
        if (lastRef == null) {
            lastRef = strOrNull(meta.get("fetched_at"));
        }
        if (lastRef == null) {
            return true;
        }
        try {
            Instant lastInstant = OffsetDateTime.parse(lastRef).toInstant();
            return Duration.between(lastInstant, now).getSeconds() >= intervalSec;
        } catch (Exception e) {
            return true;
        }
    }

    /** 检测当前榜单中是否存在未判提交（num_pending > 0）。 */
    public static boolean computeHasPending(Map<String, Object> scoreboard) {
        if (scoreboard == null) {
            return false;
        }
        if (Boolean.TRUE.equals(scoreboard.get("has_pending"))) {
            return true;
        }
        Object rowsObj = scoreboard.get("rows");
        if (!(rowsObj instanceof List<?> rows)) {
            return false;
        }
        for (Object rObj : rows) {
            if (!(rObj instanceof Map<?, ?> row)) {
                continue;
            }
            Object probsObj = row.get("problems");
            if (!(probsObj instanceof List<?> probs)) {
                continue;
            }
            for (Object pObj : probs) {
                if (pObj instanceof Map<?, ?> p && toInt(p.get("num_pending"), 0) > 0) {
                    return true;
                }
            }
        }
        return false;
    }

    static String detectTerminalReason(Contest contest, Map<String, Object> scoreboard) {
        if (contest != null) {
            String status = contest.getStatus();
            if ("archiving".equals(status) || "archived".equals(status)) {
                return "contest_archived";
            }
            if ("finished".equals(status)) {
                return "contest_status_finished";
            }
        }
        if (scoreboard != null && scoreboard.get("state") instanceof Map<?, ?> state) {
            if (isNonBlank(state.get("finalized"))) {
                return "contest_finalized";
            }
            if (isNonBlank(state.get("ended")) && !computeHasPending(scoreboard)) {
                return "contest_ended_no_pending";
            }
        }
        return null;
    }

    private boolean isEffectiveAutoRefreshEnabled(Contest contest, Map<String, Object> meta) {
        if (!hasOjBinding(contest)) {
            return false;
        }
        if (isTerminalLocalStatus(contest.getStatus())) {
            return false;
        }
        Boolean storedEnabled = asNullableBool(meta.get("auto_refresh_enabled"));
        if (storedEnabled != null) {
            return storedEnabled;
        }
        boolean explicitlySet = boolVal(meta.get("auto_refresh_explicitly_set"), false);
        String stoppedReason = strOrNull(meta.get("auto_stopped_reason"));
        return "running".equals(contest.getStatus()) && !explicitlySet && stoppedReason == null;
    }

    private String effectiveStoppedReason(Contest contest, Map<String, Object> meta) {
        String stored = strOrNull(meta.get("auto_stopped_reason"));
        if (stored != null) {
            return stored;
        }
        String status = contest.getStatus();
        if ("archiving".equals(status) || "archived".equals(status)) {
            return "contest_archived";
        }
        if ("finished".equals(status)) {
            return "contest_status_finished";
        }
        return null;
    }

    private static boolean isTerminalLocalStatus(String status) {
        return "finished".equals(status) || "archiving".equals(status) || "archived".equals(status);
    }

    private static int effectiveIntervalSec(Map<String, Object> meta) {
        return clampInterval(toInt(meta.get("auto_refresh_interval_sec"), DEFAULT_INTERVAL_SEC));
    }

    public static int clampInterval(int raw) {
        return Math.max(MIN_INTERVAL_SEC, Math.min(MAX_INTERVAL_SEC, raw));
    }

    private Map<String, Object> readMetaUnlocked(Long contestId) {
        Path p = metaPath(contestId);
        if (!Files.isRegularFile(p)) {
            return defaultMeta();
        }
        try {
            Map<String, Object> parsed = mapper.readValue(
                    Files.readString(p, StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() { });
            Map<String, Object> merged = defaultMeta();
            if (parsed != null) {
                merged.putAll(parsed);
            }
            return merged;
        } catch (Exception e) {
            log.warn("读取比赛 {} 榜单元数据失败，使用默认值: {}", contestId, e.getMessage());
            return defaultMeta();
        }
    }

    private void writeMetaUnlocked(Long contestId, Map<String, Object> meta) {
        try {
            atomicWriteText(metaPath(contestId),
                    mapper.writerWithDefaultPrettyPrinter().writeValueAsString(meta));
        } catch (IOException e) {
            throw new RuntimeException("写入比赛榜单元数据失败", e);
        }
    }

    private static Map<String, Object> defaultMeta() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("fetched_at", null);
        m.put("source", null);
        m.put("oj_state", emptyOjState());
        m.put("has_pending", false);
        m.put("submitted_team_ids", new ArrayList<String>());
        m.put("auto_refresh_enabled", null);
        m.put("auto_refresh_explicitly_set", false);
        m.put("auto_refresh_interval_sec", DEFAULT_INTERVAL_SEC);
        m.put("auto_stopped_reason", null);
        m.put("last_attempt_at", null);
        m.put("last_attempt_ok", null);
        m.put("last_error", null);
        return m;
    }

    private static Map<String, Object> emptyOjState() {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("started", null);
        s.put("frozen", null);
        s.put("ended", null);
        s.put("thawed", null);
        s.put("finalized", null);
        return s;
    }

    private static Map<String, Object> extractOjState(Map<String, Object> scoreboard) {
        Map<String, Object> out = emptyOjState();
        if (scoreboard != null && scoreboard.get("state") instanceof Map<?, ?> state) {
            out.put("started", strOrNull(state.get("started")));
            out.put("frozen", strOrNull(state.get("frozen")));
            out.put("ended", strOrNull(state.get("ended")));
            out.put("thawed", strOrNull(state.get("thawed")));
            out.put("finalized", strOrNull(state.get("finalized")));
        }
        return out;
    }

    private static List<String> resolveSubmittedTeamIds(Map<String, Object> scoreboard,
                                                        Set<String> submittedTeamIds) {
        if (submittedTeamIds != null) {
            LinkedHashSet<String> cleaned = new LinkedHashSet<>();
            for (String tid : submittedTeamIds) {
                if (tid != null && !tid.isBlank()) {
                    cleaned.add(tid);
                }
            }
            return new ArrayList<>(cleaned);
        }
        return new ArrayList<>(ScoreboardService.extractSubmittedTeamIds(scoreboard));
    }

    private void atomicWriteText(Path target, String content) {
        try {
            Files.createDirectories(target.getParent());
        } catch (IOException e) {
            throw new RuntimeException("创建目录失败: " + target.getParent(), e);
        }
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new RuntimeException("写入文件失败: " + target, e);
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
        }
    }

    private static String nowIso() {
        return OffsetDateTime.now().truncatedTo(ChronoUnit.SECONDS).format(TS_FORMAT);
    }

    private static boolean isNonBlank(Object o) {
        return o != null && !String.valueOf(o).isBlank();
    }

    private static String strOrNull(Object o) {
        if (o == null) {
            return null;
        }
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? null : s;
    }

    private static Boolean asNullableBool(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Boolean b) {
            return b;
        }
        String s = String.valueOf(o).trim();
        if ("true".equalsIgnoreCase(s)) return Boolean.TRUE;
        if ("false".equalsIgnoreCase(s)) return Boolean.FALSE;
        return null;
    }

    private static boolean boolVal(Object o, boolean def) {
        Boolean b = asNullableBool(o);
        return b == null ? def : b;
    }

    private static int toInt(Object o, int def) {
        if (o == null) {
            return def;
        }
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return null;
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }
}

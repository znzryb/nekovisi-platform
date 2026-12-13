package com.contesthelper.service;

import com.contesthelper.config.AppProperties;
import com.contesthelper.exception.ApiException;
import com.contesthelper.model.Contest;
import com.contesthelper.model.OjConfig;
import com.contesthelper.repository.ContestRepository;
import com.contesthelper.repository.LiveTrackerSessionRepository;
import com.contesthelper.repository.OjConfigRepository;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 平台比赛滚榜离线快照与静默自动更新服务。
 *
 * <p>复用每场平台比赛既有的 {@code <dataDir>/<contestId>/resolver/} 目录，
 * 在不破坏既有 {@code draft-*} / {@code last-good-*} / {@code event-feed.ndjson} / {@code scoreboard-cache-meta.json}
 * 的前提下新增两个独立文件：
 * <ul>
 *   <li>{@code rollcall-snapshot.json} — 单文件原子写入 {@code PlatformRollcallContent(meta, data)}</li>
 *   <li>{@code rollcall-raw-feed.ndjson} — 融合了平台分组与打星基线的 DOMjudge 原始事件流（供 100% 离线调参重算）</li>
 * </ul>
 */
@Service
public class PlatformRollcallService {

    private static final Logger log = LoggerFactory.getLogger(PlatformRollcallService.class);

    public static final String SNAPSHOT_FILE = "rollcall-snapshot.json";
    public static final String RAW_FEED_FILE = "rollcall-raw-feed.ndjson";

    public static final int MIN_REFRESH_INTERVAL_SEC = 15;
    public static final int MAX_REFRESH_INTERVAL_SEC = 3600;
    public static final int DEFAULT_REFRESH_INTERVAL_SEC = 30;

    public static final String AUTO_STOPPED_FINALIZED = "contest_finalized";
    public static final String AUTO_STOPPED_ARCHIVED = "contest_archived";

    private static final DateTimeFormatter TS = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    private static final ZoneOffset CN_OFFSET = ZoneOffset.ofHours(8);
    private static final Pattern RELTIME_PATTERN = Pattern.compile("^(-)?(\\d+):(\\d{2}):(\\d{2})(?:\\.(\\d+))?$");

    private final ContestRepository contests;
    private final OjConfigRepository ojConfigs;
    private final ScoreboardService scoreboardService;
    private final OjDirectRollcallService directService;
    private final ContestArchiveService archives;
    private final AppProperties props;
    private final ObjectMapper mapper;
    private final ContestScoreboardStoreService contestScoreboardStoreService;
    private final LiveTrackerSessionRepository liveTrackerSessions;
    private final DomjudgeContestSnapshotFetcher snapshotFetcher;
    private final ConcurrentHashMap<Long, Object> contestLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, CachedDerivedMeta> derivedMetaCache = new ConcurrentHashMap<>();

    private record CachedDerivedMeta(String fingerprint, PlatformRollcallMeta meta) {
    }

    public PlatformRollcallService(ContestRepository contests,
                                   OjConfigRepository ojConfigs,
                                   ScoreboardService scoreboardService,
                                   OjDirectRollcallService directService,
                                   ContestArchiveService archives,
                                   AppProperties props,
                                   ObjectMapper mapper) {
        this(contests, ojConfigs, scoreboardService, directService, archives, props, mapper, null, null, null);
    }

    @Autowired
    public PlatformRollcallService(ContestRepository contests,
                                   OjConfigRepository ojConfigs,
                                   ScoreboardService scoreboardService,
                                   OjDirectRollcallService directService,
                                   ContestArchiveService archives,
                                   AppProperties props,
                                   ObjectMapper mapper,
                                   ContestScoreboardStoreService contestScoreboardStoreService,
                                   LiveTrackerSessionRepository liveTrackerSessions,
                                   DomjudgeContestSnapshotFetcher snapshotFetcher) {
        this.contests = contests;
        this.ojConfigs = ojConfigs;
        this.scoreboardService = scoreboardService;
        this.directService = directService;
        this.archives = archives;
        this.props = props;
        this.mapper = mapper;
        this.contestScoreboardStoreService = contestScoreboardStoreService;
        this.liveTrackerSessions = liveTrackerSessions;
        this.snapshotFetcher = snapshotFetcher;
    }

    // ==================== 公共数据结构 ====================

    /** 平台比赛滚榜快照元数据（JSON 全局 SNAKE_CASE 序列化）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PlatformRollcallMeta(
            Long contestId,
            String contestName,
            String contestStatus,
            boolean hasOj,
            Long ojConfigId,
            String ojConfigName,
            String ojContestId,
            boolean hasSnapshot,
            String source,
            String savedAt,
            int teamCount,
            int problemCount,
            int pendingCount,
            int pendingJudgements,
            boolean freezeEnabled,
            Integer freezeMinutes,
            int defaultFreezeMinutes,
            boolean autoRefreshEnabled,
            int autoRefreshIntervalSec,
            String autoStoppedReason,
            String lastSuccessAt,
            String lastAttemptAt,
            Boolean lastAttemptOk,
            String lastError,
            long dataRevision,
            boolean hasRawFeed,
            boolean hasRuleOverride,
            Map<String, Object> ruleOverride,
            Map<String, Object> defaultRuleSummary,
            boolean delegatedToLiveTracker
    ) {
        public PlatformRollcallMeta(
                Long contestId,
                String contestName,
                String contestStatus,
                boolean hasOj,
                Long ojConfigId,
                String ojConfigName,
                String ojContestId,
                boolean hasSnapshot,
                String source,
                String savedAt,
                int teamCount,
                int problemCount,
                int pendingCount,
                int pendingJudgements,
                boolean freezeEnabled,
                Integer freezeMinutes,
                int defaultFreezeMinutes,
                boolean autoRefreshEnabled,
                int autoRefreshIntervalSec,
                String autoStoppedReason,
                String lastSuccessAt,
                String lastAttemptAt,
                Boolean lastAttemptOk,
                String lastError,
                long dataRevision,
                boolean hasRawFeed,
                boolean hasRuleOverride,
                Map<String, Object> ruleOverride,
                Map<String, Object> defaultRuleSummary
        ) {
            this(contestId, contestName, contestStatus, hasOj, ojConfigId, ojConfigName, ojContestId,
                    hasSnapshot, source, savedAt, teamCount, problemCount, pendingCount, pendingJudgements,
                    freezeEnabled, freezeMinutes, defaultFreezeMinutes, autoRefreshEnabled, autoRefreshIntervalSec,
                    autoStoppedReason, lastSuccessAt, lastAttemptAt, lastAttemptOk, lastError, dataRevision,
                    hasRawFeed, hasRuleOverride, ruleOverride, defaultRuleSummary, false);
        }

        public PlatformRollcallMeta withDelegated(boolean delegated) {
            if (this.delegatedToLiveTracker == delegated) {
                return this;
            }
            return new PlatformRollcallMeta(
                    contestId, contestName, contestStatus, hasOj, ojConfigId, ojConfigName, ojContestId,
                    hasSnapshot, source, savedAt, teamCount, problemCount, pendingCount, pendingJudgements,
                    freezeEnabled, freezeMinutes, defaultFreezeMinutes, autoRefreshEnabled, autoRefreshIntervalSec,
                    autoStoppedReason, lastSuccessAt, lastAttemptAt, lastAttemptOk, lastError, dataRevision,
                    hasRawFeed, hasRuleOverride, ruleOverride, defaultRuleSummary, delegated
            );
        }
    }

    /** 单文件原子存储载体：元数据 + rollboard/1 快照本体。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PlatformRollcallContent(
            PlatformRollcallMeta meta,
            Map<String, Object> data
    ) {
    }

    private record FusedRawFeed(
            String ndjson,
            List<OjDirectRollcallService.RawGroupInfo> rawGroups
    ) {
    }

    // ==================== 静态规则辅助 ====================

    public static boolean hasOjBinding(Contest contest) {
        return ContestScoreboardStoreService.hasOjBinding(contest);
    }

    public static boolean isArchivedStatus(String status) {
        return "archiving".equals(status) || "archived".equals(status);
    }

    public static int clampIntervalSec(Integer intervalSec) {
        if (intervalSec == null) {
            return DEFAULT_REFRESH_INTERVAL_SEC;
        }
        return Math.max(MIN_REFRESH_INTERVAL_SEC, Math.min(MAX_REFRESH_INTERVAL_SEC, intervalSec));
    }

    public static int parseFreezeDurationMinutes(String freezeDuration) {
        if (freezeDuration == null || freezeDuration.isBlank()) {
            return 0;
        }
        String s = freezeDuration.strip();
        String[] parts = s.split(":");
        long sec;
        try {
            if (parts.length == 3) {
                sec = Long.parseLong(parts[0].trim()) * 3600L
                        + Long.parseLong(parts[1].trim()) * 60L
                        + (long) Math.floor(Double.parseDouble(parts[2].trim()));
            } else if (parts.length == 2) {
                sec = Long.parseLong(parts[0].trim()) * 3600L
                        + Long.parseLong(parts[1].trim()) * 60L;
            } else {
                return 0;
            }
        } catch (NumberFormatException e) {
            return 0;
        }
        if (sec <= 0L) {
            return 0;
        }
        return (int) Math.max(1L, Math.round(sec / 60.0));
    }

    public static Map<String, Object> defaultMedalConfig(Contest contest) {
        return defaultMedalConfig(contest, List.of());
    }

    /**
     * 统一委托 {@link MedalPolicy#resolveEffectiveConfig}：
     * - 比赛已显式配置 medalConfig → 原样返回（保留显式全局或显式分组）；
     * - 未配置（null / 空）→ 按有效非打星正式组数自动生成默认配置（>=2 组默认按组分奖 10/20/30，否则全局）。
     */
    public static Map<String, Object> defaultMedalConfig(Contest contest, Collection<String> officialGroups) {
        return MedalPolicy.resolveEffectiveConfig(contest == null ? null : contest.getMedalConfig(), officialGroups);
    }

    public static String nowIso() {
        return OffsetDateTime.now(CN_OFFSET).truncatedTo(ChronoUnit.SECONDS).format(TS);
    }

    // ==================== 1. 列表与读取（纯本地，0 OJ 请求） ====================

    /** 列出所有平台比赛的滚榜元数据（按比赛 ID 倒序，纯本地读，0 OJ 请求）。 */
    public List<PlatformRollcallMeta> listContests() {
        List<Contest> allContests = contests.findAllByOrderByIdDesc();
        Map<Long, String> ojNamesById = loadOjNamesMap();
        Set<Long> delegatedIds = LiveTrackerDelegationHelper.findDelegatedContestIds(liveTrackerSessions, Instant.now());
        List<PlatformRollcallMeta> out = new ArrayList<>(allContests.size());
        for (Contest contest : allContests) {
            String ojName = contest.getOjConfigId() == null ? null : ojNamesById.get(contest.getOjConfigId());
            PlatformRollcallMeta meta = buildContestMetaLocal(contest, ojName);
            boolean delegated = !isArchivedStatus(meta.contestStatus())
                    && meta.hasOj()
                    && delegatedIds.contains(meta.contestId());
            out.add(meta.withDelegated(delegated));
        }
        return out;
    }

    /** 读取单场平台比赛的滚榜数据（纯本地读：snapshot / archive / resolver cache，均无抛 404）。 */
    public PlatformRollcallContent getContestRollcall(Long contestId) {
        Contest contest = requireContest(contestId);
        String ojName = resolveOjName(contest);

        if (isArchivedStatus(contest.getStatus())) {
            return loadArchivedContent(contest, ojName)
                    .orElseThrow(() -> ApiException.notFound("该归档比赛尚无滚榜数据"));
        }

        PlatformRollcallContent stored;
        synchronized (lockFor(contestId)) {
            stored = readSnapshotUnlocked(contestId);
            if (stored != null && stored.meta() != null && stored.meta().hasSnapshot() && stored.data() != null
                    && !stored.meta().hasRuleOverride()) {
                stored = recomputeNonOverrideSnapshotIfDriftedUnlocked(contest, ojName, stored);
            }
        }
        if (stored != null && stored.meta() != null && stored.meta().hasSnapshot() && stored.data() != null) {
            PlatformRollcallMeta refreshed = applyDelegatedFlag(refreshLiveMeta(contest, ojName, stored.meta()));
            return new PlatformRollcallContent(refreshed, stored.data());
        }

        Optional<PlatformRollcallContent> fallback = loadResolverCacheFallback(
                contest, ojName, stored == null ? null : stored.meta());
        if (fallback.isPresent()) {
            PlatformRollcallContent fc = fallback.get();
            return new PlatformRollcallContent(applyDelegatedFlag(fc.meta()), fc.data());
        }
        throw ApiException.notFound("比赛 #" + contestId + " 尚无本地滚榜快照，请先同步 OJ 数据");
    }

    /**
     * 平台比赛配置变更（如修改奖牌配置、打星组、分组映射）后，
     * 纯离线刷新非归档且未手工覆盖（has_rule_override == false）的滚榜快照，0 OJ 请求。
     * 若快照存在 rule_override 或比赛处于归档态，严格跳过绝不覆盖。
     */
    public boolean refreshDefaultRollcallAfterConfigChange(Contest contest) {
        if (contest == null || contest.getId() == null || isArchivedStatus(contest.getStatus())) {
            return false;
        }
        Long contestId = contest.getId();
        derivedMetaCache.remove(contestId);
        String ojName = resolveOjName(contest);
        synchronized (lockFor(contestId)) {
            PlatformRollcallContent stored = readSnapshotUnlocked(contestId);
            if (stored == null || stored.meta() == null || !stored.meta().hasSnapshot()
                    || stored.data() == null || stored.meta().hasRuleOverride()) {
                return false;
            }
            PlatformRollcallContent updated = recomputeNonOverrideSnapshotIfDriftedUnlocked(contest, ojName, stored);
            return updated != stored;
        }
    }

    /**
     * 锁内纯离线自愈检测：当非覆盖滚榜快照中的奖牌配置/组角色/封榜时长/比赛名称与当前平台默认规则漂移时
     * （例如历史旧快照落盘了无 groups 的全局配置，或管理员刚在比赛管理更新了奖牌配置），
     * 自动基于本地 rawFeed 纯离线重算并原子写回，保证在线滚榜与离线 HTML/JSON 导出零陈旧。
     */
    @SuppressWarnings("unchecked")
    private PlatformRollcallContent recomputeNonOverrideSnapshotIfDriftedUnlocked(Contest contest,
                                                                                String ojName,
                                                                                PlatformRollcallContent stored) {
        Long contestId = contest.getId();
        PlatformRollcallMeta prev = stored.meta();
        if (prev == null || !prev.hasSnapshot() || stored.data() == null || prev.hasRuleOverride()
                || isArchivedStatus(contest.getStatus())) {
            return stored;
        }
        Set<String> starredGroups = safeStarredGroups(contest);
        int defaultFreezeMin = parseFreezeDurationMinutes(contest.getFreezeDuration());
        Map<String, Object> refreshedSummary = refreshDefaultSummary(contest, prev.defaultRuleSummary(), starredGroups);
        Map<String, Object> expectedMedalConfig = asMapOrNull(refreshedSummary.get("medal_config"));
        Map<String, Object> dataMeta = asMapOrNull(stored.data().get("meta"));
        Map<String, Object> storedMedalConfig = dataMeta == null ? null : asMapOrNull(dataMeta.get("medalConfig"));

        boolean medalDrifted = !MedalPolicy.configsEqual(expectedMedalConfig, storedMedalConfig);
        boolean groupsDrifted = !Objects.equals(
                prev.defaultRuleSummary() == null ? null : prev.defaultRuleSummary().get("groups"),
                refreshedSummary.get("groups"));
        String expectedTitle = isNonBlank(contest.getName()) ? contest.getName().trim() : "DOMjudge 滚榜";
        boolean titleDrifted = !Objects.equals(
                dataMeta == null ? null : str(dataMeta.get("title")),
                expectedTitle);
        boolean freezeDrifted = prev.defaultFreezeMinutes() != defaultFreezeMin
                || !Objects.equals(prev.freezeMinutes(), defaultFreezeMin);

        if (!medalDrifted && !groupsDrifted && !titleDrifted && !freezeDrifted) {
            return stored;
        }

        try {
            String rawNdjson = resolveOfflineRawFeedUnlocked(contestId, false);
            Map<String, Object> nextData;
            Map<String, Object> nextDefaultSummary = new LinkedHashMap<>(refreshedSummary);
            int pendingCount = prev.pendingCount();
            boolean freezeEnabled = prev.freezeEnabled();
            int effectiveFreezeMin = defaultFreezeMin;
            int[] counts = new int[]{prev.teamCount(), prev.problemCount()};

            if (rawNdjson != null && !rawNdjson.isBlank()) {
                List<OjDirectRollcallService.RawGroupInfo> rawGroups =
                        extractRawGroupsFromNdjson(rawNdjson, starredGroups);
                List<OjDirectRollcallService.GroupRule> groupRules =
                        buildDefaultGroupRules(rawGroups, starredGroups);
                List<String> officialGroups = extractOfficialGroups(rawGroups, starredGroups);
                Map<String, Object> effectiveMedal = defaultMedalConfig(contest, officialGroups);
                OjDirectRollcallService.DirectRuleConfig rules =
                        new OjDirectRollcallService.DirectRuleConfig(effectiveFreezeMin, groupRules, effectiveMedal);
                RollcallDataAssembler.AssembleResult assembled = directService.assembleWithRules(
                        rawNdjson, expectedTitle, rules, prev.pendingJudgements());
                nextData = assembled.data();
                pendingCount = assembled.pendingCount();
                freezeEnabled = assembled.freezeEnabled();
                counts = extractTeamProblemCounts(nextData);
                nextDefaultSummary = buildDefaultRuleSummary(contest, rawGroups, starredGroups);
            } else {
                // 极端老快照缺失 rawFeed：纯内存按当前终榜重算奖牌字段
                nextData = new LinkedHashMap<>(stored.data());
                List<RollcallDataAssembler.TeamFinalScore> ranking = RollcallDataAssembler.computeFinalRanking(nextData);
                List<Map<String, Object>> medalRows = new ArrayList<>(ranking.size());
                Set<String> officialGroups = new LinkedHashSet<>();
                int officialRank = 0;
                for (var score : ranking) {
                    String grp = score.group() == null ? "" : score.group().trim();
                    boolean starred = score.starred() || (!grp.isEmpty() && starredGroups.contains(grp));
                    if (!starred && !grp.isEmpty()) {
                        officialGroups.add(grp);
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("team_id", score.teamId());
                    row.put("rank", starred ? 0 : ++officialRank);
                    row.put("num_solved", score.solved());
                    row.put("group", grp);
                    row.put("starred", starred);
                    medalRows.add(row);
                }
                Map<String, Object> effectiveMedal = defaultMedalConfig(contest, officialGroups);
                Map<String, Object> medalsByTeam = new LinkedHashMap<>();
                int goldCount = 0, silverCount = 0, bronzeCount = 0;
                for (var row : MedalPolicy.calculate(medalRows, effectiveMedal)) {
                    String tid = String.valueOf(row.get("team_id"));
                    Object medal = row.get("medal");
                    medalsByTeam.put(tid, medal);
                    if ("gold".equals(medal)) goldCount++;
                    else if ("silver".equals(medal)) silverCount++;
                    else if ("bronze".equals(medal)) bronzeCount++;
                }
                Map<String, Object> nextMeta = dataMeta == null ? new LinkedHashMap<>() : new LinkedHashMap<>(dataMeta);
                nextMeta.put("title", expectedTitle);
                nextMeta.put("medals", new LinkedHashMap<>(Map.of(
                        "gold", goldCount, "silver", silverCount, "bronze", bronzeCount)));
                nextMeta.put("medalsByTeam", medalsByTeam);
                nextMeta.put("medalConfig", effectiveMedal);
                nextData.put("meta", nextMeta);
                // 同步回写 defaultRuleSummary.medal_config，确保下次读取严格收敛幂等
                nextDefaultSummary.put("medal_config", effectiveMedal);
            }

            // 终极幂等护栏：若重算产物与原快照在关键配置与奖牌上完全等价，跳过写盘与 dataRevision 递增
            Map<String, Object> nextDataMeta = asMapOrNull(nextData.get("meta"));
            Map<String, Object> nextDataMedal = nextDataMeta == null ? null : asMapOrNull(nextDataMeta.get("medalConfig"));
            if (MedalPolicy.configsEqual(storedMedalConfig, nextDataMedal)
                    && Objects.equals(dataMeta == null ? null : dataMeta.get("medalsByTeam"),
                            nextDataMeta == null ? null : nextDataMeta.get("medalsByTeam"))
                    && Objects.equals(dataMeta == null ? null : str(dataMeta.get("title")),
                            nextDataMeta == null ? null : str(nextDataMeta.get("title")))
                    && Objects.equals(prev.freezeMinutes(), effectiveFreezeMin)
                    && prev.defaultFreezeMinutes() == defaultFreezeMin
                    && Objects.equals(prev.defaultRuleSummary(), nextDefaultSummary)) {
                return stored;
            }

            long nextRev = prev.dataRevision() + 1L;
            PlatformRollcallMeta updatedMeta = new PlatformRollcallMeta(
                    contest.getId(),
                    contest.getName(),
                    contest.getStatus(),
                    hasOjBinding(contest),
                    contest.getOjConfigId(),
                    ojName,
                    contest.getOjContestId(),
                    true,
                    prev.source(),
                    nowIso(),
                    counts[0],
                    counts[1],
                    pendingCount,
                    prev.pendingJudgements(),
                    freezeEnabled,
                    effectiveFreezeMin,
                    defaultFreezeMin,
                    prev.autoRefreshEnabled(),
                    clampIntervalSec(prev.autoRefreshIntervalSec()),
                    prev.autoStoppedReason(),
                    prev.lastSuccessAt(),
                    prev.lastAttemptAt(),
                    prev.lastAttemptOk(),
                    prev.lastError(),
                    nextRev,
                    prev.hasRawFeed(),
                    false,
                    null,
                    nextDefaultSummary
            );
            PlatformRollcallContent updated = new PlatformRollcallContent(updatedMeta, nextData);
            persistSnapshotUnlocked(contestId, updated);
            derivedMetaCache.remove(contestId);
            return updated;
        } catch (Exception e) {
            log.warn("比赛 {} 非覆盖滚榜快照离线自愈重算失败，暂返回原快照: {}", contestId, e.getMessage());
            return stored;
        }
    }

    /** 判断指定平台比赛当前是否正由活跃的 live 模式实时追踪会话代为轮询（120s 活跃窗口）。 */
    public boolean isDelegatedToLiveTracker(Long contestId) {
        return LiveTrackerDelegationHelper.isDelegatedToLiveTracker(liveTrackerSessions, contestId);
    }

    private PlatformRollcallMeta applyDelegatedFlag(PlatformRollcallMeta meta) {
        if (meta == null) {
            return null;
        }
        boolean delegated = !isArchivedStatus(meta.contestStatus())
                && meta.hasOj()
                && isDelegatedToLiveTracker(meta.contestId());
        return meta.withDelegated(delegated);
    }

    // ==================== 2. 手动 / 后台静默同步 OJ ====================

    /**
     * 同步指定平台比赛的滚榜数据。
     *
     * @param contestId 平台比赛 ID
     * @param isAuto    true=后台定时静默同步（异常不抛出、绝不覆盖旧快照、绝不关闭开关）
     */
    public Map<String, Object> syncContest(Long contestId, boolean isAuto) {
        Contest contest;
        try {
            contest = requireContest(contestId);
        } catch (Exception e) {
            if (isAuto) {
                return Map.of("ok", false);
            }
            throw e;
        }
        String ojName = resolveOjName(contest);

        // 归档态：0 次调用 OJ，直接返回归档数据并确保关闭自动刷新
        if (isArchivedStatus(contest.getStatus())) {
            disableAutoRefreshIfArchived(contest);
            Optional<PlatformRollcallContent> archived = loadArchivedContent(contest, ojName);
            if (archived.isEmpty()) {
                if (isAuto) {
                    return Map.of("ok", false);
                }
                throw ApiException.notFound("该归档比赛尚无滚榜数据");
            }
            PlatformRollcallMeta m = archived.get().meta();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("meta", m);
            out.put("pending_count", m.pendingCount());
            out.put("pending_judgements", 0);
            return out;
        }

        if (!hasOjBinding(contest)) {
            if (isAuto) {
                return Map.of("ok", false);
            }
            throw ApiException.badRequest("比赛未关联 OJ，无法同步滚榜数据");
        }

        OjConfig oj = ojConfigs.findById(contest.getOjConfigId()).orElse(null);
        if (oj == null) {
            String err = "关联的 OJ 配置 #" + contest.getOjConfigId() + " 不存在";
            recordSyncFailure(contest, ojName, err);
            if (isAuto) {
                return Map.of("ok", false, "error", err);
            }
            throw ApiException.notFound(err);
        }

        boolean deletedDuringSync = false;
        Contest archivedDuringSync = null;
        try {
            OjDirectRollcallService.FetchedSnapshotAndFeed fetchedPair =
                    directService.fetchRawSnapshotAndFeed(oj, contest.getOjContestId().trim());
            DomjudgeContestSnapshotFetcher.DomjudgeContestRawSnapshot rawSnapshot = fetchedPair.snapshot();
            OjDirectRollcallService.FetchedRawFeed fetched = fetchedPair.feed();
            FusedRawFeed fused = fusePlatformGroupsIntoRawFeed(contest, fetched);

            boolean ojFinalized = fetched.ojState() != null && isNonBlank(fetched.ojState().get("finalized"));
            boolean reachedFinalized = ojFinalized && fetched.pendingJudgements() == 0;

            PlatformRollcallMeta savedMeta = null;
            int pendingCount = 0;
            synchronized (lockFor(contestId)) {
                // 慢 HTTP 结束后进入临界区重查最新比赛状态，严禁复活已删比赛目录或穿透归档红线
                Optional<Contest> latestOpt = contests.findById(contestId);
                if (latestOpt.isEmpty()) {
                    deletedDuringSync = true;
                } else if (isArchivedStatus(latestOpt.get().getStatus())) {
                    archivedDuringSync = latestOpt.get();
                } else {
                    Contest latestContest = latestOpt.get();
                    Set<String> starredGroups = safeStarredGroups(latestContest);
                    int defaultFreezeMin = parseFreezeDurationMinutes(latestContest.getFreezeDuration());
                    Map<String, Object> defaultSummary = buildDefaultRuleSummary(latestContest, fused.rawGroups(), starredGroups);
                    PlatformRollcallContent existing = readSnapshotUnlocked(contestId);
                    PlatformRollcallMeta prevMeta = existing == null ? null : existing.meta();

                    boolean keepOverride = prevMeta != null
                            && prevMeta.hasRuleOverride()
                            && prevMeta.ruleOverride() != null;

                    String effectiveTitle;
                    int effectiveFreezeMin;
                    List<OjDirectRollcallService.GroupRule> effectiveGroupRules;
                    Map<String, Object> effectiveMedalConfig;
                    Map<String, Object> nextRuleOverride;

                    if (keepOverride) {
                        Map<String, Object> prevOverride = prevMeta.ruleOverride();
                        String overrideTitle = str(prevOverride.get("title"));
                        effectiveTitle = isNonBlank(overrideTitle) ? overrideTitle.trim() : latestContest.getName();
                        Integer overrideFreeze = prevOverride.get("freeze_minutes") != null
                                ? toInt(prevOverride.get("freeze_minutes"), defaultFreezeMin) : defaultFreezeMin;
                        effectiveFreezeMin = Math.max(0, overrideFreeze);
                        List<OjDirectRollcallService.GroupRule> prevGroupRules = extractGroupRulesFromMap(prevOverride);
                        effectiveGroupRules = OjDirectRollcallService.mergeGroupRulesWithDiscovered(
                                prevGroupRules, fused.rawGroups());
                        effectiveMedalConfig = asMapOrNull(prevOverride.get("medal_config"));
                        nextRuleOverride = buildRuleOverrideMap(
                                effectiveTitle, effectiveFreezeMin, effectiveGroupRules,
                                effectiveMedalConfig, fused.rawGroups());
                    } else {
                        effectiveTitle = latestContest.getName();
                        effectiveFreezeMin = defaultFreezeMin;
                        effectiveGroupRules = buildDefaultGroupRules(fused.rawGroups(), starredGroups);
                        List<String> officialGroups = extractOfficialGroups(fused.rawGroups(), starredGroups);
                        effectiveMedalConfig = defaultMedalConfig(latestContest, officialGroups);
                        nextRuleOverride = null;
                    }

                    OjDirectRollcallService.DirectRuleConfig ruleConfig =
                            new OjDirectRollcallService.DirectRuleConfig(
                                    effectiveFreezeMin, effectiveGroupRules, effectiveMedalConfig);
                    RollcallDataAssembler.AssembleResult assembled = directService.assembleWithRules(
                            fused.ndjson(), effectiveTitle, ruleConfig, fetched.pendingJudgements());
                    pendingCount = assembled.pendingCount();

                    boolean autoEnabled = prevMeta != null && prevMeta.autoRefreshEnabled();
                    int intervalSec = prevMeta != null
                            ? clampIntervalSec(prevMeta.autoRefreshIntervalSec()) : DEFAULT_REFRESH_INTERVAL_SEC;
                    String autoStoppedReason = prevMeta == null ? null : prevMeta.autoStoppedReason();
                    if (reachedFinalized) {
                        autoEnabled = false;
                        autoStoppedReason = AUTO_STOPPED_FINALIZED;
                    } else if (AUTO_STOPPED_FINALIZED.equals(autoStoppedReason)) {
                        autoStoppedReason = null;
                    }

                    long nextRev = (prevMeta == null ? 0L : prevMeta.dataRevision()) + 1L;
                    int[] counts = extractTeamProblemCounts(assembled.data());
                    String now = nowIso();
                    String source = isAuto ? "auto_refresh" : "oj_sync";

                    savedMeta = new PlatformRollcallMeta(
                            latestContest.getId(),
                            latestContest.getName(),
                            latestContest.getStatus(),
                            true,
                            oj.getId(),
                            oj.getName(),
                            latestContest.getOjContestId(),
                            true,
                            source,
                            now,
                            counts[0],
                            counts[1],
                            pendingCount,
                            fetched.pendingJudgements(),
                            assembled.freezeEnabled(),
                            effectiveFreezeMin,
                            defaultFreezeMin,
                            autoEnabled,
                            intervalSec,
                            autoStoppedReason,
                            now,
                            now,
                            Boolean.TRUE,
                            null,
                            nextRev,
                            true,
                            keepOverride,
                            nextRuleOverride,
                            defaultSummary
                    );

                    atomicWrite(rawFeedPath(contestId), fused.ndjson());
                    persistSnapshotUnlocked(contestId, new PlatformRollcallContent(savedMeta, assembled.data()));
                    derivedMetaCache.remove(contestId);
                }
            }

            if (!deletedDuringSync && archivedDuringSync == null) {
                // 退出锁后再次核验最新比赛状态仍存在且未归档，再反向写穿最新榜单存储（0 额外 OJ 请求，异常隔离）
                if (contestScoreboardStoreService != null) {
                    Contest freshForWriteBack = contests.findById(contestId).orElse(null);
                    if (freshForWriteBack != null && !isArchivedStatus(freshForWriteBack.getStatus())) {
                        try {
                            writeBackScoreboardFromSnapshot(freshForWriteBack, rawSnapshot, "rollcall_sync");
                        } catch (Exception ex) {
                            log.warn("平台比赛 {} 滚榜同步回写最新榜单失败（已忽略，不影响滚榜结果）: {}",
                                    contestId, ex.getMessage());
                        }
                    }
                }

                Map<String, Object> out = new LinkedHashMap<>();
                out.put("meta", applyDelegatedFlag(savedMeta));
                out.put("pending_count", pendingCount);
                out.put("pending_judgements", fetched.pendingJudgements());
                return out;
            }
        } catch (Exception e) {
            String shortErr = OjDirectRollcallService.shortErrorMessage(e);
            recordSyncFailure(contest, oj.getName(), shortErr);
            if (isAuto) {
                log.debug("平台比赛 {} 滚榜静默自动更新失败（保留旧快照且保持开关开启）: {}", contestId, shortErr);
                return Map.of("ok", false, "error", shortErr);
            }
            if (e instanceof ApiException ae) {
                throw ae;
            }
            throw new ApiException(502, "同步比赛 #" + contestId + " 滚榜数据失败（已保留原有离线快照）：" + shortErr);
        }

        if (deletedDuringSync) {
            log.info("平台比赛 {} 在拉取 OJ 期间已被删除，已跳过滚榜落盘与榜单回写", contestId);
            if (isAuto) {
                return Map.of("ok", false);
            }
            throw ApiException.notFound("比赛不存在");
        }
        log.info("平台比赛 {} 在拉取 OJ 期间已进入归档态({})，已跳过滚榜落盘与榜单回写",
                contestId, archivedDuringSync.getStatus());
        Optional<PlatformRollcallContent> archived = loadArchivedContent(archivedDuringSync, ojName);
        if (archived.isEmpty()) {
            if (isAuto) {
                return Map.of("ok", false);
            }
            throw ApiException.notFound("该归档比赛尚无滚榜数据");
        }
        PlatformRollcallMeta m = archived.get().meta();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("meta", m);
        out.put("pending_count", m.pendingCount());
        out.put("pending_judgements", 0);
        return out;
    }

    // ==================== 2.5 外部快照被动写穿（LiveTracker / 榜单同步共享） ====================

    /**
     * 接收外部模块（如实时追踪 {@code "live_tracker"} 或榜单同步 {@code "scoreboard_sync"}）
     * 已拉取的 DOMjudge 原始全量快照，零额外网络请求写穿更新平台比赛滚榜离线快照。
     *
     * <p>内置严格归档拦截、SHA-256 内容指纹防抖（无变化不重写文件、不递增 {@code dataRevision}），
     * 完整保留既有 {@code ruleOverride} 与 {@code autoRefreshEnabled} 配置（仅在终态且原本开启时自动停机）。
     *
     * @return {@code true} 表示实际写入了新快照并递增了 {@code dataRevision}；{@code false} 表示被拦截或指纹防抖跳过
     */
    public boolean ingestExternalRawSnapshot(Long contestId,
                                             DomjudgeContestSnapshotFetcher.DomjudgeContestRawSnapshot snapshot,
                                             String source) {
        if (contestId == null || snapshot == null) {
            return false;
        }
        Contest contest = contests.findById(contestId).orElse(null);
        if (contest == null || isArchivedStatus(contest.getStatus())) {
            return false;
        }

        String ojName = resolveOjName(contest);
        OjDirectRollcallService.FetchedRawFeed fetched = directService.buildFetchedRawFeedFromSnapshot(snapshot);
        FusedRawFeed fused = fusePlatformGroupsIntoRawFeed(contest, fetched);

        boolean ojFinalized = fetched.ojState() != null && isNonBlank(fetched.ojState().get("finalized"));
        boolean reachedFinalized = ojFinalized && fetched.pendingJudgements() == 0;
        String newRawFeedSha = sha256Hex(fused.ndjson());
        // 完整内容指纹（覆盖 fusedNdjson + pendingJudgements + reachedFinalized）
        String contentFingerprint = sha256Hex(
                fused.ndjson() + "\n#pending=" + fetched.pendingJudgements() + "\n#finalized=" + reachedFinalized);
        String effectiveSource = (source == null || source.isBlank()) ? "external_sync" : source.trim();

        synchronized (lockFor(contestId)) {
            Contest latestContest = contests.findById(contestId).orElse(null);
            if (latestContest == null || isArchivedStatus(latestContest.getStatus())) {
                return false;
            }
            Set<String> starredGroups = safeStarredGroups(latestContest);
            int defaultFreezeMin = parseFreezeDurationMinutes(latestContest.getFreezeDuration());
            Map<String, Object> defaultSummary = buildDefaultRuleSummary(latestContest, fused.rawGroups(), starredGroups);
            PlatformRollcallContent prevContent = readSnapshotUnlocked(contestId);
            PlatformRollcallMeta prevMeta = prevContent == null ? null : prevContent.meta();
            boolean prevAutoEnabled = prevMeta != null && prevMeta.autoRefreshEnabled();
            boolean needsFinalizedAutoStop = reachedFinalized && prevAutoEnabled;

            boolean keepOverride = prevMeta != null
                    && prevMeta.hasRuleOverride()
                    && prevMeta.ruleOverride() != null;

            String effectiveTitle;
            int effectiveFreezeMin;
            List<OjDirectRollcallService.GroupRule> effectiveGroupRules;
            Map<String, Object> effectiveMedalConfig;
            Map<String, Object> nextRuleOverride;

            if (keepOverride) {
                Map<String, Object> prevOverride = prevMeta.ruleOverride();
                String overrideTitle = str(prevOverride.get("title"));
                effectiveTitle = isNonBlank(overrideTitle) ? overrideTitle.trim() : latestContest.getName();
                Integer overrideFreeze = prevOverride.get("freeze_minutes") != null
                        ? toInt(prevOverride.get("freeze_minutes"), defaultFreezeMin) : defaultFreezeMin;
                effectiveFreezeMin = Math.max(0, overrideFreeze);
                List<OjDirectRollcallService.GroupRule> prevGroupRules = extractGroupRulesFromMap(prevOverride);
                effectiveGroupRules = OjDirectRollcallService.mergeGroupRulesWithDiscovered(
                        prevGroupRules, fused.rawGroups());
                effectiveMedalConfig = asMapOrNull(prevOverride.get("medal_config"));
                nextRuleOverride = buildRuleOverrideMap(
                        effectiveTitle, effectiveFreezeMin, effectiveGroupRules,
                        effectiveMedalConfig, fused.rawGroups());
            } else {
                effectiveTitle = latestContest.getName();
                effectiveFreezeMin = defaultFreezeMin;
                effectiveGroupRules = buildDefaultGroupRules(fused.rawGroups(), starredGroups);
                List<String> officialGroups = extractOfficialGroups(fused.rawGroups(), starredGroups);
                effectiveMedalConfig = defaultMedalConfig(latestContest, officialGroups);
                nextRuleOverride = null;
            }

            if (prevContent != null && prevMeta != null && prevMeta.hasSnapshot() && prevContent.data() != null) {
                String existingRawFeed = readTextIfExists(rawFeedPath(contestId));
                Map<String, Object> prevDataMeta = asMapOrNull(prevContent.data().get("meta"));
                Map<String, Object> prevDataMedal = prevDataMeta == null ? null : asMapOrNull(prevDataMeta.get("medalConfig"));
                String expectedTitle = isNonBlank(latestContest.getName()) ? latestContest.getName().trim() : "DOMjudge 滚榜";
                boolean defaultPolicyDrifted = !keepOverride && (
                        !MedalPolicy.configsEqual(effectiveMedalConfig, prevDataMedal)
                                || !Objects.equals(prevMeta.freezeMinutes(), effectiveFreezeMin)
                                || !Objects.equals(prevDataMeta == null ? null : str(prevDataMeta.get("title")), expectedTitle));
                if (existingRawFeed != null
                        && sha256Hex(existingRawFeed).equals(newRawFeedSha)
                        && prevMeta.pendingJudgements() == fetched.pendingJudgements()
                        && !needsFinalizedAutoStop
                        && !defaultPolicyDrifted) {
                    log.debug("比赛 {} 外部快照({}) 指纹未变化({})，跳过滚榜重写",
                            contestId, effectiveSource, contentFingerprint.substring(0, 12));
                    return false;
                }
            }

            OjDirectRollcallService.DirectRuleConfig ruleConfig =
                    new OjDirectRollcallService.DirectRuleConfig(
                            effectiveFreezeMin, effectiveGroupRules, effectiveMedalConfig);
            RollcallDataAssembler.AssembleResult assembled = directService.assembleWithRules(
                    fused.ndjson(), effectiveTitle, ruleConfig, fetched.pendingJudgements());

            boolean autoEnabled = prevAutoEnabled;
            int intervalSec = prevMeta != null
                    ? clampIntervalSec(prevMeta.autoRefreshIntervalSec()) : DEFAULT_REFRESH_INTERVAL_SEC;
            String autoStoppedReason = prevMeta == null ? null : prevMeta.autoStoppedReason();
            if (needsFinalizedAutoStop) {
                autoEnabled = false;
                autoStoppedReason = AUTO_STOPPED_FINALIZED;
            }

            long nextRev = (prevMeta == null ? 0L : prevMeta.dataRevision()) + 1L;
            int[] counts = extractTeamProblemCounts(assembled.data());
            String now = nowIso();
            String effectiveOjCid = isNonBlank(latestContest.getOjContestId())
                    ? latestContest.getOjContestId() : snapshot.ojContestId();

            PlatformRollcallMeta savedMeta = new PlatformRollcallMeta(
                    latestContest.getId(),
                    latestContest.getName(),
                    latestContest.getStatus(),
                    hasOjBinding(latestContest),
                    latestContest.getOjConfigId(),
                    ojName,
                    effectiveOjCid,
                    true,
                    effectiveSource,
                    now,
                    counts[0],
                    counts[1],
                    assembled.pendingCount(),
                    fetched.pendingJudgements(),
                    assembled.freezeEnabled(),
                    effectiveFreezeMin,
                    defaultFreezeMin,
                    autoEnabled,
                    intervalSec,
                    autoStoppedReason,
                    now,
                    now,
                    Boolean.TRUE,
                    null,
                    nextRev,
                    true,
                    keepOverride,
                    nextRuleOverride,
                    defaultSummary
            );

            atomicWrite(rawFeedPath(contestId), fused.ndjson());
            persistSnapshotUnlocked(contestId, new PlatformRollcallContent(savedMeta, assembled.data()));
            derivedMetaCache.remove(contestId);
            return true;
        }
    }

    /**
     * 供榜单刷新等外部链路触发的便捷入口：在比赛非归档且绑定 DOMjudge 时，
     * 通过统一拉取层复用短 TTL 缓存（或按需拉取）原始快照并写穿滚榜离线快照。
     * 所有异常均被隔离记录为 warn 并返回 {@code false}，绝不抛错影响调用方主流程。
     */
    public boolean syncFromExternalRefresh(Long contestId, String source) {
        if (contestId == null || snapshotFetcher == null) {
            return false;
        }
        try {
            Contest contest = contests.findById(contestId).orElse(null);
            if (contest == null || isArchivedStatus(contest.getStatus()) || !hasOjBinding(contest)) {
                return false;
            }
            OjConfig oj = ojConfigs.findById(contest.getOjConfigId()).orElse(null);
            if (oj == null || (oj.getOjType() != null && !oj.getOjType().isBlank()
                    && !"domjudge".equalsIgnoreCase(oj.getOjType().trim()))) {
                return false;
            }
            DomjudgeContestSnapshotFetcher.DomjudgeContestRawSnapshot snap =
                    snapshotFetcher.fetch(oj, contest.getOjContestId().trim(), false);
            return ingestExternalRawSnapshot(contestId, snap, source);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            log.warn("外部触发({}) 同步比赛 {} 滚榜快照被中断（已忽略）: {}", source, contestId, ie.getMessage());
            return false;
        } catch (Exception e) {
            log.warn("外部触发({}) 同步比赛 {} 滚榜快照失败（已忽略，不影响主流程）: {}",
                    source, contestId, e.getMessage());
            return false;
        }
    }

    private void writeBackScoreboardFromSnapshot(Contest contest,
                                                 DomjudgeContestSnapshotFetcher.DomjudgeContestRawSnapshot snapshot,
                                                 String source) {
        if (contest == null || snapshot == null || contestScoreboardStoreService == null) {
            return;
        }
        LiveTrackerDataset ds = projectRawSnapshotToLiveTrackerDataset(snapshot, "contest");
        Map<String, Object> sb = scoreboardService.buildScoreboardFromLiveTrackerDataset(contest, ds, snapshot.state());
        if (sb == null || sb.isEmpty()) {
            return;
        }
        Set<String> submittedTeamIds = ScoreboardService.extractSubmittedTeamIds(sb);
        contestScoreboardStoreService.saveLatest(contest.getId(), sb, source, submittedTeamIds);
        contestScoreboardStoreService.evaluateAndAutoStopIfTerminal(contest, sb);
    }

    /** 将统一 DOMjudge 原始快照纯内存投影为 {@link LiveTrackerDataset}，供复用榜单计算逻辑。 */
    static LiveTrackerDataset projectRawSnapshotToLiveTrackerDataset(
            DomjudgeContestSnapshotFetcher.DomjudgeContestRawSnapshot snapshot,
            String sourceType) {
        Map<String, Object> contestMeta = snapshot.contest();
        Map<String, Object> rawState = snapshot.state();

        Map<String, String> orgNameById = new HashMap<>();
        for (Map<String, Object> o : snapshot.organizations()) {
            String oid = str(o.get("id"));
            if (oid != null && !oid.isBlank()) {
                orgNameById.put(oid, firstNonBlank(str(o.get("name")), ""));
            }
        }

        Map<String, Map<String, Object>> groupById = new HashMap<>();
        for (Map<String, Object> g : snapshot.groups()) {
            String gid = firstNonBlank(str(g.get("id")), str(g.get("categoryid")));
            if (!gid.isBlank()) {
                groupById.put(gid, g);
            }
        }

        List<Map<String, Object>> rawProblems = new ArrayList<>(snapshot.problems());
        rawProblems.sort(Comparator.comparingInt(p -> toInt(p.get("ordinal"), 0)));
        List<LiveTrackerDataset.ProblemItem> problems = new ArrayList<>(rawProblems.size());
        for (Map<String, Object> p : rawProblems) {
            String pid = firstNonBlank(str(p.get("id")), "");
            String color = firstNonBlank(str(p.get("rgb")), str(p.get("color")), "#64748b");
            problems.add(new LiveTrackerDataset.ProblemItem(
                    pid,
                    firstNonBlank(str(p.get("label")), pid),
                    firstNonBlank(str(p.get("name")), ""),
                    color
            ));
        }

        List<LiveTrackerDataset.TeamItem> teams = new ArrayList<>(snapshot.teams().size());
        for (Map<String, Object> t : snapshot.teams()) {
            String tid = firstNonBlank(str(t.get("id")), "");
            String name = firstNonBlank(str(t.get("name")), "Team " + tid);
            String displayName = firstNonBlank(str(t.get("display_name")), name);
            String orgId = firstNonBlank(str(t.get("organization_id")), "");
            String orgName = orgNameById.getOrDefault(orgId, firstNonBlank(str(t.get("affiliation")), ""));
            boolean hidden = boolVal(t.get("hidden"));

            String groupName = "";
            boolean starred = boolVal(t.get("starred"));
            for (String gid : asStringList(t.get("group_ids"))) {
                Map<String, Object> g = groupById.get(gid);
                if (g == null) {
                    continue;
                }
                if (boolVal(g.get("hidden"))) {
                    hidden = true;
                }
                if (groupName.isEmpty()) {
                    groupName = firstNonBlank(str(g.get("name")), "");
                }
                int sortorder = toInt(g.get("sortorder"), 0);
                if (sortorder > 0 || groupName.contains("打星")
                        || groupName.toLowerCase(Locale.ROOT).contains("unofficial")) {
                    starred = true;
                }
            }

            String loc = firstNonBlank(str(t.get("location")), "").trim();
            teams.add(new LiveTrackerDataset.TeamItem(
                    tid, name, displayName, orgName, groupName, starred, hidden,
                    null, null, null, null, null, null, loc
            ));
        }

        DomjudgeContestSnapshotFetcher.VerdictPolicy verdictPolicy =
                DomjudgeContestSnapshotFetcher.resolveVerdictPolicy(snapshot.judgementTypes());

        Map<String, Map<String, Object>> validJudgements = new HashMap<>();
        for (Map<String, Object> j : snapshot.judgements()) {
            if (Boolean.FALSE.equals(j.get("valid")) || "false".equalsIgnoreCase(String.valueOf(j.get("valid")))) {
                continue;
            }
            String sid = str(j.get("submission_id"));
            if (sid == null || sid.isBlank()) {
                continue;
            }
            Map<String, Object> prev = validJudgements.get(sid);
            if (prev == null || isNewerJudgementMap(j, prev)) {
                validJudgements.put(sid, j);
            }
        }

        long rawDurationSec = OjDirectRollcallService.resolveDurationSec(contestMeta, rawState);
        int durationSec = (int) Math.max(60L, rawDurationSec);
        int penaltyTime = toInt(contestMeta.get("penalty_time"), 20);
        if (penaltyTime <= 0) {
            penaltyTime = 20;
        }

        List<LiveTrackerDataset.SubmissionItem> subs = new ArrayList<>();
        for (Map<String, Object> s : snapshot.submissions()) {
            String sid = str(s.get("id"));
            if (sid == null || sid.isBlank()) {
                continue;
            }
            long relSec = parseReltimeSeconds(str(s.get("contest_time")));
            if (relSec < 0 || (rawDurationSec > 0 && relSec > rawDurationSec)) {
                continue;
            }
            Map<String, Object> j = validJudgements.get(sid);
            String verdict = (j == null || !isNonBlank(j.get("judgement_type_id")))
                    ? "" : str(j.get("judgement_type_id")).trim().toUpperCase(Locale.ROOT);
            boolean solved = verdictPolicy.isSolved(verdict);
            boolean penalty = verdictPolicy.isPenalty(verdict);
            subs.add(new LiveTrackerDataset.SubmissionItem(
                    sid,
                    firstNonBlank(str(s.get("team_id")), ""),
                    firstNonBlank(str(s.get("problem_id")), ""),
                    (int) relSec,
                    verdict,
                    solved,
                    penalty
            ));
        }
        subs.sort(LiveTrackerRuleEngine::compareSub);

        String startedAt = isNonBlank(contestMeta.get("start_time"))
                ? str(contestMeta.get("start_time"))
                : (isNonBlank(rawState.get("started")) ? str(rawState.get("started")) : null);
        boolean frozen = isNonBlank(rawState.get("frozen")) && !isNonBlank(rawState.get("thawed"));

        Integer contestTimeSec = null;
        if (startedAt != null && !startedAt.isBlank()) {
            try {
                long elapsed = Duration.between(OffsetDateTime.parse(startedAt.strip()), OffsetDateTime.now()).getSeconds();
                contestTimeSec = (int) Math.max(0L, Math.min(durationSec, elapsed));
            } catch (Exception ignored) {
            }
        }

        String syncedAt = snapshot.fetchedAt() != null
                ? snapshot.fetchedAt().atOffset(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS).format(TS)
                : OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS).format(TS);

        return new LiveTrackerDataset(
                firstNonBlank(str(contestMeta.get("formal_name")), str(contestMeta.get("name")), snapshot.ojContestId()),
                sourceType == null || sourceType.isBlank() ? "contest" : sourceType,
                durationSec,
                penaltyTime,
                startedAt,
                frozen,
                contestTimeSec,
                syncedAt,
                problems,
                teams,
                subs,
                List.of()
        );
    }

    // ==================== 3. 自动刷新配置 ====================

    /** 开关平台比赛的滚榜后台自动刷新并设置轮询间隔（15..3600s，即使尚无快照也允许保存）。 */
    public PlatformRollcallMeta updateAutoRefresh(Long contestId, boolean enabled, Integer intervalSec) {
        Contest contest = requireContest(contestId);
        if (isArchivedStatus(contest.getStatus())) {
            throw ApiException.badRequest("归档中或已归档的比赛不支持开启或修改自动更新");
        }
        if (!hasOjBinding(contest)) {
            throw ApiException.badRequest("比赛未关联 OJ，无法配置滚榜自动更新");
        }
        String ojName = resolveOjName(contest);
        Set<String> starredGroups = safeStarredGroups(contest);

        synchronized (lockFor(contestId)) {
            PlatformRollcallContent existing = readSnapshotUnlocked(contestId);
            PlatformRollcallMeta prev = existing == null ? null : existing.meta();
            Map<String, Object> existingData = existing == null ? null : existing.data();

            int nextInterval = intervalSec != null
                    ? clampIntervalSec(intervalSec)
                    : (prev != null ? clampIntervalSec(prev.autoRefreshIntervalSec()) : DEFAULT_REFRESH_INTERVAL_SEC);
            String nextStoppedReason = null;

            PlatformRollcallMeta updated;
            if (prev != null) {
                int defaultFreezeMin = parseFreezeDurationMinutes(contest.getFreezeDuration());
                Map<String, Object> refreshedSummary = refreshDefaultSummary(contest, prev.defaultRuleSummary(), starredGroups);
                updated = new PlatformRollcallMeta(
                        contest.getId(),
                        contest.getName(),
                        contest.getStatus(),
                        true,
                        contest.getOjConfigId(),
                        ojName,
                        contest.getOjContestId(),
                        prev.hasSnapshot() && existingData != null,
                        prev.source(),
                        prev.savedAt(),
                        prev.teamCount(),
                        prev.problemCount(),
                        prev.pendingCount(),
                        prev.pendingJudgements(),
                        prev.freezeEnabled(),
                        prev.freezeMinutes(),
                        defaultFreezeMin,
                        enabled,
                        nextInterval,
                        nextStoppedReason,
                        prev.lastSuccessAt(),
                        prev.lastAttemptAt(),
                        prev.lastAttemptOk(),
                        prev.lastError(),
                        prev.dataRevision(),
                        prev.hasRawFeed() || Files.isRegularFile(rawFeedPath(contestId)),
                        prev.hasRuleOverride(),
                        prev.ruleOverride(),
                        refreshedSummary
                );
            } else {
                int defaultFreezeMin = parseFreezeDurationMinutes(contest.getFreezeDuration());
                Map<String, Object> defaultSummary = buildDefaultRuleSummary(contest, List.of(), starredGroups);
                updated = new PlatformRollcallMeta(
                        contest.getId(),
                        contest.getName(),
                        contest.getStatus(),
                        true,
                        contest.getOjConfigId(),
                        ojName,
                        contest.getOjContestId(),
                        false,
                        null,
                        null,
                        0,
                        0,
                        0,
                        0,
                        false,
                        defaultFreezeMin,
                        defaultFreezeMin,
                        enabled,
                        nextInterval,
                        nextStoppedReason,
                        null,
                        null,
                        null,
                        null,
                        0L,
                        Files.isRegularFile(rawFeedPath(contestId)),
                        false,
                        null,
                        defaultSummary
                );
            }

            persistSnapshotUnlocked(contestId, new PlatformRollcallContent(updated, existingData));
            derivedMetaCache.remove(contestId);
            return applyDelegatedFlag(updated);
        }
    }

    // ==================== 4. 现场临时规则覆盖 & 清除（100% 离线，不改 DB / 不改归档） ====================

    /**
     * 临时覆盖封榜时长、分组治理规则与奖牌配置并纯离线重算。
     * 绝不修改 DB 中的 Contest 表，也绝不修改 archive/final.json。
     */
    public Map<String, Object> updateRuleOverride(Long contestId,
                                                  String customTitle,
                                                  Integer freezeMinutes,
                                                  List<OjDirectRollcallService.GroupRule> groupRules,
                                                  boolean hasMedalConfigKey,
                                                  Map<String, Object> medalConfig) {
        return updateRuleOverride(contestId, customTitle != null, customTitle,
                freezeMinutes, groupRules, hasMedalConfigKey, medalConfig);
    }

    /**
     * 临时覆盖封榜时长、分组治理规则与奖牌配置并纯离线重算（支持显式传空标题恢复平台赛名）。
     * 绝不修改 DB 中的 Contest 表，也绝不修改 archive/final.json。
     */
    public Map<String, Object> updateRuleOverride(Long contestId,
                                                  boolean hasTitleKey,
                                                  String customTitle,
                                                  Integer freezeMinutes,
                                                  List<OjDirectRollcallService.GroupRule> groupRules,
                                                  boolean hasMedalConfigKey,
                                                  Map<String, Object> medalConfig) {
        Contest contest = requireContest(contestId);
        String ojName = resolveOjName(contest);
        boolean archived = isArchivedStatus(contest.getStatus());
        Set<String> starredGroups = safeStarredGroups(contest);
        int defaultFreezeMin = parseFreezeDurationMinutes(contest.getFreezeDuration());

        synchronized (lockFor(contestId)) {
            String rawNdjson = resolveOfflineRawFeedUnlocked(contestId, archived);
            if (rawNdjson == null || rawNdjson.isBlank()) {
                throw ApiException.badRequest("比赛 #" + contestId + " 尚无本地原始赛果数据，请先同步一次 OJ 数据");
            }

            PlatformRollcallContent existing = readSnapshotUnlocked(contestId);
            PlatformRollcallMeta prev = existing == null ? null : existing.meta();
            Map<String, Object> prevOverride = (prev != null && prev.ruleOverride() != null) ? prev.ruleOverride() : Map.of();

            List<OjDirectRollcallService.RawGroupInfo> rawGroups = extractRawGroupsFromNdjson(rawNdjson, starredGroups);

            String effectiveTitle;
            if (hasTitleKey) {
                effectiveTitle = isNonBlank(customTitle) ? customTitle.trim() : contest.getName();
            } else {
                effectiveTitle = isNonBlank(str(prevOverride.get("title")))
                        ? str(prevOverride.get("title")).trim() : contest.getName();
            }

            int effectiveFreezeMin;
            if (freezeMinutes != null) {
                effectiveFreezeMin = Math.max(0, freezeMinutes);
            } else if (prevOverride.get("freeze_minutes") != null) {
                effectiveFreezeMin = Math.max(0, toInt(prevOverride.get("freeze_minutes"), defaultFreezeMin));
            } else if (prev != null && prev.freezeMinutes() != null) {
                effectiveFreezeMin = Math.max(0, prev.freezeMinutes());
            } else {
                effectiveFreezeMin = defaultFreezeMin;
            }

            List<OjDirectRollcallService.GroupRule> effectiveGroupRules;
            if (groupRules != null && !groupRules.isEmpty()) {
                effectiveGroupRules = OjDirectRollcallService.mergeGroupRulesWithDiscovered(groupRules, rawGroups);
            } else {
                List<OjDirectRollcallService.GroupRule> prevRules = extractGroupRulesFromMap(prevOverride);
                effectiveGroupRules = !prevRules.isEmpty()
                        ? OjDirectRollcallService.mergeGroupRulesWithDiscovered(prevRules, rawGroups)
                        : buildDefaultGroupRules(rawGroups, starredGroups);
            }

            Map<String, Object> effectiveMedalConfig;
            if (hasMedalConfigKey) {
                effectiveMedalConfig = (medalConfig != null && !medalConfig.isEmpty())
                        ? MedalPolicy.normalizeConfig(medalConfig) : null;
            } else if (prev != null && prev.hasRuleOverride()) {
                effectiveMedalConfig = asMapOrNull(prevOverride.get("medal_config"));
            } else {
                List<String> officialGroups = extractOfficialGroupsFromRuleList(rawGroups, effectiveGroupRules);
                effectiveMedalConfig = defaultMedalConfig(contest, officialGroups);
            }

            int prevPendingJudgements = prev == null ? 0 : prev.pendingJudgements();
            OjDirectRollcallService.DirectRuleConfig ruleConfig =
                    new OjDirectRollcallService.DirectRuleConfig(
                            effectiveFreezeMin, effectiveGroupRules, effectiveMedalConfig);
            RollcallDataAssembler.AssembleResult assembled = directService.assembleWithRules(
                    rawNdjson, effectiveTitle, ruleConfig, prevPendingJudgements);

            Map<String, Object> ruleOverrideMap = buildRuleOverrideMap(
                    effectiveTitle, effectiveFreezeMin, effectiveGroupRules, effectiveMedalConfig, rawGroups);
            Map<String, Object> defaultSummary = buildDefaultRuleSummary(contest, rawGroups, starredGroups);

            int[] counts = extractTeamProblemCounts(assembled.data());
            long baseRev = prev != null ? prev.dataRevision() : (archived ? 1L : 0L);
            long nextRev = baseRev + 1L;
            String now = nowIso();

            boolean autoEnabled = !archived && prev != null && prev.autoRefreshEnabled();
            int intervalSec = prev != null
                    ? clampIntervalSec(prev.autoRefreshIntervalSec()) : DEFAULT_REFRESH_INTERVAL_SEC;
            String autoStoppedReason = archived
                    ? AUTO_STOPPED_ARCHIVED
                    : (prev == null ? null : prev.autoStoppedReason());

            PlatformRollcallMeta savedMeta = new PlatformRollcallMeta(
                    contest.getId(),
                    contest.getName(),
                    contest.getStatus(),
                    hasOjBinding(contest),
                    contest.getOjConfigId(),
                    ojName,
                    contest.getOjContestId(),
                    true,
                    archived ? "archive_override" : "offline_recalc",
                    now,
                    counts[0],
                    counts[1],
                    assembled.pendingCount(),
                    prevPendingJudgements,
                    assembled.freezeEnabled(),
                    effectiveFreezeMin,
                    defaultFreezeMin,
                    autoEnabled,
                    intervalSec,
                    autoStoppedReason,
                    prev == null ? null : prev.lastSuccessAt(),
                    prev == null ? null : prev.lastAttemptAt(),
                    prev == null ? null : prev.lastAttemptOk(),
                    prev == null ? null : prev.lastError(),
                    nextRev,
                    true,
                    true,
                    ruleOverrideMap,
                    defaultSummary
            );

            persistSnapshotUnlocked(contestId, new PlatformRollcallContent(savedMeta, assembled.data()));

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("meta", applyDelegatedFlag(savedMeta));
            out.put("pending_count", assembled.pendingCount());
            return out;
        }
    }

    /** 清除临时规则覆盖，按当前平台比赛最新配置纯离线重算并递增 data_revision。 */
    public Map<String, Object> clearRuleOverride(Long contestId) {
        Contest contest = requireContest(contestId);
        String ojName = resolveOjName(contest);
        boolean archived = isArchivedStatus(contest.getStatus());
        Set<String> starredGroups = safeStarredGroups(contest);
        int defaultFreezeMin = parseFreezeDurationMinutes(contest.getFreezeDuration());

        synchronized (lockFor(contestId)) {
            PlatformRollcallContent existing = readSnapshotUnlocked(contestId);
            PlatformRollcallMeta prev = existing == null ? null : existing.meta();
            long baseRev = prev != null ? prev.dataRevision() : (archived ? 1L : 0L);
            long nextRev = baseRev + 1L;

            if (archived) {
                Map<String, Object> archivePayload = safeReadArchive(contestId);
                Map<String, Object> archiveRollcall = archivePayload != null
                        ? asMapOrNull(archivePayload.get("rollcall")) : null;
                if (archiveRollcall != null) {
                    PlatformRollcallMeta baseArchiveMeta = buildArchiveMeta(contest, ojName, archivePayload, archiveRollcall, nextRev);
                    persistSnapshotUnlocked(contestId, new PlatformRollcallContent(baseArchiveMeta, archiveRollcall));
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("meta", applyDelegatedFlag(baseArchiveMeta));
                    out.put("pending_count", baseArchiveMeta.pendingCount());
                    return out;
                }
            }

            String rawNdjson = resolveOfflineRawFeedUnlocked(contestId, archived);
            if (rawNdjson == null || rawNdjson.isBlank()) {
                throw ApiException.badRequest("比赛 #" + contestId + " 尚无本地原始赛果数据，无法恢复重算");
            }

            List<OjDirectRollcallService.RawGroupInfo> rawGroups = extractRawGroupsFromNdjson(rawNdjson, starredGroups);
            List<OjDirectRollcallService.GroupRule> defaultGroupRules = buildDefaultGroupRules(rawGroups, starredGroups);
            List<String> officialGroups = extractOfficialGroups(rawGroups, starredGroups);
            Map<String, Object> defaultMedal = defaultMedalConfig(contest, officialGroups);
            int prevPendingJudgements = prev == null ? 0 : prev.pendingJudgements();

            OjDirectRollcallService.DirectRuleConfig defaultConfig =
                    new OjDirectRollcallService.DirectRuleConfig(defaultFreezeMin, defaultGroupRules, defaultMedal);
            RollcallDataAssembler.AssembleResult assembled = directService.assembleWithRules(
                    rawNdjson, contest.getName(), defaultConfig, prevPendingJudgements);

            Map<String, Object> defaultSummary = buildDefaultRuleSummary(contest, rawGroups, starredGroups);
            int[] counts = extractTeamProblemCounts(assembled.data());
            String now = nowIso();
            boolean hasPrimaryRawFeed = Files.isRegularFile(rawFeedPath(contestId));

            boolean autoEnabled = !archived && prev != null && prev.autoRefreshEnabled();
            int intervalSec = prev != null
                    ? clampIntervalSec(prev.autoRefreshIntervalSec()) : DEFAULT_REFRESH_INTERVAL_SEC;
            String autoStoppedReason = archived
                    ? AUTO_STOPPED_ARCHIVED
                    : (prev == null ? null : prev.autoStoppedReason());

            PlatformRollcallMeta savedMeta = new PlatformRollcallMeta(
                    contest.getId(),
                    contest.getName(),
                    contest.getStatus(),
                    hasOjBinding(contest),
                    contest.getOjConfigId(),
                    ojName,
                    contest.getOjContestId(),
                    true,
                    hasPrimaryRawFeed ? "offline_recalc" : "resolver_cache",
                    now,
                    counts[0],
                    counts[1],
                    assembled.pendingCount(),
                    prevPendingJudgements,
                    assembled.freezeEnabled(),
                    defaultFreezeMin,
                    defaultFreezeMin,
                    autoEnabled,
                    intervalSec,
                    autoStoppedReason,
                    prev == null ? null : prev.lastSuccessAt(),
                    prev == null ? null : prev.lastAttemptAt(),
                    prev == null ? null : prev.lastAttemptOk(),
                    prev == null ? null : prev.lastError(),
                    nextRev,
                    true,
                    false,
                    null,
                    defaultSummary
            );

            persistSnapshotUnlocked(contestId, new PlatformRollcallContent(savedMeta, assembled.data()));

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("meta", applyDelegatedFlag(savedMeta));
            out.put("pending_count", assembled.pendingCount());
            return out;
        }
    }

    // ==================== 5. 供后台调度器调用的轻量辅助 ====================

    /** 轻量读取磁盘上已保存的快照 meta（不解析归档或 resolver 缓存，供调度器每 5s 扫描）。 */
    Optional<PlatformRollcallMeta> readStoredSnapshotMeta(Long contestId) {
        if (contestId == null) {
            return Optional.empty();
        }
        Path p = snapshotPath(contestId);
        if (!Files.isRegularFile(p)) {
            return Optional.empty();
        }
        synchronized (lockFor(contestId)) {
            PlatformRollcallContent c = readSnapshotUnlocked(contestId);
            return c == null || c.meta() == null ? Optional.empty() : Optional.of(c.meta());
        }
    }

    /** 比赛切入归档态时，若磁盘快照仍开着自动更新，则静默关闭并标记 contest_archived。 */
    void disableAutoRefreshIfArchived(Contest contest) {
        if (contest == null || !isArchivedStatus(contest.getStatus())) {
            return;
        }
        Path p = snapshotPath(contest.getId());
        if (!Files.isRegularFile(p)) {
            return;
        }
        synchronized (lockFor(contest.getId())) {
            PlatformRollcallContent existing = readSnapshotUnlocked(contest.getId());
            if (existing == null || existing.meta() == null) {
                return;
            }
            PlatformRollcallMeta cur = existing.meta();
            if (!cur.autoRefreshEnabled() && AUTO_STOPPED_ARCHIVED.equals(cur.autoStoppedReason())) {
                return;
            }
            PlatformRollcallMeta updated = new PlatformRollcallMeta(
                    cur.contestId(), cur.contestName(), contest.getStatus(),
                    cur.hasOj(), cur.ojConfigId(), cur.ojConfigName(), cur.ojContestId(),
                    cur.hasSnapshot(), cur.source(), cur.savedAt(),
                    cur.teamCount(), cur.problemCount(), cur.pendingCount(), cur.pendingJudgements(),
                    cur.freezeEnabled(), cur.freezeMinutes(), cur.defaultFreezeMinutes(),
                    false, cur.autoRefreshIntervalSec(), AUTO_STOPPED_ARCHIVED,
                    cur.lastSuccessAt(), cur.lastAttemptAt(), cur.lastAttemptOk(), cur.lastError(),
                    cur.dataRevision(), cur.hasRawFeed(), cur.hasRuleOverride(),
                    cur.ruleOverride(), cur.defaultRuleSummary()
            );
            persistSnapshotUnlocked(contest.getId(), new PlatformRollcallContent(updated, existing.data()));
        }
    }

    // ==================== 内部核心逻辑 ====================

    /** 融合平台分组与打星基线到 DOMjudge 原始 NDJSON。 */
    @SuppressWarnings("unchecked")
    private FusedRawFeed fusePlatformGroupsIntoRawFeed(Contest contest,
                                                      OjDirectRollcallService.FetchedRawFeed fetched) {
        List<Map<String, Object>> events = directService.parseNdjson(fetched.ndjson());
        Set<String> starredGroups = safeStarredGroups(contest);

        Map<String, Map<String, Object>> origGroupsById = new LinkedHashMap<>();
        List<String> teamIds = new ArrayList<>();
        for (Map<String, Object> ev : events) {
            String type = str(ev.get("type"));
            String id = str(ev.get("id"));
            Map<String, Object> d = ev.get("data") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            if ("groups".equals(type) && id != null) {
                origGroupsById.put(id, d);
            } else if ("teams".equals(type) && id != null) {
                teamIds.add(id);
            }
        }

        ScoreboardService.TeamGroupMapping mapping = null;
        try {
            mapping = scoreboardService.buildTeamGroupMapping(contest, teamIds);
        } catch (Exception e) {
            log.debug("获取比赛 {} 平台分组映射失败，回退 DOMjudge 原始分组: {}", contest.getId(), e.getMessage());
        }

        List<String> platformGroupNames = (mapping != null && mapping.groupNames() != null)
                ? mapping.groupNames() : List.of();
        Map<String, String> teamGroupMap = (mapping != null && mapping.teamGroupMap() != null)
                ? mapping.teamGroupMap() : Map.of();
        boolean anyTeamMapped = teamGroupMap.values().stream().anyMatch(v -> v != null && !v.isBlank());
        boolean usePlatformGroups = !platformGroupNames.isEmpty() && (anyTeamMapped || teamIds.isEmpty());

        if (!usePlatformGroups) {
            // 平台未配置有效分组：优雅保留 DOMjudge 原始分组（若 starredGroups 命中组名也一并兼容）
            if (starredGroups.isEmpty()) {
                return new FusedRawFeed(fetched.ndjson(), fetched.rawGroups());
            }
            Set<String> starredOrigGids = new LinkedHashSet<>();
            List<Map<String, Object>> updatedEvents = new ArrayList<>(events.size());
            for (Map<String, Object> ev : events) {
                String type = str(ev.get("type"));
                String id = str(ev.get("id"));
                if ("groups".equals(type) && id != null) {
                    Map<String, Object> gd = new LinkedHashMap<>(asMap(ev.get("data")));
                    String gname = firstNonBlank(str(gd.get("name")), id);
                    boolean hidden = boolVal(gd.get("hidden"));
                    if (!hidden && starredGroups.contains(gname)) {
                        gd.put("starred", true);
                        gd.put("sortorder", Math.max(1, toInt(gd.get("sortorder"), 0)));
                        starredOrigGids.add(id);
                    }
                    updatedEvents.add(OjDirectRollcallService.eventObj("groups", id, gd));
                } else if ("teams".equals(type) && id != null) {
                    Map<String, Object> td = new LinkedHashMap<>(asMap(ev.get("data")));
                    for (String gid : asStringList(td.get("group_ids"))) {
                        if (starredOrigGids.contains(gid)) {
                            td.put("starred", true);
                            break;
                        }
                    }
                    updatedEvents.add(OjDirectRollcallService.eventObj("teams", id, td));
                } else {
                    updatedEvents.add(ev);
                }
            }
            String ndjson = directService.serializeNdjson(updatedEvents);
            return new FusedRawFeed(ndjson, extractRawGroupsFromNdjson(ndjson, starredGroups));
        }

        // 平台配置了有效分组：构造稳定 group id，将平台分组写入 groups 并更新各队 group_ids 与 starred
        Map<String, String> platformGidByName = new LinkedHashMap<>();
        for (String name : platformGroupNames) {
            if (name != null && !name.isBlank()) {
                String trimmed = name.trim();
                platformGidByName.putIfAbsent(trimmed, stablePlatformGroupId(trimmed));
            }
        }
        Map<String, Integer> platformTeamCounts = new LinkedHashMap<>();
        Map<String, Integer> retainedOrigTeamCounts = new LinkedHashMap<>();
        Set<String> retainedOrigGroupIds = new LinkedHashSet<>();

        List<Map<String, Object>> updatedTeamEvents = new ArrayList<>();
        for (Map<String, Object> ev : events) {
            if (!"teams".equals(str(ev.get("type")))) {
                continue;
            }
            String tid = str(ev.get("id"));
            if (tid == null) {
                continue;
            }
            Map<String, Object> td = new LinkedHashMap<>(asMap(ev.get("data")));
            String mappedGroup = teamGroupMap.get(tid);
            if (mappedGroup != null && !mappedGroup.isBlank()) {
                String gName = mappedGroup.trim();
                String gid = platformGidByName.computeIfAbsent(gName, PlatformRollcallService::stablePlatformGroupId);
                boolean isStarred = starredGroups.contains(gName);
                td.put("group_ids", List.of(gid));
                td.put("starred", isStarred);
                platformTeamCounts.merge(gName, 1, Integer::sum);
            } else {
                // 未映射到平台分组的队伍（如 DOMjudge 的 Jury/测试队）保留原 group_ids，避免隐藏队被意外放行
                List<String> origGids = asStringList(td.get("group_ids"));
                for (String ogid : origGids) {
                    retainedOrigGroupIds.add(ogid);
                    retainedOrigTeamCounts.merge(ogid, 1, Integer::sum);
                }
            }
            updatedTeamEvents.add(OjDirectRollcallService.eventObj("teams", tid, td));
        }

        List<Map<String, Object>> newGroupEvents = new ArrayList<>();
        List<OjDirectRollcallService.RawGroupInfo> rawGroups = new ArrayList<>();
        Set<String> emittedGids = new LinkedHashSet<>();

        for (Map.Entry<String, String> e : platformGidByName.entrySet()) {
            String gName = e.getKey();
            String gid = e.getValue();
            boolean isStarred = starredGroups.contains(gName);
            int sortorder = isStarred ? 1 : 0;
            int count = platformTeamCounts.getOrDefault(gName, 0);

            Map<String, Object> gd = new LinkedHashMap<>();
            gd.put("id", gid);
            gd.put("name", gName);
            gd.put("sortorder", sortorder);
            gd.put("hidden", false);
            gd.put("starred", isStarred);
            newGroupEvents.add(OjDirectRollcallService.eventObj("groups", gid, gd));
            rawGroups.add(new OjDirectRollcallService.RawGroupInfo(
                    gid, gName, sortorder, false, count, isStarred ? "starred" : "official"));
            emittedGids.add(gid);
        }

        for (String ogid : retainedOrigGroupIds) {
            if (emittedGids.contains(ogid)) {
                continue;
            }
            Map<String, Object> orig = origGroupsById.getOrDefault(ogid, Map.of());
            String oname = firstNonBlank(str(orig.get("name")), ogid);
            boolean hidden = boolVal(orig.get("hidden"));
            int so = toInt(orig.get("sortorder"), 0);
            boolean isStarred = !hidden && (starredGroups.contains(oname) || boolVal(orig.get("starred")) || so > 0);
            Map<String, Object> gd = new LinkedHashMap<>(orig);
            gd.put("id", ogid);
            gd.put("name", oname);
            gd.put("sortorder", so);
            gd.put("hidden", hidden);
            if (isStarred) {
                gd.put("starred", true);
            }
            newGroupEvents.add(OjDirectRollcallService.eventObj("groups", ogid, gd));
            String role = hidden ? "exclude" : (isStarred ? "starred" : "official");
            rawGroups.add(new OjDirectRollcallService.RawGroupInfo(
                    ogid, oname, so, hidden, retainedOrigTeamCounts.getOrDefault(ogid, 0), role));
            emittedGids.add(ogid);
        }

        // 重建事件流：替换 groups 与 teams
        List<Map<String, Object>> fusedEvents = new ArrayList<>(events.size());
        boolean inserted = false;
        for (Map<String, Object> ev : events) {
            String type = str(ev.get("type"));
            if ("groups".equals(type) || "teams".equals(type)) {
                if (!inserted) {
                    fusedEvents.addAll(newGroupEvents);
                    fusedEvents.addAll(updatedTeamEvents);
                    inserted = true;
                }
            } else {
                fusedEvents.add(ev);
            }
        }
        if (!inserted) {
            fusedEvents.addAll(newGroupEvents);
            fusedEvents.addAll(updatedTeamEvents);
        }

        return new FusedRawFeed(directService.serializeNdjson(fusedEvents), rawGroups);
    }

    private PlatformRollcallMeta buildContestMetaLocal(Contest contest, String ojName) {
        Long contestId = contest.getId();
        boolean archived = isArchivedStatus(contest.getStatus());

        if (archived) {
            PlatformRollcallMeta cachedArchiveMeta = loadArchivedMetaCached(contest, ojName);
            if (cachedArchiveMeta != null) {
                return cachedArchiveMeta;
            }
            return buildEmptyMeta(contest, ojName, null, true);
        }

        PlatformRollcallContent stored;
        synchronized (lockFor(contestId)) {
            stored = readSnapshotUnlocked(contestId);
        }
        if (stored != null && stored.meta() != null && stored.meta().hasSnapshot() && stored.data() != null) {
            derivedMetaCache.remove(contestId);
            return refreshLiveMeta(contest, ojName, stored.meta());
        }

        PlatformRollcallMeta fallbackMeta = loadResolverCacheMetaCached(
                contest, ojName, stored == null ? null : stored.meta());
        if (fallbackMeta != null) {
            return fallbackMeta;
        }

        derivedMetaCache.remove(contestId);
        return buildEmptyMeta(contest, ojName, stored == null ? null : stored.meta(), false);
    }

    private PlatformRollcallMeta loadArchivedMetaCached(Contest contest, String ojName) {
        Long contestId = contest.getId();
        PlatformRollcallContent stored;
        synchronized (lockFor(contestId)) {
            stored = readSnapshotUnlocked(contestId);
        }
        if (stored != null && stored.meta() != null
                && stored.meta().hasSnapshot() && stored.data() != null
                && stored.meta().hasRuleOverride()
                && "archive_override".equals(stored.meta().source())) {
            derivedMetaCache.remove(contestId);
            return refreshLiveMeta(contest, ojName, stored.meta());
        }

        long rev = Math.max(1L, stored != null && stored.meta() != null ? stored.meta().dataRevision() : 1L);
        String fp = "archive|" + fileFingerprint(archiveFinalPath(contestId))
                + "|" + fileFingerprint(rawFeedPath(contestId)) + "|rev=" + rev;
        CachedDerivedMeta cached = derivedMetaCache.get(contestId);
        if (cached != null && fp.equals(cached.fingerprint())) {
            return refreshLiveMeta(contest, ojName, cached.meta());
        }

        Optional<PlatformRollcallContent> archivedContent = loadArchivedContent(contest, ojName);
        if (archivedContent.isEmpty()) {
            derivedMetaCache.remove(contestId);
            return null;
        }
        PlatformRollcallMeta meta = archivedContent.get().meta();
        derivedMetaCache.put(contestId, new CachedDerivedMeta(fp, meta));
        return meta;
    }

    private PlatformRollcallMeta loadResolverCacheMetaCached(Contest contest,
                                                             String ojName,
                                                             PlatformRollcallMeta storedMeta) {
        Long contestId = contest.getId();
        Path cacheFeed = findResolverCacheFeedPath(contestId);
        if (cacheFeed == null) {
            derivedMetaCache.remove(contestId);
            return null;
        }
        long storedRev = storedMeta == null ? 0L : storedMeta.dataRevision();
        Set<String> starredGroups = safeStarredGroups(contest);
        String fp = "resolver|" + cacheFeed.getFileName() + "|" + fileFingerprint(cacheFeed)
                + "|freeze=" + Objects.toString(contest.getFreezeDuration(), "")
                + "|medal=" + Objects.toString(contest.getMedalConfig(), "")
                + "|starred=" + starredGroups
                + "|rev=" + storedRev;
        CachedDerivedMeta cached = derivedMetaCache.get(contestId);
        if (cached != null && fp.equals(cached.fingerprint())) {
            PlatformRollcallMeta base = cached.meta();
            PlatformRollcallMeta merged = new PlatformRollcallMeta(
                    base.contestId(), base.contestName(), base.contestStatus(), base.hasOj(),
                    base.ojConfigId(), base.ojConfigName(), base.ojContestId(), base.hasSnapshot(),
                    base.source(), base.savedAt(), base.teamCount(), base.problemCount(),
                    base.pendingCount(), base.pendingJudgements(), base.freezeEnabled(),
                    base.freezeMinutes(), base.defaultFreezeMinutes(),
                    storedMeta != null && storedMeta.autoRefreshEnabled(),
                    storedMeta != null ? clampIntervalSec(storedMeta.autoRefreshIntervalSec()) : DEFAULT_REFRESH_INTERVAL_SEC,
                    storedMeta == null ? null : storedMeta.autoStoppedReason(),
                    storedMeta == null ? null : storedMeta.lastSuccessAt(),
                    storedMeta == null ? null : storedMeta.lastAttemptAt(),
                    storedMeta == null ? null : storedMeta.lastAttemptOk(),
                    storedMeta == null ? null : storedMeta.lastError(),
                    storedRev, base.hasRawFeed(), base.hasRuleOverride(),
                    base.ruleOverride(), base.defaultRuleSummary()
            );
            return refreshLiveMeta(contest, ojName, merged);
        }

        Optional<PlatformRollcallContent> fallback = loadResolverCacheFallback(contest, ojName, storedMeta);
        if (fallback.isEmpty()) {
            derivedMetaCache.remove(contestId);
            return null;
        }
        PlatformRollcallMeta meta = fallback.get().meta();
        derivedMetaCache.put(contestId, new CachedDerivedMeta(fp, meta));
        return meta;
    }

    private Path archiveFinalPath(Long contestId) {
        return props.dataDirPath().resolve(String.valueOf(contestId)).resolve("archive").resolve("final.json");
    }

    private static String fileFingerprint(Path p) {
        if (p == null || !Files.isRegularFile(p)) {
            return "absent";
        }
        try {
            return Files.getLastModifiedTime(p).toMillis() + ":" + Files.size(p);
        } catch (IOException e) {
            return "err";
        }
    }

    private Optional<PlatformRollcallContent> loadArchivedContent(Contest contest, String ojName) {
        Long contestId = contest.getId();
        PlatformRollcallContent stored;
        synchronized (lockFor(contestId)) {
            stored = readSnapshotUnlocked(contestId);
        }

        // 优先兼容用户显式在归档后做的离线规则覆盖（绝不改 archive/final.json）
        if (stored != null && stored.meta() != null
                && stored.meta().hasSnapshot() && stored.data() != null
                && stored.meta().hasRuleOverride()
                && "archive_override".equals(stored.meta().source())) {
            PlatformRollcallMeta refreshed = refreshLiveMeta(contest, ojName, stored.meta());
            return Optional.of(new PlatformRollcallContent(refreshed, stored.data()));
        }

        Map<String, Object> archivePayload = safeReadArchive(contestId);
        if (archivePayload != null) {
            Map<String, Object> rollcall = asMapOrNull(archivePayload.get("rollcall"));
            if (rollcall != null) {
                long rev = Math.max(1L, stored != null && stored.meta() != null ? stored.meta().dataRevision() : 1L);
                PlatformRollcallMeta meta = buildArchiveMeta(contest, ojName, archivePayload, rollcall, rev);
                return Optional.of(new PlatformRollcallContent(meta, rollcall));
            }
        }

        // 归档文件缺失或不含赛果时，若此前留有本地快照则兜底返回（仍强制关闭自动刷新）
        if (stored != null && stored.meta() != null && stored.meta().hasSnapshot() && stored.data() != null) {
            PlatformRollcallMeta refreshed = refreshLiveMeta(contest, ojName, stored.meta());
            return Optional.of(new PlatformRollcallContent(refreshed, stored.data()));
        }
        return Optional.empty();
    }

    private PlatformRollcallMeta buildArchiveMeta(Contest contest,
                                                  String ojName,
                                                  Map<String, Object> archivePayload,
                                                  Map<String, Object> rollcall,
                                                  long dataRevision) {
        int[] counts = extractTeamProblemCounts(rollcall);
        int pendingCount = countPendingSubmissions(rollcall);
        Map<String, Object> rcMeta = asMap(rollcall.get("meta"));
        boolean freezeEnabled = Boolean.TRUE.equals(archivePayload.get("freeze_enabled"))
                || Boolean.TRUE.equals(rcMeta.get("freezeEnabled"));
        int defaultFreezeMin = parseFreezeDurationMinutes(contest.getFreezeDuration());
        Integer freezeMinutes = resolveFreezeMinutesFromRollcallData(rcMeta, freezeEnabled, defaultFreezeMin);
        String savedAt = str(archivePayload.get("saved_at"));
        String archiveFeed = archivePayload.get("event_feed") instanceof String s ? s : null;
        String effectiveRawFeed = isNonBlank(archiveFeed) ? archiveFeed : readTextIfExists(rawFeedPath(contest.getId()));
        boolean hasRawFeed = isNonBlank(effectiveRawFeed);
        Set<String> starredGroups = safeStarredGroups(contest);
        List<OjDirectRollcallService.RawGroupInfo> rawGroups = hasRawFeed
                ? extractRawGroupsFromNdjson(effectiveRawFeed, starredGroups) : List.of();
        Map<String, Object> defaultSummary = buildDefaultRuleSummary(contest, rawGroups, starredGroups);

        return new PlatformRollcallMeta(
                contest.getId(),
                contest.getName(),
                contest.getStatus(),
                hasOjBinding(contest),
                contest.getOjConfigId(),
                ojName,
                contest.getOjContestId(),
                true,
                "archive",
                savedAt,
                counts[0],
                counts[1],
                pendingCount,
                0,
                freezeEnabled,
                freezeMinutes,
                defaultFreezeMin,
                false,
                DEFAULT_REFRESH_INTERVAL_SEC,
                AUTO_STOPPED_ARCHIVED,
                savedAt,
                null,
                null,
                null,
                dataRevision,
                hasRawFeed,
                false,
                null,
                defaultSummary
        );
    }

    private Optional<PlatformRollcallContent> loadResolverCacheFallback(Contest contest,
                                                                        String ojName,
                                                                        PlatformRollcallMeta storedMeta) {
        Long contestId = contest.getId();
        Path cacheFeed = findResolverCacheFeedPath(contestId);
        if (cacheFeed == null) {
            return Optional.empty();
        }
        String ndjson;
        String savedAt;
        try {
            ndjson = Files.readString(cacheFeed, StandardCharsets.UTF_8);
            if (ndjson.isBlank()) {
                return Optional.empty();
            }
            savedAt = Files.getLastModifiedTime(cacheFeed).toInstant()
                    .atOffset(CN_OFFSET).truncatedTo(ChronoUnit.SECONDS).format(TS);
        } catch (IOException e) {
            log.debug("读取比赛 {} 历史 resolver 缓存失败: {}", contestId, e.getMessage());
            return Optional.empty();
        }

        try {
            Set<String> starredGroups = safeStarredGroups(contest);
            List<OjDirectRollcallService.RawGroupInfo> rawGroups = extractRawGroupsFromNdjson(ndjson, starredGroups);
            List<OjDirectRollcallService.GroupRule> groupRules = buildDefaultGroupRules(rawGroups, starredGroups);
            int defaultFreezeMin = parseFreezeDurationMinutes(contest.getFreezeDuration());
            int effectiveFreezeMin = defaultFreezeMin;
            if ((contest.getFreezeDuration() == null || contest.getFreezeDuration().isBlank())) {
                // 若 Contest 未显式填 freezeDuration，尽量尊重历史缓存 feed 自带的封榜窗口
                int feedFreezeMin = extractFreezeMinutesFromNdjson(ndjson);
                if (feedFreezeMin > 0) {
                    effectiveFreezeMin = feedFreezeMin;
                }
            }
            List<String> officialGroups = extractOfficialGroups(rawGroups, starredGroups);
            Map<String, Object> medalConfig = defaultMedalConfig(contest, officialGroups);
            OjDirectRollcallService.DirectRuleConfig rules =
                    new OjDirectRollcallService.DirectRuleConfig(effectiveFreezeMin, groupRules, medalConfig);

            RollcallDataAssembler.AssembleResult assembled = directService.assembleWithRules(
                    ndjson, contest.getName(), rules, 0);
            int[] counts = extractTeamProblemCounts(assembled.data());
            Map<String, Object> defaultSummary = buildDefaultRuleSummary(contest, rawGroups, starredGroups);

            boolean autoEnabled = storedMeta != null && storedMeta.autoRefreshEnabled();
            int intervalSec = storedMeta != null
                    ? clampIntervalSec(storedMeta.autoRefreshIntervalSec()) : DEFAULT_REFRESH_INTERVAL_SEC;

            PlatformRollcallMeta meta = new PlatformRollcallMeta(
                    contest.getId(),
                    contest.getName(),
                    contest.getStatus(),
                    hasOjBinding(contest),
                    contest.getOjConfigId(),
                    ojName,
                    contest.getOjContestId(),
                    true,
                    "resolver_cache",
                    savedAt,
                    counts[0],
                    counts[1],
                    assembled.pendingCount(),
                    0,
                    assembled.freezeEnabled(),
                    effectiveFreezeMin,
                    defaultFreezeMin,
                    autoEnabled,
                    intervalSec,
                    storedMeta == null ? null : storedMeta.autoStoppedReason(),
                    storedMeta == null ? null : storedMeta.lastSuccessAt(),
                    storedMeta == null ? null : storedMeta.lastAttemptAt(),
                    storedMeta == null ? null : storedMeta.lastAttemptOk(),
                    storedMeta == null ? null : storedMeta.lastError(),
                    storedMeta == null ? 0L : storedMeta.dataRevision(),
                    true,
                    false,
                    null,
                    defaultSummary
            );
            return Optional.of(new PlatformRollcallContent(meta, assembled.data()));
        } catch (Exception e) {
            log.debug("离线组装比赛 {} 历史 resolver 缓存失败: {}", contestId, e.getMessage());
            return Optional.empty();
        }
    }

    private PlatformRollcallMeta refreshLiveMeta(Contest contest, String ojName, PlatformRollcallMeta stored) {
        boolean archived = isArchivedStatus(contest.getStatus());
        int defaultFreezeMin = parseFreezeDurationMinutes(contest.getFreezeDuration());
        Set<String> starredGroups = safeStarredGroups(contest);
        Map<String, Object> defaultSummary = refreshDefaultSummary(contest, stored.defaultRuleSummary(), starredGroups);
        boolean hasRawFeed = stored.hasRawFeed()
                || Files.isRegularFile(rawFeedPath(contest.getId()))
                || findResolverCacheFeedPath(contest.getId()) != null
                || (archived && archiveHasEventFeed(contest.getId()));

        return new PlatformRollcallMeta(
                contest.getId(),
                contest.getName(),
                contest.getStatus(),
                hasOjBinding(contest),
                contest.getOjConfigId(),
                ojName,
                contest.getOjContestId(),
                stored.hasSnapshot(),
                stored.source(),
                stored.savedAt(),
                stored.teamCount(),
                stored.problemCount(),
                stored.pendingCount(),
                stored.pendingJudgements(),
                stored.freezeEnabled(),
                stored.freezeMinutes(),
                defaultFreezeMin,
                archived ? false : stored.autoRefreshEnabled(),
                clampIntervalSec(stored.autoRefreshIntervalSec()),
                archived ? AUTO_STOPPED_ARCHIVED : stored.autoStoppedReason(),
                stored.lastSuccessAt(),
                stored.lastAttemptAt(),
                stored.lastAttemptOk(),
                stored.lastError(),
                stored.dataRevision(),
                hasRawFeed,
                stored.hasRuleOverride(),
                stored.ruleOverride(),
                defaultSummary
        );
    }

    private PlatformRollcallMeta buildEmptyMeta(Contest contest,
                                                String ojName,
                                                PlatformRollcallMeta storedMeta,
                                                boolean archived) {
        int defaultFreezeMin = parseFreezeDurationMinutes(contest.getFreezeDuration());
        Set<String> starredGroups = safeStarredGroups(contest);
        Map<String, Object> defaultSummary = buildDefaultRuleSummary(contest, List.of(), starredGroups);

        boolean autoEnabled = !archived && storedMeta != null && storedMeta.autoRefreshEnabled();
        int intervalSec = storedMeta != null
                ? clampIntervalSec(storedMeta.autoRefreshIntervalSec()) : DEFAULT_REFRESH_INTERVAL_SEC;
        String stoppedReason = archived
                ? AUTO_STOPPED_ARCHIVED
                : (storedMeta == null ? null : storedMeta.autoStoppedReason());

        return new PlatformRollcallMeta(
                contest.getId(),
                contest.getName(),
                contest.getStatus(),
                hasOjBinding(contest),
                contest.getOjConfigId(),
                ojName,
                contest.getOjContestId(),
                false,
                null,
                null,
                0,
                0,
                0,
                0,
                false,
                defaultFreezeMin,
                defaultFreezeMin,
                autoEnabled,
                intervalSec,
                stoppedReason,
                storedMeta == null ? null : storedMeta.lastSuccessAt(),
                storedMeta == null ? null : storedMeta.lastAttemptAt(),
                storedMeta == null ? null : storedMeta.lastAttemptOk(),
                storedMeta == null ? null : storedMeta.lastError(),
                storedMeta == null ? 0L : storedMeta.dataRevision(),
                Files.isRegularFile(rawFeedPath(contest.getId())),
                false,
                null,
                defaultSummary
        );
    }

    /**
     * 静默记录一次同步失败：
     * - 绝不覆盖已有 data 或 rollcall-raw-feed.ndjson
     * - 绝不递减/改动 data_revision
     * - 绝不关闭 auto_refresh_enabled
     * - 仅更新 last_attempt_at / last_attempt_ok=false / last_error
     */
    private void recordSyncFailure(Contest contest, String ojName, String errorMessage) {
        Long contestId = contest.getId();
        String msg = errorMessage == null ? "拉取失败" : errorMessage.strip();
        if (msg.length() > 300) {
            msg = msg.substring(0, 300) + "...";
        }
        String now = nowIso();
        Set<String> starredGroups = safeStarredGroups(contest);
        int defaultFreezeMin = parseFreezeDurationMinutes(contest.getFreezeDuration());

        synchronized (lockFor(contestId)) {
            Optional<Contest> latestOpt = contests.findById(contestId);
            if (latestOpt.isEmpty() || isArchivedStatus(latestOpt.get().getStatus())) {
                return;
            }
            PlatformRollcallContent existing = readSnapshotUnlocked(contestId);
            PlatformRollcallMeta prev = existing == null ? null : existing.meta();
            Map<String, Object> existingData = existing == null ? null : existing.data();

            PlatformRollcallMeta updated;
            if (prev != null) {
                updated = new PlatformRollcallMeta(
                        contest.getId(),
                        contest.getName(),
                        contest.getStatus(),
                        hasOjBinding(contest),
                        contest.getOjConfigId(),
                        ojName,
                        contest.getOjContestId(),
                        prev.hasSnapshot(),
                        prev.source(),
                        prev.savedAt(),
                        prev.teamCount(),
                        prev.problemCount(),
                        prev.pendingCount(),
                        prev.pendingJudgements(),
                        prev.freezeEnabled(),
                        prev.freezeMinutes(),
                        defaultFreezeMin,
                        prev.autoRefreshEnabled(),
                        clampIntervalSec(prev.autoRefreshIntervalSec()),
                        prev.autoStoppedReason(),
                        prev.lastSuccessAt(),
                        now,
                        Boolean.FALSE,
                        msg,
                        prev.dataRevision(),
                        prev.hasRawFeed(),
                        prev.hasRuleOverride(),
                        prev.ruleOverride(),
                        refreshDefaultSummary(contest, prev.defaultRuleSummary(), starredGroups)
                );
            } else {
                updated = new PlatformRollcallMeta(
                        contest.getId(),
                        contest.getName(),
                        contest.getStatus(),
                        hasOjBinding(contest),
                        contest.getOjConfigId(),
                        ojName,
                        contest.getOjContestId(),
                        false,
                        null,
                        null,
                        0,
                        0,
                        0,
                        0,
                        false,
                        defaultFreezeMin,
                        defaultFreezeMin,
                        false,
                        DEFAULT_REFRESH_INTERVAL_SEC,
                        null,
                        null,
                        now,
                        Boolean.FALSE,
                        msg,
                        0L,
                        Files.isRegularFile(rawFeedPath(contestId)),
                        false,
                        null,
                        buildDefaultRuleSummary(contest, List.of(), starredGroups)
                );
            }

            try {
                persistSnapshotUnlocked(contestId, new PlatformRollcallContent(updated, existingData));
            } catch (Exception ex) {
                log.warn("记录平台比赛 {} 滚榜拉取失败状态写盘异常: {}", contestId, ex.getMessage());
            }
        }
    }

    // ==================== 规则与分组辅助 ====================

    private Map<String, Object> buildDefaultRuleSummary(Contest contest,
                                                        List<OjDirectRollcallService.RawGroupInfo> discoveredGroups,
                                                        Set<String> starredGroups) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("freeze_minutes", parseFreezeDurationMinutes(contest.getFreezeDuration()));

        List<Map<String, Object>> groupsOut = new ArrayList<>();
        List<String> officialGroups;
        if (discoveredGroups != null && !discoveredGroups.isEmpty()) {
            for (OjDirectRollcallService.RawGroupInfo g : discoveredGroups) {
                String role = g.hidden()
                        ? "exclude"
                        : (starredGroups.contains(g.name()) ? "starred" : g.defaultRole());
                Map<String, Object> gm = new LinkedHashMap<>();
                gm.put("id", g.id());
                gm.put("name", g.name());
                gm.put("role", role);
                gm.put("starred", "starred".equals(role));
                gm.put("hidden", g.hidden());
                gm.put("team_count", g.teamCount());
                groupsOut.add(gm);
            }
            officialGroups = extractOfficialGroups(discoveredGroups, starredGroups);
        } else {
            List<String> platformNames = safePlatformGroupNames(contest);
            List<String> platformOfficials = new ArrayList<>();
            for (String gName : platformNames) {
                boolean isStarred = starredGroups.contains(gName);
                Map<String, Object> gm = new LinkedHashMap<>();
                gm.put("id", stablePlatformGroupId(gName));
                gm.put("name", gName);
                gm.put("role", isStarred ? "starred" : "official");
                gm.put("starred", isStarred);
                gm.put("hidden", false);
                gm.put("team_count", 0);
                groupsOut.add(gm);
                if (!isStarred && gName != null && !gName.isBlank()) {
                    platformOfficials.add(gName.trim());
                }
            }
            officialGroups = platformOfficials;
        }
        summary.put("medal_config", defaultMedalConfig(contest, officialGroups));
        summary.put("groups", groupsOut);
        return summary;
    }

    private Map<String, Object> refreshDefaultSummary(Contest contest,
                                                      Map<String, Object> existingSummary,
                                                      Set<String> starredGroups) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("freeze_minutes", parseFreezeDurationMinutes(contest.getFreezeDuration()));

        if (existingSummary != null && existingSummary.get("groups") instanceof List<?> list && !list.isEmpty()) {
            List<Map<String, Object>> refreshedGroups = new ArrayList<>(list.size());
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    Map<String, Object> gm = new LinkedHashMap<>();
                    String id = str(m.get("id"));
                    String name = firstNonBlank(str(m.get("name")), id);
                    boolean hidden = boolVal(m.get("hidden"));
                    String storedRole = str(m.get("role"));
                    boolean isPlatformGroup = id != null && name != null && id.equals(stablePlatformGroupId(name));
                    String role = hidden
                            ? "exclude"
                            : (starredGroups.contains(name) ? "starred"
                            : (isPlatformGroup ? "official"
                            : (isNonBlank(storedRole) ? storedRole : "official")));
                    gm.put("id", id);
                    gm.put("name", name);
                    gm.put("role", role);
                    gm.put("starred", "starred".equals(role));
                    gm.put("hidden", hidden);
                    gm.put("team_count", toInt(m.get("team_count"), 0));
                    refreshedGroups.add(gm);
                }
            }
            List<String> officialGroups = extractOfficialGroupsFromSummary(refreshedGroups);
            summary.put("medal_config", defaultMedalConfig(contest, officialGroups));
            summary.put("groups", refreshedGroups);
            return summary;
        }
        return buildDefaultRuleSummary(contest, List.of(), starredGroups);
    }

    /**
     * 从发现的原始组与打星集合中提取有效非打星正式组名：
     * 优先仅取有队伍（teamCount > 0）的非隐藏正式组，避免 DOMjudge 附带的 0 人空组把单轨赛误判为多轨赛；
     * 若所有正式组均为 0 队（赛前空态），再回退到全部非隐藏正式组。
     */
    private static List<String> extractOfficialGroups(List<OjDirectRollcallService.RawGroupInfo> rawGroups,
                                                      Set<String> starredGroups) {
        if (rawGroups == null || rawGroups.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> nonEmpty = new LinkedHashSet<>();
        LinkedHashSet<String> allOfficial = new LinkedHashSet<>();
        for (OjDirectRollcallService.RawGroupInfo g : rawGroups) {
            if (g == null || g.hidden() || g.name() == null || g.name().isBlank()) {
                continue;
            }
            String name = g.name().trim();
            String role = starredGroups != null && starredGroups.contains(name) ? "starred" : g.defaultRole();
            if (!"official".equals(role)) {
                continue;
            }
            allOfficial.add(name);
            if (g.teamCount() > 0) {
                nonEmpty.add(name);
            }
        }
        return new ArrayList<>(nonEmpty.isEmpty() ? allOfficial : nonEmpty);
    }

    private static List<String> extractOfficialGroupsFromSummary(List<Map<String, Object>> summaryGroups) {
        if (summaryGroups == null || summaryGroups.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> nonEmpty = new LinkedHashSet<>();
        LinkedHashSet<String> allOfficial = new LinkedHashSet<>();
        for (Map<String, Object> gm : summaryGroups) {
            if (gm == null || boolVal(gm.get("hidden")) || !"official".equals(str(gm.get("role")))) {
                continue;
            }
            String name = str(gm.get("name"));
            if (name == null || name.isBlank()) {
                continue;
            }
            String trimmed = name.trim();
            allOfficial.add(trimmed);
            if (toInt(gm.get("team_count"), 0) > 0) {
                nonEmpty.add(trimmed);
            }
        }
        return new ArrayList<>(nonEmpty.isEmpty() ? allOfficial : nonEmpty);
    }

    private static List<String> extractOfficialGroupsFromRuleList(List<OjDirectRollcallService.RawGroupInfo> rawGroups,
                                                                  List<OjDirectRollcallService.GroupRule> rules) {
        if (rules == null || rules.isEmpty()) {
            return List.of();
        }
        Map<String, Integer> countById = new HashMap<>();
        Map<String, Integer> countByName = new HashMap<>();
        if (rawGroups != null) {
            for (OjDirectRollcallService.RawGroupInfo g : rawGroups) {
                if (g.id() != null) countById.put(g.id(), g.teamCount());
                if (g.name() != null) countByName.put(g.name(), g.teamCount());
            }
        }
        LinkedHashSet<String> nonEmpty = new LinkedHashSet<>();
        LinkedHashSet<String> allOfficial = new LinkedHashSet<>();
        for (OjDirectRollcallService.GroupRule r : rules) {
            if (r == null || !"official".equals(r.role())) {
                continue;
            }
            String effName = (r.mergeInto() != null && !r.mergeInto().isBlank())
                    ? r.mergeInto().trim() : (r.name() == null ? "" : r.name().trim());
            if (effName.isEmpty()) {
                continue;
            }
            allOfficial.add(effName);
            int tc = r.id() != null && countById.containsKey(r.id())
                    ? countById.get(r.id()) : countByName.getOrDefault(r.name(), 0);
            if (tc > 0) {
                nonEmpty.add(effName);
            }
        }
        return new ArrayList<>(nonEmpty.isEmpty() ? allOfficial : nonEmpty);
    }

    private List<OjDirectRollcallService.GroupRule> buildDefaultGroupRules(
            List<OjDirectRollcallService.RawGroupInfo> rawGroups, Set<String> starredGroups) {
        List<OjDirectRollcallService.GroupRule> rules = new ArrayList<>();
        for (OjDirectRollcallService.RawGroupInfo g : rawGroups) {
            String role = g.hidden()
                    ? "exclude"
                    : (starredGroups.contains(g.name()) ? "starred" : g.defaultRole());
            rules.add(new OjDirectRollcallService.GroupRule(g.id(), g.name(), role, ""));
        }
        return rules;
    }

    private Map<String, Object> buildRuleOverrideMap(String title,
                                                     int freezeMin,
                                                     List<OjDirectRollcallService.GroupRule> groupRules,
                                                     Map<String, Object> medalConfig,
                                                     List<OjDirectRollcallService.RawGroupInfo> rawGroups) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", title);
        m.put("freeze_minutes", freezeMin);

        List<Map<String, Object>> ruleList = new ArrayList<>();
        for (OjDirectRollcallService.GroupRule r : groupRules) {
            Map<String, Object> rm = new LinkedHashMap<>();
            rm.put("id", r.id());
            rm.put("name", r.name());
            rm.put("role", r.normalizedRole());
            rm.put("merge_into", r.normalizedMergeInto());
            ruleList.add(rm);
        }
        m.put("group_rules", ruleList);
        m.put("medal_config", medalConfig != null && !medalConfig.isEmpty() ? medalConfig : null);

        List<Map<String, Object>> rgList = new ArrayList<>();
        for (OjDirectRollcallService.RawGroupInfo g : rawGroups) {
            Map<String, Object> gm = new LinkedHashMap<>();
            gm.put("id", g.id());
            gm.put("name", g.name());
            gm.put("sortorder", g.sortorder());
            gm.put("hidden", g.hidden());
            gm.put("team_count", g.teamCount());
            gm.put("default_role", g.defaultRole());
            rgList.add(gm);
        }
        m.put("raw_groups", rgList);
        return m;
    }

    private List<OjDirectRollcallService.GroupRule> extractGroupRulesFromMap(Map<String, Object> map) {
        List<OjDirectRollcallService.GroupRule> out = new ArrayList<>();
        if (map != null && map.get("group_rules") instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    String id = str(m.get("id"));
                    String name = str(m.get("name"));
                    String role = str(m.get("role"));
                    String mergeInto = firstNonBlank(str(m.get("merge_into")), str(m.get("mergeInto")), "");
                    if (id != null || name != null) {
                        out.add(new OjDirectRollcallService.GroupRule(
                                firstNonBlank(id, name), firstNonBlank(name, id), role, mergeInto));
                    }
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private List<OjDirectRollcallService.RawGroupInfo> extractRawGroupsFromNdjson(
            String ndjson, Set<String> starredGroups) {
        List<Map<String, Object>> events = directService.parseNdjson(ndjson);
        List<Map<String, Object>> groups = new ArrayList<>();
        List<Map<String, Object>> teams = new ArrayList<>();
        Map<String, Boolean> starredFlagByGid = new LinkedHashMap<>();
        for (Map<String, Object> ev : events) {
            String type = str(ev.get("type"));
            String id = str(ev.get("id"));
            Map<String, Object> d = ev.get("data") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            if ("groups".equals(type)) {
                Map<String, Object> gd = new LinkedHashMap<>(d);
                if (id != null && !gd.containsKey("id")) {
                    gd.put("id", id);
                }
                String gid = firstNonBlank(str(gd.get("id")), str(gd.get("categoryid")), id);
                if (gid != null && !gid.isBlank() && boolVal(gd.get("starred"))) {
                    starredFlagByGid.put(gid, true);
                }
                groups.add(gd);
            } else if ("teams".equals(type)) {
                teams.add(d);
            }
        }
        List<OjDirectRollcallService.RawGroupInfo> base = OjDirectRollcallService.summarizeRawGroups(groups, teams);
        List<OjDirectRollcallService.RawGroupInfo> out = new ArrayList<>(base.size());
        for (OjDirectRollcallService.RawGroupInfo g : base) {
            boolean isPlatformGroup = g.id() != null && g.id().startsWith("g-");
            String role;
            if (g.hidden()) {
                role = "exclude";
            } else if (isPlatformGroup) {
                role = starredGroups.contains(g.name()) ? "starred" : "official";
            } else {
                role = (Boolean.TRUE.equals(starredFlagByGid.get(g.id())) || starredGroups.contains(g.name()))
                        ? "starred" : g.defaultRole();
            }
            out.add(new OjDirectRollcallService.RawGroupInfo(
                    g.id(), g.name(), g.sortorder(), g.hidden(), g.teamCount(), role));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private int extractFreezeMinutesFromNdjson(String ndjson) {
        List<Map<String, Object>> events = directService.parseNdjson(ndjson);
        Map<String, Object> contestData = null;
        Map<String, Object> stateData = null;
        for (Map<String, Object> ev : events) {
            String type = str(ev.get("type"));
            Map<String, Object> d = ev.get("data") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            if ("contest".equals(type)) {
                contestData = d;
            } else if ("state".equals(type)) {
                stateData = d;
            }
        }
        long durationSec = OjDirectRollcallService.resolveDurationSec(contestData, stateData);
        long freezeSec = OjDirectRollcallService.resolveOjFreezeDurationSec(contestData, stateData, durationSec);
        if (freezeSec <= 0L) {
            return 0;
        }
        return (int) Math.max(1L, Math.round(freezeSec / 60.0));
    }

    // ==================== 磁盘读写与路径 ====================

    private Object lockFor(Long contestId) {
        return contestLocks.computeIfAbsent(contestId, k -> new Object());
    }

    private Path resolverDir(Long contestId) {
        return props.dataDirPath().resolve(String.valueOf(contestId)).resolve("resolver");
    }

    private Path snapshotPath(Long contestId) {
        return resolverDir(contestId).resolve(SNAPSHOT_FILE);
    }

    private Path rawFeedPath(Long contestId) {
        return resolverDir(contestId).resolve(RAW_FEED_FILE);
    }

    private Path findResolverCacheFeedPath(Long contestId) {
        Path dir = resolverDir(contestId);
        Path lastGood = dir.resolve(ScoreboardCacheService.LAST_GOOD_EVENT_FEED);
        if (Files.isRegularFile(lastGood)) {
            return lastGood;
        }
        Path draft = dir.resolve(ScoreboardCacheService.DRAFT_EVENT_FEED);
        if (Files.isRegularFile(draft)) {
            return draft;
        }
        return null;
    }

    private String resolveOfflineRawFeedUnlocked(Long contestId, boolean archived) {
        Path rawPath = rawFeedPath(contestId);
        if (Files.isRegularFile(rawPath)) {
            try {
                String text = Files.readString(rawPath, StandardCharsets.UTF_8);
                if (!text.isBlank()) {
                    return text;
                }
            } catch (IOException e) {
                log.warn("读取比赛 {} rollcall-raw-feed.ndjson 失败: {}", contestId, e.getMessage());
            }
        }
        if (archived) {
            Map<String, Object> archive = safeReadArchive(contestId);
            if (archive != null && archive.get("event_feed") instanceof String s && !s.isBlank()) {
                return s;
            }
        }
        Path cachePath = findResolverCacheFeedPath(contestId);
        if (cachePath != null) {
            try {
                String text = Files.readString(cachePath, StandardCharsets.UTF_8);
                if (!text.isBlank()) {
                    return text;
                }
            } catch (IOException e) {
                log.warn("读取比赛 {} resolver 缓存 feed 失败: {}", contestId, e.getMessage());
            }
        }
        return null;
    }

    private PlatformRollcallContent readSnapshotUnlocked(Long contestId) {
        Path p = snapshotPath(contestId);
        if (!Files.isRegularFile(p)) {
            return null;
        }
        try {
            return mapper.readValue(Files.readString(p, StandardCharsets.UTF_8), PlatformRollcallContent.class);
        } catch (Exception e) {
            log.warn("读取比赛 {} 滚榜快照失败（将忽略损坏文件）: {}", contestId, e.getMessage());
            return null;
        }
    }

    public void cleanupMemoryForContest(Long contestId) {
        if (contestId == null) {
            return;
        }
        // 保留轻量 Object monitor 杜绝并发线程拿到两把不同锁破坏写盘互斥，仅清理衍生元信息缓存
        Object lock = contestLocks.get(contestId);
        if (lock != null) {
            synchronized (lock) {
                derivedMetaCache.remove(contestId);
            }
        } else {
            derivedMetaCache.remove(contestId);
        }
    }

    private String readTextIfExists(Path p) {
        if (p == null || !Files.isRegularFile(p)) {
            return null;
        }
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.debug("读取文件失败（忽略）{}: {}", p, e.getMessage());
            return null;
        }
    }

    private void persistSnapshotUnlocked(Long contestId, PlatformRollcallContent content) {
        try {
            String json = mapper.writeValueAsString(content);
            atomicWrite(snapshotPath(contestId), json);
            derivedMetaCache.remove(contestId);
        } catch (IOException e) {
            throw new RuntimeException("序列化比赛 #" + contestId + " 滚榜快照失败", e);
        }
    }

    private void atomicWrite(Path target, String content) {
        Path parent = target.getParent();
        try {
            Files.createDirectories(parent);
        } catch (IOException e) {
            throw new RuntimeException("创建滚榜目录失败: " + parent, e);
        }
        Path tmp;
        try {
            tmp = Files.createTempFile(parent, "rollcall-", ".tmp");
        } catch (IOException e) {
            throw new IllegalStateException("无法创建滚榜临时文件", e);
        }
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new RuntimeException("写入滚榜文件失败: " + target, e);
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
        }
    }

    // ==================== 通用辅助 ====================

    private Contest requireContest(Long contestId) {
        return contests.findById(contestId)
                .orElseThrow(() -> ApiException.notFound("比赛 #" + contestId + " 不存在"));
    }

    private Map<Long, String> loadOjNamesMap() {
        Map<Long, String> map = new LinkedHashMap<>();
        try {
            for (OjConfig oj : ojConfigs.findAll()) {
                if (oj != null && oj.getId() != null) {
                    map.put(oj.getId(), oj.getName());
                }
            }
        } catch (Exception e) {
            log.debug("读取 OJ 配置名称列表失败: {}", e.getMessage());
        }
        return map;
    }

    private String resolveOjName(Contest contest) {
        if (contest == null || contest.getOjConfigId() == null) {
            return null;
        }
        return ojConfigs.findById(contest.getOjConfigId()).map(OjConfig::getName).orElse(null);
    }

    private Set<String> safeStarredGroups(Contest contest) {
        try {
            Set<String> s = scoreboardService.getStarredGroups(contest);
            return s == null ? Set.of() : s;
        } catch (Exception e) {
            return Set.of();
        }
    }

    private List<String> safePlatformGroupNames(Contest contest) {
        try {
            ScoreboardService.TeamGroupMapping mapping = scoreboardService.buildTeamGroupMapping(contest, List.of());
            return mapping != null && mapping.groupNames() != null ? mapping.groupNames() : List.of();
        } catch (Exception e) {
            return List.of();
        }
    }

    private Map<String, Object> safeReadArchive(Long contestId) {
        try {
            return archives.read(contestId);
        } catch (Exception e) {
            return null;
        }
    }

    private boolean archiveHasEventFeed(Long contestId) {
        Map<String, Object> archive = safeReadArchive(contestId);
        return archive != null && archive.get("event_feed") instanceof String s && !s.isBlank();
    }

    private static String stablePlatformGroupId(String groupName) {
        return "g-" + UUID.nameUUIDFromBytes(groupName.getBytes(StandardCharsets.UTF_8));
    }

    private static int[] extractTeamProblemCounts(Map<String, Object> data) {
        int teamCount = 0;
        int problemCount = 0;
        if (data != null) {
            if (data.get("teams") instanceof List<?> l) {
                teamCount = l.size();
            }
            if (data.get("problems") instanceof List<?> l) {
                problemCount = l.size();
            }
        }
        return new int[]{teamCount, problemCount};
    }

    private static int countPendingSubmissions(Map<String, Object> data) {
        if (data == null) {
            return 0;
        }
        if (data.get("submissions") instanceof List<?> l) {
            return l.size();
        }
        if (data.get("pending") instanceof List<?> l) {
            return l.size();
        }
        return 0;
    }

    private static Integer resolveFreezeMinutesFromRollcallData(Map<String, Object> rcMeta,
                                                                boolean freezeEnabled,
                                                                int defaultFreezeMin) {
        if (rcMeta != null && rcMeta.get("freezeMinutes") instanceof Number n) {
            return Math.max(0, n.intValue());
        }
        if (!freezeEnabled) {
            return 0;
        }
        if (rcMeta != null && rcMeta.get("durationSec") instanceof Number dur
                && rcMeta.get("freezeSec") instanceof Number frz) {
            long diff = dur.longValue() - frz.longValue();
            if (diff > 0L) {
                return (int) Math.max(1L, Math.round(diff / 60.0));
            }
        }
        return defaultFreezeMin;
    }

    private static boolean isNonBlank(Object o) {
        return o != null && !String.valueOf(o).isBlank() && !"null".equals(String.valueOf(o));
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static String firstNonBlank(String... vals) {
        for (String v : vals) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return "";
    }

    private static boolean boolVal(Object o) {
        if (o instanceof Boolean b) {
            return b;
        }
        return "true".equalsIgnoreCase(String.valueOf(o));
    }

    private static int toInt(Object o, int def) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return o == null ? def : Integer.parseInt(String.valueOf(o).trim());
        } catch (Exception e) {
            return def;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        if (obj instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        return Map.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMapOrNull(Object obj) {
        if (obj instanceof Map<?, ?> m && !m.isEmpty()) {
            return (Map<String, Object>) m;
        }
        return null;
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256 算法", e);
        }
    }

    private static boolean isNewerJudgementMap(Map<String, Object> candidate, Map<String, Object> current) {
        String ct = str(candidate.get("start_time"));
        String pt = str(current.get("start_time"));
        if (ct != null && pt != null && !ct.equals(pt)) {
            return ct.compareTo(pt) > 0;
        }
        String cid = firstNonBlank(str(candidate.get("id")), "");
        String pid = firstNonBlank(str(current.get("id")), "");
        try {
            return Long.parseLong(cid) > Long.parseLong(pid);
        } catch (NumberFormatException ignored) {
            return cid.compareTo(pid) > 0;
        }
    }

    private static long parseReltimeSeconds(String s) {
        if (s == null || s.isBlank()) {
            return 0L;
        }
        Matcher m = RELTIME_PATTERN.matcher(s.strip());
        if (!m.matches()) {
            return 0L;
        }
        long h = Long.parseLong(m.group(2));
        long min = Long.parseLong(m.group(3));
        long sec = Long.parseLong(m.group(4));
        long total = h * 3600L + min * 60L + sec;
        return m.group(1) != null ? -total : total;
    }

    private static List<String> asStringList(Object obj) {
        if (!(obj instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (item != null && !String.valueOf(item).isBlank()) {
                out.add(String.valueOf(item));
            }
        }
        return out;
    }
}

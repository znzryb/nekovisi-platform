package com.contesthelper.service;

import com.contesthelper.config.AppProperties;
import com.contesthelper.exception.ApiException;
import com.contesthelper.model.*;
import com.contesthelper.repository.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 实时榜单跟踪与现场物资派发任务核心服务。
 */
@Service
public class LiveTrackerService {

    private static final Logger log = LoggerFactory.getLogger(LiveTrackerService.class);
    private static final int TIMEOUT_SECONDS = 30;
    private static final int HEAVY_TIMEOUT_SECONDS = 90;
    private static final Pattern RELTIME_PATTERN = Pattern.compile("^(-)?(\\d+):(\\d{2}):(\\d{2})(?:\\.(\\d+))?$");
    private static final DateTimeFormatter TS = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private final AppProperties props;
    private final ObjectMapper mapper;
    private final LiveTrackerSessionRepository sessions;
    private final LiveTrackerTaskRepository tasks;
    private final LiveTrackerPushLogRepository pushLogs;
    private final LiveTrackerRoomVolunteerRepository roomVolunteers;
    private final ContestRepository contests;
    private final OjConfigRepository ojConfigs;
    private final ContestAccountRepository contestAccounts;
    private final RegistrationRepository registrations;
    private final RegistrationFormRepository registrationForms;
    private final ContestRoomRepository contestRooms;
    private final RoomRepository rooms;
    private final SeatRepository seats;
    private final SeatAssignmentRepository seatAssignments;
    private final DomjudgeClient domjudgeClient;
    private final RollcallSlotService rollcallSlotService;
    private final LiveTrackerBotService botService;
    private final ScoreboardService scoreboardService;
    private final ContestScoreboardStoreService contestScoreboardStoreService;
    private final DomjudgeContestSnapshotFetcher snapshotFetcher;
    private final PlatformRollcallService platformRollcallService;
    private final TransactionTemplate transactionTemplate;
    private final TransactionTemplate requiresNewTxTemplate;

    private record FetchResult(
            LiveTrackerDataset dataset,
            DomjudgeContestSnapshotFetcher.DomjudgeContestRawSnapshot rawSnapshot
    ) {
    }

    private final ConcurrentHashMap<Long, Object> sessionLocks = new ConcurrentHashMap<>();
    /** 最近一次从 DOMjudge 拉取的 /state 原始状态（sessionId -> {started,frozen,ended,thawed,finalized}） */
    private final ConcurrentHashMap<Long, Map<String, Object>> lastFetchedOjStateBySession = new ConcurrentHashMap<>();
    /** 急停熔断标记：按下急停后立即打断正在进行的推送循环 */
    private final ConcurrentHashMap<Long, java.util.concurrent.atomic.AtomicBoolean> emergencyStopFlags = new ConcurrentHashMap<>();
    /** 积压提醒冷却时间戳（sessionId -> 上次发送积压提醒的 UTC 时间） */
    private final ConcurrentHashMap<Long, LocalDateTime> lastBacklogRemindAt = new ConcurrentHashMap<>();
    /** 已发送过超时在途提醒的任务 ID 集合（sessionId -> Set<taskId>） */
    private final ConcurrentHashMap<Long, Set<Long>> remindedOverdueTaskIds = new ConcurrentHashMap<>();
    /** 机器人群消息当前已贴表态状态缓存（"sessionId:botMessageId" -> 当前 emojiId，"" 表示无表态） */
    private final ConcurrentHashMap<String, String> messageEmojiState = new ConcurrentHashMap<>();
    /** 撤除旧表情与贴上新表情之间的间隔（毫秒），测试可通过 package-private setter 置 0 */
    private volatile long emojiSwitchDelayMs = 200L;
    /** 贴新表情失败时的单次轻重试间隔（毫秒），测试可通过 package-private setter 置 0 */
    private volatile long emojiRetryDelayMs = 250L;

    public LiveTrackerService(AppProperties props,
                              ObjectMapper mapper,
                              LiveTrackerSessionRepository sessions,
                              LiveTrackerTaskRepository tasks,
                              LiveTrackerPushLogRepository pushLogs,
                              LiveTrackerRoomVolunteerRepository roomVolunteers,
                              ContestRepository contests,
                              OjConfigRepository ojConfigs,
                              ContestAccountRepository contestAccounts,
                              RegistrationRepository registrations,
                              RegistrationFormRepository registrationForms,
                              ContestRoomRepository contestRooms,
                              RoomRepository rooms,
                              SeatRepository seats,
                              SeatAssignmentRepository seatAssignments,
                              DomjudgeClient domjudgeClient,
                              RollcallSlotService rollcallSlotService,
                              LiveTrackerBotService botService,
                              ScoreboardService scoreboardService,
                              ContestScoreboardStoreService contestScoreboardStoreService) {
        this(props, mapper, sessions, tasks, pushLogs, roomVolunteers, contests, ojConfigs,
                contestAccounts, registrations, registrationForms, contestRooms, rooms, seats,
                seatAssignments, domjudgeClient, rollcallSlotService, botService, scoreboardService,
                contestScoreboardStoreService, new DomjudgeContestSnapshotFetcher(domjudgeClient), null);
    }

    public LiveTrackerService(AppProperties props,
                              ObjectMapper mapper,
                              LiveTrackerSessionRepository sessions,
                              LiveTrackerTaskRepository tasks,
                              LiveTrackerPushLogRepository pushLogs,
                              LiveTrackerRoomVolunteerRepository roomVolunteers,
                              ContestRepository contests,
                              OjConfigRepository ojConfigs,
                              ContestAccountRepository contestAccounts,
                              RegistrationRepository registrations,
                              RegistrationFormRepository registrationForms,
                              ContestRoomRepository contestRooms,
                              RoomRepository rooms,
                              SeatRepository seats,
                              SeatAssignmentRepository seatAssignments,
                              DomjudgeClient domjudgeClient,
                              RollcallSlotService rollcallSlotService,
                              LiveTrackerBotService botService,
                              ScoreboardService scoreboardService,
                              ContestScoreboardStoreService contestScoreboardStoreService,
                              DomjudgeContestSnapshotFetcher snapshotFetcher,
                              @Nullable PlatformRollcallService platformRollcallService) {
        this(props, mapper, sessions, tasks, pushLogs, roomVolunteers, contests, ojConfigs,
                contestAccounts, registrations, registrationForms, contestRooms, rooms, seats,
                seatAssignments, domjudgeClient, rollcallSlotService, botService, scoreboardService,
                contestScoreboardStoreService, snapshotFetcher, platformRollcallService, null);
    }

    @Autowired
    public LiveTrackerService(AppProperties props,
                              ObjectMapper mapper,
                              LiveTrackerSessionRepository sessions,
                              LiveTrackerTaskRepository tasks,
                              LiveTrackerPushLogRepository pushLogs,
                              LiveTrackerRoomVolunteerRepository roomVolunteers,
                              ContestRepository contests,
                              OjConfigRepository ojConfigs,
                              ContestAccountRepository contestAccounts,
                              RegistrationRepository registrations,
                              RegistrationFormRepository registrationForms,
                              ContestRoomRepository contestRooms,
                              RoomRepository rooms,
                              SeatRepository seats,
                              SeatAssignmentRepository seatAssignments,
                              DomjudgeClient domjudgeClient,
                              RollcallSlotService rollcallSlotService,
                              LiveTrackerBotService botService,
                              ScoreboardService scoreboardService,
                              ContestScoreboardStoreService contestScoreboardStoreService,
                              DomjudgeContestSnapshotFetcher snapshotFetcher,
                              @Nullable PlatformRollcallService platformRollcallService,
                              @Nullable PlatformTransactionManager txManager) {
        this.props = props;
        this.mapper = mapper;
        this.sessions = sessions;
        this.tasks = tasks;
        this.pushLogs = pushLogs;
        this.roomVolunteers = roomVolunteers;
        this.contests = contests;
        this.ojConfigs = ojConfigs;
        this.contestAccounts = contestAccounts;
        this.registrations = registrations;
        this.registrationForms = registrationForms;
        this.contestRooms = contestRooms;
        this.rooms = rooms;
        this.seats = seats;
        this.seatAssignments = seatAssignments;
        this.domjudgeClient = domjudgeClient;
        this.rollcallSlotService = rollcallSlotService;
        this.botService = botService;
        this.scoreboardService = scoreboardService;
        this.contestScoreboardStoreService = contestScoreboardStoreService;
        this.snapshotFetcher = snapshotFetcher != null
                ? snapshotFetcher
                : new DomjudgeContestSnapshotFetcher(domjudgeClient);
        this.platformRollcallService = platformRollcallService;
        if (txManager != null) {
            this.transactionTemplate = new TransactionTemplate(txManager);
            TransactionTemplate rnt = new TransactionTemplate(txManager);
            rnt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            this.requiresNewTxTemplate = rnt;
        } else {
            this.transactionTemplate = null;
            this.requiresNewTxTemplate = null;
        }
    }

    void setEmojiSwitchDelayMs(long delayMs) {
        this.emojiSwitchDelayMs = Math.max(0L, delayMs);
    }

    void setEmojiRetryDelayMs(long delayMs) {
        this.emojiRetryDelayMs = Math.max(0L, delayMs);
    }

    // ==================== 会话 CRUD ====================

    public List<LiveTrackerSession> listSessions() {
        return sessions.findAllByOrderByUpdatedAtDesc();
    }

    public LiveTrackerSession getSession(Long id) {
        return sessions.findById(id).orElseThrow(() -> ApiException.notFound("追踪会话不存在"));
    }

    @SuppressWarnings("unchecked")
    public LiveTrackerSession createSession(Map<String, Object> body) {
        String sourceType = strOr(body.get("source_type"), "").trim().toLowerCase(Locale.ROOT);
        if (!Set.of("contest", "oj_direct", "rollcall_slot").contains(sourceType)) {
            throw ApiException.badRequest("source_type 必须是 contest / oj_direct / rollcall_slot");
        }

        Long contestId = toLong(body.get("contest_id"));
        Long ojConfigId = toLong(body.get("oj_config_id"));
        String ojContestId = strOr(body.get("oj_contest_id"), "").trim();
        Integer rollcallSlot = toInt(body.get("rollcall_slot"), null);

        String autoTitle = strOr(body.get("title"), "").trim();
        String defaultMode = "live";
        boolean contestArchived = false;

        switch (sourceType) {
            case "contest" -> {
                if (contestId == null) throw ApiException.badRequest("请选择平台比赛");
                Contest c = contests.findById(contestId).orElseThrow(() -> ApiException.badRequest("平台比赛不存在"));
                ojConfigId = c.getOjConfigId();
                ojContestId = c.getOjContestId() == null ? "" : c.getOjContestId();
                if (autoTitle.isEmpty()) autoTitle = c.getName() + " · 实时追踪";
                contestArchived = PlatformRollcallService.isArchivedStatus(c.getStatus());
            }
            case "oj_direct" -> {
                if (ojConfigId == null || ojContestId.isEmpty()) {
                    throw ApiException.badRequest("OJ 直连模式需要提供 oj_config_id 与 oj_contest_id");
                }
                ojConfigs.findById(ojConfigId).orElseThrow(() -> ApiException.badRequest("OJ 配置不存在"));
                if (autoTitle.isEmpty()) autoTitle = "OJ 追踪 · " + ojContestId;
            }
            case "rollcall_slot" -> {
                if (rollcallSlot == null || rollcallSlot < 1 || rollcallSlot > RollcallSlotService.SLOT_COUNT) {
                    throw ApiException.badRequest("请选择有效的滚榜槽位 (1..8)");
                }
                RollcallSlotService.SlotContent slotContent = rollcallSlotService.readSlot(rollcallSlot);
                if (autoTitle.isEmpty()) {
                    String cname = slotContent.meta().contestName();
                    autoTitle = (cname == null || cname.isBlank() ? ("槽位 " + rollcallSlot) : cname) + " · 演练回放";
                }
                defaultMode = "replay";
                if (slotContent.meta().ojConfigId() != null) ojConfigId = slotContent.meta().ojConfigId();
                if (slotContent.meta().ojContestId() != null) ojContestId = slotContent.meta().ojContestId();
            }
        }

        String mode = strOr(body.get("mode"), defaultMode).trim().toLowerCase(Locale.ROOT);
        if (!Set.of("live", "replay").contains(mode)) mode = defaultMode;

        String catchupMode = strOr(body.get("catchup_mode"), "new_only").trim().toLowerCase(Locale.ROOT);
        if (!Set.of("all", "new_only").contains(catchupMode)) catchupMode = "all";

        int interval = clampInterval(toInt(body.get("auto_refresh_interval_sec"), 10));
        boolean autoRefresh = !contestArchived && "live".equals(mode) && boolVal(body.get("auto_refresh_enabled"), true);

        List<Map<String, Object>> rules = body.get("rules_config") instanceof List<?> list && !list.isEmpty()
                ? (List<Map<String, Object>>) list
                : LiveTrackerRuleEngine.defaultFreshmen2026Rules();

        Map<String, Object> botCfg = LiveTrackerRuleEngine.defaultBotConfig();
        if (body.get("bot_config") instanceof Map<?, ?> incomingBot) {
            for (Map.Entry<?, ?> e : incomingBot.entrySet()) {
                if (e.getKey() != null) botCfg.put(String.valueOf(e.getKey()), e.getValue());
            }
        }

        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        LiveTrackerSession entity = LiveTrackerSession.builder()
                .title(autoTitle)
                .sourceType(sourceType)
                .contestId(contestId)
                .ojConfigId(ojConfigId)
                .ojContestId(ojContestId.isEmpty() ? null : ojContestId)
                .rollcallSlot(rollcallSlot)
                .mode(mode)
                .autoRefreshEnabled(autoRefresh)
                .autoRefreshIntervalSec(interval)
                .catchupMode(catchupMode)
                .rulesConfig(rules)
                .botConfig(botCfg)
                .dataRevision(0L)
                .contestDurationSec(14400)
                .penaltyTime(20)
                .createdAt(now)
                .updatedAt(now)
                .build();
        entity = sessions.save(entity);

        // 滚榜槽位来源直接本地初始化数据集（无网络依赖），其他来源尽量做一次初始拉取；
        // 归档中/已归档的平台比赛严禁主动向远端 OJ 发起拉取
        if (!contestArchived) {
            try {
                syncSession(entity.getId(), false);
            } catch (Exception e) {
                log.warn("新建追踪会话 {} 初始同步失败（会话已保留，可稍后手动拉取）: {}", entity.getId(), e.getMessage());
            }
        }
        return getSession(entity.getId());
    }

    @SuppressWarnings("unchecked")
    public LiveTrackerSession updateSession(Long id, Map<String, Object> body) {
        synchronized (lockFor(id)) {
            LiveTrackerSession s = getSession(id);
            if (body.containsKey("title")) {
                String t = strOr(body.get("title"), "").trim();
                if (!t.isEmpty()) s.setTitle(t);
            }
            if (body.containsKey("mode")) {
                String m = strOr(body.get("mode"), s.getMode()).trim().toLowerCase(Locale.ROOT);
                if (Set.of("live", "replay").contains(m)) {
                    String prevMode = s.getMode();
                    s.setMode(m);
                    if ("replay".equals(m)) {
                        s.setAutoRefreshEnabled(false);
                    } else if ("live".equals(m) && !"live".equals(prevMode) && !body.containsKey("auto_refresh_enabled")) {
                        // 切换到实时追踪模式默认开启自动更新
                        s.setAutoRefreshEnabled(true);
                    }
                }
            }
            if (body.containsKey("auto_refresh_enabled")) {
                boolean enabled = boolVal(body.get("auto_refresh_enabled"), false);
                s.setAutoRefreshEnabled("live".equals(s.getMode()) && enabled);
            }
            if ("contest".equals(s.getSourceType()) && s.getContestId() != null) {
                Contest linked = contests.findById(s.getContestId()).orElse(null);
                if (linked != null && PlatformRollcallService.isArchivedStatus(linked.getStatus())) {
                    s.setAutoRefreshEnabled(false);
                }
            }
            if (body.containsKey("auto_refresh_interval_sec")) {
                s.setAutoRefreshIntervalSec(clampInterval(toInt(body.get("auto_refresh_interval_sec"), 10)));
            }
            if (body.containsKey("catchup_mode")) {
                String cm = strOr(body.get("catchup_mode"), s.getCatchupMode()).trim().toLowerCase(Locale.ROOT);
                if (Set.of("all", "new_only").contains(cm)) {
                    s.setCatchupMode(cm);
                    if ("all".equals(cm)) {
                        s.setBaselineTimeSec(null);
                    }
                }
            }
            boolean rulesChanged = false;
            if (body.get("rules_config") instanceof List<?> list) {
                s.setRulesConfig((List<Map<String, Object>>) list);
                rulesChanged = true;
            }
            boolean regexChanged = false;
            if (body.get("bot_config") instanceof Map<?, ?> incomingBot) {
                Map<String, Object> merged = new LinkedHashMap<>(LiveTrackerRuleEngine.defaultBotConfig());
                if (s.getBotConfig() != null) merged.putAll(s.getBotConfig());
                String prevRegex = strOr(merged.get("location_regex"), "");
                for (Map.Entry<?, ?> e : incomingBot.entrySet()) {
                    if (e.getKey() != null) merged.put(String.valueOf(e.getKey()), e.getValue());
                }
                s.setBotConfig(merged);
                regexChanged = !prevRegex.equals(strOr(merged.get("location_regex"), ""));
            }
            s.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
            s = sessions.save(s);

            // 若规则变化且已有本地缓存数据集，立即重新对账任务
            if (rulesChanged || regexChanged) {
                LiveTrackerDataset ds = readDataset(id);
                if (ds != null) {
                    if (regexChanged) {
                        ds = reapplyLocationRegex(ds, s.getBotConfig());
                        writeDataset(id, ds);
                    }
                    if ("live".equals(s.getMode())) {
                        reconcileTasks(s, ds);
                        s.setDataRevision(s.getDataRevision() + 1);
                        sessions.save(s);
                    }
                }
            }
            return s;
        }
    }

    public void deleteSession(Long id) {
        Runnable postCommitCleanup = () -> {
            synchronized (lockFor(id)) {
                lastBacklogRemindAt.remove(id);
                remindedOverdueTaskIds.remove(id);
                lastFetchedOjStateBySession.remove(id);
                emergencyStopFlags.remove(id);
                clearEmojiStateForSession(id);
                deleteSessionDir(id);
            }
        };
        boolean outerTxActive = TransactionSynchronizationManager.isSynchronizationActive();
        synchronized (lockFor(id)) {
            Runnable dbDelete = () -> {
                if (!sessions.existsById(id)) {
                    throw ApiException.notFound("追踪会话不存在");
                }
                pushLogs.deleteBySessionId(id);
                tasks.deleteBySessionId(id);
                roomVolunteers.deleteBySessionId(id);
                sessions.deleteById(id);
            };
            if (transactionTemplate != null) {
                transactionTemplate.executeWithoutResult(status -> dbDelete.run());
            } else {
                dbDelete.run();
            }
            // 保留 sessionLocks 中的轻量 Object monitor 杜绝并发破坏互斥；
            // 处于外层事务时推迟到 afterCommit 再清内存和删盘，避免事务回滚导致 DB 复活但磁盘已删
            if (outerTxActive) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        postCommitCleanup.run();
                    }
                });
            } else {
                postCommitCleanup.run();
            }
        }
    }

    /** 停用指定平台比赛下所有已开启自动轮询的实时追踪会话，返回停用数量。 */
    public int disableAutoRefreshForContest(Long contestId) {
        if (contestId == null) {
            return 0;
        }
        // 使用独立新事务（REQUIRES_NEW）执行读写，兼容从外层事务 TransactionSynchronization.afterCommit() 回调触发的场景
        List<LiveTrackerSession> candidates = executeInNewTransaction(sessions::findAllByOrderByUpdatedAtDesc);
        int disabled = 0;
        for (LiveTrackerSession cand : candidates) {
            if (!"contest".equals(cand.getSourceType())
                    || !contestId.equals(cand.getContestId())
                    || !Boolean.TRUE.equals(cand.getAutoRefreshEnabled())) {
                continue;
            }
            synchronized (lockFor(cand.getId())) {
                boolean updated = Boolean.TRUE.equals(executeInNewTransaction(() -> {
                    LiveTrackerSession latest = sessions.findById(cand.getId()).orElse(null);
                    if (latest == null
                            || !"contest".equals(latest.getSourceType())
                            || !contestId.equals(latest.getContestId())
                            || !Boolean.TRUE.equals(latest.getAutoRefreshEnabled())) {
                        return false;
                    }
                    latest.setAutoRefreshEnabled(false);
                    latest.setDataRevision(latest.getDataRevision() + 1);
                    latest.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
                    sessions.save(latest);
                    return true;
                }));
                if (updated) {
                    disabled++;
                }
            }
        }
        return disabled;
    }

    private <T> T executeInNewTransaction(java.util.function.Supplier<T> action) {
        if (requiresNewTxTemplate != null) {
            return requiresNewTxTemplate.execute(status -> action.get());
        }
        return action.get();
    }

    /** 清理已删除平台比赛关联的所有实时追踪会话（逐会话短事务删 DB 子表 + 内存 Map 与磁盘目录清理），返回清理数量。 */
    public int cleanupSessionsForDeletedContest(Long contestId) {
        if (contestId == null) {
            return 0;
        }
        List<LiveTrackerSession> candidates = sessions.findAllByOrderByUpdatedAtDesc();
        List<Long> targetIds = new ArrayList<>();
        for (LiveTrackerSession s : candidates) {
            if ("contest".equals(s.getSourceType()) && contestId.equals(s.getContestId()) && s.getId() != null) {
                targetIds.add(s.getId());
            }
        }
        int cleaned = 0;
        for (Long sid : targetIds) {
            try {
                deleteSession(sid);
                cleaned++;
            } catch (ApiException e) {
                log.debug("清理已删除比赛 {} 的实时追踪会话 {} 时跳过: {}", contestId, sid, e.getMessage());
            }
        }
        return cleaned;
    }

    /** 重置会话下的任务与推送日志（保留机房志愿者绑定，适合测试演练后清空重新来）。 */
    @Transactional
    public Map<String, Object> resetTasks(Long id, boolean reEvaluate) {
        synchronized (lockFor(id)) {
            LiveTrackerSession s = getSession(id);
            pushLogs.deleteBySessionId(id);
            tasks.deleteBySessionId(id);
            lastBacklogRemindAt.remove(id);
            remindedOverdueTaskIds.remove(id);
            clearEmojiStateForSession(id);
            s.setBaselineTimeSec(null);
            s.setDataRevision(s.getDataRevision() + 1);
            s.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
            sessions.save(s);
            if (reEvaluate && "live".equals(s.getMode())) {
                LiveTrackerDataset ds = readDataset(id);
                if (ds != null) {
                    reconcileTasks(s, ds);
                }
            }
            return Map.of("ok", true, "session_id", id);
        }
    }

    // ==================== 同步与规则对账 ====================

    public Map<String, Object> syncSession(Long id, boolean silent) {
        LiveTrackerSession syncedSession;
        LiveTrackerDataset syncedDataset;
        DomjudgeContestSnapshotFetcher.DomjudgeContestRawSnapshot syncedRawSnapshot;
        Map<String, Object> out;

        synchronized (lockFor(id)) {
            LiveTrackerSession s = getSession(id);
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            s.setLastAttemptAt(now);
            try {
                FetchResult fetched = fetchDatasetWithSnapshot(s);
                LiveTrackerDataset ds = fetched.dataset();
                writeDataset(id, ds);
                s.setContestDurationSec(ds.durationSec());
                s.setPenaltyTime(ds.penaltyTime());
                s.setLastSyncAt(now);
                s.setLastAttemptOk(true);
                s.setLastError(null);
                s.setDataRevision(s.getDataRevision() + 1);
                s.setUpdatedAt(now);
                s = sessions.save(s);

                ReconcileSummary summary = "live".equals(s.getMode())
                        ? reconcileTasks(s, ds)
                        : new ReconcileSummary(0, 0, 0);

                out = new LinkedHashMap<>();
                out.put("session", s);
                out.put("team_count", ds.teams().size());
                out.put("problem_count", ds.problems().size());
                out.put("submission_count", ds.submissions().size());
                out.put("created_tasks", summary.created());
                out.put("cancelled_tasks", summary.cancelled());
                out.put("anomaly_tasks", summary.anomalies());

                syncedSession = s;
                syncedDataset = ds;
                syncedRawSnapshot = fetched.rawSnapshot();
            } catch (Exception e) {
                s.setLastAttemptOk(false);
                s.setLastError(truncate(e.getMessage(), 1000));
                s.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
                sessions.save(s);
                if (silent) {
                    log.debug("会话 {} 静默同步失败: {}", id, e.getMessage());
                    return Map.of("ok", false, "error", strOr(e.getMessage(), "同步失败"));
                }
                if (e instanceof ApiException ae) throw ae;
                throw ApiException.badGateway(e, log);
            }
        }

        // 释放 sessionLocks 之后、返回之前执行双写穿（零锁嵌套、零 AB-BA 死锁，且同步完成）
        if ("contest".equals(syncedSession.getSourceType()) && syncedSession.getContestId() != null) {
            writeThroughContestOutputs(syncedSession, syncedDataset, syncedRawSnapshot);
        }

        return out;
    }

    public record ReconcileSummary(int created, int cancelled, int anomalies) {
    }

    /** 紧急急停：立刻中断正在运行的推群循环，关闭自动轮询并持久化急停标记。 */
    public LiveTrackerSession emergencyStop(Long sessionId) {
        // 先置内存急停标记（不等待锁），立刻打断可能正在持锁发送的循环
        emergencyStopFlags.computeIfAbsent(sessionId, k -> new java.util.concurrent.atomic.AtomicBoolean(false)).set(true);
        synchronized (lockFor(sessionId)) {
            LiveTrackerSession s = getSession(sessionId);
            s.setAutoRefreshEnabled(false);
            Map<String, Object> cfg = new LinkedHashMap<>(LiveTrackerRuleEngine.defaultBotConfig());
            if (s.getBotConfig() != null) cfg.putAll(s.getBotConfig());
            cfg.put("emergency_stopped", true);
            s.setBotConfig(cfg);
            s.setDataRevision(s.getDataRevision() + 1);
            s.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
            return sessions.save(s);
        }
    }

    /** 解除急停并可选恢复自动轮询（不补发急停前已入库的历史任务）。 */
    public LiveTrackerSession resumeFromEmergencyStop(Long sessionId, boolean enableAutoRefresh) {
        synchronized (lockFor(sessionId)) {
            emergencyStopFlags.computeIfAbsent(sessionId, k -> new java.util.concurrent.atomic.AtomicBoolean(false)).set(false);
            LiveTrackerSession s = getSession(sessionId);
            Map<String, Object> cfg = new LinkedHashMap<>(LiveTrackerRuleEngine.defaultBotConfig());
            if (s.getBotConfig() != null) cfg.putAll(s.getBotConfig());
            cfg.put("emergency_stopped", false);
            s.setBotConfig(cfg);
            if ("live".equals(s.getMode()) && enableAutoRefresh) {
                boolean linkedArchived = "contest".equals(s.getSourceType()) && s.getContestId() != null
                        && contests.findById(s.getContestId())
                                .map(c -> PlatformRollcallService.isArchivedStatus(c.getStatus()))
                                .orElse(false);
                if (!linkedArchived) {
                    s.setAutoRefreshEnabled(true);
                }
            }
            s.setDataRevision(s.getDataRevision() + 1);
            s.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
            return sessions.save(s);
        }
    }

    private boolean isEmergencyStopped(LiveTrackerSession session) {
        java.util.concurrent.atomic.AtomicBoolean mem = emergencyStopFlags.get(session.getId());
        if (mem != null && mem.get()) return true;
        return session.getBotConfig() != null && boolVal(session.getBotConfig().get("emergency_stopped"), false);
    }

    /**
     * 核心对账逻辑：实时模式入口（全量提交、发往正式群）。
     */
    public ReconcileSummary reconcileTasks(LiveTrackerSession session, LiveTrackerDataset ds) {
        return reconcileTasks(session, ds, null, false);
    }

    /**
     * 只要规则开启了主动推送（notify_enabled == true），即自动逐条推送到群（覆盖首 A、棒棒糖、普通气球等）。
     */
    static boolean shouldAutoPushTask(String ruleType, boolean ruleNotifyEnabled) {
        return ruleNotifyEnabled;
    }

    /**
     * 统一核心派发引擎（实时模式与回放模式 100% 复用同一段逻辑）：
     * - {@code maxTimeSec == null}：实时模式（全量对账 + 重判检测 + 发往正式群）
     * - {@code maxTimeSec != null}：回放模式（按时间轴游标截断 + 仅发往测试群，跳过重判撤销）
     */
    public ReconcileSummary reconcileTasks(LiveTrackerSession session,
                                           LiveTrackerDataset ds,
                                           Integer maxTimeSec,
                                           boolean useTestGroup) {
        boolean isReplayCursor = maxTimeSec != null;
        List<LiveTrackerRuleEngine.DesiredTask> desiredList =
                LiveTrackerRuleEngine.evaluate(ds, session.getRulesConfig(), maxTimeSec);

        // 若采用「仅追踪此后新增」模式，在实时首次同步时锁定基线时间
        if (!isReplayCursor && "new_only".equals(session.getCatchupMode()) && session.getBaselineTimeSec() == null) {
            int maxSec = 0;
            if (ds.submissions() != null) {
                for (LiveTrackerDataset.SubmissionItem sub : ds.submissions()) {
                    if (sub.timeSec() > maxSec) maxSec = sub.timeSec();
                }
            }
            session.setBaselineTimeSec(maxSec);
            sessions.save(session);
        }
        Integer baselineSec = (!isReplayCursor && "new_only".equals(session.getCatchupMode()))
                ? session.getBaselineTimeSec() : null;

        Map<String, LiveTrackerRuleEngine.DesiredTask> desiredByKey = new LinkedHashMap<>();
        Map<String, LiveTrackerRuleEngine.DesiredTask> desiredFbBySlot = new HashMap<>();
        for (LiveTrackerRuleEngine.DesiredTask d : desiredList) {
            desiredByKey.put(d.dedupeKey(), d);
            if ("first_blood".equals(d.ruleType())) {
                String slotKey = LiveTrackerRuleEngine.firstBloodSlotKey(d.dedupeKey());
                if (slotKey != null) desiredFbBySlot.put(slotKey, d);
            }
        }

        List<LiveTrackerTask> existingList = tasks.findBySessionIdOrderBySeqNoAsc(session.getId());
        Map<String, LiveTrackerTask> existingByKey = new LinkedHashMap<>();
        int nextSeq = tasks.findMaxSeqNoBySessionId(session.getId());
        for (LiveTrackerTask t : existingList) {
            existingByKey.put(t.getDedupeKey(), t);
            if (t.getSeqNo() > nextSeq) nextSeq = t.getSeqNo();
        }

        int createdCount = 0;
        int cancelledCount = 0;
        int anomalyCount = 0;
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        // 1. 仅实时模式执行重判检测（避免回放往回拖时间轴时误判为 DOMjudge 重判）
        if (!isReplayCursor) {
            for (LiveTrackerTask existing : existingList) {
                if ("cancelled".equals(existing.getStatus())) {
                    continue;
                }
                if (!desiredByKey.containsKey(existing.getDedupeKey())) {
                    String reason = buildRejudgeReason(existing, desiredFbBySlot);
                    if ("delivered".equals(existing.getStatus())) {
                        if (!Boolean.TRUE.equals(existing.getRejudgeAnomaly())) {
                            existing.setRejudgeAnomaly(true);
                            existing.setAnomalyReason(reason);
                            existing.setUpdatedAt(now);
                            tasks.save(existing);
                            anomalyCount++;
                        }
                    } else {
                        existing.setStatus("cancelled");
                        existing.setCancelReason(reason);
                        existing.setUpdatedAt(now);
                        tasks.save(existing);
                        cancelledCount++;
                        clearOverdueRemind(session.getId(), existing.getId());
                        syncMessageEmojiStatus(session, existing.getBotMessageId());
                        if (Boolean.TRUE.equals(existing.getNotified()) && !isEmergencyStopped(session)) {
                            String msg = botService.formatCancelMessage(existing, reason);
                            MentionTarget mentions = resolveCancelMentions(session.getId(), existing);
                            botService.pushTaskNotification(session, existing, "rejudge_cancel", msg,
                                    useTestGroup, false, mentions.qqs(), mentions.names());
                        }
                    }
                } else if (Boolean.TRUE.equals(existing.getRejudgeAnomaly())) {
                    // 重判后又恢复成立，清除异常角标
                    existing.setRejudgeAnomaly(false);
                    existing.setAnomalyReason(null);
                    existing.setUpdatedAt(now);
                    tasks.save(existing);
                }
            }
        }

        // 2. 新增（或恢复）期望任务：凡开启 notify_enabled 的规则任务均加入自动推送队列
        List<LiveTrackerTask> toNotify = new ArrayList<>();
        for (LiveTrackerRuleEngine.DesiredTask d : desiredList) {
            LiveTrackerTask existing = existingByKey.get(d.dedupeKey());
            if (existing != null) {
                if ("cancelled".equals(existing.getStatus())) {
                    existing.setStatus("pending");
                    existing.setCancelReason(null);
                    existing.setUpdatedAt(now);
                    existing = tasks.save(existing);
                    if (shouldAutoPushTask(d.ruleType(), d.notifyEnabled())) {
                        toNotify.add(existing);
                    }
                }
                continue;
            }
            if (baselineSec != null && d.triggerTimeSec() <= baselineSec) {
                continue;
            }
            nextSeq++;
            LiveTrackerTask created = LiveTrackerTask.builder()
                    .sessionId(session.getId())
                    .seqNo(nextSeq)
                    .dedupeKey(d.dedupeKey())
                    .ruleId(d.ruleId())
                    .ruleType(d.ruleType())
                    .title(d.title())
                    .itemLabel(d.itemLabel())
                    .problemId(d.problemId())
                    .problemLabel(d.problemLabel())
                    .problemColor(d.problemColor())
                    .milestoneCount(d.milestoneCount())
                    .teamId(d.teamId())
                    .teamName(d.teamName())
                    .teamOrg(d.teamOrg())
                    .teamGroup(d.teamGroup())
                    .teamStarred(d.teamStarred())
                    .roomId(d.roomId())
                    .roomName(d.roomName())
                    .seatId(d.seatId())
                    .seatNo(d.seatNo())
                    .seatX(d.seatX())
                    .seatY(d.seatY())
                    .locationText(d.locationText())
                    .submissionId(d.submissionId())
                    .triggerTimeSec(d.triggerTimeSec())
                    .status("pending")
                    .rejudgeAnomaly(false)
                    .notified(false)
                    .createdAt(now)
                    .updatedAt(now)
                    .build();
            created = tasks.save(created);
            existingByKey.put(created.getDedupeKey(), created);
            createdCount++;
            if (shouldAutoPushTask(d.ruleType(), d.notifyEnabled())) {
                toNotify.add(created);
            }
        }

        if (!toNotify.isEmpty()) {
            if (isEmergencyStopped(session)) {
                log.info("会话 {} 处于急停状态，已跳过 {} 条任务的自动推送", session.getId(), toNotify.size());
            } else {
                for (int i = 0; i < toNotify.size(); i++) {
                    if (isEmergencyStopped(session)) {
                        log.info("会话 {} 推送中途收到急停信号，立即中止剩余 {} 条推送", session.getId(), toNotify.size() - i);
                        break;
                    }
                    dispatchNewTaskNotification(session, toNotify.get(i), useTestGroup);
                }
            }
        }

        return new ReconcileSummary(createdCount, cancelledCount, anomalyCount);
    }

    /**
     * 回放模式时间轴推进统一入口：当回放发送开关开启时，直接复用实时模式同一套 {@link #reconcileTasks} 与 {@link #checkReminders} 引擎，
     * 唯一区别是按 {@code cursorSec} 截断且目标群发往测试群。
     */
    public Map<String, Object> advanceReplay(Long sessionId, int cursorSec) {
        synchronized (lockFor(sessionId)) {
            LiveTrackerSession s = getSession(sessionId);
            if (!"replay".equals(s.getMode())) {
                return Map.of("ok", true, "skipped", true, "reason", "not_replay_mode");
            }
            if (isEmergencyStopped(s)) {
                return Map.of("ok", false, "skipped", true, "reason", "emergency_stopped");
            }
            String sendMode = s.getBotConfig() == null
                    ? "test_group_throttled"
                    : strOr(s.getBotConfig().get("replay_send_mode"), "test_group_throttled").trim();
            if ("silent".equalsIgnoreCase(sendMode)) {
                return Map.of("ok", true, "skipped", true, "reason", "replay_silent");
            }
            // 安全护栏：回放发群必须显式配置 test_group_id，严禁回退发往 default_group_id（正式志愿者群）
            Map<String, Object> cfg = s.getBotConfig() == null ? Map.of() : s.getBotConfig();
            if (boolVal(cfg.get("onebot_enabled"), false) && strOr(cfg.get("test_group_id"), "").trim().isEmpty()) {
                return Map.of("ok", false, "skipped", true, "reason", "test_group_not_configured");
            }
            LiveTrackerDataset ds = readDataset(sessionId);
            if (ds == null) {
                return Map.of("ok", false, "skipped", true, "reason", "dataset_empty");
            }

            ReconcileSummary summary = reconcileTasks(s, ds, Math.max(0, cursorSec), true);
            if (summary.created() > 0 || summary.cancelled() > 0 || summary.anomalies() > 0) {
                s.setDataRevision(s.getDataRevision() + 1);
                s.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
                sessions.save(s);
            }
            checkReminders(sessionId);

            return Map.of(
                    "ok", true,
                    "created", summary.created(),
                    "cancelled", summary.cancelled(),
                    "data_revision", s.getDataRevision()
            );
        }
    }

    private void dispatchNewTaskNotification(LiveTrackerSession session, LiveTrackerTask task, boolean useTestGroup) {
        if (Boolean.TRUE.equals(task.getNotified())) {
            return;
        }
        MentionTarget mentions = resolveDutyMentionsForTask(session.getId(), task);
        String prefix = (useTestGroup && "replay".equals(session.getMode())) ? "【历史演练】" : "";
        String msg = prefix + botService.formatNewTaskMessage(task, mentions.names());
        LiveTrackerBotService.PushOutcome outcome =
                botService.pushTaskNotification(session, task, "new_task", msg, useTestGroup, false,
                        mentions.qqs(), mentions.names());
        if (outcome.ok() && !"simulated".equals(outcome.channel())) {
            task.setNotified(true);
            task.setNotifiedAt(LocalDateTime.now(ZoneOffset.UTC));
            if (outcome.remoteMessageId() != null) {
                task.setBotMessageId(outcome.remoteMessageId());
                messageEmojiState.put(emojiStateKey(session.getId(), outcome.remoteMessageId()), "");
            }
            if ("onebot".equals(outcome.channel()) && outcome.target() != null && !outcome.target().isBlank()) {
                task.setBotGroupId(outcome.target());
            }
            tasks.save(task);
        }
    }

    private String buildRejudgeReason(LiveTrackerTask existing,
                                      Map<String, LiveTrackerRuleEngine.DesiredTask> desiredFbBySlot) {
        if ("first_blood".equals(existing.getRuleType())) {
            String slotKey = LiveTrackerRuleEngine.firstBloodSlotKey(existing.getDedupeKey());
            LiveTrackerRuleEngine.DesiredTask newWinner = slotKey == null ? null : desiredFbBySlot.get(slotKey);
            if (newWinner != null) {
                return "DOMjudge 重判后首 A 易主，现归属「" + newWinner.teamName() + "」（"
                        + LiveTrackerBotService.formatRelTime(newWinner.triggerTimeSec()) + "）";
            }
            return "DOMjudge 重判导致原首 A 提交失效（不再为 AC）";
        }
        if ("milestone".equals(existing.getRuleType())) {
            return "DOMjudge 重判导致该选手有效过题数回落，不再满足第 " + existing.getMilestoneCount() + " 题条件";
        }
        return "DOMjudge 重判导致原 AC 提交失效";
    }

    // ==================== 状态流转与 OneBot 双向指令 ====================

    public Map<String, Object> getSessionState(Long id) {
        LiveTrackerSession s = getSession(id);
        LiveTrackerDataset persistedDs = readDataset(id);
        boolean datasetHasOjData = persistedDs != null;
        List<SeatMapEntry> customSeatMap = readSeatMap(id);
        boolean hasCustomSeatMap = !customSeatMap.isEmpty();

        LiveTrackerDataset effectiveDs = persistedDs;
        Map<String, Object> platformSeatSummary = null;
        if ("contest".equals(s.getSourceType()) && s.getContestId() != null) {
            Contest contest = contests.findById(s.getContestId()).orElse(null);
            if (contest != null) {
                platformSeatSummary = buildPlatformSeatSummary(contest);
                if (effectiveDs == null) {
                    effectiveDs = buildPlatformSeatingFallbackDataset(contest, customSeatMap);
                }
            }
        }

        List<LiveTrackerTask> taskList = tasks.findBySessionIdOrderBySeqNoDesc(id);
        List<LiveTrackerPushLog> logList = pushLogs.findTop200BySessionIdOrderByCreatedAtDescIdDesc(id);
        List<LiveTrackerRoomVolunteer> volunteerList = roomVolunteers.findBySessionIdOrderByRoomKeyAscUpdatedAtAsc(id);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("session", s);
        out.put("dataset", effectiveDs);
        out.put("dataset_has_oj_data", datasetHasOjData);
        out.put("has_custom_seat_map", hasCustomSeatMap);
        out.put("platform_seat_summary", platformSeatSummary);
        out.put("tasks", taskList);
        out.put("push_logs", logList);
        out.put("room_volunteers", volunteerList);
        return out;
    }

    private void writeThroughContestOutputs(LiveTrackerSession s,
                                            LiveTrackerDataset ds,
                                            DomjudgeContestSnapshotFetcher.DomjudgeContestRawSnapshot rawSnapshot) {
        Contest contest;
        try {
            contest = contests.findById(s.getContestId()).orElse(null);
        } catch (Exception e) {
            log.warn("实时追踪会话 {} 查询关联比赛 {} 失败，跳过写穿: {}",
                    s.getId(), s.getContestId(), e.getMessage());
            return;
        }
        if (contest == null || PlatformRollcallService.isArchivedStatus(contest.getStatus())) {
            return;
        }

        // 1. 写穿比赛最新榜单存储（异常隔离，不重复打 OJ）
        writeBackContestLatestScoreboard(contest, s, ds);

        // 2. 写穿平台滚榜离线快照（独立异常隔离，绝不影响实时追踪主流程）
        if (platformRollcallService != null && rawSnapshot != null) {
            try {
                platformRollcallService.ingestExternalRawSnapshot(contest.getId(), rawSnapshot, "live_tracker");
            } catch (Exception ex) {
                log.warn("实时追踪会话 {} 写穿比赛 {} 滚榜离线快照失败（已忽略，不影响主流程）: {}",
                        s.getId(), contest.getId(), ex.getMessage());
            }
        }
    }

    private void writeBackContestLatestScoreboard(Contest contest, LiveTrackerSession s, LiveTrackerDataset ds) {
        if (contest == null || PlatformRollcallService.isArchivedStatus(contest.getStatus())) {
            return;
        }
        try {
            Map<String, Object> ojState = lastFetchedOjStateBySession.get(s.getId());
            Map<String, Object> sb = scoreboardService.buildScoreboardFromLiveTrackerDataset(contest, ds, ojState);
            Set<String> submittedTeamIds = ScoreboardService.extractSubmittedTeamIds(sb);
            contestScoreboardStoreService.saveLatest(contest.getId(), sb, "live_tracker", submittedTeamIds);
            contestScoreboardStoreService.evaluateAndAutoStopIfTerminal(contest, sb);
        } catch (Exception e) {
            log.warn("实时追踪会话 {} 回写比赛 {} 最新榜单失败（已忽略，不影响主流程）: {}",
                    s.getId(), s.getContestId(), e.getMessage());
        }
    }

    // ==================== 志愿者分机房值守绑定管理 ====================

    public List<LiveTrackerRoomVolunteer> listRoomVolunteers(Long sessionId) {
        getSession(sessionId);
        return roomVolunteers.findBySessionIdOrderByRoomKeyAscUpdatedAtAsc(sessionId);
    }

    public Map<String, Object> upsertRoomVolunteers(Long sessionId, Map<String, Object> body) {
        synchronized (lockFor(sessionId)) {
            LiveTrackerSession session = getSession(sessionId);
            String volunteerQq = strOr(body.get("volunteer_qq"), "").trim();
            if (!LiveTrackerBotService.isValidQq(volunteerQq)) {
                throw ApiException.badRequest("志愿者 QQ 号须为 5~15 位纯数字");
            }
            String volunteerName = truncate(strOr(body.get("volunteer_name"), volunteerQq).trim(), 120);
            if (volunteerName.isEmpty()) volunteerName = volunteerQq;
            boolean replaceExisting = boolVal(body.get("replace_existing"), false);

            List<String> rawRoomInputs = new ArrayList<>();
            if (body.get("room_keys") instanceof Collection<?> col) {
                for (Object item : col) {
                    if (item != null && !String.valueOf(item).isBlank()) {
                        rawRoomInputs.add(String.valueOf(item).trim());
                    }
                }
            }
            if (rawRoomInputs.isEmpty() && body.get("room_key") != null) {
                String single = String.valueOf(body.get("room_key")).trim();
                if (!single.isEmpty()) {
                    List<String> split = LiveTrackerBotService.splitRoomTokens(single, false);
                    if (!split.isEmpty()) {
                        rawRoomInputs.addAll(split);
                    } else {
                        rawRoomInputs.add(single);
                    }
                }
            }

            List<String> knownRooms = collectKnownRooms(sessionId);
            LinkedHashSet<String> normalizedRooms = new LinkedHashSet<>();
            for (String raw : rawRoomInputs) {
                String norm = truncate(LiveTrackerBotService.normalizeRoomKeyForSession(raw, knownRooms).trim(), 120);
                if (!norm.isEmpty()) {
                    normalizedRooms.add(norm);
                }
            }
            if (normalizedRooms.isEmpty()) {
                throw ApiException.badRequest("请提供至少一个有效机房（room_key 或 room_keys）");
            }

            List<LiveTrackerRoomVolunteer> savedItems = applyVolunteerRoomBinding(
                    sessionId, volunteerQq, volunteerName, new ArrayList<>(normalizedRooms), replaceExisting);

            session.setDataRevision(session.getDataRevision() + 1);
            session.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
            sessions.save(session);

            List<LiveTrackerRoomVolunteer> all = roomVolunteers.findBySessionIdOrderByRoomKeyAscUpdatedAtAsc(sessionId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("bound_rooms", new ArrayList<>(normalizedRooms));
            out.put("items", savedItems);
            out.put("room_volunteers", all);
            out.put("data_revision", session.getDataRevision());
            return out;
        }
    }

    public Map<String, Object> deleteRoomVolunteer(Long sessionId, Long volunteerId) {
        synchronized (lockFor(sessionId)) {
            LiveTrackerSession session = getSession(sessionId);
            LiveTrackerRoomVolunteer existing = roomVolunteers.findById(volunteerId)
                    .filter(v -> sessionId.equals(v.getSessionId()))
                    .orElseThrow(() -> ApiException.notFound("机房志愿者绑定记录不存在"));
            roomVolunteers.delete(existing);

            session.setDataRevision(session.getDataRevision() + 1);
            session.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
            sessions.save(session);

            List<LiveTrackerRoomVolunteer> all = roomVolunteers.findBySessionIdOrderByRoomKeyAscUpdatedAtAsc(sessionId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("deleted_id", volunteerId);
            out.put("room_volunteers", all);
            out.put("data_revision", session.getDataRevision());
            return out;
        }
    }

    @Transactional
    public Map<String, Object> clearRoomVolunteers(Long sessionId) {
        synchronized (lockFor(sessionId)) {
            LiveTrackerSession session = getSession(sessionId);
            roomVolunteers.deleteBySessionId(sessionId);
            session.setDataRevision(session.getDataRevision() + 1);
            session.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
            sessions.save(session);
            return Map.of(
                    "ok", true,
                    "room_volunteers", List.of(),
                    "data_revision", session.getDataRevision()
            );
        }
    }

    public LiveTrackerTask applyTaskAction(Long sessionId, Long taskId, String action, String actor, String actorQq) {
        synchronized (lockFor(sessionId)) {
            LiveTrackerTask task = tasks.findById(taskId)
                    .filter(t -> t.getSessionId().equals(sessionId))
                    .orElseThrow(() -> ApiException.notFound("任务不存在"));
            TransitionResult res = transitionTask(task, action, actor, actorQq, true);
            if (!res.changed() && res.error() != null) {
                throw ApiException.badRequest(res.error());
            }
            if (res.changed()) {
                if (!"claimed".equals(res.task().getStatus())) {
                    clearOverdueRemind(sessionId, res.task().getId());
                }
                LiveTrackerSession freshSession = getSession(sessionId);
                freshSession.setDataRevision(freshSession.getDataRevision() + 1);
                sessions.save(freshSession);
                syncMessageEmojiStatus(freshSession, res.task().getBotMessageId());
            }
            return res.task();
        }
    }

    public record TransitionResult(boolean changed, LiveTrackerTask task, String ackMessage, String error) {
    }

    private TransitionResult transitionTask(LiveTrackerTask task, String action, String actor, String actorQq, boolean allowAdminOverride) {
        String act = strOr(action, "").trim().toLowerCase(Locale.ROOT);
        String who = strOr(actor, "").trim();
        if (who.isEmpty()) who = "管理员";
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        String loc = LiveTrackerBotService.buildLocationDisplay(task);

        if ("cancelled".equals(task.getStatus()) && !"restore".equals(act)) {
            return new TransitionResult(false, task,
                    "⚠️ 任务 #" + task.getSeqNo() + " 已因重判作废，请勿配送",
                    "该任务已因重判撤销");
        }

        switch (act) {
            case "claim" -> {
                if ("delivered".equals(task.getStatus())) {
                    return new TransitionResult(false, task,
                            "ℹ️ 任务 #" + task.getSeqNo() + " 已由 " + strOr(task.getDeliveredBy(), "志愿者") + " 送达，无需重复跑腿",
                            "该任务已送达");
                }
                if ("claimed".equals(task.getStatus())) {
                    boolean samePerson = actorQq != null && !actorQq.isBlank() && actorQq.equals(task.getClaimedByQq());
                    if (!samePerson && !allowAdminOverride) {
                        return new TransitionResult(false, task,
                                "⚠️ 任务 #" + task.getSeqNo() + " 已由 " + strOr(task.getClaimedBy(), "其他志愿者") + " 认领配送中，请勿撞单～",
                                "任务已被他人认领");
                    }
                }
                task.setStatus("claimed");
                task.setClaimedBy(who);
                task.setClaimedByQq(actorQq);
                task.setClaimedAt(now);
                task.setUpdatedAt(now);
                task = tasks.save(task);
                return new TransitionResult(true, task,
                        "✅ 任务 #" + task.getSeqNo() + "（" + loc + " · " + task.getTitle() + "）已由 " + who + " 认领配送中",
                        null);
            }
            case "deliver" -> {
                if ("delivered".equals(task.getStatus())) {
                    return new TransitionResult(false, task,
                            "ℹ️ 任务 #" + task.getSeqNo() + " 此前已标记送达（核销人：" + strOr(task.getDeliveredBy(), "志愿者") + "）",
                            null);
                }
                task.setStatus("delivered");
                if (task.getClaimedBy() == null || task.getClaimedBy().isBlank()) {
                    task.setClaimedBy(who);
                    task.setClaimedByQq(actorQq);
                    task.setClaimedAt(now);
                }
                task.setDeliveredBy(who);
                task.setDeliveredAt(now);
                task.setUpdatedAt(now);
                task = tasks.save(task);
                return new TransitionResult(true, task,
                        "🎉 任务 #" + task.getSeqNo() + "（" + loc + " · " + task.getTeamName() + "）已送达（核销人：" + who + "）",
                        null);
            }
            case "unclaim", "undo_deliver", "reopen" -> {
                if ("pending".equals(task.getStatus())) {
                    return new TransitionResult(false, task,
                            "ℹ️ 任务 #" + task.getSeqNo() + " 当前已是「待认领」状态",
                            null);
                }
                task.setStatus("pending");
                task.setClaimedBy(null);
                task.setClaimedByQq(null);
                task.setClaimedAt(null);
                task.setDeliveredBy(null);
                task.setDeliveredAt(null);
                task.setUpdatedAt(now);
                task = tasks.save(task);
                return new TransitionResult(true, task,
                        "↩️ 任务 #" + task.getSeqNo() + " 已退回「待认领」队列（操作人：" + who + "）",
                        null);
            }
            case "cancel" -> {
                task.setStatus("cancelled");
                task.setCancelReason("由 " + who + " 手动取消");
                task.setUpdatedAt(now);
                task = tasks.save(task);
                return new TransitionResult(true, task,
                        "🚫 任务 #" + task.getSeqNo() + " 已手动取消",
                        null);
            }
            default -> {
                return new TransitionResult(false, task, null, "不支持的操作类型: " + act);
            }
        }
    }

    /** 处理 OneBot v11 HTTP Post 入站事件（真实回调）。 */
    @SuppressWarnings("unchecked")
    public Map<String, Object> handleOneBotWebhook(Long explicitSessionId,
                                                   byte[] rawBody,
                                                   String xSignature,
                                                   String authHeader,
                                                   String querySecret) {
        Map<String, Object> event;
        try {
            event = mapper.readValue(rawBody == null ? "{}".getBytes(StandardCharsets.UTF_8) : rawBody, Map.class);
        } catch (Exception e) {
            throw ApiException.badRequest("无效的 OneBot JSON 报文");
        }

        List<LiveTrackerSession> candidates = explicitSessionId != null
                ? List.of(getSession(explicitSessionId))
                : sessions.findAllByOrderByUpdatedAtDesc();

        // 校验 secret：必须至少命中一个配置了非空 onebot_webhook_secret 的会话
        List<LiveTrackerSession> authorized = new ArrayList<>();
        for (LiveTrackerSession s : candidates) {
            String expected = s.getBotConfig() == null ? "" : strOr(s.getBotConfig().get("onebot_webhook_secret"), "");
            if (!expected.isBlank() && botService.verifyWebhookSecret(expected, rawBody, xSignature, authHeader, querySecret)) {
                authorized.add(s);
            }
        }
        if (authorized.isEmpty()) {
            throw new ApiException(401, "OneBot Webhook 签名或密钥校验失败");
        }

        LiveTrackerBotService.ParsedCommand cmd = botService.parseOneBotEvent(event);
        if (cmd == null) {
            return Map.of("ok", true, "handled", false, "reason", "not_a_command");
        }
        log.info("收到 OneBot 群指令: action={}, seqNo={}, replyMsgId={}, group={}, sender={}({})",
                cmd.action(), cmd.seqNo(), cmd.replyMessageId(), cmd.groupId(), cmd.senderName(), cmd.senderQq());
        return executeInboundCommand(authorized, cmd, false);
    }

    /** 在本地控台「模拟一条群回复指令」—— 方便无 NapCat 时测试双向状态流转。 */
    public Map<String, Object> simulateInboundCommand(Long sessionId, Map<String, Object> body) {
        LiveTrackerSession s = getSession(sessionId);
        Map<String, Object> fakeEvent = new LinkedHashMap<>();
        fakeEvent.put("post_type", "message");
        fakeEvent.put("message_type", "group");
        fakeEvent.put("group_id", strOr(body.get("group_id"),
                strOr(s.getBotConfig() == null ? null : s.getBotConfig().get("default_group_id"), "100001")));
        fakeEvent.put("user_id", strOr(body.get("sender_qq"), "9990001"));
        fakeEvent.put("sender", Map.of(
                "card", strOr(body.get("sender_name"), "志愿者小王"),
                "nickname", strOr(body.get("sender_name"), "志愿者小王")
        ));
        String text = strOr(body.get("message"), "").trim();
        String replyMsgId = strOr(body.get("reply_message_id"), "").trim();
        if (!replyMsgId.isEmpty()) {
            fakeEvent.put("message", List.of(
                    Map.of("type", "reply", "data", Map.of("id", replyMsgId)),
                    Map.of("type", "text", "data", Map.of("text", text))
            ));
        } else {
            fakeEvent.put("message", text);
        }
        LiveTrackerBotService.ParsedCommand cmd = botService.parseOneBotEvent(fakeEvent);
        if (cmd == null) {
            throw ApiException.badRequest("未识别到有效群指令（示例：「242」「我在 242」「解绑」「值班」「接 1」「已送 1」「已送」「退 1」「待发」）");
        }
        return executeInboundCommand(List.of(s), cmd, true);
    }

    private Map<String, Object> executeInboundCommand(List<LiveTrackerSession> authorizedSessions,
                                                      LiveTrackerBotService.ParsedCommand cmd,
                                                      boolean simulated) {
        // 0. 志愿者分机房绑定/解绑/值班表 + 名下全核销/全退回/进度查询
        if (Set.of("bind_rooms", "unbind_rooms", "duty_list", "deliver_all", "unclaim_all", "status").contains(cmd.action())) {
            LiveTrackerSession targetSession = resolveSessionForGroup(authorizedSessions, cmd.groupId(), simulated);
            if (targetSession == null) {
                return Map.of("ok", true, "handled", false, "reason", "session_not_matched");
            }
            return switch (cmd.action()) {
                case "bind_rooms" -> executeBindRoomsCommand(targetSession.getId(), cmd, simulated);
                case "unbind_rooms" -> executeUnbindRoomsCommand(targetSession.getId(), cmd, simulated);
                case "duty_list" -> executeDutyListCommand(targetSession.getId(), cmd, simulated);
                case "deliver_all" -> executeDeliverAllCommand(targetSession.getId(), cmd, simulated);
                case "unclaim_all" -> executeUnclaimAllCommand(targetSession.getId(), cmd, simulated);
                case "status" -> executeStatusCommand(targetSession.getId(), cmd, simulated);
                default -> Map.of("ok", true, "handled", false);
            };
        }

        // 1. 若带引用 reply_message_id，优先按 bot_message_id 精准定位任务
        LiveTrackerTask targetTask = null;
        LiveTrackerSession targetSession = null;
        Set<Long> allowedSessionIds = new HashSet<>();
        for (LiveTrackerSession s : authorizedSessions) allowedSessionIds.add(s.getId());

        if (cmd.seqNo() == null && cmd.replyMessageId() != null && !cmd.replyMessageId().isBlank()) {
            Optional<LiveTrackerTask> byMsg = tasks.findFirstByBotMessageIdOrderByIdDesc(cmd.replyMessageId());
            if (byMsg.isPresent() && allowedSessionIds.contains(byMsg.get().getSessionId())) {
                Long sid = byMsg.get().getSessionId();
                List<LiveTrackerTask> batch = tasks.findBySessionIdAndBotMessageId(sid, cmd.replyMessageId());
                if (batch.size() > 1 && ("deliver".equals(cmd.action()) || "unclaim".equals(cmd.action()))) {
                    return executeBatchReplyAction(sid, cmd.replyMessageId(), cmd, simulated);
                }
                targetTask = byMsg.get();
                targetSession = getSession(sid);
            }
        }

        // 2. 否则按群号匹配最活跃的会话 + seq_no 查找
        if (targetTask == null && cmd.seqNo() != null) {
            for (LiveTrackerSession s : authorizedSessions) {
                if (matchesSessionGroup(s, cmd.groupId()) || simulated) {
                    Optional<LiveTrackerTask> bySeq = tasks.findBySessionIdAndSeqNo(s.getId(), cmd.seqNo());
                    if (bySeq.isPresent()) {
                        targetTask = bySeq.get();
                        targetSession = s;
                        break;
                    }
                }
            }
        }

        if (targetTask == null || targetSession == null) {
            return Map.of("ok", true, "handled", false, "reason", "task_not_found");
        }

        final Long sid = targetSession.getId();
        final Long tid = targetTask.getId();
        synchronized (lockFor(sid)) {
            LiveTrackerTask fresh = tasks.findById(tid).orElseThrow();
            TransitionResult res = transitionTask(fresh, cmd.action(), cmd.senderName(), cmd.senderQq(), false);
            LiveTrackerSession freshSession = getSession(sid);
            freshSession.setDataRevision(freshSession.getDataRevision() + 1);
            sessions.save(freshSession);

            if (res.changed()) {
                if (!"claimed".equals(res.task().getStatus())) {
                    clearOverdueRemind(sid, res.task().getId());
                }
                if (!simulated) {
                    syncMessageEmojiStatus(freshSession, res.task().getBotMessageId());
                }
            }

            boolean replyAck = !isEmergencyStopped(freshSession)
                    && (freshSession.getBotConfig() == null
                        || boolVal(freshSession.getBotConfig().get("reply_ack_enabled"), true));
            if (replyAck && res.ackMessage() != null) {
                sendGroupReply(freshSession, res.task(), "reply_ack", cmd.groupId(), res.ackMessage(), simulated);
            }

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("handled", true);
            out.put("changed", res.changed());
            out.put("action", cmd.action());
            out.put("ack_message", res.ackMessage());
            out.put("task", res.task());
            return out;
        }
    }

    private LiveTrackerSession resolveSessionForGroup(List<LiveTrackerSession> authorizedSessions,
                                                      String groupId,
                                                      boolean simulated) {
        if (authorizedSessions == null || authorizedSessions.isEmpty()) return null;
        if (simulated) return authorizedSessions.get(0);
        // 优先命中处于 live 模式的群匹配会话
        for (LiveTrackerSession s : authorizedSessions) {
            if ("live".equals(s.getMode()) && matchesSessionGroup(s, groupId)) {
                return s;
            }
        }
        for (LiveTrackerSession s : authorizedSessions) {
            if (matchesSessionGroup(s, groupId)) {
                return s;
            }
        }
        return null;
    }

    /** 志愿者群内发房号（如 242 / 我在 242 / 141 142）：先清除原绑定，再写入新值守机房（支持一房多人、单人换房/兼管）。 */
    private Map<String, Object> executeBindRoomsCommand(Long sid,
                                                        LiveTrackerBotService.ParsedCommand cmd,
                                                        boolean simulated) {
        synchronized (lockFor(sid)) {
            LiveTrackerSession session = getSession(sid);
            String qq = strOr(cmd.senderQq(), "").trim();
            String name = strOr(cmd.senderName(), qq.isEmpty() ? "志愿者" : qq).trim();
            if (qq.isEmpty()) {
                return Map.of("ok", true, "handled", false, "reason", "missing_sender_qq");
            }

            List<String> knownRooms = collectKnownRooms(sid);
            LinkedHashSet<String> normalizedRooms = new LinkedHashSet<>();
            for (String raw : cmd.roomTokens()) {
                String norm = LiveTrackerBotService.normalizeRoomKeyForSession(raw, knownRooms);
                if (!norm.isEmpty()) {
                    normalizedRooms.add(norm);
                }
            }
            if (normalizedRooms.isEmpty()) {
                return Map.of("ok", true, "handled", false, "reason", "no_valid_room");
            }

            List<String> boundRoomList = new ArrayList<>(normalizedRooms);
            applyVolunteerRoomBinding(sid, qq, name, boundRoomList, true);
            session.setDataRevision(session.getDataRevision() + 1);
            session.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
            sessions.save(session);

            String ack = botService.formatBindRoomsMessage(name, boundRoomList);
            sendGroupReply(session, null, "room_bind", cmd.groupId(), ack, simulated, List.of(qq), List.of(name));

            List<LiveTrackerRoomVolunteer> all = roomVolunteers.findBySessionIdOrderByRoomKeyAscUpdatedAtAsc(sid);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("handled", true);
            out.put("changed", true);
            out.put("action", "bind_rooms");
            out.put("volunteer_qq", qq);
            out.put("volunteer_name", name);
            out.put("bound_rooms", boundRoomList);
            out.put("ack_message", ack);
            out.put("room_volunteers", all);
            return out;
        }
    }

    /** 志愿者群内发「解绑 / 下班 / 解绑 242」：全部解绑或按机房局部解绑。 */
    private Map<String, Object> executeUnbindRoomsCommand(Long sid,
                                                          LiveTrackerBotService.ParsedCommand cmd,
                                                          boolean simulated) {
        synchronized (lockFor(sid)) {
            LiveTrackerSession session = getSession(sid);
            String qq = strOr(cmd.senderQq(), "").trim();
            String name = strOr(cmd.senderName(), qq.isEmpty() ? "志愿者" : qq).trim();
            if (qq.isEmpty()) {
                return Map.of("ok", true, "handled", false, "reason", "missing_sender_qq");
            }

            List<LiveTrackerRoomVolunteer> existing = roomVolunteers.findBySessionIdAndVolunteerQq(sid, qq);
            List<LiveTrackerRoomVolunteer> toDelete = new ArrayList<>();
            List<String> remainingRooms = new ArrayList<>();

            if (cmd.roomTokens().isEmpty()) {
                toDelete.addAll(existing);
            } else {
                List<String> knownRooms = collectKnownRooms(sid);
                List<String> targets = cmd.roomTokens().stream()
                        .map(tok -> LiveTrackerBotService.normalizeRoomKeyForSession(tok, knownRooms))
                        .filter(s -> !s.isEmpty())
                        .toList();
                for (LiveTrackerRoomVolunteer v : existing) {
                    boolean matched = targets.stream().anyMatch(t -> LiveTrackerBotService.roomKeysMatch(v.getRoomKey(), t));
                    if (matched) {
                        toDelete.add(v);
                    } else {
                        remainingRooms.add(v.getRoomKey());
                    }
                }
            }

            List<String> removedRooms = toDelete.stream().map(LiveTrackerRoomVolunteer::getRoomKey).distinct().toList();
            if (!toDelete.isEmpty()) {
                roomVolunteers.deleteAll(toDelete);
                session.setDataRevision(session.getDataRevision() + 1);
                session.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
                sessions.save(session);
            }

            String ack = botService.formatUnbindRoomsMessage(name, removedRooms, remainingRooms);
            sendGroupReply(session, null, "room_unbind", cmd.groupId(), ack, simulated, List.of(qq), List.of(name));

            List<LiveTrackerRoomVolunteer> all = roomVolunteers.findBySessionIdOrderByRoomKeyAscUpdatedAtAsc(sid);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("handled", true);
            out.put("changed", !removedRooms.isEmpty());
            out.put("action", "unbind_rooms");
            out.put("removed_rooms", removedRooms);
            out.put("remaining_rooms", remainingRooms);
            out.put("ack_message", ack);
            out.put("room_volunteers", all);
            return out;
        }
    }

    /** 志愿者群内发「值班 / 值班表 / 值守表」查询当前各机房绑定值守人员。 */
    private Map<String, Object> executeDutyListCommand(Long sid,
                                                       LiveTrackerBotService.ParsedCommand cmd,
                                                       boolean simulated) {
        synchronized (lockFor(sid)) {
            LiveTrackerSession session = getSession(sid);
            List<LiveTrackerRoomVolunteer> all = roomVolunteers.findBySessionIdOrderByRoomKeyAscUpdatedAtAsc(sid);
            Map<String, List<String>> byRoom = new LinkedHashMap<>();
            for (LiveTrackerRoomVolunteer v : all) {
                List<String> names = byRoom.computeIfAbsent(v.getRoomKey(), k -> new ArrayList<>());
                String display = strOr(v.getVolunteerName(), v.getVolunteerQq());
                if (!names.contains(display)) {
                    names.add(display);
                }
            }
            String ack = botService.formatDutyListMessage(byRoom);
            sendGroupReply(session, null, "duty_list", cmd.groupId(), ack, simulated);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("handled", true);
            out.put("changed", false);
            out.put("action", "duty_list");
            out.put("ack_message", ack);
            out.put("room_volunteers", all);
            return out;
        }
    }

    /** 发「已送」一键核销该志愿者名下全部在途任务，明确逐条列出，并同步把原消息表态从 👌 换成 👍。 */
    private Map<String, Object> executeDeliverAllCommand(Long sid,
                                                         LiveTrackerBotService.ParsedCommand cmd,
                                                         boolean simulated) {
        synchronized (lockFor(sid)) {
            LiveTrackerSession session = getSession(sid);
            List<LiveTrackerTask> myClaimed = tasks.findBySessionIdAndStatusOrderBySeqNoAsc(sid, "claimed").stream()
                    .filter(t -> isClaimedByVolunteer(t, cmd.senderQq(), cmd.senderName()))
                    .toList();
            if (myClaimed.isEmpty()) {
                String ack = "ℹ️ " + cmd.senderName() + " 你当前没有正在配送中的任务（可发「待发」查看待认领任务）";
                sendGroupReply(session, null, "reply_ack", cmd.groupId(), ack, simulated);
                return Map.of("ok", true, "handled", true, "changed", false, "action", "deliver_all", "ack_message", ack);
            }

            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            Set<String> touchedMsgIds = new LinkedHashSet<>();
            for (LiveTrackerTask t : myClaimed) {
                t.setStatus("delivered");
                t.setDeliveredBy(cmd.senderName());
                t.setDeliveredAt(now);
                t.setUpdatedAt(now);
                clearOverdueRemind(sid, t.getId());
                if (t.getBotMessageId() != null && !t.getBotMessageId().isBlank()) {
                    touchedMsgIds.add(t.getBotMessageId());
                }
            }
            List<LiveTrackerTask> saved = tasks.saveAll(myClaimed);
            session.setDataRevision(session.getDataRevision() + 1);
            sessions.save(session);

            if (!simulated) {
                for (String msgId : touchedMsgIds) {
                    syncMessageEmojiStatus(session, msgId);
                }
            }

            String ack = botService.formatDeliverAllMessage(cmd.senderName(), saved);
            sendGroupReply(session, saved.get(0), "reply_ack", cmd.groupId(), ack, simulated);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("handled", true);
            out.put("changed", true);
            out.put("action", "deliver_all");
            out.put("count", saved.size());
            out.put("ack_message", ack);
            out.put("tasks", saved);
            return out;
        }
    }

    /** 发「退」一键退回该志愿者名下全部在途任务，并撤除原消息 👌 表态。 */
    private Map<String, Object> executeUnclaimAllCommand(Long sid,
                                                         LiveTrackerBotService.ParsedCommand cmd,
                                                         boolean simulated) {
        synchronized (lockFor(sid)) {
            LiveTrackerSession session = getSession(sid);
            List<LiveTrackerTask> myClaimed = tasks.findBySessionIdAndStatusOrderBySeqNoAsc(sid, "claimed").stream()
                    .filter(t -> isClaimedByVolunteer(t, cmd.senderQq(), cmd.senderName()))
                    .toList();
            if (myClaimed.isEmpty()) {
                String ack = "ℹ️ " + cmd.senderName() + " 你当前没有正在配送中的任务可退回";
                sendGroupReply(session, null, "reply_ack", cmd.groupId(), ack, simulated);
                return Map.of("ok", true, "handled", true, "changed", false, "action", "unclaim_all", "ack_message", ack);
            }

            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            Set<String> touchedMsgIds = new LinkedHashSet<>();
            for (LiveTrackerTask t : myClaimed) {
                t.setStatus("pending");
                t.setClaimedBy(null);
                t.setClaimedByQq(null);
                t.setClaimedAt(null);
                t.setDeliveredBy(null);
                t.setDeliveredAt(null);
                t.setUpdatedAt(now);
                clearOverdueRemind(sid, t.getId());
                if (t.getBotMessageId() != null && !t.getBotMessageId().isBlank()) {
                    touchedMsgIds.add(t.getBotMessageId());
                }
            }
            List<LiveTrackerTask> saved = tasks.saveAll(myClaimed);
            session.setDataRevision(session.getDataRevision() + 1);
            sessions.save(session);

            if (!simulated) {
                for (String msgId : touchedMsgIds) {
                    syncMessageEmojiStatus(session, msgId);
                }
            }

            String ack = botService.formatUnclaimAllMessage(cmd.senderName(), saved);
            sendGroupReply(session, saved.get(0), "reply_ack", cmd.groupId(), ack, simulated);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("handled", true);
            out.put("changed", true);
            out.put("action", "unclaim_all");
            out.put("count", saved.size());
            out.put("ack_message", ack);
            out.put("tasks", saved);
            return out;
        }
    }

    /** 引用回复某条「批次派单消息」并输入「已送」或「退」，对该批次内未完成任务批量处理。 */
    private Map<String, Object> executeBatchReplyAction(Long sid,
                                                        String replyMsgId,
                                                        LiveTrackerBotService.ParsedCommand cmd,
                                                        boolean simulated) {
        synchronized (lockFor(sid)) {
            LiveTrackerSession session = getSession(sid);
            List<LiveTrackerTask> batch = tasks.findBySessionIdAndBotMessageId(sid, replyMsgId).stream()
                    .filter(t -> !"cancelled".equals(t.getStatus()))
                    .sorted(Comparator.comparing(LiveTrackerTask::getSeqNo))
                    .toList();
            List<LiveTrackerTask> targets = "deliver".equals(cmd.action())
                    ? batch.stream().filter(t -> !"delivered".equals(t.getStatus())).toList()
                    : batch.stream().filter(t -> "claimed".equals(t.getStatus())).toList();

            if (targets.isEmpty()) {
                String ack = "ℹ️ 该批次任务此前已全部处理完毕";
                sendGroupReply(session, null, "reply_ack", cmd.groupId(), ack, simulated);
                return Map.of("ok", true, "handled", true, "changed", false, "action", cmd.action(), "ack_message", ack);
            }

            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            for (LiveTrackerTask t : targets) {
                if ("deliver".equals(cmd.action())) {
                    t.setStatus("delivered");
                    if (t.getClaimedBy() == null || t.getClaimedBy().isBlank()) {
                        t.setClaimedBy(cmd.senderName());
                        t.setClaimedByQq(cmd.senderQq());
                        t.setClaimedAt(now);
                    }
                    t.setDeliveredBy(cmd.senderName());
                    t.setDeliveredAt(now);
                } else {
                    t.setStatus("pending");
                    t.setClaimedBy(null);
                    t.setClaimedByQq(null);
                    t.setClaimedAt(null);
                }
                t.setUpdatedAt(now);
                clearOverdueRemind(sid, t.getId());
            }
            List<LiveTrackerTask> saved = tasks.saveAll(targets);
            session.setDataRevision(session.getDataRevision() + 1);
            sessions.save(session);

            if (!simulated) {
                syncMessageEmojiStatus(session, replyMsgId);
            }

            String ack = "deliver".equals(cmd.action())
                    ? botService.formatDeliverAllMessage(cmd.senderName(), saved)
                    : botService.formatUnclaimAllMessage(cmd.senderName(), saved);
            sendGroupReply(session, saved.get(0), "reply_ack", cmd.groupId(), ack, simulated);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("handled", true);
            out.put("changed", true);
            out.put("action", cmd.action());
            out.put("count", saved.size());
            out.put("ack_message", ack);
            out.put("tasks", saved);
            return out;
        }
    }

    /** 发「待发」查询各机房当前待领棒棒糖、待认领首 A 与配送中总数。 */
    private Map<String, Object> executeStatusCommand(Long sid,
                                                     LiveTrackerBotService.ParsedCommand cmd,
                                                     boolean simulated) {
        synchronized (lockFor(sid)) {
            LiveTrackerSession session = getSession(sid);
            List<LiveTrackerTask> pendingAll = tasks.findBySessionIdAndStatusOrderBySeqNoAsc(sid, "pending");
            List<LiveTrackerTask> pendingPullable = pendingAll.stream()
                    .filter(t -> !"first_blood".equals(t.getRuleType()))
                    .toList();
            List<LiveTrackerTask> pendingFb = pendingAll.stream()
                    .filter(t -> "first_blood".equals(t.getRuleType()))
                    .toList();
            int claimedCount = tasks.findBySessionIdAndStatusOrderBySeqNoAsc(sid, "claimed").size();

            Map<String, List<LiveTrackerTask>> byRoom = groupTasksByRoom(pendingPullable);
            String ack = botService.formatQueueStatusMessage(byRoom, pendingFb, claimedCount);
            sendGroupReply(session, null, "status_query", cmd.groupId(), ack, simulated);
            return Map.of("ok", true, "handled", true, "changed", false, "action", "status", "ack_message", ack);
        }
    }

    /**
     * 后台定时检查并发送「积压轻提醒」与「在途超时提醒」（实时模式发往正式群；回放模式开启发送开关时发往测试群，逻辑 100% 一致）。
     */
    public void checkReminders(Long sid) {
        synchronized (lockFor(sid)) {
            LiveTrackerSession session = sessions.findById(sid).orElse(null);
            if (session == null || isEmergencyStopped(session)) {
                return;
            }
            Map<String, Object> cfg = session.getBotConfig();
            if (cfg == null || !boolVal(cfg.get("onebot_enabled"), false)) {
                return;
            }
            boolean isReplay = "replay".equals(session.getMode());
            if (isReplay) {
                String sendMode = strOr(cfg.get("replay_send_mode"), "test_group_throttled").trim();
                if ("silent".equalsIgnoreCase(sendMode)) {
                    return;
                }
            } else if (!"live".equals(session.getMode())) {
                return;
            }

            // 回放模式严禁回退到 default_group_id，防止演练提醒泄漏到正式志愿者群
            String targetGroup = isReplay
                    ? strOr(cfg.get("test_group_id"), "").trim()
                    : strOr(cfg.get("default_group_id"), "").trim();
            if (targetGroup.isEmpty()) {
                return;
            }

            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

            // 1. 未认领待送积压提醒（覆盖所有 pending 任务，按机房汇总并 @ 积压机房的已绑定志愿者）
            if (boolVal(cfg.get("backlog_remind_enabled"), true)) {
                int minWaitMinutes = clampInt(toInt(cfg.get("backlog_remind_minutes"), 3), 1, 60);
                int minCount = clampInt(toInt(cfg.get("backlog_remind_count"), 5), 1, 50);
                int cooldownSec = clampInt(toInt(cfg.get("backlog_remind_cooldown_sec"), 120), 30, 1800);
                LocalDateTime lastSent = lastBacklogRemindAt.get(sid);
                boolean cooldownOk = lastSent == null
                        || java.time.Duration.between(lastSent, now).getSeconds() >= cooldownSec;

                if (cooldownOk) {
                    List<LiveTrackerTask> pendingAll = tasks.findBySessionIdAndStatusOrderBySeqNoAsc(sid, "pending");
                    if (!pendingAll.isEmpty()) {
                        Map<String, List<LiveTrackerTask>> byRoom = groupTasksByRoom(pendingAll);
                        Map<String, Long> oldestMinutesByRoom = new LinkedHashMap<>();
                        List<String> backloggedRooms = new ArrayList<>();
                        for (Map.Entry<String, List<LiveTrackerTask>> e : byRoom.entrySet()) {
                            long oldestMin = e.getValue().stream()
                                    .map(LiveTrackerTask::getCreatedAt)
                                    .filter(Objects::nonNull)
                                    .mapToLong(ct -> Math.max(0L, java.time.Duration.between(ct, now).toMinutes()))
                                    .max()
                                    .orElse(0L);
                            oldestMinutesByRoom.put(e.getKey(), oldestMin);
                            if (oldestMin >= minWaitMinutes || e.getValue().size() >= minCount) {
                                backloggedRooms.add(e.getKey());
                            }
                        }
                        if (!backloggedRooms.isEmpty() && !isEmergencyStopped(session)) {
                            List<LiveTrackerRoomVolunteer> allVols =
                                    roomVolunteers.findBySessionIdOrderByRoomKeyAscUpdatedAtAsc(sid);
                            Map<String, List<String>> volunteersByRoom = new LinkedHashMap<>();
                            LinkedHashSet<String> mentionQqs = new LinkedHashSet<>();
                            LinkedHashSet<String> mentionNames = new LinkedHashSet<>();
                            for (String room : byRoom.keySet()) {
                                List<LiveTrackerRoomVolunteer> matched = matchVolunteersForRoom(allVols, room);
                                if (!matched.isEmpty()) {
                                    List<String> names = matched.stream()
                                            .map(v -> strOr(v.getVolunteerName(), v.getVolunteerQq()))
                                            .distinct()
                                            .toList();
                                    volunteersByRoom.put(room, names);
                                    if (backloggedRooms.contains(room)) {
                                        for (LiveTrackerRoomVolunteer v : matched) {
                                            if (v.getVolunteerQq() != null && !v.getVolunteerQq().isBlank()) {
                                                mentionQqs.add(v.getVolunteerQq().trim());
                                            }
                                            mentionNames.add(strOr(v.getVolunteerName(), v.getVolunteerQq()));
                                        }
                                    }
                                }
                            }
                            String prefix = isReplay ? "【历史演练】" : "";
                            String msg = prefix + botService.formatBacklogRemindMessage(byRoom, oldestMinutesByRoom, volunteersByRoom);
                            LiveTrackerBotService.PushOutcome out = botService.sendOneBotGroupMessage(
                                    sid, cfg, null, "backlog_remind", targetGroup, msg,
                                    new ArrayList<>(mentionQqs), new ArrayList<>(mentionNames));
                            if (out.ok()) {
                                lastBacklogRemindAt.put(sid, now);
                            }
                        }
                    }
                }
            }

            // 2. 在途超时未核销提醒（按认领人聚合，直接使用 claimedByQq 真实 @ 认领人本人）
            if (boolVal(cfg.get("overdue_remind_enabled"), true) && !isEmergencyStopped(session)) {
                int overdueMin = clampInt(toInt(cfg.get("overdue_remind_minutes"), 10), 2, 120);
                Set<Long> alreadyReminded = remindedOverdueTaskIds.computeIfAbsent(
                        sid, k -> ConcurrentHashMap.newKeySet());
                List<LiveTrackerTask> claimedAll = tasks.findBySessionIdAndStatusOrderBySeqNoAsc(sid, "claimed");
                Map<String, List<LiveTrackerTask>> overdueByVolunteer = new LinkedHashMap<>();
                for (LiveTrackerTask t : claimedAll) {
                    if (t.getClaimedAt() == null || alreadyReminded.contains(t.getId())) continue;
                    long heldMin = java.time.Duration.between(t.getClaimedAt(), now).toMinutes();
                    if (heldMin >= overdueMin) {
                        String key = (t.getClaimedByQq() != null && !t.getClaimedByQq().isBlank())
                                ? ("qq:" + t.getClaimedByQq().trim())
                                : ("name:" + strOr(t.getClaimedBy(), "志愿者"));
                        overdueByVolunteer.computeIfAbsent(key, k -> new ArrayList<>()).add(t);
                    }
                }
                for (List<LiveTrackerTask> overdueTasks : overdueByVolunteer.values()) {
                    if (isEmergencyStopped(session)) {
                        break;
                    }
                    LiveTrackerTask first = overdueTasks.get(0);
                    String volunteerName = strOr(first.getClaimedBy(), "志愿者");
                    String volunteerQq = strOr(first.getClaimedByQq(), "").trim();
                    List<String> mentionQqs = volunteerQq.isEmpty() ? List.of() : List.of(volunteerQq);
                    List<String> mentionNames = volunteerQq.isEmpty() ? List.of() : List.of(volunteerName);
                    String prefix = isReplay ? "【历史演练】" : "";
                    String msg = prefix + botService.formatOverdueRemindMessage(volunteerName, overdueTasks, overdueMin);
                    LiveTrackerBotService.PushOutcome out = botService.sendOneBotGroupMessage(
                            sid, cfg, first, "overdue_remind", targetGroup, msg, mentionQqs, mentionNames);
                    if (out.ok()) {
                        for (LiveTrackerTask t : overdueTasks) {
                            alreadyReminded.add(t.getId());
                        }
                    }
                }
            }
        }
    }

    /**
     * 同步某条机器人群消息下方的表情表态小图标（👌=124 配送中 / 👍=76 已送达 / 无标=待认领或已撤回）。
     * 维护已贴表态缓存，避免对未贴过的表情盲目 set=false；切换表情时在撤旧与贴新间插入短延迟并支持单次轻重试。
     */
    private void syncMessageEmojiStatus(LiveTrackerSession session, String botMessageId) {
        if (session == null || botMessageId == null || botMessageId.isBlank() || isEmergencyStopped(session)) {
            return;
        }
        Map<String, Object> cfg = session.getBotConfig();
        if (cfg == null || !boolVal(cfg.get("onebot_enabled"), false) || !boolVal(cfg.get("emoji_react_enabled"), true)) {
            return;
        }
        String claimedEmoji = strOr(cfg.get("emoji_claimed_id"), "124").trim();
        String deliveredEmoji = resolveDeliveredEmojiId(cfg);

        List<LiveTrackerTask> related = tasks.findBySessionIdAndBotMessageId(session.getId(), botMessageId).stream()
                .filter(t -> !"cancelled".equals(t.getStatus()))
                .toList();

        String targetEmoji;
        if (related.isEmpty()) {
            targetEmoji = "";
        } else {
            boolean allDelivered = related.stream().allMatch(t -> "delivered".equals(t.getStatus()));
            boolean anyClaimed = related.stream().anyMatch(t -> "claimed".equals(t.getStatus()));
            if (allDelivered) {
                targetEmoji = deliveredEmoji;
            } else if (anyClaimed) {
                targetEmoji = claimedEmoji;
            } else {
                targetEmoji = "";
            }
        }

        String stateKey = emojiStateKey(session.getId(), botMessageId);
        String currentEmoji = messageEmojiState.get(stateKey);
        if (currentEmoji != null && currentEmoji.equals(targetEmoji)) {
            return;
        }

        boolean removedAny = false;
        boolean removedKnownOld = false;
        if (currentEmoji != null) {
            if (!currentEmoji.isEmpty()) {
                removedKnownOld = botService.setMessageEmojiLike(cfg, botMessageId, currentEmoji, false);
                removedAny = true;
            }
        } else {
            // 进程重启后首次切换（未知旧状态）：稳妥撤除可能残留的另一种表情
            if (targetEmoji.isEmpty()) {
                botService.setMessageEmojiLike(cfg, botMessageId, claimedEmoji, false);
                sleepQuietly(emojiSwitchDelayMs);
                botService.setMessageEmojiLike(cfg, botMessageId, deliveredEmoji, false);
                removedAny = true;
            } else {
                String opposite = targetEmoji.equals(deliveredEmoji) ? claimedEmoji : deliveredEmoji;
                if (!opposite.equals(targetEmoji)) {
                    botService.setMessageEmojiLike(cfg, botMessageId, opposite, false);
                    removedAny = true;
                }
            }
        }

        if (targetEmoji.isEmpty()) {
            if (currentEmoji == null || currentEmoji.isEmpty() || removedKnownOld) {
                messageEmojiState.put(stateKey, "");
            }
            return;
        }

        if (removedAny) {
            sleepQuietly(emojiSwitchDelayMs);
        }

        boolean applied = botService.setMessageEmojiLike(cfg, botMessageId, targetEmoji, true);
        if (!applied) {
            sleepQuietly(emojiRetryDelayMs);
            applied = botService.setMessageEmojiLike(cfg, botMessageId, targetEmoji, true);
        }
        if (applied) {
            messageEmojiState.put(stateKey, targetEmoji);
        } else if (removedKnownOld) {
            // 撤旧已成功但贴新两次均失败：清空缓存为 ""（无表态），避免残留旧表态导致后续切回旧状态被误跳过
            messageEmojiState.put(stateKey, "");
        }
    }

    /** 运行时兜底：若配置中仍残留旧默认 9989（Unicode ✅），自动视为 QQ 原生系统表情 76（👍 赞）。 */
    static String resolveDeliveredEmojiId(Map<String, Object> cfg) {
        String id = cfg == null ? "76" : strOr(cfg.get("emoji_delivered_id"), "76").trim();
        if (id.isEmpty() || "9989".equals(id)) {
            return "76";
        }
        return id;
    }

    private static String emojiStateKey(Long sessionId, String botMessageId) {
        return sessionId + ":" + botMessageId.trim();
    }

    private void clearEmojiStateForSession(Long sessionId) {
        String prefix = sessionId + ":";
        messageEmojiState.keySet().removeIf(k -> k.startsWith(prefix));
    }

    private static void sleepQuietly(long ms) {
        if (ms <= 0L) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private record MentionTarget(List<String> qqs, List<String> names) {
        static final MentionTarget EMPTY = new MentionTarget(List.of(), List.of());
    }

    private List<String> collectKnownRooms(Long sessionId) {
        LinkedHashSet<String> known = new LinkedHashSet<>();
        LiveTrackerDataset ds = readDataset(sessionId);
        if (ds == null) {
            LiveTrackerSession s = sessions.findById(sessionId).orElse(null);
            if (s != null && "contest".equals(s.getSourceType()) && s.getContestId() != null) {
                Contest contest = contests.findById(s.getContestId()).orElse(null);
                if (contest != null) {
                    ds = buildPlatformSeatingFallbackDataset(contest, readSeatMap(sessionId));
                }
            }
        }
        if (ds != null) {
            if (ds.rooms() != null) {
                for (LiveTrackerDataset.RoomLayoutItem r : ds.rooms()) {
                    if (r.roomName() != null && !r.roomName().isBlank()) {
                        known.add(r.roomName().trim());
                    }
                }
            }
            if (ds.teams() != null) {
                for (LiveTrackerDataset.TeamItem t : ds.teams()) {
                    if (t.roomName() != null && !t.roomName().isBlank()) {
                        known.add(t.roomName().trim());
                    }
                }
            }
        }
        for (LiveTrackerTask t : tasks.findBySessionIdOrderBySeqNoAsc(sessionId)) {
            String rk = resolveRoomKey(t);
            if (!"未分配机房".equals(rk)) {
                known.add(rk);
            }
        }
        return new ArrayList<>(known);
    }

    private List<LiveTrackerRoomVolunteer> applyVolunteerRoomBinding(Long sessionId,
                                                                     String volunteerQq,
                                                                     String volunteerName,
                                                                     List<String> targetRooms,
                                                                     boolean replaceExisting) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        String safeQq = truncate(strOr(volunteerQq, "").trim(), 64);
        String safeName = truncate(strOr(volunteerName, safeQq).trim(), 120);
        if (safeName.isEmpty()) safeName = safeQq;

        List<LiveTrackerRoomVolunteer> existing = roomVolunteers.findBySessionIdAndVolunteerQq(sessionId, safeQq);
        Map<String, LiveTrackerRoomVolunteer> existingByRoom = new LinkedHashMap<>();
        for (LiveTrackerRoomVolunteer v : existing) {
            existingByRoom.put(v.getRoomKey(), v);
        }

        LinkedHashSet<String> targetSet = new LinkedHashSet<>();
        for (String rawRoom : targetRooms) {
            if (rawRoom == null) continue;
            String safeRoom = truncate(rawRoom.trim(), 120);
            if (!safeRoom.isEmpty()) {
                targetSet.add(safeRoom);
            }
        }
        if (replaceExisting) {
            List<LiveTrackerRoomVolunteer> toDelete = existing.stream()
                    .filter(v -> !targetSet.contains(v.getRoomKey()))
                    .toList();
            if (!toDelete.isEmpty()) {
                roomVolunteers.deleteAll(toDelete);
            }
        }

        List<LiveTrackerRoomVolunteer> result = new ArrayList<>();
        for (String roomKey : targetSet) {
            LiveTrackerRoomVolunteer entity = existingByRoom.get(roomKey);
            if (entity == null) {
                entity = roomVolunteers.findBySessionIdAndRoomKeyAndVolunteerQq(sessionId, roomKey, safeQq).orElse(null);
            }
            if (entity != null) {
                entity.setVolunteerName(safeName);
                entity.setUpdatedAt(now);
            } else {
                entity = LiveTrackerRoomVolunteer.builder()
                        .sessionId(sessionId)
                        .roomKey(roomKey)
                        .volunteerQq(safeQq)
                        .volunteerName(safeName)
                        .createdAt(now)
                        .updatedAt(now)
                        .build();
            }
            result.add(roomVolunteers.save(entity));
        }
        return result;
    }

    private MentionTarget resolveDutyMentionsForTask(Long sessionId, LiveTrackerTask task) {
        if (task == null) return MentionTarget.EMPTY;
        String taskRoom = resolveRoomKey(task);
        if ("未分配机房".equals(taskRoom)) return MentionTarget.EMPTY;
        List<LiveTrackerRoomVolunteer> all = roomVolunteers.findBySessionIdOrderByRoomKeyAscUpdatedAtAsc(sessionId);
        List<LiveTrackerRoomVolunteer> matched = matchVolunteersForRoom(all, taskRoom);
        if (matched.isEmpty()) return MentionTarget.EMPTY;
        LinkedHashSet<String> qqs = new LinkedHashSet<>();
        LinkedHashSet<String> names = new LinkedHashSet<>();
        for (LiveTrackerRoomVolunteer v : matched) {
            if (v.getVolunteerQq() != null && !v.getVolunteerQq().isBlank()) {
                qqs.add(v.getVolunteerQq().trim());
            }
            names.add(strOr(v.getVolunteerName(), v.getVolunteerQq()));
        }
        return new MentionTarget(new ArrayList<>(qqs), new ArrayList<>(names));
    }

    private MentionTarget resolveCancelMentions(Long sessionId, LiveTrackerTask task) {
        if (task == null) return MentionTarget.EMPTY;
        if (task.getClaimedByQq() != null && !task.getClaimedByQq().isBlank()) {
            String qq = task.getClaimedByQq().trim();
            String name = strOr(task.getClaimedBy(), qq);
            return new MentionTarget(List.of(qq), List.of(name));
        }
        return resolveDutyMentionsForTask(sessionId, task);
    }

    private static List<LiveTrackerRoomVolunteer> matchVolunteersForRoom(List<LiveTrackerRoomVolunteer> all, String roomKey) {
        if (all == null || all.isEmpty() || roomKey == null || roomKey.isBlank() || "未分配机房".equals(roomKey)) {
            return List.of();
        }
        List<LiveTrackerRoomVolunteer> matched = new ArrayList<>();
        Set<String> seenQq = new HashSet<>();
        for (LiveTrackerRoomVolunteer v : all) {
            if (LiveTrackerBotService.roomKeysMatch(v.getRoomKey(), roomKey)) {
                String dedupe = strOr(v.getVolunteerQq(), String.valueOf(v.getId()));
                if (seenQq.add(dedupe)) {
                    matched.add(v);
                }
            }
        }
        return matched;
    }

    private LiveTrackerBotService.PushOutcome sendGroupReply(LiveTrackerSession session,
                                                             LiveTrackerTask task,
                                                             String eventType,
                                                             String groupId,
                                                             String message,
                                                             boolean simulated) {
        return sendGroupReply(session, task, eventType, groupId, message, simulated, List.of(), List.of());
    }

    private LiveTrackerBotService.PushOutcome sendGroupReply(LiveTrackerSession session,
                                                             LiveTrackerTask task,
                                                             String eventType,
                                                             String groupId,
                                                             String message,
                                                             boolean simulated,
                                                             List<String> mentionQqs,
                                                             List<String> mentionNames) {
        if (isEmergencyStopped(session)) {
            return null;
        }
        if (simulated) {
            return botService.pushTaskNotification(session, task, eventType, message, true, true, mentionQqs, mentionNames);
        }
        if (groupId != null && !groupId.isBlank()) {
            return botService.sendOneBotGroupMessage(session.getId(), session.getBotConfig(), task, eventType,
                    groupId, message, mentionQqs, mentionNames);
        }
        return null;
    }

    private void clearOverdueRemind(Long sid, Long taskId) {
        Set<Long> set = remindedOverdueTaskIds.get(sid);
        if (set != null && taskId != null) {
            set.remove(taskId);
        }
    }

    private static boolean isClaimedByVolunteer(LiveTrackerTask t, String senderQq, String senderName) {
        if (senderQq != null && !senderQq.isBlank() && t.getClaimedByQq() != null && !t.getClaimedByQq().isBlank()) {
            return senderQq.trim().equals(t.getClaimedByQq().trim());
        }
        return senderName != null && !senderName.isBlank()
                && senderName.trim().equals(strOr(t.getClaimedBy(), "").trim());
    }

    private static Map<String, List<LiveTrackerTask>> groupTasksByRoom(List<LiveTrackerTask> list) {
        Map<String, List<LiveTrackerTask>> map = new LinkedHashMap<>();
        for (LiveTrackerTask t : list) {
            String roomKey = resolveRoomKey(t);
            map.computeIfAbsent(roomKey, k -> new ArrayList<>()).add(t);
        }
        return map;
    }

    static String resolveRoomKey(LiveTrackerTask t) {
        if (t.getRoomName() != null && !t.getRoomName().isBlank()) {
            return t.getRoomName().trim();
        }
        String loc = strOr(t.getLocationText(), "").trim();
        if (!loc.isEmpty() && !"未分配座位".equals(loc)) {
            int hashIdx = loc.indexOf('#');
            String prefix = hashIdx > 0 ? loc.substring(0, hashIdx).trim() : loc;
            if (!prefix.isEmpty()) return prefix;
        }
        return "未分配机房";
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    @SuppressWarnings("unchecked")
    private boolean matchesSessionGroup(LiveTrackerSession s, String groupId) {
        if (groupId == null || groupId.isBlank()) return false;
        Map<String, Object> cfg = s.getBotConfig();
        if (cfg == null) return false;
        // 回放会话严格只响应测试群（test_group_id），绝不截获或回复正式志愿者群消息
        if ("replay".equals(s.getMode())) {
            String testGroup = strOr(cfg.get("test_group_id"), "").trim();
            return !testGroup.isEmpty() && groupId.equals(testGroup);
        }
        if (groupId.equals(strOr(cfg.get("default_group_id"), "").trim())) return true;
        if (groupId.equals(strOr(cfg.get("test_group_id"), "").trim())) return true;
        if (cfg.get("room_group_routes") instanceof List<?> routes) {
            for (Object item : routes) {
                if (item instanceof Map<?, ?> m && groupId.equals(strOr(m.get("group_id"), "").trim())) {
                    return true;
                }
            }
        }
        return false;
    }

    // ==================== 试发 / 回放推送 / 测试消息 ====================

    public Map<String, Object> sendTestNotification(Long sessionId, Map<String, Object> body) {
        LiveTrackerSession s = getSession(sessionId);
        boolean useTestGroup = boolVal(body.get("use_test_group"), true);
        String customMsg = strOr(body.get("message"), "").trim();
        if (customMsg.isEmpty()) {
            customMsg = "🧪【ContestHelper 志愿派发机器人就绪】\n"
                    + "会话：" + s.getTitle() + "\n"
                    + "📍 值守绑定：群内直接发房号（如「242」或「141 142」）绑定值守机房，后续该机房新任务将自动 @ 你（发「值班」查表、「解绑」退出）\n"
                    + "🎈🍭 任务推送：首 A 气球与过题棒棒糖均实时推群，回复「接 编号」或引用回复「接」认领，「已送 编号」/引用「已送」核销\n"
                    + "👍 快捷核销：送完直接发「已送」一键核销名下全部在途单（也可「退 编号」「退」「待发」）\n"
                    + "🏷️ 下方小图标：空白=待认领 · 👌=配送中 · 👍=已送达";
        }
        LiveTrackerBotService.PushOutcome outcome =
                botService.pushTaskNotification(s, null, "test", customMsg, useTestGroup, false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", outcome.ok());
        out.put("channel", outcome.channel());
        out.put("target", outcome.target());
        out.put("remote_message_id", outcome.remoteMessageId());
        out.put("error", outcome.errorMessage());
        return out;
    }

    /** 查询当前会话绑定的 OneBot 在线状态及 QQ 群列表（供前端下拉选择群聊）。 */
    public Map<String, Object> getBotStatusAndGroups(Long sessionId) {
        LiveTrackerSession s = getSession(sessionId);
        return botService.fetchOneBotStatusAndGroups(s.getBotConfig());
    }

    /** 历史时间轴回放时任务落库与按需推送测试群（绑定 bot_message_id 与机房值守 @，绝不炸正式群）。 */
    public Map<String, Object> pushReplaySample(Long sessionId, Map<String, Object> body) {
        synchronized (lockFor(sessionId)) {
            LiveTrackerSession s = getSession(sessionId);
            boolean realSend = boolVal(body.get("real_send"), true);
            String ruleType = strOr(body.get("rule_type"), "first_blood");
            boolean pushToGroup = boolVal(body.get("push_to_group"), true);
            boolean forceRepush = boolVal(body.get("force_repush"), false);
            Map<String, Object> cfg = s.getBotConfig() == null ? Map.of() : s.getBotConfig();
            boolean anyChannelOn = boolVal(cfg.get("onebot_enabled"), false) || boolVal(cfg.get("webhook_enabled"), false);
            if (realSend && pushToGroup && !anyChannelOn) {
                return Map.of(
                        "ok", false,
                        "channel", "none",
                        "target", "",
                        "error", "尚未启用 QQ 机器人或 Webhook，请先点击「配置群聊 / 机器人」开启并选择测试群"
                );
            }
            if (realSend && pushToGroup && boolVal(cfg.get("onebot_enabled"), false)
                    && strOr(cfg.get("test_group_id"), "").trim().isEmpty()) {
                return Map.of(
                        "ok", false,
                        "channel", "onebot",
                        "target", "",
                        "error", "未配置「测试发送群」，为防止演练消息误发到正式志愿者群已拦截"
                );
            }

            int requestedSeq = Math.max(1, toInt(body.get("seq_no"), 1));
            String teamName = strOr(body.get("team_name"), "测试队伍");
            String title = strOr(body.get("title"), "首 A 气球");
            String dedupeKey = strOr(body.get("dedupe_key"),
                    "replay:" + requestedSeq + ":" + ruleType + ":" + teamName).trim();

            LiveTrackerTask task;
            if (realSend) {
                // 落库演练任务并绑定 bot_message_id 供引用回复与表情表态同步
                LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
                Optional<LiveTrackerTask> existingOpt = tasks.findBySessionIdAndDedupeKey(sessionId, dedupeKey);
                if (existingOpt.isPresent()) {
                    task = existingOpt.get();
                } else {
                    int seqToUse = tasks.findBySessionIdAndSeqNo(sessionId, requestedSeq).isEmpty()
                            ? requestedSeq
                            : (tasks.findMaxSeqNoBySessionId(sessionId) + 1);
                    task = LiveTrackerTask.builder()
                            .sessionId(sessionId)
                            .seqNo(seqToUse)
                            .dedupeKey(dedupeKey)
                            .ruleId(strOr(body.get("rule_id"), "replay"))
                            .ruleType(ruleType)
                            .title(title)
                            .itemLabel(strOr(body.get("item_label"), "16寸金色字母气球"))
                            .problemId(strOr(body.get("problem_id"), null))
                            .problemLabel(strOr(body.get("problem_label"), null))
                            .problemColor(strOr(body.get("problem_color"), null))
                            .milestoneCount(toInt(body.get("milestone_count"), null))
                            .teamId(strOr(body.get("team_id"), "replay-team-" + seqToUse))
                            .teamName(teamName)
                            .teamOrg(strOr(body.get("team_org"), ""))
                            .teamGroup(strOr(body.get("team_group"), ""))
                            .teamStarred(boolVal(body.get("team_starred"), false))
                            .roomId(toLong(body.get("room_id")))
                            .roomName(strOr(body.get("room_name"), null))
                            .seatId(toLong(body.get("seat_id")))
                            .seatNo(toInt(body.get("seat_no"), null))
                            .seatX(toInt(body.get("seat_x"), null))
                            .seatY(toInt(body.get("seat_y"), null))
                            .locationText(strOr(body.get("location_text"), "未分配座位"))
                            .triggerTimeSec(toInt(body.get("trigger_time_sec"), 0))
                            .status("pending")
                            .rejudgeAnomaly(false)
                            .notified(false)
                            .createdAt(now)
                            .updatedAt(now)
                            .build();
                    task = tasks.save(task);
                    s.setDataRevision(s.getDataRevision() + 1);
                    sessions.save(s);
                }

                // 按 pushToGroup 参数决定是否推群：false 时仅落库排队，不往测试群发消息
                if (!pushToGroup) {
                    return Map.of(
                            "ok", true,
                            "channel", "queued",
                            "target", "",
                            "remote_message_id", "",
                            "task_seq_no", task.getSeqNo(),
                            "error", ""
                    );
                }
                if (isEmergencyStopped(s)) {
                    return Map.of(
                            "ok", false,
                            "channel", "stopped",
                            "target", "",
                            "remote_message_id", "",
                            "task_seq_no", task.getSeqNo(),
                            "error", "当前处于急停状态，已拦截推群"
                    );
                }
                if (Boolean.TRUE.equals(task.getNotified()) && !forceRepush) {
                    return Map.of(
                            "ok", true,
                            "channel", "already_sent",
                            "target", strOr(task.getBotGroupId(), ""),
                            "remote_message_id", strOr(task.getBotMessageId(), ""),
                            "task_seq_no", task.getSeqNo(),
                            "error", ""
                    );
                }
            } else {
                task = LiveTrackerTask.builder()
                        .sessionId(sessionId)
                        .seqNo(requestedSeq)
                        .ruleType(ruleType)
                        .title(title)
                        .itemLabel(strOr(body.get("item_label"), "16寸金色字母气球"))
                        .teamName(teamName)
                        .teamOrg(strOr(body.get("team_org"), ""))
                        .teamGroup(strOr(body.get("team_group"), ""))
                        .teamStarred(boolVal(body.get("team_starred"), false))
                        .roomName(strOr(body.get("room_name"), ""))
                        .locationText(strOr(body.get("location_text"), "未分配座位"))
                        .triggerTimeSec(toInt(body.get("trigger_time_sec"), 0))
                        .build();
            }

            MentionTarget mentions = resolveDutyMentionsForTask(sessionId, task);
            String msg = "【历史演练】" + botService.formatNewTaskMessage(task, mentions.names());
            LiveTrackerBotService.PushOutcome outcome =
                    botService.pushTaskNotification(s, task, "new_task", msg, true, !realSend,
                            mentions.qqs(), mentions.names());

            if (realSend && outcome.ok() && !"simulated".equals(outcome.channel())) {
                task.setNotified(true);
                task.setNotifiedAt(LocalDateTime.now(ZoneOffset.UTC));
                if (outcome.remoteMessageId() != null && !outcome.remoteMessageId().isBlank()) {
                    task.setBotMessageId(outcome.remoteMessageId());
                    messageEmojiState.put(emojiStateKey(sessionId, outcome.remoteMessageId()), "");
                }
                if ("onebot".equals(outcome.channel()) && outcome.target() != null && !outcome.target().isBlank()) {
                    task.setBotGroupId(outcome.target());
                }
                task.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
                tasks.save(task);
            }

            return Map.of(
                    "ok", outcome.ok(),
                    "channel", outcome.channel(),
                    "target", strOr(outcome.target(), ""),
                    "remote_message_id", strOr(outcome.remoteMessageId(), ""),
                    "task_seq_no", task.getSeqNo(),
                    "error", strOr(outcome.errorMessage(), "")
            );
        }
    }

    public Map<String, Object> retryTaskPush(Long sessionId, Long taskId, boolean useTestGroup) {
        LiveTrackerSession s = getSession(sessionId);
        LiveTrackerTask task = tasks.findById(taskId)
                .filter(t -> t.getSessionId().equals(sessionId))
                .orElseThrow(() -> ApiException.notFound("任务不存在"));
        MentionTarget mentions = resolveDutyMentionsForTask(sessionId, task);
        String msg = botService.formatNewTaskMessage(task, mentions.names());
        LiveTrackerBotService.PushOutcome outcome =
                botService.pushTaskNotification(s, task, "new_task", msg, useTestGroup, false,
                        mentions.qqs(), mentions.names());
        if (outcome.ok() && !"simulated".equals(outcome.channel())) {
            task.setNotified(true);
            task.setNotifiedAt(LocalDateTime.now(ZoneOffset.UTC));
            if (outcome.remoteMessageId() != null) {
                task.setBotMessageId(outcome.remoteMessageId());
                messageEmojiState.put(emojiStateKey(sessionId, outcome.remoteMessageId()), "");
            }
            if ("onebot".equals(outcome.channel()) && outcome.target() != null) task.setBotGroupId(outcome.target());
            tasks.save(task);
        }
        return Map.of(
                "ok", outcome.ok(),
                "channel", outcome.channel(),
                "target", strOr(outcome.target(), ""),
                "remote_message_id", strOr(outcome.remoteMessageId(), ""),
                "error", strOr(outcome.errorMessage(), "")
        );
    }

    // ==================== 导出 CSV / Excel ====================

    public byte[] exportTasksCsv(Long sessionId) {
        List<LiveTrackerTask> list = tasks.findBySessionIdOrderBySeqNoAsc(sessionId);
        StringBuilder sb = new StringBuilder();
        sb.append('\uFEFF'); // UTF-8 BOM for Excel
        sb.append("任务编号,规则类型,任务名称,物资,题号,选手/队名,学校,组别,打星,位置,触发时间,状态,认领人,送达核销人,重判异常,备注\n");
        for (LiveTrackerTask t : list) {
            sb.append(csvCell("#" + t.getSeqNo())).append(',')
              .append(csvCell(ruleTypeLabel(t.getRuleType()))).append(',')
              .append(csvCell(t.getTitle())).append(',')
              .append(csvCell(t.getItemLabel())).append(',')
              .append(csvCell(strOr(t.getProblemLabel(), ""))).append(',')
              .append(csvCell(t.getTeamName())).append(',')
              .append(csvCell(strOr(t.getTeamOrg(), ""))).append(',')
              .append(csvCell(strOr(t.getTeamGroup(), ""))).append(',')
              .append(csvCell(Boolean.TRUE.equals(t.getTeamStarred()) ? "是" : "否")).append(',')
              .append(csvCell(LiveTrackerBotService.buildLocationDisplay(t))).append(',')
              .append(csvCell(LiveTrackerBotService.formatRelTime(t.getTriggerTimeSec()))).append(',')
              .append(csvCell(statusLabel(t.getStatus()))).append(',')
              .append(csvCell(strOr(t.getClaimedBy(), ""))).append(',')
              .append(csvCell(strOr(t.getDeliveredBy(), ""))).append(',')
              .append(csvCell(Boolean.TRUE.equals(t.getRejudgeAnomaly()) ? "是" : "否")).append(',')
              .append(csvCell(strOr(t.getAnomalyReason(), strOr(t.getCancelReason(), ""))))
              .append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    public byte[] exportTasksExcel(Long sessionId) {
        List<LiveTrackerTask> list = tasks.findBySessionIdOrderBySeqNoAsc(sessionId);
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("现场派发记录");
            String[] headers = {"任务编号", "规则类型", "任务名称", "物资", "题号", "选手/队名", "学校",
                    "组别", "打星", "位置", "触发时间", "状态", "认领人", "送达核销人", "重判异常", "备注"};
            Row headerRow = sheet.createRow(0);
            CellStyle headerStyle = wb.createCellStyle();
            Font f = wb.createFont();
            f.setBold(true);
            headerStyle.setFont(f);
            for (int i = 0; i < headers.length; i++) {
                Cell c = headerRow.createCell(i);
                c.setCellValue(headers[i]);
                c.setCellStyle(headerStyle);
            }
            int rowIdx = 1;
            for (LiveTrackerTask t : list) {
                Row r = sheet.createRow(rowIdx++);
                r.createCell(0).setCellValue("#" + t.getSeqNo());
                r.createCell(1).setCellValue(ruleTypeLabel(t.getRuleType()));
                r.createCell(2).setCellValue(strOr(t.getTitle(), ""));
                r.createCell(3).setCellValue(strOr(t.getItemLabel(), ""));
                r.createCell(4).setCellValue(strOr(t.getProblemLabel(), ""));
                r.createCell(5).setCellValue(strOr(t.getTeamName(), ""));
                r.createCell(6).setCellValue(strOr(t.getTeamOrg(), ""));
                r.createCell(7).setCellValue(strOr(t.getTeamGroup(), ""));
                r.createCell(8).setCellValue(Boolean.TRUE.equals(t.getTeamStarred()) ? "是" : "否");
                r.createCell(9).setCellValue(LiveTrackerBotService.buildLocationDisplay(t));
                r.createCell(10).setCellValue(LiveTrackerBotService.formatRelTime(t.getTriggerTimeSec()));
                r.createCell(11).setCellValue(statusLabel(t.getStatus()));
                r.createCell(12).setCellValue(strOr(t.getClaimedBy(), ""));
                r.createCell(13).setCellValue(strOr(t.getDeliveredBy(), ""));
                r.createCell(14).setCellValue(Boolean.TRUE.equals(t.getRejudgeAnomaly()) ? "是" : "否");
                r.createCell(15).setCellValue(strOr(t.getAnomalyReason(), strOr(t.getCancelReason(), "")));
            }
            for (int i = 0; i < headers.length; i++) {
                sheet.autoSizeColumn(i);
            }
            wb.write(bos);
            return bos.toByteArray();
        } catch (IOException e) {
            throw ApiException.badRequest("导出 Excel 失败: " + e.getMessage());
        }
    }

    // ==================== 数据集拉取（本地比赛 / OJ 直连 / 滚榜槽位） ====================

    private LiveTrackerDataset fetchDatasetForSession(LiveTrackerSession session) throws IOException, InterruptedException {
        return fetchDatasetWithSnapshot(session).dataset();
    }

    private FetchResult fetchDatasetWithSnapshot(LiveTrackerSession session) throws IOException, InterruptedException {
        FetchResult fetched = switch (session.getSourceType()) {
            case "rollcall_slot" -> new FetchResult(buildFromRollcallSlot(session), null);
            case "contest" -> buildFromLocalContest(session);
            case "oj_direct" -> buildFromOjDirect(session);
            default -> throw ApiException.badRequest("不支持的数据源: " + session.getSourceType());
        };
        LiveTrackerDataset ds = fetched.dataset();
        List<SeatMapEntry> customSeats = readSeatMap(session.getId());
        if (!customSeats.isEmpty()) {
            ds = applyCustomSeatMapToDataset(ds, customSeats).dataset();
        }
        return new FetchResult(ds, fetched.rawSnapshot());
    }

    // ==================== 自定义座位表导入与 2D 机房自动绑定 ====================

    public record SeatMapEntry(
            String key,
            String teamName,
            String roomName,
            Integer seatNo,
            String locationText
    ) {
    }

    public record SeatMapApplyResult(
            LiveTrackerDataset dataset,
            int matchedCount,
            int totalTeams,
            List<String> linkedRooms,
            List<String> unmatchedSample
    ) {
    }

    public Map<String, Object> importSeatMapFromFile(Long sessionId, String filename, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw ApiException.badRequest("上传的座位表文件为空");
        }
        String lower = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        List<List<String>> table = (lower.endsWith(".xlsx") || lower.endsWith(".xls"))
                ? parseExcelTable(bytes)
                : parseDelimitedText(decodeCsvBytes(bytes));
        List<SeatMapEntry> entries = extractSeatEntriesFromTable(table);
        if (entries.isEmpty()) {
            throw ApiException.badRequest("未解析到有效座位记录，请确认表格包含「账号/队名」「机房」「座号」列");
        }
        return saveAndApplySeatMap(sessionId, entries);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> importSeatMapFromPayload(Long sessionId, Map<String, Object> body) {
        List<SeatMapEntry> entries = new ArrayList<>();
        if (body.get("entries") instanceof List<?> rawList && !rawList.isEmpty()) {
            for (Object item : rawList) {
                if (!(item instanceof Map<?, ?> m)) continue;
                String key = strOr(m.get("key"), strOr(m.get("team_id"), strOr(m.get("username"), ""))).trim();
                String teamName = strOr(m.get("team_name"), strOr(m.get("name"), "")).trim();
                String roomName = strOr(m.get("room_name"), strOr(m.get("room"), "")).trim();
                Integer seatNo = toInt(m.get("seat_no"), toInt(m.get("seat"), null));
                String locText = strOr(m.get("location_text"), "").trim();
                if (!key.isEmpty() || !teamName.isEmpty()) {
                    entries.add(new SeatMapEntry(key, teamName, roomName, seatNo, locText));
                }
            }
        } else if (body.get("text") instanceof String text && !text.isBlank()) {
            entries = extractSeatEntriesFromTable(parseDelimitedText(text));
        }
        if (entries.isEmpty()) {
            throw ApiException.badRequest("未解析到有效座位记录（示例：账号/队名, 机房, 座号）");
        }
        return saveAndApplySeatMap(sessionId, entries);
    }

    public Map<String, Object> clearSeatMap(Long sessionId) {
        boolean needsSync;
        synchronized (lockFor(sessionId)) {
            getSession(sessionId);
            try {
                Files.deleteIfExists(seatMapPath(sessionId));
            } catch (IOException ignored) {
            }
            // 若已有持久化数据集，重新拉取恢复原始排座；若尚无数据集（如平台比赛赛前），清空覆盖文件即恢复平台排座
            needsSync = readDataset(sessionId) != null;
        }
        if (needsSync) {
            try {
                syncSession(sessionId, true);
            } catch (Exception ignored) {
            }
        }
        synchronized (lockFor(sessionId)) {
            LiveTrackerSession s = getSession(sessionId);
            s.setDataRevision(s.getDataRevision() + 1);
            s.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
            sessions.save(s);
            return Map.of("ok", true);
        }
    }

    private Map<String, Object> saveAndApplySeatMap(Long sessionId, List<SeatMapEntry> entries) {
        synchronized (lockFor(sessionId)) {
            LiveTrackerSession s = getSession(sessionId);
            writeSeatMap(sessionId, entries);

            LiveTrackerDataset ds = readDataset(sessionId);
            boolean hadPersistedDataset = ds != null;
            if (ds == null) {
                try {
                    ds = fetchDatasetForSession(s);
                    hadPersistedDataset = true;
                } catch (Exception e) {
                    if ("contest".equals(s.getSourceType()) && s.getContestId() != null) {
                        Contest contest = contests.findById(s.getContestId()).orElse(null);
                        if (contest != null) {
                            ds = buildPlatformSeatingFallbackDataset(contest, List.of());
                        }
                    }
                    if (ds == null) {
                        throw ApiException.badRequest("当前会话暂无榜单数据，请先同步比赛后再导入座位表");
                    }
                }
            }
            SeatMapApplyResult applied = applyCustomSeatMapToDataset(ds, entries);
            if (hadPersistedDataset) {
                writeDataset(sessionId, applied.dataset());
            }

            // 同步更新已落库任务的位置与 2D 坐标
            Map<String, LiveTrackerDataset.TeamItem> teamById = new HashMap<>();
            for (LiveTrackerDataset.TeamItem t : applied.dataset().teams()) {
                teamById.put(t.id(), t);
            }
            List<LiveTrackerTask> existingTasks = tasks.findBySessionIdOrderBySeqNoAsc(sessionId);
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            for (LiveTrackerTask t : existingTasks) {
                LiveTrackerDataset.TeamItem ti = teamById.get(t.getTeamId());
                if (ti != null) {
                    t.setRoomId(ti.roomId());
                    t.setRoomName(ti.roomName());
                    t.setSeatId(ti.seatId());
                    t.setSeatNo(ti.seatNo());
                    t.setSeatX(ti.seatX());
                    t.setSeatY(ti.seatY());
                    t.setLocationText(ti.locationText());
                    t.setUpdatedAt(now);
                    tasks.save(t);
                }
            }

            s.setDataRevision(s.getDataRevision() + 1);
            s.setUpdatedAt(now);
            sessions.save(s);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("imported_rows", entries.size());
            out.put("matched_count", applied.matchedCount());
            out.put("total_teams", applied.totalTeams());
            out.put("linked_rooms", applied.linkedRooms());
            out.put("unmatched_sample", applied.unmatchedSample());
            return out;
        }
    }

    private SeatMapApplyResult applyCustomSeatMapToDataset(LiveTrackerDataset ds, List<SeatMapEntry> entries) {
        Map<String, SeatMapEntry> byExactKey = new HashMap<>();
        Map<String, SeatMapEntry> byNameNorm = new HashMap<>();
        for (SeatMapEntry e : entries) {
            if (e.key() != null && !e.key().isBlank()) {
                byExactKey.put(e.key().trim().toLowerCase(Locale.ROOT), e);
                byNameNorm.putIfAbsent(normalizeMatchKey(e.key()), e);
            }
            if (e.teamName() != null && !e.teamName().isBlank()) {
                byExactKey.putIfAbsent(e.teamName().trim().toLowerCase(Locale.ROOT), e);
                byNameNorm.putIfAbsent(normalizeMatchKey(e.teamName()), e);
            }
        }

        // 加载本地「机房管理」全部机房与座位，按机房名/编号自动匹配 2D 坐标
        List<Room> allRooms = rooms.findAll();
        Map<Long, List<Seat>> seatsByRoom = new HashMap<>();
        Map<Long, Map<Integer, Seat>> seatByNoInRoom = new HashMap<>();
        for (Room r : allRooms) {
            List<Seat> rSeats = seats.findByRoomIdOrderByYAscXAsc(r.getId());
            seatsByRoom.put(r.getId(), rSeats);
            Map<Integer, Seat> noMap = new HashMap<>();
            for (Seat st : rSeats) {
                if (st.getSeatNo() != null) noMap.put(st.getSeatNo(), st);
            }
            seatByNoInRoom.put(r.getId(), noMap);
        }

        List<LiveTrackerDataset.TeamItem> enriched = new ArrayList<>();
        Map<Long, List<LiveTrackerDataset.RoomSeatAssignItem>> assignsByRoomId = new LinkedHashMap<>();
        Map<Long, Room> linkedRoomMap = new LinkedHashMap<>();
        int matched = 0;
        int visibleTotal = 0;
        List<String> unmatchedSample = new ArrayList<>();

        for (LiveTrackerDataset.TeamItem t : ds.teams()) {
            if (!t.hidden()) visibleTotal++;
            SeatMapEntry hit = matchSeatEntry(t, byExactKey, byNameNorm);
            if (hit == null) {
                enriched.add(t);
                if (!t.hidden() && unmatchedSample.size() < 10) {
                    unmatchedSample.add(t.name() + " (" + t.id() + ")");
                }
                continue;
            }
            matched++;
            Room matchedRoom = matchLocalRoom(hit.roomName(), allRooms);
            Long roomId = matchedRoom != null ? matchedRoom.getId() : t.roomId();
            String roomName = matchedRoom != null ? matchedRoom.getName()
                    : (hit.roomName() != null && !hit.roomName().isBlank() ? hit.roomName().trim() : t.roomName());
            Integer seatNo = hit.seatNo() != null ? hit.seatNo() : t.seatNo();
            Long seatId = t.seatId();
            Integer seatX = t.seatX();
            Integer seatY = t.seatY();

            if (matchedRoom != null && seatNo != null) {
                Seat st = seatByNoInRoom.getOrDefault(matchedRoom.getId(), Map.of()).get(seatNo);
                if (st != null) {
                    seatId = st.getId();
                    seatX = st.getX();
                    seatY = st.getY();
                }
                linkedRoomMap.put(matchedRoom.getId(), matchedRoom);
            }

            String locText = hit.locationText() != null && !hit.locationText().isBlank()
                    ? hit.locationText().trim()
                    : (roomName != null && !roomName.isBlank()
                            ? (seatNo != null ? (roomName + " #" + String.format("%03d", seatNo)) : roomName)
                            : t.locationText());

            LiveTrackerDataset.TeamItem updatedTeam = new LiveTrackerDataset.TeamItem(
                    t.id(), t.name(), t.displayName(), t.org(), t.group(), t.starred(), t.hidden(),
                    roomId, roomName, seatId, seatNo, seatX, seatY, locText
            );
            enriched.add(updatedTeam);

            if (matchedRoom != null && seatId != null) {
                assignsByRoomId.computeIfAbsent(matchedRoom.getId(), k -> new ArrayList<>())
                        .add(new LiveTrackerDataset.RoomSeatAssignItem(seatId, t.id(), t.name(), locText));
            }
        }

        List<LiveTrackerDataset.RoomLayoutItem> roomLayouts = new ArrayList<>();
        if (!linkedRoomMap.isEmpty()) {
            for (Room r : linkedRoomMap.values()) {
                List<LiveTrackerDataset.RoomSeatItem> seatItems = new ArrayList<>();
                for (Seat st : seatsByRoom.getOrDefault(r.getId(), List.of())) {
                    seatItems.add(new LiveTrackerDataset.RoomSeatItem(st.getId(), st.getX(), st.getY(), st.getSeatNo(), st.isDisabled(), st.getDisabledReason()));
                }
                roomLayouts.add(new LiveTrackerDataset.RoomLayoutItem(
                        r.getId(), r.getName(), seatItems, assignsByRoomId.getOrDefault(r.getId(), List.of())));
            }
        } else if (ds.rooms() != null) {
            roomLayouts = ds.rooms();
        }

        LiveTrackerDataset updatedDs = new LiveTrackerDataset(
                ds.contestName(), ds.sourceType(), ds.durationSec(), ds.penaltyTime(),
                ds.startedAt(), ds.frozen(), ds.contestTimeSec(), ds.syncedAt(),
                ds.problems(), enriched, ds.submissions(), roomLayouts
        );
        List<String> linkedNames = linkedRoomMap.values().stream().map(Room::getName).toList();
        return new SeatMapApplyResult(updatedDs, matched, visibleTotal, linkedNames, unmatchedSample);
    }

    private static SeatMapEntry matchSeatEntry(LiveTrackerDataset.TeamItem t,
                                               Map<String, SeatMapEntry> byExact,
                                               Map<String, SeatMapEntry> byNorm) {
        List<String> exactCandidates = List.of(
                t.id() == null ? "" : t.id().trim().toLowerCase(Locale.ROOT),
                t.displayName() == null ? "" : t.displayName().trim().toLowerCase(Locale.ROOT),
                t.name() == null ? "" : t.name().trim().toLowerCase(Locale.ROOT)
        );
        for (String c : exactCandidates) {
            if (!c.isEmpty() && byExact.containsKey(c)) return byExact.get(c);
        }
        // 兼容「学校-姓名」vs 纯「姓名」匹配
        String[] normCandidates = new String[] {
                normalizeMatchKey(t.name()),
                normalizeMatchKey(t.displayName()),
                stripSchoolPrefix(t.name())
        };
        for (String c : normCandidates) {
            if (c != null && !c.isEmpty() && byNorm.containsKey(c)) return byNorm.get(c);
        }
        return null;
    }

    private static String normalizeMatchKey(String s) {
        if (s == null) return "";
        return s.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s\\-_—·()（）]+", "");
    }

    private static String stripSchoolPrefix(String name) {
        if (name == null) return "";
        int idx = Math.max(name.lastIndexOf('-'), name.lastIndexOf('—'));
        if (idx >= 0 && idx + 1 < name.length()) {
            return normalizeMatchKey(name.substring(idx + 1));
        }
        return "";
    }

    private static Room matchLocalRoom(String roomName, List<Room> allRooms) {
        if (roomName == null || roomName.isBlank() || allRooms == null || allRooms.isEmpty()) return null;
        String target = roomName.trim();
        for (Room r : allRooms) {
            if (r.getName().equalsIgnoreCase(target)) return r;
        }
        // 提取 3 位教室号（如 141 / 242 / 258 / 358 / 149）匹配本地机房名
        Matcher m = Pattern.compile("(\\d{3})").matcher(target);
        String digits = m.find() ? m.group(1) : "";
        for (Room r : allRooms) {
            if (r.getName().contains(target) || target.contains(r.getName())) return r;
            if (!digits.isEmpty() && r.getName().contains(digits)) return r;
        }
        return null;
    }

    private static String decodeCsvBytes(byte[] bytes) {
        String utf8 = new String(bytes, StandardCharsets.UTF_8);
        if (utf8.startsWith("\uFEFF")) utf8 = utf8.substring(1);
        if (!utf8.contains("\uFFFD")) return utf8;
        return new String(bytes, java.nio.charset.Charset.forName("GB18030"));
    }

    private static List<List<String>> parseDelimitedText(String text) {
        List<List<String>> rows = new ArrayList<>();
        if (text == null) return rows;
        String[] lines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n");
        for (String line : lines) {
            if (line.isBlank()) continue;
            char delim = line.contains("\t") ? '\t' : ',';
            rows.add(splitCsvLine(line, delim));
        }
        return rows;
    }

    private static List<String> splitCsvLine(String line, char delim) {
        List<String> cols = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '"') {
                if (inQuotes && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    cur.append('"');
                    i++;
                } else {
                    inQuotes = !inQuotes;
                }
            } else if (ch == delim && !inQuotes) {
                cols.add(cur.toString().trim());
                cur.setLength(0);
            } else {
                cur.append(ch);
            }
        }
        cols.add(cur.toString().trim());
        return cols;
    }

    private static List<List<String>> parseExcelTable(byte[] bytes) {
        List<List<String>> rows = new ArrayList<>();
        DataFormatter fmt = new DataFormatter();
        try (Workbook wb = WorkbookFactory.create(new java.io.ByteArrayInputStream(bytes))) {
            Sheet sheet = wb.getSheetAt(0);
            for (Row row : sheet) {
                List<String> cols = new ArrayList<>();
                short last = row.getLastCellNum();
                boolean any = false;
                for (int c = 0; c < last; c++) {
                    Cell cell = row.getCell(c);
                    String v = cell == null ? "" : fmt.formatCellValue(cell).trim();
                    if (!v.isEmpty()) any = true;
                    cols.add(v);
                }
                if (any) rows.add(cols);
            }
        } catch (Exception e) {
            throw ApiException.badRequest("解析 Excel 座位表失败: " + e.getMessage());
        }
        return rows;
    }

    private static List<SeatMapEntry> extractSeatEntriesFromTable(List<List<String>> table) {
        if (table == null || table.isEmpty()) return List.of();
        int keyCol = -1, nameCol = -1, roomCol = -1, seatCol = -1, locCol = -1;
        int startRow = 0;
        List<String> first = table.get(0);
        for (int i = 0; i < first.size(); i++) {
            String h = first.get(i).trim().toLowerCase(Locale.ROOT);
            if (h.contains("账号") || h.contains("帐号") || h.equals("username") || h.equals("team_id") || h.equals("id") || h.contains("登录名")) {
                if (keyCol < 0) keyCol = i;
            } else if (h.contains("队名") || h.contains("姓名") || h.contains("选手") || h.equals("name") || h.equals("team")) {
                if (nameCol < 0) nameCol = i;
            } else if (h.contains("机房") || h.contains("考场") || h.contains("教室") || h.contains("房间") || h.equals("room")) {
                if (roomCol < 0) roomCol = i;
            } else if (h.contains("座号") || h.contains("座位") || h.contains("机位") || h.equals("seat") || h.equals("seat_no")) {
                if (seatCol < 0) seatCol = i;
            } else if (h.contains("位置") || h.equals("location")) {
                if (locCol < 0) locCol = i;
            }
        }
        boolean hasHeader = (keyCol >= 0 || nameCol >= 0 || roomCol >= 0 || seatCol >= 0 || locCol >= 0);
        if (hasHeader) {
            startRow = 1;
        } else {
            // 无表头默认按 3 列或 4 列顺序：[账号/队名, 机房, 座号] 或 [账号, 队名, 机房, 座号]
            if (first.size() >= 4 && toInt(first.get(3).replaceAll("\\D+", ""), null) != null) {
                keyCol = 0; nameCol = 1; roomCol = 2; seatCol = 3;
            } else if (first.size() >= 3) {
                keyCol = 0; roomCol = 1; seatCol = 2;
            } else if (first.size() == 2) {
                keyCol = 0; locCol = 1;
            }
        }

        List<SeatMapEntry> out = new ArrayList<>();
        for (int r = startRow; r < table.size(); r++) {
            List<String> row = table.get(r);
            String key = cellAt(row, keyCol);
            String name = cellAt(row, nameCol);
            String room = cellAt(row, roomCol);
            String seatRaw = cellAt(row, seatCol);
            String loc = cellAt(row, locCol);
            if (key.isEmpty() && name.isEmpty()) continue;
            Integer seatNo = parseSeatNumber(seatRaw);
            // 若未拆出机房与座号但有合并位置如 "141 #012" 或 "141-12"
            if (room.isEmpty() && seatNo == null && !loc.isEmpty()) {
                ExtractedLocation ex = extractFallbackLocation(loc, "", "", "(\\d{3})[-#_\\s]+(\\d{1,3})");
                if (ex.roomName() != null) room = ex.roomName();
                if (ex.seatNo() != null) seatNo = ex.seatNo();
            }
            if (room.isEmpty() && seatNo == null && loc.isEmpty()) continue;
            out.add(new SeatMapEntry(key, name, room, seatNo, loc));
        }
        return out;
    }

    private static String cellAt(List<String> row, int idx) {
        return (idx >= 0 && idx < row.size()) ? row.get(idx).trim() : "";
    }

    private static Integer parseSeatNumber(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String digits = raw.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) return null;
        try {
            int n = Integer.parseInt(digits);
            return n > 0 ? n : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Path seatMapPath(Long sessionId) {
        return Paths.get(props.getDataDir(), "live-tracker", "session-" + sessionId, "seat-map.json");
    }

    private List<SeatMapEntry> readSeatMap(Long sessionId) {
        Path p = seatMapPath(sessionId);
        if (!Files.isRegularFile(p)) return List.of();
        try {
            return mapper.readValue(Files.readString(p, StandardCharsets.UTF_8),
                    new com.fasterxml.jackson.core.type.TypeReference<List<SeatMapEntry>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private void writeSeatMap(Long sessionId, List<SeatMapEntry> entries) {
        Path p = seatMapPath(sessionId);
        try {
            Files.createDirectories(p.getParent());
            Path tmp = p.resolveSibling("seat-map.json.tmp");
            Files.writeString(tmp, mapper.writeValueAsString(entries), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw ApiException.badRequest("保存座位表失败: " + e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private LiveTrackerDataset buildFromRollcallSlot(LiveTrackerSession session) {
        if (session.getRollcallSlot() == null) {
            throw ApiException.badRequest("未指定滚榜槽位");
        }
        RollcallSlotService.SlotContent content = rollcallSlotService.readSlot(session.getRollcallSlot());
        Map<String, Object> data = content.data() == null ? Map.of() : content.data();
        Map<String, Object> meta = asMap(data.get("meta"));

        // 尝试从 raw-feed.ndjson 补充 DOMjudge 原生 location / display_name，并提取全场完整提交（含封榜前+封榜后）
        Map<String, String> rawLocationByTeamId = new HashMap<>();
        Map<String, String> rawDisplayNameByTeamId = new HashMap<>();
        Map<String, String> rawProbIdToLabel = new HashMap<>();
        Map<String, Boolean> jtSolved = new HashMap<>();
        Map<String, Boolean> jtPenalty = new HashMap<>();
        List<Map<String, Object>> rawFeedSubs = new ArrayList<>();
        List<Map<String, Object>> rawFeedJudgements = new ArrayList<>();

        Path rawFeedPath = Paths.get(props.getDataDir(), "rollcall-slots",
                "slot-" + session.getRollcallSlot(), "raw-feed.ndjson");
        if (Files.isRegularFile(rawFeedPath)) {
            try {
                for (String line : Files.readAllLines(rawFeedPath, StandardCharsets.UTF_8)) {
                    if (line.isBlank()) continue;
                    Map<String, Object> ev = mapper.readValue(line, Map.class);
                    String evType = strOr(ev.get("type"), "");
                    if (!(ev.get("data") instanceof Map<?, ?> rawData)) continue;
                    Map<String, Object> dm = (Map<String, Object>) rawData;
                    switch (evType) {
                        case "teams" -> {
                            String tid = strOr(dm.get("id"), "");
                            String loc = strOr(dm.get("location"), "").trim();
                            String disp = strOr(dm.get("display_name"), "").trim();
                            if (!tid.isEmpty()) {
                                if (!loc.isEmpty()) rawLocationByTeamId.put(tid, loc);
                                if (!disp.isEmpty()) rawDisplayNameByTeamId.put(tid, disp);
                            }
                        }
                        case "problems" -> {
                            String pid = strOr(dm.get("id"), "");
                            String lbl = strOr(dm.get("label"), pid);
                            if (!pid.isEmpty()) rawProbIdToLabel.put(pid, lbl);
                        }
                        case "judgement-types" -> {
                            String jtid = strOr(dm.get("id"), "").toUpperCase(Locale.ROOT);
                            if (!jtid.isEmpty()) {
                                jtSolved.put(jtid, boolVal(dm.get("solved"), "AC".equals(jtid)));
                                jtPenalty.put(jtid, boolVal(dm.get("penalty"), !"AC".equals(jtid) && !"CE".equals(jtid)));
                            }
                        }
                        case "submissions" -> rawFeedSubs.add(dm);
                        case "judgements" -> rawFeedJudgements.add(dm);
                        default -> {
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("读取槽位 raw-feed.ndjson 失败（将回退 snapshot.json）: {}", e.getMessage());
            }
        }

        String locationRegex = session.getBotConfig() == null ? "" : strOr(session.getBotConfig().get("location_regex"), "");

        List<LiveTrackerDataset.ProblemItem> problems = new ArrayList<>();
        Set<String> validProblemIds = new HashSet<>();
        for (Object item : asList(data.get("problems"))) {
            Map<String, Object> pm = asMap(item);
            String pid = strOr(pm.get("id"), "");
            validProblemIds.add(pid);
            problems.add(new LiveTrackerDataset.ProblemItem(
                    pid,
                    strOr(pm.get("label"), pid),
                    strOr(pm.get("name"), ""),
                    strOr(pm.get("color"), "#64748b")
            ));
        }

        List<LiveTrackerDataset.TeamItem> teams = new ArrayList<>();
        for (Object item : asList(data.get("teams"))) {
            Map<String, Object> tm = asMap(item);
            String tid = strOr(tm.get("id"), "");
            String name = strOr(tm.get("name"), "Team " + tid);
            String displayName = rawDisplayNameByTeamId.getOrDefault(tid, name);
            String rawLoc = rawLocationByTeamId.getOrDefault(tid, strOr(tm.get("location"), ""));
            ExtractedLocation extracted = extractFallbackLocation(rawLoc, displayName, name, locationRegex);
            teams.add(new LiveTrackerDataset.TeamItem(
                    tid,
                    name,
                    displayName,
                    strOr(tm.get("org"), ""),
                    strOr(tm.get("group"), ""),
                    boolVal(tm.get("starred"), false),
                    boolVal(tm.get("hidden"), false),
                    null,
                    extracted.roomName(),
                    null,
                    extracted.seatNo(),
                    null,
                    null,
                    extracted.locationText()
            ));
        }

        List<LiveTrackerDataset.SubmissionItem> subs = new ArrayList<>();
        if (!rawFeedSubs.isEmpty()) {
            // 优先使用 raw-feed.ndjson 全量提交（覆盖封榜前 + 封榜后完整时间轴）
            Map<String, Map<String, Object>> validJudgements = new HashMap<>();
            for (Map<String, Object> j : rawFeedJudgements) {
                if (Boolean.FALSE.equals(j.get("valid")) || "false".equalsIgnoreCase(strOr(j.get("valid"), ""))) {
                    continue;
                }
                String sid = strOr(j.get("submission_id"), "");
                if (sid.isEmpty()) continue;
                Map<String, Object> prev = validJudgements.get(sid);
                if (prev == null || isNewerJudgement(j, prev)) {
                    validJudgements.put(sid, j);
                }
            }
            for (Map<String, Object> rs : rawFeedSubs) {
                String sid = strOr(rs.get("id"), "");
                String tid = strOr(rs.get("team_id"), "");
                String rawPid = strOr(rs.get("problem_id"), "");
                String mappedPid = validProblemIds.contains(rawPid)
                        ? rawPid
                        : rawProbIdToLabel.getOrDefault(rawPid, rawPid);
                int timeSec = parseReltimeToSec(strOr(rs.get("contest_time"), "0:00:00"));
                Map<String, Object> j = validJudgements.get(sid);
                String verdict = j == null ? "" : strOr(j.get("judgement_type_id"), "").toUpperCase(Locale.ROOT);
                boolean solved = jtSolved.getOrDefault(verdict, "AC".equals(verdict));
                boolean penalty = jtPenalty.getOrDefault(verdict, !verdict.isEmpty() && !solved && !"CE".equals(verdict));
                subs.add(new LiveTrackerDataset.SubmissionItem(sid, tid, mappedPid, timeSec, verdict, solved, penalty));
            }
        } else {
            // 无 raw-feed.ndjson（如纯 .rboard.json 导入）时：合并 frozen（封榜前汇总）与 submissions（封榜后明细）
            if (data.get("frozen") instanceof Map<?, ?> frozenMap) {
                int synId = 1;
                for (Map.Entry<?, ?> teamEntry : frozenMap.entrySet()) {
                    String tid = strOr(teamEntry.getKey(), "");
                    if (!(teamEntry.getValue() instanceof Map<?, ?> probMap)) continue;
                    for (Map.Entry<?, ?> probEntry : probMap.entrySet()) {
                        String pid = strOr(probEntry.getKey(), "");
                        Map<String, Object> cell = asMap(probEntry.getValue());
                        int attempts = toInt(cell.get("attempts"), 0);
                        boolean solved = boolVal(cell.get("solved"), false);
                        Integer solveSec = toInt(cell.get("solveSec"), toInt(cell.get("solve_sec"), null));
                        int baseWrongSec = solveSec != null ? Math.max(0, solveSec - attempts) : 60;
                        for (int k = 0; k < attempts; k++) {
                            subs.add(new LiveTrackerDataset.SubmissionItem(
                                    "frozen-wa-" + (synId++), tid, pid, Math.max(0, baseWrongSec + k), "WA", false, true));
                        }
                        if (solved) {
                            subs.add(new LiveTrackerDataset.SubmissionItem(
                                    "frozen-ac-" + (synId++), tid, pid, solveSec == null ? 60 : solveSec, "AC", true, false));
                        }
                    }
                }
            }
            for (Object item : asList(data.get("submissions"))) {
                Map<String, Object> sm = asMap(item);
                String verdict = strOr(sm.get("verdict"), "").toUpperCase(Locale.ROOT);
                boolean solved = "AC".equals(verdict);
                boolean penalty = boolVal(sm.get("penalty"), !solved && !"CE".equals(verdict) && !verdict.isEmpty());
                subs.add(new LiveTrackerDataset.SubmissionItem(
                        strOr(sm.get("id"), ""),
                        strOr(sm.get("teamId"), strOr(sm.get("team_id"), "")),
                        strOr(sm.get("problemId"), strOr(sm.get("problem_id"), "")),
                        toInt(sm.get("timeSec"), toInt(sm.get("time_sec"), 0)),
                        verdict,
                        solved,
                        penalty
                ));
            }
        }
        subs.sort(LiveTrackerRuleEngine::compareSub);

        int durationSec = toInt(meta.get("durationSec"), toInt(meta.get("duration_sec"), 14400));
        int penaltyTime = toInt(meta.get("penaltyTime"), toInt(meta.get("penalty_time"), 20));
        String contestName = strOr(meta.get("title"), strOr(content.meta().contestName(), session.getTitle()));

        return new LiveTrackerDataset(
                contestName,
                "rollcall_slot",
                durationSec,
                penaltyTime,
                strOr(meta.get("startedAt"), null),
                false,
                durationSec,
                OffsetDateTime.now(ZoneOffset.UTC).format(TS),
                problems,
                teams,
                subs,
                List.of()
        );
    }

    private FetchResult buildFromLocalContest(LiveTrackerSession session) throws IOException, InterruptedException {
        Contest contest = contests.findById(session.getContestId())
                .orElseThrow(() -> ApiException.badRequest("关联的平台比赛不存在"));
        if (PlatformRollcallService.isArchivedStatus(contest.getStatus())) {
            throw ApiException.badRequest("比赛已归档或正在归档，停止实时拉取远端 OJ");
        }
        if (contest.getOjConfigId() == null || contest.getOjContestId() == null || contest.getOjContestId().isBlank()) {
            throw ApiException.badRequest("该平台比赛尚未绑定 DOMjudge 比赛 ID");
        }
        OjConfig oj = ojConfigs.findById(contest.getOjConfigId())
                .orElseThrow(() -> ApiException.badRequest("OJ 配置不存在"));

        FetchResult baseRes = fetchFromDomjudge(oj, contest.getOjContestId(), "contest", session.getBotConfig(), session.getId());
        LiveTrackerDataset base = baseRes.dataset();

        // 构建本地账号 + 排座 + 报名数据 + 2D 机房布局映射
        List<ContestAccount> accList = contestAccounts.findByContestIdAndAccountType(contest.getId(), "contest");
        if (accList.isEmpty()) {
            accList = contestAccounts.findByContestId(contest.getId());
        }
        Map<Long, Registration> regById = new HashMap<>();
        if (contest.getFormId() != null) {
            for (Registration r : registrations.findByFormIdOrderByIdAsc(contest.getFormId())) {
                regById.put(r.getId(), r);
            }
        }
        Set<String> starredGroups = new HashSet<>();
        if (contest.getFormId() != null) {
            RegistrationForm form = registrationForms.findById(contest.getFormId()).orElse(null);
            if (form != null && form.getStarredGroups() != null) {
                for (Object g : form.getStarredGroups()) {
                    if (g != null && !String.valueOf(g).isBlank()) starredGroups.add(String.valueOf(g).trim());
                }
            }
        }

        Map<Long, SeatAssignment> assignById = new HashMap<>();
        Map<Long, SeatAssignment> assignByRegId = new HashMap<>();
        Map<Long, SeatAssignment> assignBySeatId = new HashMap<>();
        for (SeatAssignment sa : seatAssignments.findByContestId(contest.getId())) {
            assignById.put(sa.getId(), sa);
            if (sa.getRegistrationId() != null) assignByRegId.put(sa.getRegistrationId(), sa);
            if (sa.getSeatId() != null) assignBySeatId.put(sa.getSeatId(), sa);
        }

        List<ContestRoom> cRooms = contestRooms.findByContestId(contest.getId());
        Map<Long, Room> roomById = new HashMap<>();
        Map<Long, Seat> seatById = new HashMap<>();
        Map<Long, List<Seat>> seatsByRoomId = new LinkedHashMap<>();
        for (ContestRoom cr : cRooms) {
            Room room = rooms.findById(cr.getRoomId()).orElse(null);
            if (room == null) continue;
            roomById.put(room.getId(), room);
            List<Seat> rSeats = seats.findByRoomIdOrderByYAscXAsc(room.getId());
            seatsByRoomId.put(room.getId(), rSeats);
            for (Seat st : rSeats) seatById.put(st.getId(), st);
        }
        // 兜底补充可能未在 contestRooms 里但已分配的座位
        for (SeatAssignment sa : assignById.values()) {
            if (sa.getSeatId() != null && !seatById.containsKey(sa.getSeatId())) {
                seats.findById(sa.getSeatId()).ifPresent(st -> {
                    seatById.put(st.getId(), st);
                    rooms.findById(st.getRoomId()).ifPresent(r -> {
                        roomById.put(r.getId(), r);
                        seatsByRoomId.computeIfAbsent(r.getId(), k -> seats.findByRoomIdOrderByYAscXAsc(k));
                    });
                });
            }
        }

        Map<String, ContestAccount> accByKey = new HashMap<>();
        for (ContestAccount acc : accList) {
            if (acc.getUsername() != null && !acc.getUsername().isBlank()) {
                accByKey.put(acc.getUsername().trim(), acc);
            }
            if (acc.getDisplayName() != null && !acc.getDisplayName().isBlank()) {
                accByKey.putIfAbsent(acc.getDisplayName().trim(), acc);
            }
        }

        List<LiveTrackerDataset.TeamItem> enrichedTeams = new ArrayList<>();
        Map<Long, LiveTrackerDataset.TeamItem> teamBySeatId = new HashMap<>();
        for (LiveTrackerDataset.TeamItem t : base.teams()) {
            ContestAccount acc = accByKey.get(t.id());
            if (acc == null && t.displayName() != null) acc = accByKey.get(t.displayName().trim());
            if (acc == null && t.name() != null) acc = accByKey.get(t.name().trim());

            Long roomId = t.roomId();
            String roomName = t.roomName();
            Long seatId = t.seatId();
            Integer seatNo = t.seatNo();
            Integer seatX = t.seatX();
            Integer seatY = t.seatY();
            String locText = t.locationText();
            String group = t.group();
            boolean starred = t.starred();

            if (acc != null) {
                SeatAssignment sa = acc.getSeatAssignmentId() != null
                        ? assignById.get(acc.getSeatAssignmentId())
                        : (acc.getRegistrationId() != null ? assignByRegId.get(acc.getRegistrationId()) : null);
                if (sa != null && sa.getSeatId() != null) {
                    Seat st = seatById.get(sa.getSeatId());
                    if (st != null) {
                        Room r = roomById.get(st.getRoomId());
                        roomId = st.getRoomId();
                        roomName = r != null ? r.getName() : ("机房#" + st.getRoomId());
                        seatId = st.getId();
                        seatNo = st.getSeatNo();
                        seatX = st.getX();
                        seatY = st.getY();
                        locText = seatNo != null
                                ? (roomName + " #" + String.format("%03d", seatNo))
                                : (roomName + " (" + st.getX() + "," + st.getY() + ")");
                    }
                }
                if (acc.getRegistrationId() != null) {
                    Registration reg = regById.get(acc.getRegistrationId());
                    if (reg != null && reg.getSource() != null && (group == null || group.isBlank())) {
                        group = reg.getSource();
                    }
                }
            }
            if (group != null && starredGroups.contains(group.trim())) {
                starred = true;
            }

            LiveTrackerDataset.TeamItem enriched = new LiveTrackerDataset.TeamItem(
                    t.id(), t.name(), t.displayName(), t.org(), group, starred, t.hidden(),
                    roomId, roomName, seatId, seatNo, seatX, seatY, locText
            );
            enrichedTeams.add(enriched);
            if (seatId != null) {
                teamBySeatId.put(seatId, enriched);
            }
        }

        // 组装 2D 机房布局数据供前端高亮待配送座位
        List<LiveTrackerDataset.RoomLayoutItem> roomLayouts = new ArrayList<>();
        for (Map.Entry<Long, List<Seat>> e : seatsByRoomId.entrySet()) {
            Room room = roomById.get(e.getKey());
            if (room == null) continue;
            List<LiveTrackerDataset.RoomSeatItem> seatItems = new ArrayList<>();
            List<LiveTrackerDataset.RoomSeatAssignItem> assignItems = new ArrayList<>();
            for (Seat st : e.getValue()) {
                seatItems.add(new LiveTrackerDataset.RoomSeatItem(st.getId(), st.getX(), st.getY(), st.getSeatNo(), st.isDisabled(), st.getDisabledReason()));
                LiveTrackerDataset.TeamItem occupying = teamBySeatId.get(st.getId());
                if (occupying != null) {
                    assignItems.add(new LiveTrackerDataset.RoomSeatAssignItem(
                            st.getId(), occupying.id(), occupying.name(), occupying.locationText()));
                }
            }
            roomLayouts.add(new LiveTrackerDataset.RoomLayoutItem(room.getId(), room.getName(), seatItems, assignItems));
        }

        LiveTrackerDataset enrichedDs = new LiveTrackerDataset(
                contest.getName(),
                "contest",
                base.durationSec(),
                base.penaltyTime(),
                base.startedAt(),
                base.frozen(),
                base.contestTimeSec(),
                base.syncedAt(),
                base.problems(),
                enrichedTeams,
                base.submissions(),
                roomLayouts
        );
        return new FetchResult(enrichedDs, baseRes.rawSnapshot());
    }

    /** 汇总平台比赛数据库中的机房与排座覆盖统计（不依赖 OJ 连接）。 */
    private Map<String, Object> buildPlatformSeatSummary(Contest contest) {
        List<SeatAssignment> assigns = seatAssignments.findByContestId(contest.getId());
        long assignedCount = assigns.stream().filter(a -> a.getSeatId() != null).count();
        long regCount = contest.getFormId() != null ? registrations.countByFormId(contest.getFormId()) : 0L;
        long totalParticipants = regCount;
        if (totalParticipants == 0L) {
            List<ContestAccount> accList = contestAccounts.findByContestIdAndAccountType(contest.getId(), "contest");
            totalParticipants = Math.max(assignedCount, accList.size());
        } else if (assignedCount > totalParticipants) {
            totalParticipants = assignedCount;
        }

        LinkedHashMap<Long, Room> roomMap = new LinkedHashMap<>();
        for (ContestRoom cr : contestRooms.findByContestId(contest.getId())) {
            if (cr.getRoomId() != null) {
                rooms.findById(cr.getRoomId()).ifPresent(r -> roomMap.put(r.getId(), r));
            }
        }
        for (SeatAssignment sa : assigns) {
            if (sa.getSeatId() == null) continue;
            seats.findById(sa.getSeatId()).ifPresent(st -> {
                if (st.getRoomId() != null && !roomMap.containsKey(st.getRoomId())) {
                    rooms.findById(st.getRoomId()).ifPresent(r -> roomMap.put(r.getId(), r));
                }
            });
        }
        List<String> roomNames = roomMap.values().stream()
                .map(Room::getName)
                .filter(n -> n != null && !n.isBlank())
                .toList();

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("contest_id", contest.getId());
        summary.put("contest_name", contest.getName());
        summary.put("total_participants", totalParticipants);
        summary.put("assigned_count", assignedCount);
        summary.put("room_count", roomNames.size());
        summary.put("room_names", roomNames);
        return summary;
    }

    /**
     * 基于平台数据库构造「平台比赛」兜底数据集（用于尚未从 OJ 拉通时即刻展示机房 2D 座位图与志愿者已知机房）。
     */
    private LiveTrackerDataset buildPlatformSeatingFallbackDataset(Contest contest, List<SeatMapEntry> customSeatMap) {
        List<ContestAccount> accList = contestAccounts.findByContestIdAndAccountType(contest.getId(), "contest");
        if (accList.isEmpty()) {
            accList = contestAccounts.findByContestId(contest.getId());
        }
        RegistrationForm form = contest.getFormId() != null
                ? registrationForms.findById(contest.getFormId()).orElse(null)
                : null;
        Map<String, Object> sourceGroups = (form != null && form.getSourceGroups() != null)
                ? form.getSourceGroups() : Map.of();
        Set<String> starredGroups = new HashSet<>();
        if (form != null && form.getStarredGroups() != null) {
            for (Object g : form.getStarredGroups()) {
                if (g != null && !String.valueOf(g).isBlank()) starredGroups.add(String.valueOf(g).trim());
            }
        }

        List<Registration> allRegs = contest.getFormId() != null
                ? registrations.findByFormIdOrderByIdAsc(contest.getFormId())
                : List.of();
        Map<Long, Registration> regById = new HashMap<>();
        for (Registration r : allRegs) {
            regById.put(r.getId(), r);
        }

        Map<Long, SeatAssignment> assignById = new HashMap<>();
        Map<Long, SeatAssignment> assignByRegId = new HashMap<>();
        for (SeatAssignment sa : seatAssignments.findByContestId(contest.getId())) {
            assignById.put(sa.getId(), sa);
            if (sa.getRegistrationId() != null) assignByRegId.put(sa.getRegistrationId(), sa);
        }

        Map<Long, Room> roomById = new LinkedHashMap<>();
        Map<Long, Seat> seatById = new HashMap<>();
        Map<Long, List<Seat>> seatsByRoomId = new LinkedHashMap<>();
        for (ContestRoom cr : contestRooms.findByContestId(contest.getId())) {
            Room room = rooms.findById(cr.getRoomId()).orElse(null);
            if (room == null) continue;
            roomById.put(room.getId(), room);
            List<Seat> rSeats = seats.findByRoomIdOrderByYAscXAsc(room.getId());
            seatsByRoomId.put(room.getId(), rSeats);
            for (Seat st : rSeats) seatById.put(st.getId(), st);
        }
        for (SeatAssignment sa : assignById.values()) {
            if (sa.getSeatId() != null && !seatById.containsKey(sa.getSeatId())) {
                seats.findById(sa.getSeatId()).ifPresent(st -> {
                    seatById.put(st.getId(), st);
                    rooms.findById(st.getRoomId()).ifPresent(r -> {
                        roomById.put(r.getId(), r);
                        seatsByRoomId.computeIfAbsent(r.getId(), k -> seats.findByRoomIdOrderByYAscXAsc(k));
                    });
                });
            }
        }

        List<LiveTrackerDataset.TeamItem> teams = new ArrayList<>();
        Map<Long, LiveTrackerDataset.TeamItem> teamBySeatId = new HashMap<>();
        Set<Long> coveredRegIds = new HashSet<>();

        for (ContestAccount acc : accList) {
            Registration reg = acc.getRegistrationId() != null ? regById.get(acc.getRegistrationId()) : null;
            if (acc.getRegistrationId() != null) {
                coveredRegIds.add(acc.getRegistrationId());
            }
            SeatAssignment sa = acc.getSeatAssignmentId() != null
                    ? assignById.get(acc.getSeatAssignmentId())
                    : (acc.getRegistrationId() != null ? assignByRegId.get(acc.getRegistrationId()) : null);
            String tid = acc.getUsername() != null && !acc.getUsername().isBlank()
                    ? acc.getUsername().trim()
                    : ("acc-" + acc.getId());
            String displayName = acc.getDisplayName() != null && !acc.getDisplayName().isBlank()
                    ? acc.getDisplayName().trim()
                    : (reg != null ? extractRegistrationDisplayName(reg, form, tid) : tid);
            String org = reg != null ? extractRegistrationOrg(reg, form) : "";
            String group = resolveGroupFromRegistration(reg, sourceGroups);
            boolean starred = !group.isEmpty() && starredGroups.contains(group.trim());

            LiveTrackerDataset.TeamItem item = buildTeamItemWithSeat(
                    tid, displayName, displayName, org, group, starred, sa, seatById, roomById);
            teams.add(item);
            if (item.seatId() != null) {
                teamBySeatId.put(item.seatId(), item);
            }
        }

        // 尚未生成账号的报名记录（含已排座选手）同样纳入兜底团队与 2D 座位图
        for (Registration reg : allRegs) {
            if (coveredRegIds.contains(reg.getId())) continue;
            SeatAssignment sa = assignByRegId.get(reg.getId());
            String tid = "reg-" + reg.getId();
            String displayName = extractRegistrationDisplayName(reg, form, "选手 #" + reg.getId());
            String org = extractRegistrationOrg(reg, form);
            String group = resolveGroupFromRegistration(reg, sourceGroups);
            boolean starred = !group.isEmpty() && starredGroups.contains(group.trim());

            LiveTrackerDataset.TeamItem item = buildTeamItemWithSeat(
                    tid, displayName, displayName, org, group, starred, sa, seatById, roomById);
            teams.add(item);
            if (item.seatId() != null) {
                teamBySeatId.put(item.seatId(), item);
            }
        }

        List<LiveTrackerDataset.RoomLayoutItem> roomLayouts = new ArrayList<>();
        for (Map.Entry<Long, List<Seat>> e : seatsByRoomId.entrySet()) {
            Room room = roomById.get(e.getKey());
            if (room == null) continue;
            List<LiveTrackerDataset.RoomSeatItem> seatItems = new ArrayList<>();
            List<LiveTrackerDataset.RoomSeatAssignItem> assignItems = new ArrayList<>();
            for (Seat st : e.getValue()) {
                seatItems.add(new LiveTrackerDataset.RoomSeatItem(
                        st.getId(), st.getX(), st.getY(), st.getSeatNo(), st.isDisabled(), st.getDisabledReason()));
                LiveTrackerDataset.TeamItem occupying = teamBySeatId.get(st.getId());
                if (occupying != null) {
                    assignItems.add(new LiveTrackerDataset.RoomSeatAssignItem(
                            st.getId(), occupying.id(), occupying.name(), occupying.locationText()));
                }
            }
            roomLayouts.add(new LiveTrackerDataset.RoomLayoutItem(room.getId(), room.getName(), seatItems, assignItems));
        }

        LiveTrackerDataset fallback = new LiveTrackerDataset(
                contest.getName(),
                "contest",
                ScoreboardService.parseDurationToSeconds(contest.getDuration()),
                contest.getPenaltyTime() == null ? 20 : contest.getPenaltyTime(),
                contest.getStartTime(),
                false,
                null,
                null,
                List.of(),
                teams,
                List.of(),
                roomLayouts
        );
        if (customSeatMap != null && !customSeatMap.isEmpty()) {
            return applyCustomSeatMapToDataset(fallback, customSeatMap).dataset();
        }
        return fallback;
    }

    private LiveTrackerDataset.TeamItem buildTeamItemWithSeat(String id,
                                                              String name,
                                                              String displayName,
                                                              String org,
                                                              String group,
                                                              boolean starred,
                                                              SeatAssignment sa,
                                                              Map<Long, Seat> seatById,
                                                              Map<Long, Room> roomById) {
        Long roomId = null;
        String roomName = null;
        Long seatId = null;
        Integer seatNo = null;
        Integer seatX = null;
        Integer seatY = null;
        String locText = "";
        if (sa != null && sa.getSeatId() != null) {
            Seat st = seatById.get(sa.getSeatId());
            if (st != null) {
                Room r = roomById.get(st.getRoomId());
                roomId = st.getRoomId();
                roomName = r != null ? r.getName() : ("机房#" + st.getRoomId());
                seatId = st.getId();
                seatNo = st.getSeatNo();
                seatX = st.getX();
                seatY = st.getY();
                locText = seatNo != null
                        ? (roomName + " #" + String.format("%03d", seatNo))
                        : (roomName + " (" + st.getX() + "," + st.getY() + ")");
            }
        }
        return new LiveTrackerDataset.TeamItem(
                id, name, displayName, org, group, starred, false,
                roomId, roomName, seatId, seatNo, seatX, seatY, locText
        );
    }

    private static String resolveGroupFromRegistration(Registration reg, Map<String, Object> sourceGroups) {
        if (reg == null || reg.getSource() == null || reg.getSource().isBlank()) {
            return "";
        }
        if (sourceGroups != null && sourceGroups.containsKey(reg.getSource())) {
            Object mapped = sourceGroups.get(reg.getSource());
            if (mapped != null && !String.valueOf(mapped).isBlank()) {
                return String.valueOf(mapped).trim();
            }
        }
        return reg.getSource().trim();
    }

    private static String extractRegistrationDisplayName(Registration reg, RegistrationForm form, String fallback) {
        if (reg == null || reg.getData() == null || reg.getData().isEmpty()) {
            return fallback;
        }
        Map<String, Object> data = reg.getData();
        if (form != null && form.getFields() != null) {
            for (Object fObj : form.getFields()) {
                if (!(fObj instanceof Map<?, ?> fm)) continue;
                String key = strOr(fm.get("key"), "");
                String label = strOr(fm.get("label"), key);
                String combined = (key + " " + label).toLowerCase(Locale.ROOT);
                if (combined.contains("姓名") || combined.contains("队名") || combined.contains("name")) {
                    String val = strOr(data.get(key), "").trim();
                    if (!val.isEmpty()) return val;
                }
            }
        }
        for (String candidate : List.of("name", "姓名", "team_name", "队名", "full_name")) {
            String val = strOr(data.get(candidate), "").trim();
            if (!val.isEmpty()) return val;
        }
        for (Object v : data.values()) {
            String s = strOr(v, "").trim();
            if (!s.isEmpty()) return s;
        }
        return fallback;
    }

    private static String extractRegistrationOrg(Registration reg, RegistrationForm form) {
        if (reg == null || reg.getData() == null || reg.getData().isEmpty()) {
            return "";
        }
        Map<String, Object> data = reg.getData();
        if (form != null && form.getFields() != null) {
            for (Object fObj : form.getFields()) {
                if (!(fObj instanceof Map<?, ?> fm)) continue;
                String key = strOr(fm.get("key"), "");
                String label = strOr(fm.get("label"), key);
                String combined = (key + " " + label).toLowerCase(Locale.ROOT);
                if (combined.contains("学校") || combined.contains("学院") || combined.contains("school") || combined.contains("org")) {
                    String val = strOr(data.get(key), "").trim();
                    if (!val.isEmpty()) return val;
                }
            }
        }
        return "";
    }

    private FetchResult buildFromOjDirect(LiveTrackerSession session) throws IOException, InterruptedException {
        OjConfig oj = ojConfigs.findById(session.getOjConfigId())
                .orElseThrow(() -> ApiException.badRequest("OJ 配置不存在"));
        return fetchFromDomjudge(oj, session.getOjContestId(), "oj_direct", session.getBotConfig(), session.getId());
    }

    /**
     * 通过统一快照拉取层获取 DOMjudge CCS v4 管理员全量比赛数据（不受封榜限制）。
     */
    private FetchResult fetchFromDomjudge(OjConfig oj,
                                          String ojContestId,
                                          String sourceType,
                                          Map<String, Object> botConfig,
                                          Long sessionId) throws IOException, InterruptedException {
        DomjudgeContestSnapshotFetcher.DomjudgeContestRawSnapshot snapshot =
                snapshotFetcher.fetch(oj, ojContestId, true);

        Map<String, Object> contestMeta = snapshot.contest();
        List<Map<String, Object>> rawProblems = new ArrayList<>(snapshot.problems());
        List<Map<String, Object>> rawTeams = snapshot.teams();
        List<Map<String, Object>> rawGroups = snapshot.groups();
        List<Map<String, Object>> rawOrgs = snapshot.organizations();
        Map<String, Object> rawState = snapshot.state();
        if (sessionId != null) {
            Map<String, Object> normalizedState = new LinkedHashMap<>();
            normalizedState.put("started", rawState.get("started"));
            normalizedState.put("frozen", rawState.get("frozen"));
            normalizedState.put("ended", rawState.get("ended"));
            normalizedState.put("thawed", rawState.get("thawed"));
            normalizedState.put("finalized", rawState.get("finalized"));
            lastFetchedOjStateBySession.put(sessionId, normalizedState);
        }
        List<Map<String, Object>> rawSubs = snapshot.submissions();
        List<Map<String, Object>> rawJudgements = snapshot.judgements();

        // 统一复用 DomjudgeContestSnapshotFetcher.resolveVerdictPolicy，确保与滚榜/榜单口径 100% 一致
        DomjudgeContestSnapshotFetcher.VerdictPolicy verdictPolicy =
                DomjudgeContestSnapshotFetcher.resolveVerdictPolicy(snapshot.judgementTypes());

        Map<String, String> orgNameById = new HashMap<>();
        for (Map<String, Object> o : rawOrgs) {
            orgNameById.put(strOr(o.get("id"), ""), strOr(o.get("name"), ""));
        }

        Map<String, Map<String, Object>> groupById = new HashMap<>();
        for (Map<String, Object> g : rawGroups) {
            groupById.put(strOr(g.get("id"), ""), g);
        }

        rawProblems.sort(Comparator.comparingInt(p -> toInt(p.get("ordinal"), 0)));
        List<LiveTrackerDataset.ProblemItem> problems = new ArrayList<>();
        for (Map<String, Object> p : rawProblems) {
            String pid = strOr(p.get("id"), "");
            String color = strOr(p.get("rgb"), strOr(p.get("color"), "#64748b"));
            problems.add(new LiveTrackerDataset.ProblemItem(
                    pid, strOr(p.get("label"), pid), strOr(p.get("name"), ""), color));
        }

        String locationRegex = botConfig == null ? "" : strOr(botConfig.get("location_regex"), "");
        List<LiveTrackerDataset.TeamItem> teams = new ArrayList<>();
        for (Map<String, Object> t : rawTeams) {
            String tid = strOr(t.get("id"), "");
            String name = strOr(t.get("name"), "Team " + tid);
            String displayName = strOr(t.get("display_name"), name);
            String orgId = strOr(t.get("organization_id"), "");
            String orgName = orgNameById.getOrDefault(orgId, strOr(t.get("affiliation"), ""));
            boolean hidden = boolVal(t.get("hidden"), false);

            String groupName = "";
            boolean starred = false;
            for (Object gidObj : asList(t.get("group_ids"))) {
                Map<String, Object> g = groupById.get(strOr(gidObj, ""));
                if (g == null) continue;
                if (boolVal(g.get("hidden"), false)) {
                    hidden = true;
                }
                if (groupName.isEmpty()) {
                    groupName = strOr(g.get("name"), "");
                }
                int sortorder = toInt(g.get("sortorder"), 0);
                if (sortorder > 0 || groupName.contains("打星") || groupName.toLowerCase(Locale.ROOT).contains("unofficial")) {
                    starred = true;
                }
            }

            String rawLoc = strOr(t.get("location"), "").trim();
            ExtractedLocation extracted = extractFallbackLocation(rawLoc, displayName, name, locationRegex);
            teams.add(new LiveTrackerDataset.TeamItem(
                    tid, name, displayName, orgName, groupName, starred, hidden,
                    null, extracted.roomName(), null, extracted.seatNo(), null, null, extracted.locationText()
            ));
        }

        // 过滤 valid=false 重判失效记录，每条 submission 取最新有效 judgement
        Map<String, Map<String, Object>> validJudgements = new HashMap<>();
        for (Map<String, Object> j : rawJudgements) {
            if (Boolean.FALSE.equals(j.get("valid")) || "false".equalsIgnoreCase(strOr(j.get("valid"), ""))) {
                continue;
            }
            String sid = strOr(j.get("submission_id"), "");
            if (sid.isEmpty()) continue;
            Map<String, Object> prev = validJudgements.get(sid);
            if (prev == null || isNewerJudgement(j, prev)) {
                validJudgements.put(sid, j);
            }
        }

        List<LiveTrackerDataset.SubmissionItem> subs = new ArrayList<>();
        for (Map<String, Object> s : rawSubs) {
            String sid = strOr(s.get("id"), "");
            int timeSec = parseReltimeToSec(strOr(s.get("contest_time"), "0:00:00"));
            Map<String, Object> j = validJudgements.get(sid);
            String verdict = j == null ? "" : strOr(j.get("judgement_type_id"), "").trim().toUpperCase(Locale.ROOT);
            boolean solved = verdictPolicy.isSolved(verdict);
            boolean penalty = verdictPolicy.isPenalty(verdict);
            subs.add(new LiveTrackerDataset.SubmissionItem(
                    sid,
                    strOr(s.get("team_id"), ""),
                    strOr(s.get("problem_id"), ""),
                    timeSec,
                    verdict,
                    solved,
                    penalty
            ));
        }
        subs.sort(LiveTrackerRuleEngine::compareSub);

        int durationSec = Math.max(60, parseReltimeToSec(strOr(contestMeta.get("duration"), "4:00:00")));
        int penaltyTime = toInt(contestMeta.get("penalty_time"), 20);
        String startedAt = strOr(contestMeta.get("start_time"), strOr(rawState.get("started"), null));
        boolean frozen = rawState.get("frozen") != null && rawState.get("thawed") == null;

        Integer contestTimeSec = null;
        if (startedAt != null && !startedAt.isBlank()) {
            try {
                long elapsed = java.time.Duration.between(OffsetDateTime.parse(startedAt), OffsetDateTime.now()).getSeconds();
                contestTimeSec = (int) Math.max(0, Math.min(durationSec, elapsed));
            } catch (Exception ignored) {
            }
        }

        LiveTrackerDataset dataset = new LiveTrackerDataset(
                strOr(contestMeta.get("formal_name"), strOr(contestMeta.get("name"), ojContestId)),
                sourceType,
                durationSec,
                penaltyTime,
                startedAt,
                frozen,
                contestTimeSec,
                OffsetDateTime.now(ZoneOffset.UTC).format(TS),
                problems,
                teams,
                subs,
                List.of()
        );
        return new FetchResult(dataset, snapshot);
    }

    private LiveTrackerDataset reapplyLocationRegex(LiveTrackerDataset ds, Map<String, Object> botConfig) {
        if ("contest".equals(ds.sourceType())) return ds;
        String regex = botConfig == null ? "" : strOr(botConfig.get("location_regex"), "");
        List<LiveTrackerDataset.TeamItem> updated = new ArrayList<>();
        for (LiveTrackerDataset.TeamItem t : ds.teams()) {
            ExtractedLocation ex = extractFallbackLocation(t.locationText(), t.displayName(), t.name(), regex);
            updated.add(new LiveTrackerDataset.TeamItem(
                    t.id(), t.name(), t.displayName(), t.org(), t.group(), t.starred(), t.hidden(),
                    t.roomId(), ex.roomName(), t.seatId(), ex.seatNo(), t.seatX(), t.seatY(), ex.locationText()
            ));
        }
        return new LiveTrackerDataset(
                ds.contestName(), ds.sourceType(), ds.durationSec(), ds.penaltyTime(),
                ds.startedAt(), ds.frozen(), ds.contestTimeSec(), ds.syncedAt(),
                ds.problems(), updated, ds.submissions(), ds.rooms()
        );
    }

    public record ExtractedLocation(String roomName, Integer seatNo, String locationText) {
    }

    /** 位置兜底解析：DOMjudge location → 可选正则从账号/队名提取（如 141-001）→ 空 */
    public static ExtractedLocation extractFallbackLocation(String rawLoc, String displayName, String name, String regex) {
        String loc = rawLoc == null ? "" : rawLoc.trim();
        if (!loc.isEmpty() && !"未分配座位".equals(loc)) {
            if (regex != null && !regex.isBlank()) {
                ExtractedLocation fromLoc = tryMatchRegex(loc, regex);
                if (fromLoc != null) {
                    return new ExtractedLocation(fromLoc.roomName(), fromLoc.seatNo(), loc);
                }
            }
            return new ExtractedLocation(null, null, loc);
        }
        if (regex != null && !regex.isBlank()) {
            for (String candidate : List.of(displayName == null ? "" : displayName, name == null ? "" : name)) {
                if (candidate.isBlank()) continue;
                ExtractedLocation matched = tryMatchRegex(candidate, regex);
                if (matched != null) return matched;
            }
        }
        return new ExtractedLocation(null, null, "");
    }

    private static ExtractedLocation tryMatchRegex(String input, String regex) {
        try {
            Matcher m = Pattern.compile(regex).matcher(input);
            if (!m.find()) return null;
            if (m.groupCount() >= 2) {
                String room = m.group(1).trim();
                Integer seatNo = toInt(m.group(2), null);
                String text = seatNo != null ? (room + " #" + String.format("%03d", seatNo)) : (room + " " + m.group(2));
                return new ExtractedLocation(room, seatNo, text);
            }
            if (m.groupCount() == 1) {
                return new ExtractedLocation(m.group(1).trim(), null, m.group(1).trim());
            }
            return new ExtractedLocation(null, null, m.group(0).trim());
        } catch (Exception ignored) {
            return null;
        }
    }

    // ==================== 磁盘缓存 ====================

    private Path datasetPath(Long sessionId) {
        return Paths.get(props.getDataDir(), "live-tracker", "session-" + sessionId, "dataset.json");
    }

    public LiveTrackerDataset readDataset(Long sessionId) {
        Path path = datasetPath(sessionId);
        if (!Files.isRegularFile(path)) return null;
        try {
            return mapper.readValue(Files.readString(path, StandardCharsets.UTF_8), LiveTrackerDataset.class);
        } catch (Exception e) {
            log.warn("读取追踪数据集缓存失败 (session={}): {}", sessionId, e.getMessage());
            return null;
        }
    }

    private void writeDataset(Long sessionId, LiveTrackerDataset ds) {
        Path path = datasetPath(sessionId);
        try {
            Files.createDirectories(path.getParent());
            Path tmp = path.resolveSibling("dataset.json.tmp");
            Files.writeString(tmp, mapper.writeValueAsString(ds), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            log.warn("写入追踪数据集缓存失败 (session={}): {}", sessionId, e.getMessage());
        }
    }

    private void deleteSessionDir(Long sessionId) {
        Path dir = datasetPath(sessionId).getParent();
        if (!Files.exists(dir)) return;
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    // ==================== 工具方法 ====================

    private Object lockFor(Long sessionId) {
        return sessionLocks.computeIfAbsent(sessionId, k -> new Object());
    }

    private static int clampInterval(int v) {
        return Math.max(2, Math.min(60, v));
    }

    static int parseReltimeToSec(String raw) {
        if (raw == null || raw.isBlank()) return 0;
        Matcher m = RELTIME_PATTERN.matcher(raw.trim());
        if (!m.matches()) return 0;
        boolean neg = m.group(1) != null;
        int h = Integer.parseInt(m.group(2));
        int min = Integer.parseInt(m.group(3));
        int sec = Integer.parseInt(m.group(4));
        int total = h * 3600 + min * 60 + sec;
        return neg ? -total : total;
    }

    private static boolean isNewerJudgement(Map<String, Object> cand, Map<String, Object> existing) {
        String ce = strOr(cand.get("end_time"), "");
        String pe = strOr(existing.get("end_time"), "");
        if (!ce.isEmpty() && !pe.isEmpty()) {
            int cmp = ce.compareTo(pe);
            if (cmp != 0) return cmp > 0;
        } else if (!ce.isEmpty()) {
            return true;
        } else if (!pe.isEmpty()) {
            return false;
        }
        return toInt(cand.get("id"), 0) >= toInt(existing.get("id"), 0);
    }

    private static String ruleTypeLabel(String type) {
        return switch (strOr(type, "")) {
            case "first_blood" -> "首 A 气球";
            case "milestone" -> "过题里程碑";
            case "problem_balloon" -> "普通气球";
            default -> strOr(type, "");
        };
    }

    private static String statusLabel(String status) {
        return switch (strOr(status, "")) {
            case "pending" -> "待认领";
            case "claimed" -> "配送中";
            case "delivered" -> "已送达";
            case "cancelled" -> "已撤销";
            default -> strOr(status, "");
        };
    }

    private static String csvCell(String v) {
        String s = v == null ? "" : v;
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    private static List<?> asList(Object o) {
        return o instanceof List<?> l ? l : List.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asMapList(Object o) {
        if (!(o instanceof List<?> list)) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> m) out.add((Map<String, Object>) m);
        }
        return out;
    }

    private static String strOr(Object o, String def) {
        if (o == null) return def;
        String s = String.valueOf(o);
        return s.isBlank() ? def : s;
    }

    private static boolean boolVal(Object o, boolean def) {
        if (o == null) return def;
        if (o instanceof Boolean b) return b;
        return "true".equalsIgnoreCase(String.valueOf(o).trim());
    }

    private static Long toLong(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer toInt(Object o, Integer def) {
        if (o == null) return def;
        if (o instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}

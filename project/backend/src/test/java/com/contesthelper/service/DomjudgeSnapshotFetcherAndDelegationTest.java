package com.contesthelper.service;

import com.contesthelper.config.AppProperties;
import com.contesthelper.model.Contest;
import com.contesthelper.model.LiveTrackerSession;
import com.contesthelper.model.OjConfig;
import com.contesthelper.repository.ContestAccountRepository;
import com.contesthelper.repository.ContestRepository;
import com.contesthelper.repository.GroupRoomMappingRepository;
import com.contesthelper.repository.LiveTrackerSessionRepository;
import com.contesthelper.repository.OjConfigRepository;
import com.contesthelper.repository.RegistrationFormRepository;
import com.contesthelper.repository.RegistrationRepository;
import com.contesthelper.repository.SeatAssignmentRepository;
import com.contesthelper.repository.SeatRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 统一 DOMjudge 快照拉取层（singleflight / TTL / 顺序 / 错误不缓存）、
 * 120s 实时追踪委派避让与急停接管、滚榜反向写穿榜单、榜单调度写穿滚榜异常隔离、
 * 以及 LiveTrackerScheduler 归档/删除自动停用单元测试。
 */
class DomjudgeSnapshotFetcherAndDelegationTest {

    @TempDir
    Path tempDir;

    private AppProperties props;
    private ObjectMapper plainMapper;
    private ObjectMapper snakeMapper;
    private DomjudgeClient domjudgeClient;
    private OjConfig defaultOj;

    @BeforeEach
    void setUp() {
        props = new AppProperties();
        props.setDataDir(tempDir.toString());
        plainMapper = new ObjectMapper();
        snakeMapper = new ObjectMapper();
        snakeMapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        domjudgeClient = mock(DomjudgeClient.class);

        defaultOj = OjConfig.builder()
                .id(10L)
                .name("校内 DOMjudge")
                .baseUrl("http://127.0.0.1:18080/domjudge")
                .username("admin")
                .password("secret")
                .ojType("domjudge")
                .isActive(true)
                .build();
    }

    private void stubFullDomjudgeResponses(String ojCid,
                                           List<String> callLog,
                                           Map<String, Object> state,
                                           List<Map<String, Object>> judgementTypes,
                                           List<Map<String, Object>> submissions,
                                           List<Map<String, Object>> judgements) throws Exception {
        String basePrefix = "/api/v4/contests/" + ojCid;
        when(domjudgeClient.getJson(anyString(), anyString(), anyString(), anyString(), anyInt()))
                .thenAnswer(inv -> {
                    String url = inv.getArgument(3, String.class);
                    int timeout = inv.getArgument(4, Integer.class);
                    if (callLog != null) {
                        callLog.add(url + "@" + timeout);
                    }
                    if (url.endsWith(basePrefix)) {
                        return Map.of(
                                "id", ojCid,
                                "name", "DJ-" + ojCid,
                                "formal_name", "DJ-" + ojCid,
                                "start_time", "2026-12-10T09:00:00+08:00",
                                "duration", "5:00:00.000",
                                "scoreboard_freeze_duration", "1:00:00.000",
                                "penalty_time", 20
                        );
                    }
                    if (url.endsWith(basePrefix + "/state")) {
                        return state == null ? Map.of() : state;
                    }
                    if (url.contains(basePrefix + "/scoreboard")) {
                        return Map.of("state", state == null ? Map.of() : state, "rows", List.of());
                    }
                    if (url.endsWith(basePrefix + "/problems")) {
                        return List.of(
                                Map.of("id", "pA", "label", "A", "name", "Alpha", "ordinal", 1, "rgb", "#ff0000"),
                                Map.of("id", "pB", "label", "B", "name", "Beta", "ordinal", 2, "rgb", "#00ff00")
                        );
                    }
                    if (url.endsWith(basePrefix + "/groups")) {
                        return List.of(
                                Map.of("id", "g1", "name", "Participants", "sortorder", 0, "hidden", false)
                        );
                    }
                    if (url.endsWith(basePrefix + "/teams")) {
                        return List.of(
                                Map.of("id", "t1", "name", "队伍一", "display_name", "队伍一",
                                        "organization_id", "org1", "group_ids", List.of("g1"), "hidden", false)
                        );
                    }
                    if (url.endsWith("/api/v4/organizations")) {
                        return List.of(Map.of("id", "org1", "name", "东华大学"));
                    }
                    if (url.endsWith(basePrefix + "/judgement-types")) {
                        return judgementTypes;
                    }
                    if (url.endsWith(basePrefix + "/submissions")) {
                        return submissions;
                    }
                    if (url.endsWith(basePrefix + "/judgements")) {
                        return judgements;
                    }
                    return List.of();
                });
    }

    // ==================== 维度 6：DomjudgeContestSnapshotFetcher singleflight / TTL / 顺序 / 失败不缓存 ====================

    @Test
    void singleflightMergesConcurrentRequestsForSameContestAndPreservesSubmissionsBeforeJudgementsOrder() throws Exception {
        String ojCid = "sf-101";
        List<String> callLog = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch enteredUpstream = new CountDownLatch(1);
        CountDownLatch releaseUpstream = new CountDownLatch(1);
        AtomicInteger contestEndpointCalls = new AtomicInteger(0);

        String basePrefix = "/api/v4/contests/" + ojCid;
        when(domjudgeClient.getJson(anyString(), anyString(), anyString(), anyString(), anyInt()))
                .thenAnswer(inv -> {
                    String url = inv.getArgument(3, String.class);
                    int timeout = inv.getArgument(4, Integer.class);
                    callLog.add(url + "@" + timeout);
                    if (url.endsWith(basePrefix)) {
                        contestEndpointCalls.incrementAndGet();
                        enteredUpstream.countDown();
                        assertThat(releaseUpstream.await(5, TimeUnit.SECONDS)).isTrue();
                        return Map.of("id", ojCid, "name", "SF Contest", "duration", "5:00:00", "penalty_time", 20);
                    }
                    if (url.endsWith(basePrefix + "/state")) {
                        return Map.of("started", "2026-12-10T09:00:00+08:00");
                    }
                    if (url.endsWith(basePrefix + "/problems")) {
                        return List.of(Map.of("id", "pA", "label", "A", "ordinal", 1));
                    }
                    if (url.endsWith(basePrefix + "/teams")) {
                        return List.of(Map.of("id", "t1", "name", "T1", "group_ids", List.of("g1")));
                    }
                    if (url.endsWith(basePrefix + "/groups")) {
                        return List.of(Map.of("id", "g1", "name", "Participants", "sortorder", 0, "hidden", false));
                    }
                    if (url.endsWith("/api/v4/organizations")) {
                        return List.of(Map.of("id", "org1", "name", "DHU"));
                    }
                    if (url.endsWith(basePrefix + "/judgement-types")) {
                        return List.of(Map.of("id", "AC", "penalty", false), Map.of("id", "PE", "penalty", false));
                    }
                    if (url.endsWith(basePrefix + "/submissions")) {
                        return List.of(Map.of("id", "s1", "team_id", "t1", "problem_id", "pA", "contest_time", "0:10:00.000"));
                    }
                    if (url.endsWith(basePrefix + "/judgements")) {
                        return List.of(Map.of("id", "j1", "submission_id", "s1", "judgement_type_id", "AC", "valid", true));
                    }
                    return List.of();
                });

        DomjudgeContestSnapshotFetcher fetcher = new DomjudgeContestSnapshotFetcher(domjudgeClient, 2000L);
        int concurrency = 8;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        try {
            CountDownLatch startGate = new CountDownLatch(1);
            List<Future<DomjudgeContestSnapshotFetcher.DomjudgeContestRawSnapshot>> futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                // 即使 bypassCache=true，并发 in-flight 请求也必须合并为 1 次上游调用
                futures.add(pool.submit(() -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    return fetcher.fetch(defaultOj, ojCid, true);
                }));
            }
            startGate.countDown();
            assertThat(enteredUpstream.await(5, TimeUnit.SECONDS)).isTrue();
            // 留出短暂窗口让其余线程进入 inFlight 等待
            Thread.sleep(60);
            releaseUpstream.countDown();

            List<DomjudgeContestSnapshotFetcher.DomjudgeContestRawSnapshot> results = new ArrayList<>();
            for (var f : futures) {
                results.add(f.get(5, TimeUnit.SECONDS));
            }

            DomjudgeContestSnapshotFetcher.DomjudgeContestRawSnapshot first = results.get(0);
            assertThat(first).isNotNull();
            for (var snap : results) {
                assertThat(snap).isSameAs(first);
            }
            // 上游 9 个端点每个严格只请求 1 次（总计 9 次，不含 /scoreboard 回退）
            assertThat(contestEndpointCalls.get()).isEqualTo(1);
            assertThat(callLog).hasSize(9);

            int subIdx = -1;
            int judIdx = -1;
            for (int i = 0; i < callLog.size(); i++) {
                if (callLog.get(i).contains("/submissions@90")) subIdx = i;
                if (callLog.get(i).contains("/judgements@90")) judIdx = i;
            }
            assertThat(subIdx).as("submissions 必须以 90s 超时拉取").isGreaterThanOrEqualTo(0);
            assertThat(judIdx).as("judgements 必须以 90s 超时拉取").isGreaterThan(subIdx);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void fetcherNeverCachesFailures_hitsShortTtlCache_andRespectsBypassCache() throws Exception {
        String ojCid = "ttl-102";
        AtomicInteger attempt = new AtomicInteger(0);
        String basePrefix = "/api/v4/contests/" + ojCid;

        when(domjudgeClient.getJson(anyString(), anyString(), anyString(), anyString(), anyInt()))
                .thenAnswer(inv -> {
                    String url = inv.getArgument(3, String.class);
                    if (url.endsWith(basePrefix)) {
                        int n = attempt.incrementAndGet();
                        if (n == 1) {
                            throw new IOException("upstream 503 temporary error");
                        }
                        return Map.of("id", ojCid, "name", "Run-" + n, "duration", "5:00:00", "penalty_time", 20);
                    }
                    if (url.endsWith(basePrefix + "/state")) {
                        return Map.of("started", "2026-12-10T09:00:00+08:00");
                    }
                    return List.of();
                });

        DomjudgeContestSnapshotFetcher fetcher = new DomjudgeContestSnapshotFetcher(domjudgeClient, 2000L);

        // 1. 首次上游抛 IOException -> 向上传播且绝不缓存失败
        assertThatThrownBy(() -> fetcher.fetch(defaultOj, ojCid, false))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("503");
        assertThat(attempt.get()).isEqualTo(1);

        // 2. 紧接着再次调用（bypassCache=false）-> 未命中失败缓存，重新请求上游并成功
        var snap1 = fetcher.fetch(defaultOj, ojCid, false);
        assertThat(attempt.get()).isEqualTo(2);
        assertThat(snap1.contest().get("name")).isEqualTo("Run-2");

        // 3. TTL 内 bypassCache=false -> 直接命中缓存，0 次上游调用
        var snapCached = fetcher.fetch(defaultOj, ojCid, false);
        assertThat(attempt.get()).isEqualTo(2);
        assertThat(snapCached).isSameAs(snap1);

        // 4. bypassCache=true -> 跳过短 TTL 缓存，再次打上游
        var snapBypass = fetcher.fetch(defaultOj, ojCid, true);
        assertThat(attempt.get()).isEqualTo(3);
        assertThat(snapBypass.contest().get("name")).isEqualTo("Run-3");
    }

    @Test
    void fetcherFallsBackToScoreboardStateWhenStateEmpty_andRestoresInterruptFlag() throws Exception {
        String ojCid = "fb-103";
        String basePrefix = "/api/v4/contests/" + ojCid;

        when(domjudgeClient.getJson(anyString(), anyString(), anyString(), anyString(), anyInt()))
                .thenAnswer(inv -> {
                    String url = inv.getArgument(3, String.class);
                    if (url.endsWith(basePrefix)) {
                        return Map.of("id", ojCid, "name", "FallbackState", "duration", "5:00:00");
                    }
                    if (url.endsWith(basePrefix + "/state")) {
                        return Map.of(); // 空 state 触发回退
                    }
                    if (url.contains(basePrefix + "/scoreboard?public=false")) {
                        return Map.of("state", Map.of("started", "2026-12-10T09:00:00+08:00", "frozen", "2026-12-10T13:00:00+08:00"));
                    }
                    return List.of();
                });

        DomjudgeContestSnapshotFetcher fetcher = new DomjudgeContestSnapshotFetcher(domjudgeClient, 2000L);
        var snap = fetcher.fetch(defaultOj, ojCid, true);
        assertThat(snap.state()).containsEntry("frozen", "2026-12-10T13:00:00+08:00");

        // 验证 InterruptedException 恢复线程中断位且不缓存
        String interruptedCid = "int-104";
        when(domjudgeClient.getJson(anyString(), anyString(), anyString(),
                eq("http://127.0.0.1:18080/domjudge/api/v4/contests/" + interruptedCid), anyInt()))
                .thenThrow(new InterruptedException("simulated interrupt"));
        try {
            assertThatThrownBy(() -> fetcher.fetch(defaultOj, interruptedCid, false))
                    .isInstanceOf(InterruptedException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted(); // 清理当前测试线程中断位
        }
    }

    // ==================== 维度 5：120s 活跃窗口委派避让 & 急停接管 ====================

    @Test
    void delegationHelperEnforces120sBoundaryEmergencyStopAndFreshSessionWindow() {
        LiveTrackerSessionRepository repo = mock(LiveTrackerSessionRepository.class);
        Instant now = Instant.parse("2026-12-10T10:00:00Z");
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now, ZoneOffset.UTC);

        // 1. 恰好 120s 前同步 -> 仍在活跃窗口内
        LiveTrackerSession atBoundary = buildLiveContestSession(1L, 100L, nowUtc.minusSeconds(120), null, null, null, false);
        when(repo.findByModeAndAutoRefreshEnabledTrue("live")).thenReturn(List.of(atBoundary));
        assertThat(LiveTrackerDelegationHelper.isDelegatedToLiveTracker(repo, 100L, now)).isTrue();
        assertThat(LiveTrackerDelegationHelper.findDelegatedContestIds(repo, now)).containsExactly(100L);

        // 2. 121s 前同步且无更近成功尝试 -> 超过 120s 窗口，解除委派
        LiveTrackerSession stale = buildLiveContestSession(2L, 100L, nowUtc.minusSeconds(121), nowUtc.minusSeconds(121), true, nowUtc.minusMinutes(10), false);
        when(repo.findByModeAndAutoRefreshEnabledTrue("live")).thenReturn(List.of(stale));
        assertThat(LiveTrackerDelegationHelper.isDelegatedToLiveTracker(repo, 100L, now)).isFalse();

        // 3. 急停标志（布尔 true 与字符串 "true"）即使 5s 前刚同步也立刻解除委派
        LiveTrackerSession emergencyBool = buildLiveContestSession(3L, 100L, nowUtc.minusSeconds(5), nowUtc.minusSeconds(5), true, nowUtc.minusMinutes(1), true);
        when(repo.findByModeAndAutoRefreshEnabledTrue("live")).thenReturn(List.of(emergencyBool));
        assertThat(LiveTrackerDelegationHelper.isDelegatedToLiveTracker(repo, 100L, now)).isFalse();

        LiveTrackerSession emergencyStr = buildLiveContestSession(4L, 100L, nowUtc.minusSeconds(5), null, null, nowUtc.minusMinutes(1), false);
        emergencyStr.setBotConfig(new LinkedHashMap<>(Map.of("emergency_stopped", "true")));
        when(repo.findByModeAndAutoRefreshEnabledTrue("live")).thenReturn(List.of(emergencyStr));
        assertThat(LiveTrackerDelegationHelper.isDelegatedToLiveTracker(repo, 100L, now)).isFalse();

        // 4. 刚新建尚未首次轮询（<=120s 委派，>120s 解除）
        LiveTrackerSession freshOk = buildLiveContestSession(5L, 100L, null, null, null, nowUtc.minusSeconds(60), false);
        when(repo.findByModeAndAutoRefreshEnabledTrue("live")).thenReturn(List.of(freshOk));
        assertThat(LiveTrackerDelegationHelper.isDelegatedToLiveTracker(repo, 100L, now)).isTrue();

        LiveTrackerSession freshExpired = buildLiveContestSession(6L, 100L, null, null, null, nowUtc.minusSeconds(121), false);
        when(repo.findByModeAndAutoRefreshEnabledTrue("live")).thenReturn(List.of(freshExpired));
        assertThat(LiveTrackerDelegationHelper.isDelegatedToLiveTracker(repo, 100L, now)).isFalse();

        // 5. oj_direct 来源不参与平台比赛委派
        LiveTrackerSession ojDirect = buildLiveContestSession(7L, 100L, nowUtc.minusSeconds(5), null, null, nowUtc.minusSeconds(10), false);
        ojDirect.setSourceType("oj_direct");
        when(repo.findByModeAndAutoRefreshEnabledTrue("live")).thenReturn(List.of(ojDirect));
        assertThat(LiveTrackerDelegationHelper.isDelegatedToLiveTracker(repo, 100L, now)).isFalse();
    }

    @Test
    void platformRollcallSchedulerSkipsWhenDelegated_andTakesOverOnEmergencyStopOrStale120s() throws Exception {
        ContestRepository contestRepo = mock(ContestRepository.class);
        OjConfigRepository ojRepo = mock(OjConfigRepository.class);
        ScoreboardService scoreboardService = mock(ScoreboardService.class);
        ContestArchiveService archiveService = mock(ContestArchiveService.class);
        LiveTrackerSessionRepository liveTrackerRepo = mock(LiveTrackerSessionRepository.class);

        Contest c = new Contest();
        c.setId(301L);
        c.setName("委派测试赛");
        c.setStatus("running");
        c.setOjConfigId(10L);
        c.setOjContestId("dj-301");
        c.setFreezeDuration("1:00:00");
        when(contestRepo.findById(301L)).thenReturn(Optional.of(c));
        when(contestRepo.findAllByOrderByIdDesc()).thenReturn(List.of(c));
        when(ojRepo.findById(10L)).thenReturn(Optional.of(defaultOj));
        when(ojRepo.findAll()).thenReturn(List.of(defaultOj));
        when(scoreboardService.buildTeamGroupMapping(any(), any()))
                .thenReturn(new ScoreboardService.TeamGroupMapping(List.of(), Map.of()));
        when(scoreboardService.getStarredGroups(any())).thenReturn(Set.of());

        stubFullDomjudgeResponses(
                "dj-301",
                null,
                Map.of("started", "2026-12-10T09:00:00+08:00"),
                List.of(Map.of("id", "AC", "penalty", false), Map.of("id", "WA", "penalty", true)),
                List.of(Map.of("id", "s1", "team_id", "t1", "problem_id", "pA", "contest_time", "0:10:00.000")),
                List.of(Map.of("id", "j1", "submission_id", "s1", "judgement_type_id", "AC", "valid", true))
        );

        DomjudgeContestSnapshotFetcher fetcher = new DomjudgeContestSnapshotFetcher(domjudgeClient, 0L);
        RollcallSlotService slotService = new RollcallSlotService(props, plainMapper);
        OjDirectRollcallService directService = new OjDirectRollcallService(
                ojRepo, domjudgeClient, fetcher, new RollcallDataAssembler(plainMapper), slotService, plainMapper);
        PlatformRollcallService rollcallService = new PlatformRollcallService(
                contestRepo, ojRepo, scoreboardService, directService, archiveService, props, snakeMapper,
                null, liveTrackerRepo, fetcher);
        PlatformRollcallAutoRefreshScheduler scheduler = new PlatformRollcallAutoRefreshScheduler(contestRepo, rollcallService);

        // 开启滚榜自动更新（间隔 15s）
        rollcallService.updateAutoRefresh(301L, true, 15);

        // 1. 存在活跃 live LiveTracker（10s 前刚同步，未急停）
        LocalDateTime nowUtc = LocalDateTime.now(ZoneOffset.UTC);
        LiveTrackerSession activeSession = buildLiveContestSession(11L, 301L, nowUtc.minusSeconds(10), nowUtc.minusSeconds(10), true, nowUtc.minusMinutes(5), false);
        when(liveTrackerRepo.findByModeAndAutoRefreshEnabledTrue("live")).thenReturn(List.of(activeSession));

        List<PlatformRollcallService.PlatformRollcallMeta> listed = rollcallService.listContests();
        assertThat(listed).hasSize(1);
        assertThat(listed.get(0).delegatedToLiveTracker()).isTrue();
        assertThat(rollcallService.isDelegatedToLiveTracker(301L)).isTrue();

        // 调度器 tick 必须委派避让，0 次调用 OJ
        scheduler.tick();
        verifyNoInteractions(domjudgeClient);

        // 2. LiveTracker 急停 -> delegatedToLiveTracker=false，滚榜调度器自动接管拉取
        activeSession.setBotConfig(new LinkedHashMap<>(Map.of("emergency_stopped", true)));
        assertThat(rollcallService.listContests().get(0).delegatedToLiveTracker()).isFalse();

        scheduler.tick();
        var afterTakeover = rollcallService.getContestRollcall(301L);
        assertThat(afterTakeover.meta().hasSnapshot()).isTrue();
        assertThat(afterTakeover.meta().dataRevision()).isEqualTo(1L);
        assertThat(afterTakeover.meta().source()).isEqualTo("auto_refresh");
        assertThat(afterTakeover.meta().delegatedToLiveTracker()).isFalse();

        // 3. 解除急停但同步时间超过 120s（且滚榜已到下轮节流间隔）-> 同样自动接管拉取
        activeSession.setBotConfig(new LinkedHashMap<>(Map.of("emergency_stopped", false)));
        activeSession.setLastSyncAt(nowUtc.minusSeconds(125));
        activeSession.setLastAttemptAt(nowUtc.minusSeconds(125));
        assertThat(rollcallService.listContests().get(0).delegatedToLiveTracker()).isFalse();

        // 调整滚榜快照中的 last_attempt_at 为 60s 前以触发下一次 due
        Path snapshotFile = tempDir.resolve("301").resolve("resolver").resolve(PlatformRollcallService.SNAPSHOT_FILE);
        String oldJson = java.nio.file.Files.readString(snapshotFile);
        String pastIso = java.time.OffsetDateTime.now(ZoneOffset.ofHours(8)).minusSeconds(60)
                .truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
                .format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        String updatedJson = oldJson.replace(afterTakeover.meta().lastAttemptAt(), pastIso);
        java.nio.file.Files.writeString(snapshotFile, updatedJson);

        scheduler.tick();
        var afterStaleTakeover = rollcallService.getContestRollcall(301L);
        assertThat(afterStaleTakeover.meta().dataRevision()).isEqualTo(2L);
    }

    // ==================== 维度 3 + 6：滚榜反向写穿榜单（0 额外请求 + 非罚时精度 + 归档禁回写） ====================

    @Test
    @SuppressWarnings("unchecked")
    void platformRollcallSyncReverseWritesScoreboardWithZeroExtraRequests_respectsNonPenaltyVerdicts_andBlocksArchived() throws Exception {
        ContestRepository contestRepo = mock(ContestRepository.class);
        OjConfigRepository ojRepo = mock(OjConfigRepository.class);
        ContestArchiveService archiveService = mock(ContestArchiveService.class);
        ContestScoreboardStoreService storeService = new ContestScoreboardStoreService(props, plainMapper);

        // 构造真实 ScoreboardService（空 DB repo 即可纯内存运行 buildScoreboardFromLiveTrackerDataset）
        ContestAccountRepository accRepo = mock(ContestAccountRepository.class);
        RegistrationRepository regRepo = mock(RegistrationRepository.class);
        RegistrationFormRepository formRepo = mock(RegistrationFormRepository.class);
        GroupRoomMappingRepository mappingRepo = mock(GroupRoomMappingRepository.class);
        SeatAssignmentRepository seatAssignRepo = mock(SeatAssignmentRepository.class);
        SeatRepository seatRepo = mock(SeatRepository.class);
        OjScoreboardFactory sbFactory = mock(OjScoreboardFactory.class);
        when(accRepo.findByContestIdAndAccountType(any(), any())).thenReturn(List.of());
        when(mappingRepo.findByContestId(any())).thenReturn(List.of());
        ScoreboardService realScoreboardService = new ScoreboardService(
                contestRepo, ojRepo, accRepo, regRepo, formRepo, mappingRepo, seatAssignRepo, seatRepo, sbFactory);

        Contest running = new Contest();
        running.setId(401L);
        running.setName("滚榜反向回写测试赛");
        running.setStatus("running");
        running.setOjConfigId(10L);
        running.setOjContestId("dj-401");
        running.setFreezeDuration("1:00:00");
        running.setPenaltyTime(20);
        when(contestRepo.findById(401L)).thenReturn(Optional.of(running));
        when(ojRepo.findById(10L)).thenReturn(Optional.of(defaultOj));

        List<String> callLog = Collections.synchronizedList(new ArrayList<>());
        List<Map<String, Object>> judgementTypes = List.of(
                Map.of("id", "AC", "penalty", false, "solved", true),
                Map.of("id", "WA", "penalty", true, "solved", false),
                Map.of("id", "PE", "penalty", false, "solved", false),
                Map.of("id", "NO", "penalty", false, "solved", false),
                Map.of("id", "SE", "penalty", false, "solved", false)
        );
        // t1 对 pA 依次提交 PE / NO / SE（均 penalty=false）、WA（penalty=true）、AC（10分钟）
        // 正确总罚时应为 10 + 1*20 = 30，num_judged = 2（不含 PE/NO/SE）
        List<Map<String, Object>> submissions = List.of(
                Map.of("id", "s1", "team_id", "t1", "problem_id", "pA", "contest_time", "0:05:00.000"),
                Map.of("id", "s2", "team_id", "t1", "problem_id", "pA", "contest_time", "0:06:00.000"),
                Map.of("id", "s3", "team_id", "t1", "problem_id", "pA", "contest_time", "0:07:00.000"),
                Map.of("id", "s4", "team_id", "t1", "problem_id", "pA", "contest_time", "0:08:00.000"),
                Map.of("id", "s5", "team_id", "t1", "problem_id", "pA", "contest_time", "0:10:00.000")
        );
        List<Map<String, Object>> judgements = List.of(
                Map.of("id", "j1", "submission_id", "s1", "judgement_type_id", "PE", "valid", true),
                Map.of("id", "j2", "submission_id", "s2", "judgement_type_id", "NO", "valid", true),
                Map.of("id", "j3", "submission_id", "s3", "judgement_type_id", "SE", "valid", true),
                Map.of("id", "j4", "submission_id", "s4", "judgement_type_id", "WA", "valid", true),
                Map.of("id", "j5", "submission_id", "s5", "judgement_type_id", "AC", "valid", true)
        );
        stubFullDomjudgeResponses("dj-401", callLog,
                Map.of("started", "2026-12-10T09:00:00+08:00"), judgementTypes, submissions, judgements);

        DomjudgeContestSnapshotFetcher fetcher = new DomjudgeContestSnapshotFetcher(domjudgeClient, 2000L);
        RollcallSlotService slotService = new RollcallSlotService(props, plainMapper);
        OjDirectRollcallService directService = new OjDirectRollcallService(
                ojRepo, domjudgeClient, fetcher, new RollcallDataAssembler(plainMapper), slotService, plainMapper);
        PlatformRollcallService rollcallService = new PlatformRollcallService(
                contestRepo, ojRepo, realScoreboardService, directService, archiveService, props, snakeMapper,
                storeService, null, fetcher);

        rollcallService.syncContest(401L, false);

        // 1. 同一份快照零额外请求（总共恰好 9 次 DOMjudge 端点请求，绝不触发额外 /scoreboard 或第二次拉取）
        assertThat(callLog).hasSize(9);
        verifyNoInteractions(sbFactory);

        // 2. 反向写穿最新榜单存储成功，source="rollcall_sync"，且 PE/NO/SE 绝不计罚时
        var storedOpt = storeService.loadLatest(401L);
        assertThat(storedOpt).isPresent();
        var stored = storedOpt.get();
        assertThat(stored.meta().get("source")).isEqualTo("rollcall_sync");

        List<Map<String, Object>> rows = (List<Map<String, Object>>) stored.scoreboard().get("rows");
        assertThat(rows).hasSize(1);
        Map<String, Object> t1Row = rows.get(0);
        assertThat(t1Row.get("team_id")).isEqualTo("t1");
        assertThat(t1Row.get("num_solved")).isEqualTo(1);
        assertThat(t1Row.get("total_time")).isEqualTo(30); // 10 min AC + 1 * 20 min WA（PE/NO/SE 不罚时）
        List<Map<String, Object>> probCells = (List<Map<String, Object>>) t1Row.get("problems");
        Map<String, Object> cellA = probCells.stream()
                .filter(p -> "pA".equals(p.get("problem_id")))
                .findFirst().orElseThrow();
        assertThat(cellA.get("solved")).isEqualTo(true);
        assertThat(cellA.get("num_judged")).isEqualTo(2); // 1 WA + 1 AC

        // 3. archived 态下调用 syncContest：0 次 OJ 请求且严禁回写 ContestScoreboardStoreService
        Contest archived = new Contest();
        archived.setId(402L);
        archived.setName("已归档赛");
        archived.setStatus("archived");
        archived.setOjConfigId(10L);
        archived.setOjContestId("dj-402");
        when(contestRepo.findById(402L)).thenReturn(Optional.of(archived));
        Map<String, Object> archivePayload = new LinkedHashMap<>();
        archivePayload.put("saved_at", "2026-12-10T15:00:00+08:00");
        archivePayload.put("rollcall", Map.of(
                "teams", List.of(Map.of("id", "t1", "name", "队伍一")),
                "problems", List.of(Map.of("id", "pA", "label", "A")),
                "submissions", List.of(),
                "meta", Map.of("freezeEnabled", false)
        ));
        when(archiveService.read(402L)).thenReturn(archivePayload);

        int callsBefore = callLog.size();
        rollcallService.syncContest(402L, false);
        assertThat(callLog).hasSize(callsBefore);
        assertThat(storeService.loadLatest(402L)).isEmpty();
    }

    // ==================== 维度 4：ContestScoreboardAutoRefreshScheduler 写穿滚榜与异常隔离 ====================

    @Test
    void scoreboardAutoRefreshSchedulerTriggersRollcallWriteThrough_andIsolatesRollcallExceptions() {
        ContestRepository contestRepo = mock(ContestRepository.class);
        ContestScoreboardStoreService storeService = new ContestScoreboardStoreService(props, plainMapper);
        ScoreboardService scoreboardService = mock(ScoreboardService.class);
        LiveTrackerSessionRepository liveTrackerRepo = mock(LiveTrackerSessionRepository.class);
        PlatformRollcallService rollcallService = mock(PlatformRollcallService.class);

        Contest c1 = new Contest();
        c1.setId(501L);
        c1.setName("赛一");
        c1.setStatus("running");
        c1.setOjConfigId(10L);
        c1.setOjContestId("dj-501");

        Contest c2 = new Contest();
        c2.setId(502L);
        c2.setName("赛二");
        c2.setStatus("running");
        c2.setOjConfigId(10L);
        c2.setOjContestId("dj-502");

        when(contestRepo.findAllByOrderByIdDesc()).thenReturn(List.of(c1, c2));
        when(liveTrackerRepo.findByModeAndAutoRefreshEnabledTrue("live")).thenReturn(List.of());

        Map<String, Object> sbPayload = new LinkedHashMap<>();
        sbPayload.put("rows", List.of(Map.of(
                "rank", 1, "team_id", "t1", "team_name", "Team 1",
                "num_solved", 1, "total_time", 15, "has_submitted", true, "submission_count", 1,
                "problems", List.of(Map.of("problem_id", "pA", "num_judged", 1, "num_pending", 0, "solved", true, "time", 15))
        )));
        sbPayload.put("problems", List.of(Map.of("id", "pA", "label", "A")));
        sbPayload.put("state", Map.of("started", "2026-12-10T09:00:00+08:00"));

        when(scoreboardService.buildScoreboardDataWithSubmissionTracking(501L)).thenReturn(sbPayload);
        when(scoreboardService.buildScoreboardDataWithSubmissionTracking(502L)).thenReturn(sbPayload);
        // 模拟 c1 写穿滚榜抛出异常
        doThrow(new RuntimeException("rollcall IO error"))
                .when(rollcallService).syncFromExternalRefresh(501L, "scoreboard_sync");

        ContestScoreboardAutoRefreshScheduler scheduler = new ContestScoreboardAutoRefreshScheduler(
                contestRepo, storeService, scoreboardService, liveTrackerRepo, rollcallService);

        scheduler.tick();

        // 两场比赛的榜单存储都必须落盘成功，异常被隔离且未中断后续场次
        assertThat(storeService.loadLatest(501L)).isPresent();
        assertThat(storeService.loadLatest(501L).get().meta().get("source")).isEqualTo("auto_refresh");
        assertThat(storeService.loadLatest(502L)).isPresent();
        assertThat(storeService.loadLatest(502L).get().meta().get("source")).isEqualTo("auto_refresh");

        verify(rollcallService, times(1)).syncFromExternalRefresh(501L, "scoreboard_sync");
        verify(rollcallService, times(1)).syncFromExternalRefresh(502L, "scoreboard_sync");
    }

    // ==================== 维度 7：LiveTrackerScheduler 遇到归档/已删除比赛自动停用并跳过拉 OJ ====================

    @Test
    void liveTrackerSchedulerAutoDisablesAndSkipsArchivedArchivingAndDeletedContests() {
        LiveTrackerSessionRepository sessionRepo = mock(LiveTrackerSessionRepository.class);
        LiveTrackerService trackerService = mock(LiveTrackerService.class);
        ContestRepository contestRepo = mock(ContestRepository.class);

        LocalDateTime dueTime = LocalDateTime.now(ZoneOffset.UTC).minusSeconds(30);
        LiveTrackerSession sArchived = buildLiveContestSession(1L, 601L, dueTime, dueTime, true, dueTime, false);
        LiveTrackerSession sArchiving = buildLiveContestSession(2L, 602L, dueTime, dueTime, true, dueTime, false);
        LiveTrackerSession sDeleted = buildLiveContestSession(3L, 603L, dueTime, dueTime, true, dueTime, false);
        LiveTrackerSession sRunning = buildLiveContestSession(4L, 604L, dueTime, dueTime, true, dueTime, false);

        when(sessionRepo.findByModeAndAutoRefreshEnabledTrue("live"))
                .thenReturn(List.of(sArchived, sArchiving, sDeleted, sRunning));
        when(sessionRepo.findByMode("replay")).thenReturn(List.of());

        Contest cArchived = new Contest();
        cArchived.setId(601L);
        cArchived.setStatus("archived");
        Contest cArchiving = new Contest();
        cArchiving.setId(602L);
        cArchiving.setStatus("archiving");
        Contest cRunning = new Contest();
        cRunning.setId(604L);
        cRunning.setStatus("running");

        when(contestRepo.findById(601L)).thenReturn(Optional.of(cArchived));
        when(contestRepo.findById(602L)).thenReturn(Optional.of(cArchiving));
        when(contestRepo.findById(603L)).thenReturn(Optional.empty()); // 已删除比赛
        when(contestRepo.findById(604L)).thenReturn(Optional.of(cRunning));

        LiveTrackerScheduler scheduler = new LiveTrackerScheduler(sessionRepo, trackerService, contestRepo);
        scheduler.tick();

        // 已归档 / 归档中 / 已删除比赛必须自动停用且绝不调用 syncSession
        verify(trackerService, times(1)).disableAutoRefreshForContest(601L);
        verify(trackerService, times(1)).disableAutoRefreshForContest(602L);
        verify(trackerService, times(1)).disableAutoRefreshForContest(603L);
        verify(trackerService, never()).syncSession(eq(1L), any(Boolean.class));
        verify(trackerService, never()).syncSession(eq(2L), any(Boolean.class));
        verify(trackerService, never()).syncSession(eq(3L), any(Boolean.class));

        // 正常进行中的比赛照常拉取
        verify(trackerService, never()).disableAutoRefreshForContest(604L);
        verify(trackerService, times(1)).syncSession(4L, true);
        verify(trackerService, times(1)).checkReminders(4L);
    }

    // ==================== 回归测试：VerdictPolicy / 赛前赛后过滤 / waiter 中断位 / 历史29字段反序列化 / 慢HTTP状态切换 ====================

    @Test
    @SuppressWarnings("unchecked")
    void verdictPolicyHandlesMissingKeysEmptyTypesCustomSolvedPendingAndScoreboardWindowFilter() {
        // 1. DEFAULT_JUDGEMENT_TYPES 全部显式包含 id/name/solved/penalty，且包含 SE(solved=false, penalty=false)
        assertThat(DomjudgeContestSnapshotFetcher.DEFAULT_JUDGEMENT_TYPES)
                .isNotEmpty()
                .allSatisfy(jt -> assertThat(jt).containsKeys("id", "name", "solved", "penalty"));
        assertThat(DomjudgeContestSnapshotFetcher.DEFAULT_JUDGEMENT_TYPES)
                .anySatisfy(jt -> {
                    assertThat(jt.get("id")).isEqualTo("SE");
                    assertThat(jt.get("solved")).isEqualTo(false);
                    assertThat(jt.get("penalty")).isEqualTo(false);
                });

        // 2. 空列表自动回退 DEFAULT_JUDGEMENT_TYPES：SE/CE/PE 不计罚时，WA/TLE 计罚时，AC 通过且不罚时，pending 不通过不罚时
        var defaultPolicy = DomjudgeContestSnapshotFetcher.resolveVerdictPolicy(List.of());
        assertThat(defaultPolicy.isSolved("AC")).isTrue();
        assertThat(defaultPolicy.isPenalty("AC")).isFalse();
        assertThat(defaultPolicy.isPenalty("WA")).isTrue();
        assertThat(defaultPolicy.isPenalty("TLE")).isTrue();
        assertThat(defaultPolicy.isPenalty("CE")).isFalse();
        assertThat(defaultPolicy.isPenalty("PE")).isFalse();
        assertThat(defaultPolicy.isPenalty("SE")).isFalse();
        assertThat(defaultPolicy.isSolved("")).isFalse();
        assertThat(defaultPolicy.isPenalty("")).isFalse();
        assertThat(defaultPolicy.isSolved(null)).isFalse();
        assertThat(defaultPolicy.isPenalty(null)).isFalse();

        // 3. 缺 penalty / solved 键的 WA 仍计罚时，缺 penalty 键的 NO/SE/PE/CE 不计罚时
        var partialPolicy = DomjudgeContestSnapshotFetcher.resolveVerdictPolicy(List.of(
                Map.of("id", "WA"),
                Map.of("id", "NO"),
                Map.of("id", "SE"),
                Map.of("id", "CUSTOM_AC", "solved", true),
                Map.of("id", "AC", "solved", false, "penalty", false)
        ));
        assertThat(partialPolicy.isSolved("WA")).isFalse();
        assertThat(partialPolicy.isPenalty("WA")).as("缺 penalty 键的 WA 必须计罚时").isTrue();
        assertThat(partialPolicy.isPenalty("NO")).as("缺 penalty 键的 NO 不计罚时").isFalse();
        assertThat(partialPolicy.isPenalty("SE")).as("缺 penalty 键的 SE 不计罚时").isFalse();
        assertThat(partialPolicy.isSolved("CUSTOM_AC")).as("solved 字段优先于 verdict ID").isTrue();
        assertThat(partialPolicy.isPenalty("CUSTOM_AC")).isFalse();
        assertThat(partialPolicy.isSolved("AC")).as("显式 solved=false 优先于 AC 名称").isFalse();
        assertThat(partialPolicy.isPenalty("UNKNOWN_ERR")).isTrue();
        assertThat(partialPolicy.isPenalty("CE")).isFalse();

        // 4. ScoreboardService.buildScoreboardFromLiveTrackerDataset 过滤赛前 (<0) 与赛后 (>durationSec) 提交
        ScoreboardService realSb = new ScoreboardService(
                mock(ContestRepository.class), mock(OjConfigRepository.class),
                mock(ContestAccountRepository.class), mock(RegistrationRepository.class),
                mock(RegistrationFormRepository.class), mock(GroupRoomMappingRepository.class),
                mock(SeatAssignmentRepository.class), mock(SeatRepository.class),
                mock(OjScoreboardFactory.class));
        LiveTrackerDataset ds = new LiveTrackerDataset(
                "窗口测试赛", "contest", 3600, 20, null, false, 1800, null,
                List.of(new LiveTrackerDataset.ProblemItem("pA", "A", "Alpha", "#ff0000")),
                List.of(new LiveTrackerDataset.TeamItem("t1", "队1", "t1", "东华", "本校", false, false,
                        null, null, null, null, null, null, "")),
                List.of(
                        new LiveTrackerDataset.SubmissionItem("pre", "t1", "pA", -60, "WA", false, true),
                        new LiveTrackerDataset.SubmissionItem("in", "t1", "pA", 600, "AC", true, false),
                        new LiveTrackerDataset.SubmissionItem("post", "t1", "pA", 3601, "WA", false, true)
                ),
                List.of()
        );
        Map<String, Object> sb = realSb.buildScoreboardFromLiveTrackerDataset(null, ds, null);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) sb.get("rows");
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("num_solved")).isEqualTo(1);
        assertThat(rows.get(0).get("total_time")).as("赛前 WA 不应计入罚时").isEqualTo(10);
        assertThat(rows.get(0).get("submission_count")).as("赛前与赛后提交不应计入有效提交数").isEqualTo(1);
    }

    @Test
    void leaderInterruptThrowsIoExceptionToWaiterWithoutPollutingWaiterInterruptFlag() throws Exception {
        String ojCid = "waiter-int-701";
        CountDownLatch leaderEntered = new CountDownLatch(1);
        CountDownLatch waiterQueued = new CountDownLatch(1);

        when(domjudgeClient.getJson(anyString(), anyString(), anyString(), anyString(), anyInt()))
                .thenAnswer(inv -> {
                    leaderEntered.countDown();
                    // 阻塞等待外部中断 leader 线程
                    new CountDownLatch(1).await();
                    return Map.of();
                });

        DomjudgeContestSnapshotFetcher fetcher = new DomjudgeContestSnapshotFetcher(domjudgeClient, 2000L);
        AtomicReference<Throwable> leaderErr = new AtomicReference<>();
        AtomicBoolean leaderInterruptedAfter = new AtomicBoolean(false);
        AtomicReference<Throwable> waiterErr = new AtomicReference<>();
        AtomicBoolean waiterInterruptedAfter = new AtomicBoolean(true);

        Thread leader = new Thread(() -> {
            try {
                fetcher.fetch(defaultOj, ojCid, true);
            } catch (Throwable t) {
                leaderErr.set(t);
            } finally {
                leaderInterruptedAfter.set(Thread.currentThread().isInterrupted());
            }
        }, "test-sf-leader");

        Thread waiter = new Thread(() -> {
            try {
                waiterQueued.countDown();
                fetcher.fetch(defaultOj, ojCid, true);
            } catch (Throwable t) {
                waiterErr.set(t);
            } finally {
                waiterInterruptedAfter.set(Thread.currentThread().isInterrupted());
            }
        }, "test-sf-waiter");

        leader.start();
        assertThat(leaderEntered.await(5, TimeUnit.SECONDS)).isTrue();

        waiter.start();
        assertThat(waiterQueued.await(5, TimeUnit.SECONDS)).isTrue();
        // 短暂等待 waiter 进入 future.get()
        Thread.sleep(60);

        // 仅中断 leader 线程
        leader.interrupt();
        leader.join(5000);
        waiter.join(5000);

        assertThat(leaderErr.get()).isInstanceOf(InterruptedException.class);
        assertThat(leaderInterruptedAfter.get()).as("leader 自身中断位必须恢复").isTrue();
        assertThat(waiterErr.get()).isInstanceOf(IOException.class);
        assertThat(waiterInterruptedAfter.get()).as("leader 被中断绝不能污染非中断 waiter 线程的中断位").isFalse();
    }

    @Test
    void legacy29FieldRollcallSnapshotJsonDeserializesBackwardCompatibly() throws Exception {
        String legacyJson = """
                {
                  "meta": {
                    "contest_id": 88,
                    "contest_name": "历史29字段比赛",
                    "contest_status": "finished",
                    "has_oj": true,
                    "oj_config_id": 10,
                    "oj_config_name": "校内 DOMjudge",
                    "oj_contest_id": "dj-88",
                    "has_snapshot": true,
                    "source": "oj_sync",
                    "saved_at": "2026-12-10T14:00:00+08:00",
                    "team_count": 2,
                    "problem_count": 3,
                    "pending_count": 1,
                    "pending_judgements": 0,
                    "freeze_enabled": true,
                    "freeze_minutes": 60,
                    "default_freeze_minutes": 60,
                    "auto_refresh_enabled": false,
                    "auto_refresh_interval_sec": 30,
                    "auto_stopped_reason": null,
                    "last_success_at": "2026-12-10T14:00:00+08:00",
                    "last_attempt_at": "2026-12-10T14:00:00+08:00",
                    "last_attempt_ok": true,
                    "last_error": null,
                    "data_revision": 7,
                    "has_raw_feed": true,
                    "has_rule_override": false,
                    "rule_override": null,
                    "default_rule_summary": {"freeze_minutes": 60}
                  },
                  "data": {
                    "schema": "rollboard/1",
                    "teams": [],
                    "problems": [],
                    "submissions": []
                  }
                }
                """;
        PlatformRollcallService.PlatformRollcallContent content =
                snakeMapper.readValue(legacyJson, PlatformRollcallService.PlatformRollcallContent.class);
        assertThat(content).isNotNull();
        assertThat(content.meta()).isNotNull();
        assertThat(content.meta().contestId()).isEqualTo(88L);
        assertThat(content.meta().contestName()).isEqualTo("历史29字段比赛");
        assertThat(content.meta().dataRevision()).isEqualTo(7L);
        assertThat(content.meta().delegatedToLiveTracker())
                .as("缺省 delegated_to_live_tracker 字段应向后兼容默认 false")
                .isFalse();
        assertThat(content.data()).containsEntry("schema", "rollboard/1");
    }

    @Test
    void platformRollcallSyncSkipsDiskWriteAndScoreboardWriteBackIfArchivedOrDeletedDuringHttpFetch() throws Exception {
        ContestRepository contestRepo = mock(ContestRepository.class);
        OjConfigRepository ojRepo = mock(OjConfigRepository.class);
        ContestArchiveService archiveService = mock(ContestArchiveService.class);
        ContestScoreboardStoreService storeService = new ContestScoreboardStoreService(props, plainMapper);

        ScoreboardService realSb = new ScoreboardService(
                contestRepo, ojRepo, mock(ContestAccountRepository.class), mock(RegistrationRepository.class),
                mock(RegistrationFormRepository.class), mock(GroupRoomMappingRepository.class),
                mock(SeatAssignmentRepository.class), mock(SeatRepository.class), mock(OjScoreboardFactory.class));
        when(ojRepo.findById(10L)).thenReturn(Optional.of(defaultOj));

        DomjudgeContestSnapshotFetcher fetcher = new DomjudgeContestSnapshotFetcher(domjudgeClient, 0L);
        RollcallSlotService slotService = new RollcallSlotService(props, plainMapper);
        OjDirectRollcallService directService = new OjDirectRollcallService(
                ojRepo, domjudgeClient, fetcher, new RollcallDataAssembler(plainMapper), slotService, plainMapper);
        PlatformRollcallService rollcallService = new PlatformRollcallService(
                contestRepo, ojRepo, realSb, directService, archiveService, props, snakeMapper,
                storeService, null, fetcher);

        // 场景 A：HTTP 拉取过程中比赛切换为 archived
        Contest cArchive = new Contest();
        cArchive.setId(701L);
        cArchive.setName("并发归档赛");
        cArchive.setStatus("running");
        cArchive.setOjConfigId(10L);
        cArchive.setOjContestId("dj-701");
        cArchive.setFreezeDuration("1:00:00");
        cArchive.setPenaltyTime(20);
        AtomicReference<Optional<Contest>> c701State = new AtomicReference<>(Optional.of(cArchive));
        when(contestRepo.findById(701L)).thenAnswer(inv -> c701State.get());

        // 场景 B：HTTP 拉取过程中比赛被删除
        Contest cDelete = new Contest();
        cDelete.setId(702L);
        cDelete.setName("并发删除赛");
        cDelete.setStatus("running");
        cDelete.setOjConfigId(10L);
        cDelete.setOjContestId("dj-702");
        cDelete.setFreezeDuration("1:00:00");
        cDelete.setPenaltyTime(20);
        AtomicReference<Optional<Contest>> c702State = new AtomicReference<>(Optional.of(cDelete));
        when(contestRepo.findById(702L)).thenAnswer(inv -> c702State.get());

        when(domjudgeClient.getJson(anyString(), anyString(), anyString(), anyString(), anyInt()))
                .thenAnswer(inv -> {
                    String url = inv.getArgument(3, String.class);
                    if (url.contains("/dj-701/judgements")) {
                        // 拉取最后一步瞬间比赛变为 archived
                        Contest archivedCopy = new Contest();
                        archivedCopy.setId(701L);
                        archivedCopy.setName("并发归档赛");
                        archivedCopy.setStatus("archived");
                        archivedCopy.setOjConfigId(10L);
                        archivedCopy.setOjContestId("dj-701");
                        c701State.set(Optional.of(archivedCopy));
                        return List.of(Map.of("id", "j1", "submission_id", "s1", "judgement_type_id", "AC", "valid", true));
                    }
                    if (url.contains("/dj-702/judgements")) {
                        // 拉取最后一步瞬间比赛已被删除
                        c702State.set(Optional.empty());
                        return List.of(Map.of("id", "j1", "submission_id", "s1", "judgement_type_id", "AC", "valid", true));
                    }
                    if (url.endsWith("/dj-701") || url.endsWith("/dj-702")) {
                        return Map.of("id", "dj", "name", "Race", "duration", "5:00:00", "penalty_time", 20);
                    }
                    if (url.endsWith("/state")) {
                        return Map.of("started", "2026-12-10T09:00:00+08:00");
                    }
                    if (url.endsWith("/problems")) {
                        return List.of(Map.of("id", "pA", "label", "A", "ordinal", 1));
                    }
                    if (url.endsWith("/groups")) {
                        return List.of(Map.of("id", "g1", "name", "Participants", "sortorder", 0, "hidden", false));
                    }
                    if (url.endsWith("/teams")) {
                        return List.of(Map.of("id", "t1", "name", "T1", "group_ids", List.of("g1")));
                    }
                    if (url.endsWith("/submissions")) {
                        return List.of(Map.of("id", "s1", "team_id", "t1", "problem_id", "pA", "contest_time", "0:10:00.000"));
                    }
                    return List.of();
                });

        // 场景 A：auto 模式返回 ok=false，绝不写盘、绝不反向写穿榜单
        Map<String, Object> archivedRes = rollcallService.syncContest(701L, true);
        assertThat(archivedRes).containsEntry("ok", false);
        assertThat(Files.exists(tempDir.resolve("701").resolve("resolver").resolve(PlatformRollcallService.SNAPSHOT_FILE)))
                .as("拉取期间归档绝不能写 rollcall-snapshot.json").isFalse();
        assertThat(Files.exists(tempDir.resolve("701").resolve("resolver").resolve(PlatformRollcallService.RAW_FEED_FILE)))
                .as("拉取期间归档绝不能写 rollcall-raw-feed.ndjson").isFalse();
        assertThat(storeService.loadLatest(701L))
                .as("拉取期间归档绝不能反向写穿榜单").isEmpty();

        // 场景 B：拉取期间比赛被删除 -> 手动同步抛 404 且绝不复活比赛目录、绝不反向写穿榜单
        assertThatThrownBy(() -> rollcallService.syncContest(702L, false))
                .isInstanceOf(com.contesthelper.exception.ApiException.class)
                .hasMessageContaining("比赛不存在");
        assertThat(Files.exists(tempDir.resolve("702")))
                .as("拉取期间删除比赛绝不能复活本地比赛目录").isFalse();
        assertThat(storeService.loadLatest(702L))
                .as("拉取期间删除比赛绝不能反向写穿榜单").isEmpty();
    }

    private LiveTrackerSession buildLiveContestSession(Long sessionId,
                                                       Long contestId,
                                                       LocalDateTime lastSyncAt,
                                                       LocalDateTime lastAttemptAt,
                                                       Boolean lastAttemptOk,
                                                       LocalDateTime createdAt,
                                                       boolean emergencyStopped) {
        LiveTrackerSession s = new LiveTrackerSession();
        s.setId(sessionId);
        s.setMode("live");
        s.setSourceType("contest");
        s.setContestId(contestId);
        s.setAutoRefreshEnabled(true);
        s.setAutoRefreshIntervalSec(10);
        s.setLastSyncAt(lastSyncAt);
        s.setLastAttemptAt(lastAttemptAt);
        s.setLastAttemptOk(lastAttemptOk);
        s.setCreatedAt(createdAt);
        if (emergencyStopped) {
            s.setBotConfig(new LinkedHashMap<>(Map.of("emergency_stopped", true)));
        } else {
            s.setBotConfig(new LinkedHashMap<>());
        }
        return s;
    }
}

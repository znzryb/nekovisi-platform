package com.contesthelper.service;

import com.contesthelper.config.AppProperties;
import com.contesthelper.exception.ApiException;
import com.contesthelper.model.Contest;
import com.contesthelper.model.OjConfig;
import com.contesthelper.repository.ContestRepository;
import com.contesthelper.repository.OjConfigRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 平台比赛滚榜服务（PlatformRollcallService）与后台静默调度器（PlatformRollcallAutoRefreshScheduler）
 * 独立自动化回归测试。
 */
class PlatformRollcallServiceAndSchedulerTest {

    @TempDir
    Path tempDir;

    private AppProperties props;
    private ObjectMapper snakeMapper;
    private ContestRepository contestRepo;
    private OjConfigRepository ojRepo;
    private ScoreboardService scoreboardService;
    private DomjudgeClient domjudgeClient;
    private ContestArchiveService archiveService;
    private OjDirectRollcallService directService;
    private PlatformRollcallService service;
    private PlatformRollcallAutoRefreshScheduler scheduler;
    private OjConfig defaultOj;

    @BeforeEach
    void setUp() {
        props = new AppProperties();
        props.setDataDir(tempDir.toString());

        snakeMapper = new ObjectMapper();
        snakeMapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

        contestRepo = mock(ContestRepository.class);
        ojRepo = mock(OjConfigRepository.class);
        scoreboardService = mock(ScoreboardService.class);
        domjudgeClient = mock(DomjudgeClient.class);
        archiveService = mock(ContestArchiveService.class);

        ObjectMapper plainMapper = new ObjectMapper();
        RollcallSlotService slotService = new RollcallSlotService(props, plainMapper);
        directService = new OjDirectRollcallService(
                ojRepo, domjudgeClient, new RollcallDataAssembler(plainMapper), slotService, plainMapper);

        service = new PlatformRollcallService(
                contestRepo, ojRepo, scoreboardService, directService, archiveService, props, snakeMapper);
        scheduler = new PlatformRollcallAutoRefreshScheduler(contestRepo, service);

        defaultOj = OjConfig.builder()
                .id(10L)
                .name("校内 DOMjudge")
                .baseUrl("http://127.0.0.1:18080/domjudge")
                .username("admin")
                .password("secret")
                .ojType("domjudge")
                .isActive(true)
                .build();
        when(ojRepo.findById(10L)).thenReturn(Optional.of(defaultOj));
        when(ojRepo.findAll()).thenReturn(List.of(defaultOj));
    }

    private Contest contest(Long id, String name, String status, Long ojConfigId, String ojContestId) {
        Contest c = new Contest();
        c.setId(id);
        c.setName(name);
        c.setPrefix("C" + id);
        c.setStatus(status);
        c.setFormId(1L);
        c.setOjConfigId(ojConfigId);
        c.setOjContestId(ojContestId);
        c.setFreezeDuration("1:00:00");
        c.setMedalConfig(new LinkedHashMap<>(Map.of(
                "mode", "count",
                "gold", 1,
                "silver", 0,
                "bronze", 0
        )));
        return c;
    }

    private void stubDomjudgeContest(String ojCid,
                                     Map<String, Object> state,
                                     boolean includePendingJudgement) throws Exception {
        String basePrefix = "/api/v4/contests/" + ojCid;

        when(domjudgeClient.getJson(anyString(), anyString(), anyString(), contains(basePrefix), anyInt()))
                .thenAnswer(inv -> {
                    String url = inv.getArgument(3, String.class);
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
                    if (url.contains("/scoreboard")) {
                        return Map.of("state", state, "rows", List.of());
                    }
                    if (url.endsWith("/state")) {
                        return state;
                    }
                    if (url.endsWith("/problems")) {
                        return List.of(
                                Map.of("id", "pA", "label", "A", "name", "Alpha", "ordinal", 1),
                                Map.of("id", "pB", "label", "B", "name", "Beta", "ordinal", 2)
                        );
                    }
                    if (url.endsWith("/groups")) {
                        return List.of(
                                Map.of("id", "dj-g1", "name", "Participants", "sortorder", 0, "hidden", false),
                                Map.of("id", "dj-jury", "name", "Jury", "sortorder", 99, "hidden", true)
                        );
                    }
                    if (url.endsWith("/teams")) {
                        return List.of(
                                Map.of("id", "t1", "name", "东华一队", "group_ids", List.of("dj-g1")),
                                Map.of("id", "t2", "name", "高年级打星队", "group_ids", List.of("dj-g1")),
                                Map.of("id", "t3", "name", "东华二队", "group_ids", List.of("dj-g1")),
                                Map.of("id", "t_jury", "name", "裁判队", "group_ids", List.of("dj-jury"))
                        );
                    }
                    if (url.endsWith("/judgement-types")) {
                        return List.of(
                                Map.of("id", "AC", "penalty", false),
                                Map.of("id", "WA", "penalty", true)
                        );
                    }
                    if (url.endsWith("/submissions")) {
                        List<Map<String, Object>> subs = new java.util.ArrayList<>();
                        subs.add(Map.of("id", "s1", "team_id", "t1", "problem_id", "pA", "contest_time", "0:30:00.000"));
                        subs.add(Map.of("id", "s2", "team_id", "t2", "problem_id", "pA", "contest_time", "0:20:00.000"));
                        subs.add(Map.of("id", "s3", "team_id", "t3", "problem_id", "pA", "contest_time", "4:20:00.000"));
                        if (includePendingJudgement) {
                            subs.add(Map.of("id", "s_pending", "team_id", "t1", "problem_id", "pB", "contest_time", "4:35:00.000"));
                        }
                        return subs;
                    }
                    if (url.endsWith("/judgements")) {
                        List<Map<String, Object>> juds = new java.util.ArrayList<>();
                        juds.add(Map.of("id", "j1", "submission_id", "s1", "judgement_type_id", "AC", "valid", true));
                        juds.add(Map.of("id", "j2", "submission_id", "s2", "judgement_type_id", "AC", "valid", true));
                        juds.add(Map.of("id", "j3", "submission_id", "s3", "judgement_type_id", "AC", "valid", true));
                        if (includePendingJudgement) {
                            Map<String, Object> pendingJ = new LinkedHashMap<>();
                            pendingJ.put("id", "j_pending");
                            pendingJ.put("submission_id", "s_pending");
                            pendingJ.put("judgement_type_id", null);
                            pendingJ.put("valid", true);
                            juds.add(pendingJ);
                        }
                        return juds;
                    }
                    return List.of();
                });

        when(domjudgeClient.getJson(anyString(), anyString(), anyString(), contains("/api/v4/organizations"), anyInt()))
                .thenReturn(List.of());
    }

    private static final String SAMPLE_CACHE_NDJSON = """
            {"type":"contest","id":"c-cache","data":{"id":"c-cache","name":"历史缓存赛","duration":"5:00:00.000","scoreboard_freeze_duration":"1:00:00.000","penalty_time":20}}
            {"type":"state","data":{"started":"2026-10-01T09:00:00+08:00","frozen":"2026-10-01T13:00:00+08:00","ended":"2026-10-01T14:00:00+08:00","finalized":"2026-10-01T14:10:00+08:00"}}
            {"type":"judgement-types","id":"AC","data":{"id":"AC","penalty":false}}
            {"type":"judgement-types","id":"WA","data":{"id":"WA","penalty":true}}
            {"type":"groups","id":"g1","data":{"id":"g1","name":"正式组","sortorder":0,"hidden":false}}
            {"type":"problems","id":"p1","data":{"id":"p1","label":"A","name":"Alpha","ordinal":1}}
            {"type":"teams","id":"t1","data":{"id":"t1","name":"缓存队伍一","group_ids":["g1"]}}
            {"type":"teams","id":"t2","data":{"id":"t2","name":"缓存队伍二","group_ids":["g1"]}}
            {"type":"submissions","id":"s1","data":{"id":"s1","team_id":"t1","problem_id":"p1","contest_time":"0:20:00.000"}}
            {"type":"judgements","id":"j1","data":{"id":"j1","submission_id":"s1","judgement_type_id":"AC"}}
            {"type":"submissions","id":"s2","data":{"id":"s2","team_id":"t2","problem_id":"p1","contest_time":"4:25:00.000"}}
            {"type":"judgements","id":"j2","data":{"id":"j2","submission_id":"s2","judgement_type_id":"AC"}}
            """;

    @Test
    void reusesResolverDirWithoutPollutingLegacyCacheAndLeavesNoTmpFiles() throws Exception {
        Contest c = contest(101L, "2026 新生正式赛", "running", 10L, "dj101");
        when(contestRepo.findById(101L)).thenReturn(Optional.of(c));
        when(scoreboardService.buildTeamGroupMapping(any(), anyList()))
                .thenReturn(new ScoreboardService.TeamGroupMapping(List.of(), Map.of()));
        when(scoreboardService.getStarredGroups(any())).thenReturn(Set.of());

        Map<String, Object> runningState = new LinkedHashMap<>();
        runningState.put("started", "2026-12-10T09:00:00+08:00");
        runningState.put("frozen", null);
        runningState.put("ended", null);
        runningState.put("finalized", null);
        stubDomjudgeContest("dj101", runningState, false);

        // 预先在 <contestId>/resolver/ 放旧榜单缓存文件
        Path resolverDir = tempDir.resolve("101").resolve("resolver");
        Files.createDirectories(resolverDir);
        String draftSentinel = "{\"sentinel\":\"draft-untouched\"}\n";
        String lastGoodSentinel = "{\"sentinel\":\"last-good-untouched\"}\n";
        String metaSentinel = "{\"last_sync_at\":\"2026-12-10T09:10:00+08:00\"}";
        Files.writeString(resolverDir.resolve(ScoreboardCacheService.DRAFT_EVENT_FEED), draftSentinel, StandardCharsets.UTF_8);
        Files.writeString(resolverDir.resolve(ScoreboardCacheService.LAST_GOOD_EVENT_FEED), lastGoodSentinel, StandardCharsets.UTF_8);
        Files.writeString(resolverDir.resolve("scoreboard-cache-meta.json"), metaSentinel, StandardCharsets.UTF_8);

        Map<String, Object> syncOut = service.syncContest(101L, false);
        PlatformRollcallService.PlatformRollcallMeta meta =
                (PlatformRollcallService.PlatformRollcallMeta) syncOut.get("meta");
        assertThat(meta.hasSnapshot()).isTrue();
        assertThat(meta.hasRawFeed()).isTrue();
        assertThat(meta.dataRevision()).isEqualTo(1L);
        assertThat(meta.source()).isEqualTo("oj_sync");

        // 1. 仅使用 <contestId>/resolver/，未创建平行目录
        try (Stream<Path> contestChildren = Files.list(tempDir.resolve("101"))) {
            List<String> names = contestChildren.map(p -> p.getFileName().toString()).toList();
            assertThat(names).containsExactly("resolver");
        }

        // 2. 新快照与 raw-feed 已落盘，且无 .tmp 残留
        assertThat(resolverDir.resolve(PlatformRollcallService.SNAPSHOT_FILE)).isRegularFile();
        assertThat(resolverDir.resolve(PlatformRollcallService.RAW_FEED_FILE)).isRegularFile();
        try (Stream<Path> files = Files.list(resolverDir)) {
            List<String> fileNames = files.map(p -> p.getFileName().toString()).toList();
            assertThat(fileNames).noneMatch(n -> n.endsWith(".tmp"));
        }

        // 3. 既有缓存文件完全零污染
        assertThat(Files.readString(resolverDir.resolve(ScoreboardCacheService.DRAFT_EVENT_FEED), StandardCharsets.UTF_8))
                .isEqualTo(draftSentinel);
        assertThat(Files.readString(resolverDir.resolve(ScoreboardCacheService.LAST_GOOD_EVENT_FEED), StandardCharsets.UTF_8))
                .isEqualTo(lastGoodSentinel);
        assertThat(Files.readString(resolverDir.resolve("scoreboard-cache-meta.json"), StandardCharsets.UTF_8))
                .isEqualTo(metaSentinel);
    }

    @Test
    @SuppressWarnings("unchecked")
    void inProgressTolerantSyncInheritsPlatformGroupsStarredFreezeAndMedals() throws Exception {
        Contest c = contest(102L, "2026 新生赛 · 赛中测试", "running", 10L, "dj102");
        when(contestRepo.findById(102L)).thenReturn(Optional.of(c));

        when(scoreboardService.buildTeamGroupMapping(any(), anyList())).thenReturn(
                new ScoreboardService.TeamGroupMapping(
                        List.of("新生组", "高年级组"),
                        Map.of("t1", "新生组", "t2", "高年级组", "t3", "新生组")
                )
        );
        when(scoreboardService.getStarredGroups(any())).thenReturn(Set.of("高年级组"));

        // 赛中态：ended == null, finalized == null，且包含 1 条未判提交
        Map<String, Object> inProgressState = new LinkedHashMap<>();
        inProgressState.put("started", "2026-12-10T09:00:00+08:00");
        inProgressState.put("frozen", null);
        inProgressState.put("ended", null);
        inProgressState.put("finalized", null);
        stubDomjudgeContest("dj102", inProgressState, true);

        Map<String, Object> res = service.syncContest(102L, false);
        assertThat(res.get("pending_judgements")).isEqualTo(1);
        assertThat(res.get("pending_count")).isEqualTo(1);

        PlatformRollcallService.PlatformRollcallMeta meta =
                (PlatformRollcallService.PlatformRollcallMeta) res.get("meta");
        assertThat(meta.pendingJudgements()).isEqualTo(1);
        assertThat(meta.freezeEnabled()).isTrue();
        assertThat(meta.freezeMinutes()).isEqualTo(60);
        assertThat(meta.defaultFreezeMinutes()).isEqualTo(60);
        assertThat(meta.teamCount()).isEqualTo(3); // Jury 隐藏组自动排除

        PlatformRollcallService.PlatformRollcallContent content = service.getContestRollcall(102L);
        List<Map<String, Object>> teams = (List<Map<String, Object>>) content.data().get("teams");
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        for (Map<String, Object> t : teams) {
            byId.put(String.valueOf(t.get("id")), t);
        }
        assertThat(byId).containsKeys("t1", "t2", "t3").doesNotContainKey("t_jury");
        assertThat(byId.get("t1").get("group")).isEqualTo("新生组");
        assertThat(byId.get("t1").get("starred")).isEqualTo(Boolean.FALSE);
        assertThat(byId.get("t2").get("group")).isEqualTo("高年级组");
        assertThat(byId.get("t2").get("starred")).isEqualTo(Boolean.TRUE);
        assertThat(byId.get("t3").get("group")).isEqualTo("新生组");
        assertThat(byId.get("t3").get("starred")).isEqualTo(Boolean.FALSE);

        // 奖牌继承 Contest.medalConfig (count: gold=1)，t2 打星不占奖牌，t1 拿金
        Map<String, Object> dataMeta = (Map<String, Object>) content.data().get("meta");
        Map<String, Object> medalsByTeam = (Map<String, Object>) dataMeta.get("medalsByTeam");
        assertThat(medalsByTeam.get("t1")).isEqualTo("gold");
        assertThat(medalsByTeam.get("t2")).isNull();
        assertThat(medalsByTeam.get("t3")).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void offlineRuleOverrideNeverMutatesContestDbPersistsAcrossSyncAndResetRestoresDefaults() throws Exception {
        Contest c = contest(103L, "2026 平台原赛名", "running", 10L, "dj103");
        String origName = c.getName();
        String origFreeze = c.getFreezeDuration();
        Map<String, Object> origMedal = new LinkedHashMap<>(c.getMedalConfig());

        when(contestRepo.findById(103L)).thenReturn(Optional.of(c));
        when(scoreboardService.buildTeamGroupMapping(any(), anyList())).thenReturn(
                new ScoreboardService.TeamGroupMapping(
                        List.of("新生组", "高年级组"),
                        Map.of("t1", "新生组", "t2", "高年级组", "t3", "新生组")
                )
        );
        when(scoreboardService.getStarredGroups(any())).thenReturn(Set.of("高年级组"));

        Map<String, Object> state = new LinkedHashMap<>();
        state.put("started", "2026-12-10T09:00:00+08:00");
        state.put("ended", null);
        state.put("finalized", null);
        stubDomjudgeContest("dj103", state, false);

        // 首次同步 -> rev=1
        service.syncContest(103L, false);

        // 1. 离线临时微调：改标题、改封榜 30 分钟、把高年级组从打星改为正式算奖、改为发 2 枚金牌
        List<OjDirectRollcallService.GroupRule> overrideRules = List.of(
                new OjDirectRollcallService.GroupRule("g-fresh", "新生组", "official", ""),
                new OjDirectRollcallService.GroupRule("g-senior", "高年级组", "official", "")
        );
        Map<String, Object> overrideMedal = Map.of("mode", "count", "gold", 2, "silver", 0, "bronze", 0);

        Map<String, Object> overrideOut = service.updateRuleOverride(
                103L, "现场自定义大屏标题", 30, overrideRules, true, overrideMedal);
        PlatformRollcallService.PlatformRollcallMeta m2 =
                (PlatformRollcallService.PlatformRollcallMeta) overrideOut.get("meta");

        assertThat(m2.dataRevision()).isEqualTo(2L);
        assertThat(m2.source()).isEqualTo("offline_recalc");
        assertThat(m2.hasRuleOverride()).isTrue();
        assertThat(m2.freezeMinutes()).isEqualTo(30);
        assertThat(m2.defaultFreezeMinutes()).isEqualTo(60);

        // 严禁修改 DB 中的 Contest
        verify(contestRepo, never()).save(any());
        assertThat(c.getName()).isEqualTo(origName);
        assertThat(c.getFreezeDuration()).isEqualTo(origFreeze);
        assertThat(c.getMedalConfig()).isEqualTo(origMedal);

        // 验证高年级组已变为正式队并获得金牌
        PlatformRollcallService.PlatformRollcallContent c2 = service.getContestRollcall(103L);
        List<Map<String, Object>> teams2 = (List<Map<String, Object>>) c2.data().get("teams");
        Map<String, Object> t2AfterOverride = teams2.stream()
                .filter(t -> "t2".equals(t.get("id"))).findFirst().orElseThrow();
        assertThat(t2AfterOverride.get("starred")).isEqualTo(Boolean.FALSE);
        Map<String, Object> medals2 = (Map<String, Object>) ((Map<String, Object>) c2.data().get("meta")).get("medalsByTeam");
        assertThat(medals2.get("t2")).isEqualTo("gold");
        assertThat(medals2.get("t1")).isEqualTo("gold");

        // 2. 再次 syncContest：必须保留并重套临时规则覆盖！
        Map<String, Object> resyncOut = service.syncContest(103L, false);
        PlatformRollcallService.PlatformRollcallMeta m3 =
                (PlatformRollcallService.PlatformRollcallMeta) resyncOut.get("meta");
        assertThat(m3.dataRevision()).isEqualTo(3L);
        assertThat(m3.hasRuleOverride()).isTrue();
        assertThat(m3.freezeMinutes()).isEqualTo(30);
        assertThat(m3.ruleOverride().get("title")).isEqualTo("现场自定义大屏标题");

        PlatformRollcallService.PlatformRollcallContent c3 = service.getContestRollcall(103L);
        Map<String, Object> t2AfterResync = ((List<Map<String, Object>>) c3.data().get("teams")).stream()
                .filter(t -> "t2".equals(t.get("id"))).findFirst().orElseThrow();
        assertThat(t2AfterResync.get("starred")).isEqualTo(Boolean.FALSE);

        // 3. 清除临时覆盖 -> 恢复平台默认配置并递增 data_revision
        Map<String, Object> resetOut = service.clearRuleOverride(103L);
        PlatformRollcallService.PlatformRollcallMeta m4 =
                (PlatformRollcallService.PlatformRollcallMeta) resetOut.get("meta");
        assertThat(m4.dataRevision()).isEqualTo(4L);
        assertThat(m4.hasRuleOverride()).isFalse();
        assertThat(m4.ruleOverride()).isNull();
        assertThat(m4.freezeMinutes()).isEqualTo(60);

        PlatformRollcallService.PlatformRollcallContent c4 = service.getContestRollcall(103L);
        Map<String, Object> t2AfterReset = ((List<Map<String, Object>>) c4.data().get("teams")).stream()
                .filter(t -> "t2".equals(t.get("id"))).findFirst().orElseThrow();
        assertThat(t2AfterReset.get("starred")).isEqualTo(Boolean.TRUE);
        verify(contestRepo, never()).save(any());
    }

    @Test
    void syncFailureProtectsOldSnapshotRawFeedRevisionAndAutoRefreshEnabled() throws Exception {
        Contest c = contest(104L, "断网保护测试赛", "running", 10L, "dj104");
        when(contestRepo.findById(104L)).thenReturn(Optional.of(c));
        when(scoreboardService.buildTeamGroupMapping(any(), anyList()))
                .thenReturn(new ScoreboardService.TeamGroupMapping(List.of(), Map.of()));
        when(scoreboardService.getStarredGroups(any())).thenReturn(Set.of());

        Map<String, Object> state = new LinkedHashMap<>();
        state.put("started", "2026-12-10T09:00:00+08:00");
        stubDomjudgeContest("dj104", state, false);

        service.syncContest(104L, false);
        service.updateAutoRefresh(104L, true, 30);

        PlatformRollcallService.PlatformRollcallContent before = service.getContestRollcall(104L);
        String rawFeedBefore = Files.readString(
                tempDir.resolve("104/resolver/" + PlatformRollcallService.RAW_FEED_FILE), StandardCharsets.UTF_8);

        // 模拟 OJ 断网超时
        when(domjudgeClient.getJson(anyString(), anyString(), anyString(), anyString(), anyInt()))
                .thenThrow(new IOException("Read timed out"));

        // 后台自动刷新失败：不抛错，返回 ok=false
        Map<String, Object> autoFail = service.syncContest(104L, true);
        assertThat(autoFail.get("ok")).isEqualTo(Boolean.FALSE);

        PlatformRollcallService.PlatformRollcallContent afterAutoFail = service.getContestRollcall(104L);
        assertThat(afterAutoFail.meta().dataRevision()).isEqualTo(before.meta().dataRevision());
        assertThat(afterAutoFail.meta().autoRefreshEnabled()).isTrue();
        assertThat(afterAutoFail.meta().lastAttemptOk()).isEqualTo(Boolean.FALSE);
        assertThat(afterAutoFail.meta().lastError()).isNotBlank();
        assertThat(afterAutoFail.meta().lastSuccessAt()).isEqualTo(before.meta().lastSuccessAt());
        assertThat(afterAutoFail.data()).isEqualTo(before.data());
        assertThat(Files.readString(
                tempDir.resolve("104/resolver/" + PlatformRollcallService.RAW_FEED_FILE), StandardCharsets.UTF_8))
                .isEqualTo(rawFeedBefore);

        // 手动同步失败：抛 502，同样不损坏旧快照/revision/开关
        assertThatThrownBy(() -> service.syncContest(104L, false))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getStatusCode()).isEqualTo(502));

        PlatformRollcallService.PlatformRollcallContent afterManualFail = service.getContestRollcall(104L);
        assertThat(afterManualFail.meta().dataRevision()).isEqualTo(before.meta().dataRevision());
        assertThat(afterManualFail.meta().autoRefreshEnabled()).isTrue();
        assertThat(afterManualFail.data()).isEqualTo(before.data());
    }

    @Test
    void finalizedWithZeroPendingAutoStopsWhileFinishedWithPendingOrUnfinalizedKeepsRunning() throws Exception {
        Contest c = contest(105L, "终态停机测试赛", "finished", 10L, "dj105");
        when(contestRepo.findById(105L)).thenReturn(Optional.of(c));
        when(scoreboardService.buildTeamGroupMapping(any(), anyList()))
                .thenReturn(new ScoreboardService.TeamGroupMapping(List.of(), Map.of()));
        when(scoreboardService.getStarredGroups(any())).thenReturn(Set.of());

        // finished 状态允许开启自动更新
        PlatformRollcallService.PlatformRollcallMeta enabledMeta = service.updateAutoRefresh(105L, true, 30);
        assertThat(enabledMeta.autoRefreshEnabled()).isTrue();

        // 1. ended 非空但 finalized 为空 -> 保持开启
        Map<String, Object> endedNotFinalized = new LinkedHashMap<>();
        endedNotFinalized.put("started", "2026-12-10T09:00:00+08:00");
        endedNotFinalized.put("ended", "2026-12-10T14:00:00+08:00");
        endedNotFinalized.put("finalized", null);
        stubDomjudgeContest("dj105", endedNotFinalized, false);

        PlatformRollcallService.PlatformRollcallMeta m1 =
                (PlatformRollcallService.PlatformRollcallMeta) service.syncContest(105L, false).get("meta");
        assertThat(m1.autoRefreshEnabled()).isTrue();
        assertThat(m1.autoStoppedReason()).isNull();

        // 2. finalized 非空但仍有 pending_judgements > 0 -> 保持开启
        Map<String, Object> finalizedWithPending = new LinkedHashMap<>();
        finalizedWithPending.put("started", "2026-12-10T09:00:00+08:00");
        finalizedWithPending.put("ended", "2026-12-10T14:00:00+08:00");
        finalizedWithPending.put("finalized", "2026-12-10T14:10:00+08:00");
        stubDomjudgeContest("dj105", finalizedWithPending, true);

        PlatformRollcallService.PlatformRollcallMeta m2 =
                (PlatformRollcallService.PlatformRollcallMeta) service.syncContest(105L, false).get("meta");
        assertThat(m2.pendingJudgements()).isEqualTo(1);
        assertThat(m2.autoRefreshEnabled()).isTrue();
        assertThat(m2.autoStoppedReason()).isNull();

        // 3. finalized 非空且 pending_judgements == 0 -> 自动停机 contest_finalized
        stubDomjudgeContest("dj105", finalizedWithPending, false);
        PlatformRollcallService.PlatformRollcallMeta m3 =
                (PlatformRollcallService.PlatformRollcallMeta) service.syncContest(105L, true).get("meta");
        assertThat(m3.pendingJudgements()).isEqualTo(0);
        assertThat(m3.autoRefreshEnabled()).isFalse();
        assertThat(m3.autoStoppedReason()).isEqualTo(PlatformRollcallService.AUTO_STOPPED_FINALIZED);
    }

    @Test
    void archivedAndArchivingNeverCallOjAndOfflineOverrideLeavesArchiveFinalJsonUntouched() throws Exception {
        Contest archived = contest(106L, "2025 已归档赛", "archived", 10L, "dj106");
        Contest archiving = contest(107L, "2026 归档中赛", "archiving", 10L, "dj107");
        when(contestRepo.findById(106L)).thenReturn(Optional.of(archived));
        when(contestRepo.findById(107L)).thenReturn(Optional.of(archiving));
        when(contestRepo.findAllByOrderByIdDesc()).thenReturn(List.of(archiving, archived));
        when(scoreboardService.getStarredGroups(any())).thenReturn(Set.of());

        RollcallDataAssembler.AssembleResult archivedBuilt = directService.assembleWithRules(
                SAMPLE_CACHE_NDJSON, "2025 已归档赛",
                new OjDirectRollcallService.DirectRuleConfig(60, List.of(), Map.of("mode", "count", "gold", 1)), 0);

        Map<String, Object> archivePayload = new LinkedHashMap<>();
        archivePayload.put("version", 1);
        archivePayload.put("contest_id", 106L);
        archivePayload.put("saved_at", "2026-10-01T15:00:00+08:00");
        archivePayload.put("freeze_enabled", true);
        archivePayload.put("event_feed", SAMPLE_CACHE_NDJSON);
        archivePayload.put("rollcall", archivedBuilt.data());

        Path archivePath = tempDir.resolve("106/archive/final.json");
        Files.createDirectories(archivePath.getParent());
        String archiveJsonOriginal = snakeMapper.writeValueAsString(archivePayload);
        Files.writeString(archivePath, archiveJsonOriginal, StandardCharsets.UTF_8);

        when(archiveService.read(106L)).thenReturn(archivePayload);
        when(archiveService.read(107L)).thenReturn(archivePayload);

        // 1. list / read / sync 均 0 次调用 OJ
        List<PlatformRollcallService.PlatformRollcallMeta> list = service.listContests();
        assertThat(list).hasSize(2);
        assertThat(list.get(0).source()).isEqualTo("archive");
        assertThat(list.get(1).source()).isEqualTo("archive");

        PlatformRollcallService.PlatformRollcallContent read = service.getContestRollcall(106L);
        assertThat(read.meta().source()).isEqualTo("archive");
        assertThat(read.meta().dataRevision()).isEqualTo(1L);
        assertThat(read.meta().autoRefreshEnabled()).isFalse();

        Map<String, Object> syncArchived = service.syncContest(106L, false);
        assertThat(((PlatformRollcallService.PlatformRollcallMeta) syncArchived.get("meta")).source())
                .isEqualTo("archive");
        Map<String, Object> syncArchiving = service.syncContest(107L, false);
        assertThat(((PlatformRollcallService.PlatformRollcallMeta) syncArchiving.get("meta")).source())
                .isEqualTo("archive");

        // 2. 拒绝 PUT /auto-refresh（400）
        assertThatThrownBy(() -> service.updateAutoRefresh(106L, true, 30))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getStatusCode()).isEqualTo(400));
        assertThatThrownBy(() -> service.updateAutoRefresh(107L, true, 30))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getStatusCode()).isEqualTo(400));

        // 3. 归档后做离线微调：data_revision 严格递增（1 -> 2），archive/final.json 字节完全不动
        Map<String, Object> overrideOut = service.updateRuleOverride(
                106L, "归档临时展演标题", 0, List.of(), true, null);
        PlatformRollcallService.PlatformRollcallMeta overrideMeta =
                (PlatformRollcallService.PlatformRollcallMeta) overrideOut.get("meta");
        assertThat(overrideMeta.source()).isEqualTo("archive_override");
        assertThat(overrideMeta.hasRuleOverride()).isTrue();
        assertThat(overrideMeta.dataRevision()).isEqualTo(2L);
        assertThat(Files.readString(archivePath, StandardCharsets.UTF_8)).isEqualTo(archiveJsonOriginal);

        // 读取返回 archive_override
        PlatformRollcallService.PlatformRollcallContent afterOverride = service.getContestRollcall(106L);
        assertThat(afterOverride.meta().source()).isEqualTo("archive_override");
        assertThat(afterOverride.meta().dataRevision()).isEqualTo(2L);

        // 清除微调恢复 archive，data_revision 继续递增（2 -> 3），archive/final.json 仍不动
        Map<String, Object> cleared = service.clearRuleOverride(106L);
        PlatformRollcallService.PlatformRollcallMeta clearedMeta =
                (PlatformRollcallService.PlatformRollcallMeta) cleared.get("meta");
        assertThat(clearedMeta.source()).isEqualTo("archive");
        assertThat(clearedMeta.hasRuleOverride()).isFalse();
        assertThat(clearedMeta.dataRevision()).isEqualTo(3L);
        assertThat(Files.readString(archivePath, StandardCharsets.UTF_8)).isEqualTo(archiveJsonOriginal);

        // 全程 0 次调用 DOMjudgeClient
        verifyNoInteractions(domjudgeClient);
    }

    @Test
    void resolverCacheFallbackLoadsLastGoodAndDraftOfflineWithoutSnapshot() throws Exception {
        Contest cLastGood = contest(108L, "历史 last-good 缓存赛", "finished", 10L, "dj108");
        Contest cDraft = contest(109L, "历史 draft 缓存赛", "running", 10L, "dj109");
        when(contestRepo.findById(108L)).thenReturn(Optional.of(cLastGood));
        when(contestRepo.findById(109L)).thenReturn(Optional.of(cDraft));
        when(contestRepo.findAllByOrderByIdDesc()).thenReturn(List.of(cDraft, cLastGood));
        when(scoreboardService.getStarredGroups(any())).thenReturn(Set.of());

        Path dir108 = tempDir.resolve("108/resolver");
        Files.createDirectories(dir108);
        Files.writeString(dir108.resolve(ScoreboardCacheService.LAST_GOOD_EVENT_FEED),
                SAMPLE_CACHE_NDJSON, StandardCharsets.UTF_8);

        Path dir109 = tempDir.resolve("109/resolver");
        Files.createDirectories(dir109);
        Files.writeString(dir109.resolve(ScoreboardCacheService.DRAFT_EVENT_FEED),
                SAMPLE_CACHE_NDJSON, StandardCharsets.UTF_8);

        PlatformRollcallService.PlatformRollcallContent r108 = service.getContestRollcall(108L);
        assertThat(r108.meta().hasSnapshot()).isTrue();
        assertThat(r108.meta().source()).isEqualTo("resolver_cache");
        assertThat(r108.meta().teamCount()).isEqualTo(2);
        assertThat(r108.data().get("schema")).isEqualTo("rollboard/1");

        PlatformRollcallService.PlatformRollcallContent r109 = service.getContestRollcall(109L);
        assertThat(r109.meta().hasSnapshot()).isTrue();
        assertThat(r109.meta().source()).isEqualTo("resolver_cache");
        assertThat(r109.meta().teamCount()).isEqualTo(2);

        List<PlatformRollcallService.PlatformRollcallMeta> listed = service.listContests();
        assertThat(listed).extracting(PlatformRollcallService.PlatformRollcallMeta::source)
                .containsExactly("resolver_cache", "resolver_cache");

        verifyNoInteractions(domjudgeClient);
    }

    @Test
    void schedulerTriggersDueContestsSwallowsFailuresAndDisablesArchived() throws Exception {
        // Contest 201: 到期（lastAttempt 90s 前, interval 30s） -> 触发刷新
        Contest c201 = contest(201L, "到期赛", "running", 10L, "dj201");
        // Contest 202: 未到期（lastAttempt 5s 前, interval 60s） -> 跳过
        Contest c202 = contest(202L, "未到期赛", "running", 10L, "dj202");
        // Contest 203: 到期但 OJ 抛异常 -> 静默吞掉不中断后续比赛且保持开关开启
        Contest c203 = contest(203L, "异常赛", "running", 10L, "dj203");
        // Contest 204: 已归档但磁盘曾开着 auto_refresh -> 自动关停并标记 contest_archived，0 次调 OJ
        Contest c204 = contest(204L, "归档自动关停赛", "archived", 10L, "dj204");

        when(contestRepo.findAllByOrderByIdDesc()).thenReturn(List.of(c203, c202, c201, c204));
        when(contestRepo.findById(201L)).thenReturn(Optional.of(c201));
        when(contestRepo.findById(202L)).thenReturn(Optional.of(c202));
        when(contestRepo.findById(203L)).thenReturn(Optional.of(c203));
        when(contestRepo.findById(204L)).thenReturn(Optional.of(c204));
        when(scoreboardService.buildTeamGroupMapping(any(), anyList()))
                .thenReturn(new ScoreboardService.TeamGroupMapping(List.of(), Map.of()));
        when(scoreboardService.getStarredGroups(any())).thenReturn(Set.of());

        String oldTs = OffsetDateTime.now(ZoneOffset.ofHours(8)).minusSeconds(90)
                .truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        String recentTs = OffsetDateTime.now(ZoneOffset.ofHours(8)).minusSeconds(5)
                .truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);

        writeStoredMeta(201L, "到期赛", "running", "dj201", true, 30, oldTs, 1L);
        writeStoredMeta(202L, "未到期赛", "running", "dj202", true, 60, recentTs, 1L);
        writeStoredMeta(203L, "异常赛", "running", "dj203", true, 30, oldTs, 1L);
        writeStoredMeta(204L, "归档自动关停赛", "archived", "dj204", true, 30, oldTs, 1L);

        Map<String, Object> runningState = new LinkedHashMap<>();
        runningState.put("started", "2026-12-10T09:00:00+08:00");
        stubDomjudgeContest("dj201", runningState, false);
        when(domjudgeClient.getJson(anyString(), anyString(), anyString(), contains("/contests/dj203"), anyInt()))
                .thenThrow(new IOException("OJ 503"));

        // 执行一次调度 tick：绝不抛错
        scheduler.tick();

        // 203 失败但不影响 201 成功刷新，且 203 保持开启
        PlatformRollcallService.PlatformRollcallMeta m203 = service.readStoredSnapshotMeta(203L).orElseThrow();
        assertThat(m203.autoRefreshEnabled()).isTrue();
        assertThat(m203.lastAttemptOk()).isEqualTo(Boolean.FALSE);
        assertThat(m203.dataRevision()).isEqualTo(1L);

        PlatformRollcallService.PlatformRollcallMeta m201 = service.readStoredSnapshotMeta(201L).orElseThrow();
        assertThat(m201.dataRevision()).isEqualTo(2L);
        assertThat(m201.source()).isEqualTo("auto_refresh");
        assertThat(m201.lastAttemptOk()).isEqualTo(Boolean.TRUE);

        // 202 未到期，未刷新
        PlatformRollcallService.PlatformRollcallMeta m202 = service.readStoredSnapshotMeta(202L).orElseThrow();
        assertThat(m202.dataRevision()).isEqualTo(1L);
        verify(domjudgeClient, never()).getJson(anyString(), anyString(), anyString(), contains("/contests/dj202"), anyInt());

        // 204 已归档 -> 自动关闭 auto_refresh_enabled 并标 contest_archived，0 次调 OJ
        PlatformRollcallService.PlatformRollcallMeta m204 = service.readStoredSnapshotMeta(204L).orElseThrow();
        assertThat(m204.autoRefreshEnabled()).isFalse();
        assertThat(m204.autoStoppedReason()).isEqualTo(PlatformRollcallService.AUTO_STOPPED_ARCHIVED);
        verify(domjudgeClient, never()).getJson(anyString(), anyString(), anyString(), contains("/contests/dj204"), anyInt());
    }

    @Test
    @SuppressWarnings("unchecked")
    void clearingTitleWithEmptyStringRevertsToContestName() throws Exception {
        Contest c = contest(110L, "2026 平台原始赛名", "running", 10L, "dj110");
        when(contestRepo.findById(110L)).thenReturn(Optional.of(c));
        when(scoreboardService.buildTeamGroupMapping(any(), anyList()))
                .thenReturn(new ScoreboardService.TeamGroupMapping(List.of(), Map.of()));
        when(scoreboardService.getStarredGroups(any())).thenReturn(Set.of());

        Map<String, Object> state = new LinkedHashMap<>();
        state.put("started", "2026-12-10T09:00:00+08:00");
        stubDomjudgeContest("dj110", state, false);

        service.syncContest(110L, false);

        // 先覆盖为自定义大屏标题
        service.updateRuleOverride(110L, true, "临时大屏标题", 30, List.of(), false, null);
        PlatformRollcallService.PlatformRollcallContent overridden = service.getContestRollcall(110L);
        assertThat(overridden.meta().ruleOverride().get("title")).isEqualTo("临时大屏标题");
        assertThat(((Map<String, Object>) overridden.data().get("meta")).get("title")).isEqualTo("临时大屏标题");

        // 不带 title 键（hasTitleKey=false）修改封榜 -> 保留已有自定义标题
        service.updateRuleOverride(110L, false, null, 45, List.of(), false, null);
        PlatformRollcallService.PlatformRollcallContent kept = service.getContestRollcall(110L);
        assertThat(kept.meta().ruleOverride().get("title")).isEqualTo("临时大屏标题");

        // 显式传空字符串 title=""（hasTitleKey=true） -> 还原为平台比赛原名
        service.updateRuleOverride(110L, true, "", 45, List.of(), false, null);
        PlatformRollcallService.PlatformRollcallContent reverted = service.getContestRollcall(110L);
        assertThat(reverted.meta().ruleOverride().get("title")).isEqualTo("2026 平台原始赛名");
        assertThat(((Map<String, Object>) reverted.data().get("meta")).get("title")).isEqualTo("2026 平台原始赛名");
    }

    @Test
    @SuppressWarnings("unchecked")
    void unStarringPlatformGroupReflectsImmediatelyInListAndClearRuleOverrideWithoutSticking() throws Exception {
        Contest c = contest(111L, "取消打星立即生效测试赛", "running", 10L, "dj111");
        when(contestRepo.findById(111L)).thenReturn(Optional.of(c));
        when(contestRepo.findAllByOrderByIdDesc()).thenReturn(List.of(c));
        when(scoreboardService.buildTeamGroupMapping(any(), anyList())).thenReturn(
                new ScoreboardService.TeamGroupMapping(
                        List.of("新生组", "高年级组"),
                        Map.of("t1", "新生组", "t2", "高年级组", "t3", "新生组")
                )
        );
        when(scoreboardService.getStarredGroups(any())).thenReturn(Set.of("高年级组"));

        Map<String, Object> state = new LinkedHashMap<>();
        state.put("started", "2026-12-10T09:00:00+08:00");
        stubDomjudgeContest("dj111", state, false);

        // 初始同步时「高年级组」为打星
        service.syncContest(111L, false);
        PlatformRollcallService.PlatformRollcallMeta beforeUnstar = service.listContests().get(0);
        List<Map<String, Object>> groupsBefore =
                (List<Map<String, Object>>) beforeUnstar.defaultRuleSummary().get("groups");
        Map<String, Object> seniorBefore = groupsBefore.stream()
                .filter(g -> "高年级组".equals(g.get("name"))).findFirst().orElseThrow();
        assertThat(seniorBefore.get("role")).isEqualTo("starred");
        assertThat(seniorBefore.get("starred")).isEqualTo(Boolean.TRUE);

        // 在「比赛管理」取消「高年级组」打星
        when(scoreboardService.getStarredGroups(any())).thenReturn(Set.of());

        // 1. listContests() 立即反映为 official（不再粘滞旧 starred）
        PlatformRollcallService.PlatformRollcallMeta afterUnstarList = service.listContests().get(0);
        List<Map<String, Object>> groupsAfterList =
                (List<Map<String, Object>>) afterUnstarList.defaultRuleSummary().get("groups");
        Map<String, Object> seniorAfterList = groupsAfterList.stream()
                .filter(g -> "高年级组".equals(g.get("name"))).findFirst().orElseThrow();
        assertThat(seniorAfterList.get("role")).isEqualTo("official");
        assertThat(seniorAfterList.get("starred")).isEqualTo(Boolean.FALSE);

        // 2. clearRuleOverride() 离线重算也立即反映为 official，t2.starred == false
        service.clearRuleOverride(111L);
        PlatformRollcallService.PlatformRollcallContent afterReset = service.getContestRollcall(111L);
        List<Map<String, Object>> teamsAfterReset = (List<Map<String, Object>>) afterReset.data().get("teams");
        Map<String, Object> t2 = teamsAfterReset.stream()
                .filter(t -> "t2".equals(t.get("id"))).findFirst().orElseThrow();
        assertThat(t2.get("starred")).isEqualTo(Boolean.FALSE);
        List<Map<String, Object>> groupsAfterReset =
                (List<Map<String, Object>>) afterReset.meta().defaultRuleSummary().get("groups");
        Map<String, Object> seniorAfterReset = groupsAfterReset.stream()
                .filter(g -> "高年级组".equals(g.get("name"))).findFirst().orElseThrow();
        assertThat(seniorAfterReset.get("role")).isEqualTo("official");
    }

    @Test
    void listContestsHitsDerivedMetaCacheForUnchangedArchiveAndResolverCache() throws Exception {
        OjDirectRollcallService directSpy = spy(directService);
        PlatformRollcallService cachedService = new PlatformRollcallService(
                contestRepo, ojRepo, scoreboardService, directSpy, archiveService, props, snakeMapper);

        Contest archived = contest(112L, "归档缓存命中赛", "archived", 10L, "dj112");
        Contest cacheFallback = contest(113L, "历史缓存命中赛", "finished", 10L, "dj113");
        when(contestRepo.findAllByOrderByIdDesc()).thenReturn(List.of(cacheFallback, archived));
        when(scoreboardService.getStarredGroups(any())).thenReturn(Set.of());

        RollcallDataAssembler.AssembleResult built = directService.assembleWithRules(
                SAMPLE_CACHE_NDJSON, "归档缓存命中赛",
                new OjDirectRollcallService.DirectRuleConfig(60, List.of(), Map.of("mode", "count", "gold", 1)), 0);
        Map<String, Object> archivePayload = new LinkedHashMap<>();
        archivePayload.put("version", 1);
        archivePayload.put("contest_id", 112L);
        archivePayload.put("saved_at", "2026-10-01T15:00:00+08:00");
        archivePayload.put("freeze_enabled", true);
        archivePayload.put("event_feed", SAMPLE_CACHE_NDJSON);
        archivePayload.put("rollcall", built.data());
        Path archivePath = tempDir.resolve("112/archive/final.json");
        Files.createDirectories(archivePath.getParent());
        Files.writeString(archivePath, snakeMapper.writeValueAsString(archivePayload), StandardCharsets.UTF_8);
        when(archiveService.read(112L)).thenReturn(archivePayload);

        Path cachePath = tempDir.resolve("113/resolver/" + ScoreboardCacheService.LAST_GOOD_EVENT_FEED);
        Files.createDirectories(cachePath.getParent());
        Files.writeString(cachePath, SAMPLE_CACHE_NDJSON, StandardCharsets.UTF_8);

        // 连续两次 listContests()，底层文件未变 -> 命中派生缓存
        List<PlatformRollcallService.PlatformRollcallMeta> first = cachedService.listContests();
        List<PlatformRollcallService.PlatformRollcallMeta> second = cachedService.listContests();
        assertThat(first).hasSize(2);
        assertThat(second).hasSize(2);
        assertThat(second.get(0).source()).isEqualTo("resolver_cache");
        assertThat(second.get(1).source()).isEqualTo("archive");

        // archive 的 archives.read 与 resolver_cache 的 assembleWithRules 均仅触发 1 次
        verify(archiveService, times(1)).read(112L);
        verify(directSpy, times(1)).assembleWithRules(anyString(), anyString(), any(), anyInt());

        // 修改 resolver 缓存文件内容（改变指纹） -> 缓存失效重新组装 1 次
        Files.writeString(cachePath, SAMPLE_CACHE_NDJSON + "\n", StandardCharsets.UTF_8);
        cachedService.listContests();
        verify(directSpy, times(2)).assembleWithRules(anyString(), anyString(), any(), anyInt());
        verify(archiveService, times(1)).read(112L);
    }

    private void writeStoredMeta(Long contestId, String name, String status, String ojCid,
                                 boolean autoEnabled, int intervalSec, String lastAttemptAt, long rev) throws Exception {
        PlatformRollcallService.PlatformRollcallMeta meta = new PlatformRollcallService.PlatformRollcallMeta(
                contestId, name, status, true, 10L, "校内 DOMjudge", ojCid,
                true, "oj_sync", lastAttemptAt,
                2, 1, 1, 0,
                true, 60, 60,
                autoEnabled, intervalSec, null,
                lastAttemptAt, lastAttemptAt, Boolean.TRUE, null,
                rev, true, false, null, Map.of()
        );
        Map<String, Object> stubData = Map.of("schema", "rollboard/1", "meta", Map.of(), "teams", List.of(), "problems", List.of());
        Path p = tempDir.resolve(contestId + "/resolver/" + PlatformRollcallService.SNAPSHOT_FILE);
        Files.createDirectories(p.getParent());
        Files.writeString(p, snakeMapper.writeValueAsString(
                new PlatformRollcallService.PlatformRollcallContent(meta, stubData)), StandardCharsets.UTF_8);
    }
}

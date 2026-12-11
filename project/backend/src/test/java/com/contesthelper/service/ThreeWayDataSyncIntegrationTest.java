package com.contesthelper.service;

import com.contesthelper.config.AppProperties;
import com.contesthelper.model.Contest;
import com.contesthelper.model.ContestAccount;
import com.contesthelper.model.LiveTrackerSession;
import com.contesthelper.model.OjConfig;
import com.contesthelper.model.Registration;
import com.contesthelper.model.RegistrationForm;
import com.contesthelper.repository.ContestAccountRepository;
import com.contesthelper.repository.ContestRepository;
import com.contesthelper.repository.OjConfigRepository;
import com.contesthelper.repository.RegistrationFormRepository;
import com.contesthelper.repository.RegistrationRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 端到端集成测试（真实 Spring Bean 装配 + 内嵌 Fake DOMjudge HTTP Server）：
 * <ul>
 *   <li>维度 1：LiveTracker → 榜单 + 滚榜双写穿 & SHA-256 指纹防抖 & 新增 AC 递增 revision</li>
 *   <li>维度 2：离线 rule_override（title/freeze_minutes/group_rules/medal_config）与 auto_refresh_enabled=false 保护</li>
 *   <li>维度 6：judgement-types 非罚时精度（PE/NO/SE penalty=false，WA penalty=true）</li>
 *   <li>维度 7：archiving / archived 比赛严格拦截 LiveTracker 写穿榜单与滚榜</li>
 * </ul>
 */
@SpringBootTest
@ActiveProfiles("test")
class ThreeWayDataSyncIntegrationTest {

    @Autowired private LiveTrackerService liveTrackerService;
    @Autowired private PlatformRollcallService platformRollcallService;
    @Autowired private ContestScoreboardStoreService scoreboardStoreService;
    @Autowired private DomjudgeContestSnapshotFetcher snapshotFetcher;
    @Autowired private ContestRepository contests;
    @Autowired private RegistrationFormRepository forms;
    @Autowired private RegistrationRepository registrations;
    @Autowired private ContestAccountRepository contestAccounts;
    @Autowired private OjConfigRepository ojConfigs;
    @Autowired private AppProperties appProperties;
    @Autowired private ObjectMapper objectMapper;

    private final List<Long> createdSessionIds = new ArrayList<>();
    private final List<Long> createdContestIds = new ArrayList<>();
    private final List<Long> createdFormIds = new ArrayList<>();
    private final List<Long> createdOjIds = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (Long sid : createdSessionIds) {
            try { liveTrackerService.deleteSession(sid); } catch (Exception ignored) {}
        }
        createdSessionIds.clear();
        for (Long cid : createdContestIds) {
            try { platformRollcallService.cleanupMemoryForContest(cid); } catch (Exception ignored) {}
            try { contestAccounts.deleteByContestId(cid); } catch (Exception ignored) {}
            try { contests.deleteById(cid); } catch (Exception ignored) {}
            cleanupContestDir(cid);
        }
        createdContestIds.clear();
        for (Long fid : createdFormIds) {
            try { registrations.deleteByFormId(fid); } catch (Exception ignored) {}
            try { forms.deleteById(fid); } catch (Exception ignored) {}
        }
        createdFormIds.clear();
        for (Long oid : createdOjIds) {
            try { ojConfigs.deleteById(oid); } catch (Exception ignored) {}
        }
        createdOjIds.clear();
    }

    private void cleanupContestDir(Long contestId) {
        Path dir = appProperties.dataDirPath().resolve(String.valueOf(contestId));
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }

    private static void respondJson(HttpExchange exchange, int code, Object payload, ObjectMapper mapper) throws IOException {
        byte[] bytes = mapper.writeValueAsBytes(payload);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(code, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private record Fixture(Contest contest, OjConfig oj) {}

    private Fixture createFixture(String status, String ojBaseUrl, String ojCid) {
        LocalDateTime now = LocalDateTime.now();

        RegistrationForm form = new RegistrationForm();
        form.setName("tw-sync-" + System.nanoTime());
        form.setFields(List.of(Map.of("key", "name", "label", "姓名", "type", "text", "required", true)));
        Map<String, Object> sourceGroups = new LinkedHashMap<>();
        sourceGroups.put("raw_main", "本校正式组");
        sourceGroups.put("raw_guest", "外校打星组");
        form.setSourceGroups(sourceGroups);
        form.setStarredGroups(List.of("外校打星组"));
        form.setCreatedAt(now);
        form.setUpdatedAt(now);
        form = forms.save(form);
        createdFormIds.add(form.getId());

        Registration reg1 = new Registration();
        reg1.setFormId(form.getId());
        reg1.setSource("raw_main");
        reg1.setData(new LinkedHashMap<>(Map.of("name", "正式选手甲")));
        reg1.setCreatedAt(now);
        reg1.setUpdatedAt(now);
        reg1 = registrations.save(reg1);

        Registration reg2 = new Registration();
        reg2.setFormId(form.getId());
        reg2.setSource("raw_guest");
        reg2.setData(new LinkedHashMap<>(Map.of("name", "打星选手乙")));
        reg2.setCreatedAt(now);
        reg2.setUpdatedAt(now);
        reg2 = registrations.save(reg2);

        OjConfig oj = OjConfig.builder()
                .name("oj-" + System.nanoTime())
                .baseUrl(ojBaseUrl)
                .username("admin")
                .password("pass")
                .ojType("domjudge")
                .isActive(true)
                .createdAt(now)
                .updatedAt(now)
                .build();
        oj = ojConfigs.save(oj);
        createdOjIds.add(oj.getId());

        Contest c = new Contest();
        c.setName("2026 三方互通集成赛");
        c.setPrefix("TW" + (Math.abs(System.nanoTime()) % 100000));
        c.setStatus(status);
        c.setFormId(form.getId());
        c.setOjConfigId(oj.getId());
        c.setOjContestId(ojCid);
        c.setPasswordLength(10);
        c.setDuration("5:00:00");
        c.setFreezeDuration("1:00:00");
        c.setPenaltyTime(20);
        c.setIsPublic(true);
        c.setExportFields(new ArrayList<>());
        c.setMedalConfig(new LinkedHashMap<>(Map.of("mode", "count", "gold", 1, "silver", 1, "bronze", 1)));
        c.setCreatedAt(now);
        c.setUpdatedAt(now);
        c = contests.save(c);
        createdContestIds.add(c.getId());

        ContestAccount a1 = new ContestAccount();
        a1.setContestId(c.getId());
        a1.setAccountType("contest");
        a1.setUsername("team_a");
        a1.setPassword("pwd1234567");
        a1.setDisplayName("正式队A");
        a1.setRegistrationId(reg1.getId());
        a1.setPushStatus("pushed");
        a1.setCreatedAt(now);
        contestAccounts.save(a1);

        ContestAccount a2 = new ContestAccount();
        a2.setContestId(c.getId());
        a2.setAccountType("contest");
        a2.setUsername("team_b");
        a2.setPassword("pwd1234567");
        a2.setDisplayName("打星队B");
        a2.setRegistrationId(reg2.getId());
        a2.setPushStatus("pushed");
        a2.setCreatedAt(now);
        contestAccounts.save(a2);

        return new Fixture(c, oj);
    }

    private LiveTrackerSession createContestLiveSession(Long contestId) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("source_type", "contest");
        req.put("contest_id", contestId);
        req.put("mode", "live");
        req.put("catchup_mode", "all");
        req.put("auto_refresh_enabled", false);
        LiveTrackerSession s = liveTrackerService.createSession(req);
        createdSessionIds.add(s.getId());
        return s;
    }

    private HttpServer startFakeDomjudge(String cid,
                                         AtomicReference<Map<String, Object>> stateRef,
                                         List<Map<String, Object>> judgementTypes,
                                         List<Map<String, Object>> submissions,
                                         List<Map<String, Object>> judgements) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v4/contests/" + cid + "/problems", ex -> respondJson(ex, 200, List.of(
                Map.of("id", "pA", "label", "A", "name", "Problem A", "ordinal", 1, "rgb", "#ff0000"),
                Map.of("id", "pB", "label", "B", "name", "Problem B", "ordinal", 2, "rgb", "#00ff00")
        ), objectMapper));
        server.createContext("/api/v4/contests/" + cid + "/groups", ex -> respondJson(ex, 200, List.of(
                Map.of("id", "g_part", "name", "Participants", "hidden", false, "sortorder", 0)
        ), objectMapper));
        server.createContext("/api/v4/organizations", ex -> respondJson(ex, 200, List.of(
                Map.of("id", "org1", "name", "东华大学")
        ), objectMapper));
        server.createContext("/api/v4/contests/" + cid + "/teams", ex -> respondJson(ex, 200, List.of(
                Map.of("id", "team_a", "name", "正式队A", "display_name", "team_a",
                        "organization_id", "org1", "group_ids", List.of("g_part"), "hidden", false),
                Map.of("id", "team_b", "name", "打星队B", "display_name", "team_b",
                        "organization_id", "org1", "group_ids", List.of("g_part"), "hidden", false)
        ), objectMapper));
        server.createContext("/api/v4/contests/" + cid + "/state", ex -> respondJson(ex, 200, stateRef.get(), objectMapper));
        server.createContext("/api/v4/contests/" + cid + "/judgement-types", ex -> respondJson(ex, 200, judgementTypes, objectMapper));
        server.createContext("/api/v4/contests/" + cid + "/submissions", ex -> respondJson(ex, 200, new ArrayList<>(submissions), objectMapper));
        server.createContext("/api/v4/contests/" + cid + "/judgements", ex -> respondJson(ex, 200, new ArrayList<>(judgements), objectMapper));
        server.createContext("/api/v4/contests/" + cid, ex -> respondJson(ex, 200, Map.of(
                "id", cid,
                "name", "2026 三方互通集成赛",
                "formal_name", "2026 三方互通集成赛",
                "start_time", "2026-12-10T09:00:00+08:00",
                "duration", "5:00:00.000",
                "scoreboard_freeze_duration", "1:00:00.000",
                "penalty_time", 20
        ), objectMapper));
        server.start();
        return server;
    }

    // ==================== 维度 1：LiveTracker → 榜单 + 滚榜双写穿 & 指纹防抖 & 新增 AC 递增 ====================

    @Test
    @SuppressWarnings("unchecked")
    void liveTrackerDualWriteThroughAndFingerprintDebounceAndNewAcRefresh() throws Exception {
        String cid = "tw-debounce-1";
        AtomicReference<Map<String, Object>> stateRef = new AtomicReference<>(
                Map.of("started", "2026-12-10T09:00:00+08:00"));
        List<Map<String, Object>> jt = List.of(
                Map.of("id", "AC", "penalty", false, "solved", true),
                Map.of("id", "WA", "penalty", true, "solved", false)
        );
        List<Map<String, Object>> subs = new CopyOnWriteArrayList<>(List.of(
                Map.of("id", "s1", "team_id", "team_a", "problem_id", "pA", "contest_time", "0:20:00.000")
        ));
        List<Map<String, Object>> juds = new CopyOnWriteArrayList<>(List.of(
                Map.of("id", "j1", "submission_id", "s1", "judgement_type_id", "AC", "valid", true)
        ));

        HttpServer fakeDj = startFakeDomjudge(cid, stateRef, jt, subs, juds);
        try {
            String baseUrl = "http://127.0.0.1:" + fakeDj.getAddress().getPort();
            Fixture fx = createFixture("running", baseUrl, cid);
            Long contestId = fx.contest().getId();
            LiveTrackerSession session = createContestLiveSession(contestId);

            // 1. 首次同步：同时生成最新榜单（source="live_tracker"）与滚榜离线快照（source="live_tracker", dataRevision=1）
            liveTrackerService.syncSession(session.getId(), true);

            var sb1 = scoreboardStoreService.loadLatest(contestId);
            assertThat(sb1).isPresent();
            assertThat(sb1.get().meta().get("source")).isEqualTo("live_tracker");

            var rc1 = platformRollcallService.getContestRollcall(contestId);
            assertThat(rc1.meta().hasSnapshot()).isTrue();
            assertThat(rc1.meta().hasRawFeed()).isTrue();
            assertThat(rc1.meta().source()).isEqualTo("live_tracker");
            assertThat(rc1.meta().dataRevision()).isEqualTo(1L);
            assertThat(rc1.meta().pendingCount()).isEqualTo(0);

            // 记录磁盘文件并回拨修改时间，以便精确验证“无变化不重写文件”
            Path resolverDir = appProperties.dataDirPath().resolve(String.valueOf(contestId)).resolve("resolver");
            Path snapshotFile = resolverDir.resolve(PlatformRollcallService.SNAPSHOT_FILE);
            Path rawFeedFile = resolverDir.resolve(PlatformRollcallService.RAW_FEED_FILE);
            FileTime sentinelTime = FileTime.from(Instant.now().minusSeconds(30));
            Files.setLastModifiedTime(snapshotFile, sentinelTime);
            Files.setLastModifiedTime(rawFeedFile, sentinelTime);
            String snapshotContentBefore = Files.readString(snapshotFile);

            // 2. DOMjudge 提交与状态未变化：
            // 2a. 直接调用 ingestExternalRawSnapshot 必须返回 false、不递增 dataRevision、不重写文件
            var sameSnap = snapshotFetcher.fetch(fx.oj(), cid, true);
            boolean ingestedSame = platformRollcallService.ingestExternalRawSnapshot(contestId, sameSnap, "live_tracker");
            assertThat(ingestedSame).isFalse();
            assertThat(platformRollcallService.getContestRollcall(contestId).meta().dataRevision()).isEqualTo(1L);
            assertThat(Files.getLastModifiedTime(snapshotFile)).isEqualTo(sentinelTime);
            assertThat(Files.getLastModifiedTime(rawFeedFile)).isEqualTo(sentinelTime);

            // 2b. 再次完整调用 liveTrackerService.syncSession -> 同样命中指纹防抖，不递增 dataRevision、不重写滚榜文件
            liveTrackerService.syncSession(session.getId(), true);
            assertThat(platformRollcallService.getContestRollcall(contestId).meta().dataRevision()).isEqualTo(1L);
            assertThat(Files.getLastModifiedTime(snapshotFile)).isEqualTo(sentinelTime);
            assertThat(Files.readString(snapshotFile)).isEqualTo(snapshotContentBefore);

            // 3. 新增封榜期 AC 后再次同步：dataRevision 递增为 2，新 AC 立即反映在滚榜与榜单快照中
            subs.add(Map.of("id", "s2", "team_id", "team_a", "problem_id", "pB", "contest_time", "4:25:00.000"));
            juds.add(Map.of("id", "j2", "submission_id", "s2", "judgement_type_id", "AC", "valid", true));

            liveTrackerService.syncSession(session.getId(), true);

            var rc2 = platformRollcallService.getContestRollcall(contestId);
            assertThat(rc2.meta().dataRevision()).isEqualTo(2L);
            assertThat(rc2.meta().source()).isEqualTo("live_tracker");
            assertThat(rc2.meta().pendingCount()).isEqualTo(1); // 4:25:00 落在最后 1 小时封榜期
            assertThat(Files.getLastModifiedTime(snapshotFile)).isGreaterThan(sentinelTime);

            List<Map<String, Object>> pendingSubs = (List<Map<String, Object>>) rc2.data().get("submissions");
            assertThat(pendingSubs).hasSize(1);
            assertThat(pendingSubs.get(0).get("teamId")).isEqualTo("team_a");
            assertThat(pendingSubs.get(0).get("problemId")).isEqualTo("B");
            assertThat(pendingSubs.get(0).get("verdict")).isEqualTo("AC");

            // 榜单也同步更新为 2 题 AC
            var sb2 = scoreboardStoreService.loadLatest(contestId).orElseThrow();
            List<Map<String, Object>> rows2 = (List<Map<String, Object>>) sb2.scoreboard().get("rows");
            Map<String, Object> teamARow = rows2.stream()
                    .filter(r -> "team_a".equals(r.get("team_id"))).findFirst().orElseThrow();
            assertThat(teamARow.get("num_solved")).isEqualTo(2);

            // 4. 直接调用 ingestExternalRawSnapshot 传入再一条新 AC 必须返回 true 且 dataRevision=3
            subs.add(Map.of("id", "s3", "team_id", "team_b", "problem_id", "pA", "contest_time", "4:30:00.000"));
            juds.add(Map.of("id", "j3", "submission_id", "s3", "judgement_type_id", "AC", "valid", true));
            var thirdSnap = snapshotFetcher.fetch(fx.oj(), cid, true);
            assertThat(platformRollcallService.ingestExternalRawSnapshot(contestId, thirdSnap, "live_tracker")).isTrue();
            assertThat(platformRollcallService.getContestRollcall(contestId).meta().dataRevision()).isEqualTo(3L);
        } finally {
            fakeDj.stop(0);
        }
    }

    // ==================== 维度 2：离线 rule_override 保留与 auto_refresh_enabled=false 保护 ====================

    @Test
    @SuppressWarnings("unchecked")
    void liveTrackerWriteThroughPreservesOfflineRuleOverrideAndAutoRefreshDisabled() throws Exception {
        String cid = "tw-override-2";
        AtomicReference<Map<String, Object>> stateRef = new AtomicReference<>(
                Map.of("started", "2026-12-10T09:00:00+08:00"));
        List<Map<String, Object>> jt = List.of(
                Map.of("id", "AC", "penalty", false, "solved", true),
                Map.of("id", "WA", "penalty", true, "solved", false)
        );
        List<Map<String, Object>> subs = new CopyOnWriteArrayList<>(List.of(
                Map.of("id", "s1", "team_id", "team_a", "problem_id", "pA", "contest_time", "0:20:00.000")
        ));
        List<Map<String, Object>> juds = new CopyOnWriteArrayList<>(List.of(
                Map.of("id", "j1", "submission_id", "s1", "judgement_type_id", "AC", "valid", true)
        ));

        HttpServer fakeDj = startFakeDomjudge(cid, stateRef, jt, subs, juds);
        try {
            String baseUrl = "http://127.0.0.1:" + fakeDj.getAddress().getPort();
            Fixture fx = createFixture("running", baseUrl, cid);
            Long contestId = fx.contest().getId();
            LiveTrackerSession session = createContestLiveSession(contestId);

            // 1. 首次同步建立滚榜初始快照（此时 autoRefreshEnabled=false）
            liveTrackerService.syncSession(session.getId(), true);
            var initialRc = platformRollcallService.getContestRollcall(contestId);
            assertThat(initialRc.meta().dataRevision()).isEqualTo(1L);
            assertThat(initialRc.meta().autoRefreshEnabled()).isFalse();

            // 2. 在滚榜侧设置完整离线 rule_override（title / freeze_minutes / group_rules / medal_config）
            // 并显式保持 auto_refresh_enabled=false
            platformRollcallService.updateAutoRefresh(contestId, false, 45);
            List<Map<String, Object>> defaultGroups =
                    (List<Map<String, Object>>) initialRc.meta().defaultRuleSummary().get("groups");
            assertThat(defaultGroups).isNotEmpty();
            List<OjDirectRollcallService.GroupRule> customRules = new ArrayList<>();
            for (Map<String, Object> g : defaultGroups) {
                String gid = String.valueOf(g.get("id"));
                String gname = String.valueOf(g.get("name"));
                // 故意将所有组设为自定义角色（外校打星组改为 exclude，本校正式组保持 official）
                String role = gname.contains("打星") ? "exclude" : "official";
                customRules.add(new OjDirectRollcallService.GroupRule(gid, gname, role, ""));
            }
            Map<String, Object> customMedal = new LinkedHashMap<>();
            customMedal.put("mode", "count");
            customMedal.put("gold", 2);
            customMedal.put("silver", 4);
            customMedal.put("bronze", 6);

            platformRollcallService.updateRuleOverride(
                    contestId, true, "现场大屏自定义滚榜标题", 90, customRules, true, customMedal);

            var overridden = platformRollcallService.getContestRollcall(contestId);
            assertThat(overridden.meta().dataRevision()).isEqualTo(2L);
            assertThat(overridden.meta().hasRuleOverride()).isTrue();
            assertThat(overridden.meta().autoRefreshEnabled()).isFalse();
            assertThat(overridden.meta().freezeMinutes()).isEqualTo(90);

            // 3. LiveTracker 拉取新 AC 写穿滚榜 -> 必须 100% 保留 rule_override 且保持 auto_refresh_enabled=false
            subs.add(Map.of("id", "s2", "team_id", "team_a", "problem_id", "pB", "contest_time", "3:50:00.000"));
            juds.add(Map.of("id", "j2", "submission_id", "s2", "judgement_type_id", "AC", "valid", true));
            liveTrackerService.syncSession(session.getId(), true);

            var afterWriteThrough = platformRollcallService.getContestRollcall(contestId);
            var meta = afterWriteThrough.meta();
            assertThat(meta.dataRevision()).isEqualTo(3L);
            assertThat(meta.source()).isEqualTo("live_tracker");
            assertThat(meta.autoRefreshEnabled()).as("写穿绝不能覆盖关闭的 auto_refresh_enabled").isFalse();
            assertThat(meta.hasRuleOverride()).isTrue();
            assertThat(meta.freezeMinutes()).isEqualTo(90);
            assertThat(meta.pendingCount()).as("按 90 分钟自定义封榜，3:50:00 的提交落入封榜期").isEqualTo(1);

            Map<String, Object> ro = meta.ruleOverride();
            assertThat(ro).isNotNull();
            assertThat(ro.get("title")).isEqualTo("现场大屏自定义滚榜标题");
            assertThat(((Number) ro.get("freeze_minutes")).intValue()).isEqualTo(90);
            Map<String, Object> savedMedal = (Map<String, Object>) ro.get("medal_config");
            assertThat(savedMedal).containsEntry("mode", "count")
                    .containsEntry("gold", 2)
                    .containsEntry("silver", 4)
                    .containsEntry("bronze", 6);
            List<Map<String, Object>> savedGroupRules = (List<Map<String, Object>>) ro.get("group_rules");
            assertThat(savedGroupRules).anySatisfy(gr -> {
                assertThat(String.valueOf(gr.get("name"))).contains("打星");
                assertThat(gr.get("role")).isEqualTo("exclude");
            });

            // 验证规则覆盖确实生效于重算后的 rollboard/1 data（而不仅仅是保留了 meta 字段）
            Map<String, Object> dataMeta = (Map<String, Object>) afterWriteThrough.data().get("meta");
            assertThat(dataMeta.get("title")).isEqualTo("现场大屏自定义滚榜标题");
            List<Map<String, Object>> rcTeams = (List<Map<String, Object>>) afterWriteThrough.data().get("teams");
            assertThat(rcTeams).extracting(t -> String.valueOf(t.get("id")))
                    .contains("team_a")
                    .doesNotContain("team_b"); // 被自定义 group_rule exclude 的外校打星组应被排除
        } finally {
            fakeDj.stop(0);
        }
    }

    // ==================== 维度 6：LiveTracker 与回写榜单 judgement-types 非罚时精度（PE / NO / SE） ====================

    @Test
    @SuppressWarnings("unchecked")
    void liveTrackerAndWrittenBackScoreboardDoNotPenalizePeNoSeWhenPenaltyFalse() throws Exception {
        String cid = "tw-penalty-6";
        AtomicReference<Map<String, Object>> stateRef = new AtomicReference<>(
                Map.of("started", "2026-12-10T09:00:00+08:00"));
        List<Map<String, Object>> jt = List.of(
                Map.of("id", "AC", "penalty", false, "solved", true),
                Map.of("id", "WA", "penalty", true, "solved", false),
                Map.of("id", "PE", "penalty", false, "solved", false),
                Map.of("id", "NO", "penalty", false, "solved", false),
                Map.of("id", "SE", "penalty", false, "solved", false)
        );
        // team_a：PE + NO + SE（均不罚时）+ WA（罚 20 分）+ AC（15 分） -> 总罚时 35，num_judged = 2
        // team_b：PE + NO + SE（均不罚时）+ AC（12 分） -> 总罚时 12，num_judged = 1
        List<Map<String, Object>> subs = List.of(
                Map.of("id", "s1", "team_id", "team_a", "problem_id", "pA", "contest_time", "0:04:00.000"),
                Map.of("id", "s2", "team_id", "team_a", "problem_id", "pA", "contest_time", "0:05:00.000"),
                Map.of("id", "s3", "team_id", "team_a", "problem_id", "pA", "contest_time", "0:06:00.000"),
                Map.of("id", "s4", "team_id", "team_a", "problem_id", "pA", "contest_time", "0:07:00.000"),
                Map.of("id", "s5", "team_id", "team_a", "problem_id", "pA", "contest_time", "0:15:00.000"),
                Map.of("id", "s6", "team_id", "team_b", "problem_id", "pA", "contest_time", "0:08:00.000"),
                Map.of("id", "s7", "team_id", "team_b", "problem_id", "pA", "contest_time", "0:09:00.000"),
                Map.of("id", "s8", "team_id", "team_b", "problem_id", "pA", "contest_time", "0:10:00.000"),
                Map.of("id", "s9", "team_id", "team_b", "problem_id", "pA", "contest_time", "0:12:00.000")
        );
        List<Map<String, Object>> juds = List.of(
                Map.of("id", "j1", "submission_id", "s1", "judgement_type_id", "PE", "valid", true),
                Map.of("id", "j2", "submission_id", "s2", "judgement_type_id", "NO", "valid", true),
                Map.of("id", "j3", "submission_id", "s3", "judgement_type_id", "SE", "valid", true),
                Map.of("id", "j4", "submission_id", "s4", "judgement_type_id", "WA", "valid", true),
                Map.of("id", "j5", "submission_id", "s5", "judgement_type_id", "AC", "valid", true),
                Map.of("id", "j6", "submission_id", "s6", "judgement_type_id", "PE", "valid", true),
                Map.of("id", "j7", "submission_id", "s7", "judgement_type_id", "NO", "valid", true),
                Map.of("id", "j8", "submission_id", "s8", "judgement_type_id", "SE", "valid", true),
                Map.of("id", "j9", "submission_id", "s9", "judgement_type_id", "AC", "valid", true)
        );

        HttpServer fakeDj = startFakeDomjudge(cid, stateRef, jt, subs, juds);
        try {
            String baseUrl = "http://127.0.0.1:" + fakeDj.getAddress().getPort();
            Fixture fx = createFixture("running", baseUrl, cid);
            LiveTrackerSession session = createContestLiveSession(fx.contest().getId());

            liveTrackerService.syncSession(session.getId(), true);

            // 1. 验证 LiveTrackerDataset 每条提交的 penalty 标记精度
            LiveTrackerDataset ds = liveTrackerService.readDataset(session.getId());
            assertThat(ds).isNotNull();
            Map<String, LiveTrackerDataset.SubmissionItem> subById = new LinkedHashMap<>();
            for (var item : ds.submissions()) {
                subById.put(item.id(), item);
            }
            assertThat(subById.get("s1").penalty()).as("PE 不应计罚时").isFalse();
            assertThat(subById.get("s2").penalty()).as("NO(penalty=false) 不应计罚时").isFalse();
            assertThat(subById.get("s3").penalty()).as("SE(penalty=false) 不应计罚时").isFalse();
            assertThat(subById.get("s4").penalty()).as("WA 必须计罚时").isTrue();
            assertThat(subById.get("s5").solved()).isTrue();
            assertThat(subById.get("s5").penalty()).isFalse();

            // 2. 验证回写榜单的 total_time 与 num_judged 精度
            var stored = scoreboardStoreService.loadLatest(fx.contest().getId()).orElseThrow();
            List<Map<String, Object>> rows = (List<Map<String, Object>>) stored.scoreboard().get("rows");
            Map<String, Map<String, Object>> byTeam = new LinkedHashMap<>();
            for (Map<String, Object> r : rows) {
                byTeam.put(String.valueOf(r.get("team_id")), r);
            }

            assertThat(byTeam.get("team_a").get("num_solved")).isEqualTo(1);
            assertThat(byTeam.get("team_a").get("total_time")).isEqualTo(35); // 15 + 1*20
            List<Map<String, Object>> teamAProbs = (List<Map<String, Object>>) byTeam.get("team_a").get("problems");
            assertThat(teamAProbs.get(0).get("num_judged")).isEqualTo(2);

            assertThat(byTeam.get("team_b").get("num_solved")).isEqualTo(1);
            assertThat(byTeam.get("team_b").get("total_time")).isEqualTo(12); // 12 + 0*20
            List<Map<String, Object>> teamBProbs = (List<Map<String, Object>>) byTeam.get("team_b").get("problems");
            assertThat(teamBProbs.get(0).get("num_judged")).isEqualTo(1);
        } finally {
            fakeDj.stop(0);
        }
    }

    // ==================== 维度 7：archiving / archived 比赛严格拦截 LiveTracker 主动打 OJ 与回写榜单/滚榜 ====================

    @Test
    void archivingAndArchivedContestsBlockLiveTrackerWriteThroughZeroWrites() throws Exception {
        String cid = "tw-archive-7";
        AtomicInteger ojRequestHits = new AtomicInteger(0);
        HttpServer fakeDj = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeDj.createContext("/api/v4/contests/" + cid + "/problems", ex -> {
            ojRequestHits.incrementAndGet();
            respondJson(ex, 200, List.of(
                    Map.of("id", "pA", "label", "A", "name", "Problem A", "ordinal", 1, "rgb", "#ff0000")
            ), objectMapper);
        });
        fakeDj.createContext("/api/v4/contests/" + cid + "/groups", ex -> {
            ojRequestHits.incrementAndGet();
            respondJson(ex, 200, List.of(
                    Map.of("id", "g_part", "name", "Participants", "hidden", false, "sortorder", 0)
            ), objectMapper);
        });
        fakeDj.createContext("/api/v4/organizations", ex -> {
            ojRequestHits.incrementAndGet();
            respondJson(ex, 200, List.of(Map.of("id", "org1", "name", "东华大学")), objectMapper);
        });
        fakeDj.createContext("/api/v4/contests/" + cid + "/teams", ex -> {
            ojRequestHits.incrementAndGet();
            respondJson(ex, 200, List.of(
                    Map.of("id", "team_a", "name", "正式队A", "display_name", "team_a",
                            "organization_id", "org1", "group_ids", List.of("g_part"), "hidden", false)
            ), objectMapper);
        });
        fakeDj.createContext("/api/v4/contests/" + cid + "/state", ex -> {
            ojRequestHits.incrementAndGet();
            respondJson(ex, 200, Map.of("started", "2026-12-10T09:00:00+08:00"), objectMapper);
        });
        fakeDj.createContext("/api/v4/contests/" + cid + "/judgement-types", ex -> {
            ojRequestHits.incrementAndGet();
            respondJson(ex, 200, List.of(Map.of("id", "AC", "penalty", false, "solved", true)), objectMapper);
        });
        fakeDj.createContext("/api/v4/contests/" + cid + "/submissions", ex -> {
            ojRequestHits.incrementAndGet();
            respondJson(ex, 200, List.of(
                    Map.of("id", "s1", "team_id", "team_a", "problem_id", "pA", "contest_time", "0:15:00.000")
            ), objectMapper);
        });
        fakeDj.createContext("/api/v4/contests/" + cid + "/judgements", ex -> {
            ojRequestHits.incrementAndGet();
            respondJson(ex, 200, List.of(
                    Map.of("id", "j1", "submission_id", "s1", "judgement_type_id", "AC", "valid", true)
            ), objectMapper);
        });
        fakeDj.createContext("/api/v4/contests/" + cid, ex -> {
            ojRequestHits.incrementAndGet();
            respondJson(ex, 200, Map.of(
                    "id", cid, "name", "2026 归档拦截赛", "duration", "5:00:00.000", "penalty_time", 20
            ), objectMapper);
        });
        fakeDj.start();

        try {
            String baseUrl = "http://127.0.0.1:" + fakeDj.getAddress().getPort();
            for (String blockedStatus : List.of("archiving", "archived")) {
                ojRequestHits.set(0);
                Fixture fx = createFixture(blockedStatus, baseUrl, cid);
                Long contestId = fx.contest().getId();

                // 1. 即使请求 auto_refresh_enabled=true，建会话也必须强制 autoRefreshEnabled=false 且 0 次打 OJ
                Map<String, Object> createReq = new LinkedHashMap<>();
                createReq.put("source_type", "contest");
                createReq.put("contest_id", contestId);
                createReq.put("mode", "live");
                createReq.put("catchup_mode", "all");
                createReq.put("auto_refresh_enabled", true);
                LiveTrackerSession session = liveTrackerService.createSession(createReq);
                createdSessionIds.add(session.getId());
                assertThat(session.getAutoRefreshEnabled())
                        .as("status=%s 创建会话必须强制关闭 autoRefreshEnabled", blockedStatus)
                        .isFalse();
                assertThat(ojRequestHits.get())
                        .as("status=%s 创建会话绝不能触发远端 OJ 请求", blockedStatus)
                        .isZero();

                // 2. updateSession 尝试重新开启 auto_refresh_enabled 也必须被强制置回 false
                LiveTrackerSession updated = liveTrackerService.updateSession(
                        session.getId(), Map.of("auto_refresh_enabled", true));
                assertThat(updated.getAutoRefreshEnabled())
                        .as("status=%s updateSession 必须强制关闭 autoRefreshEnabled", blockedStatus)
                        .isFalse();

                // 3. 静默与手动 syncSession 均被拦截，0 次向远端 OJ 发请求
                Map<String, Object> silentRes = liveTrackerService.syncSession(session.getId(), true);
                assertThat(silentRes).containsEntry("ok", false);
                assertThatThrownBy(() -> liveTrackerService.syncSession(session.getId(), false))
                        .isInstanceOf(com.contesthelper.exception.ApiException.class)
                        .hasMessageContaining("已归档或正在归档");
                assertThat(ojRequestHits.get())
                        .as("status=%s syncSession 绝不能向远端 OJ 发请求", blockedStatus)
                        .isZero();

                // 4. 榜单存储与滚榜离线快照必须零写入
                assertThat(scoreboardStoreService.loadLatest(contestId))
                        .as("status=%s 严禁 LiveTracker 回写最新榜单", blockedStatus)
                        .isEmpty();
                Path rcSnapshot = appProperties.dataDirPath()
                        .resolve(String.valueOf(contestId))
                        .resolve("resolver")
                        .resolve(PlatformRollcallService.SNAPSHOT_FILE);
                assertThat(Files.exists(rcSnapshot))
                        .as("status=%s 严禁 LiveTracker 回写滚榜快照", blockedStatus)
                        .isFalse();

                // 5. 直接调用 ingestExternalRawSnapshot / syncFromExternalRefresh 同样必须拦截返回 false
                var snap = snapshotFetcher.fetch(fx.oj(), cid, true);
                assertThat(platformRollcallService.ingestExternalRawSnapshot(contestId, snap, "live_tracker"))
                        .isFalse();
                assertThat(platformRollcallService.syncFromExternalRefresh(contestId, "scoreboard_sync"))
                        .isFalse();
                assertThat(Files.exists(rcSnapshot)).isFalse();
            }
        } finally {
            fakeDj.stop(0);
        }
    }
}

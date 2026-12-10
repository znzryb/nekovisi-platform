package com.contesthelper.controller;

import com.contesthelper.config.AppProperties;
import com.contesthelper.dto.ContestListItemResponse;
import com.contesthelper.exception.GlobalExceptionHandler;
import com.contesthelper.model.Contest;
import com.contesthelper.model.OjConfig;
import com.contesthelper.model.RegistrationForm;
import com.contesthelper.repository.ContestRepository;
import com.contesthelper.repository.OjConfigRepository;
import com.contesthelper.repository.RegistrationFormRepository;
import com.contesthelper.service.ContestArchiveService;
import com.contesthelper.service.ContestScoreboardStoreService;
import com.contesthelper.service.OjScoreboardBase;
import com.contesthelper.service.OjScoreboardFactory;
import com.contesthelper.service.ScoreboardCacheService;
import com.contesthelper.service.ScoreboardService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 智能读取接口 GET /api/contests/{id}/scoreboard/latest、
 * 自动更新配置 PUT /api/contests/{id}/scoreboard/auto-refresh、
 * CE/pending 提交追踪（buildScoreboardDataWithSubmissionTracking）及
 * ContestListItemResponse 新字段契约回归测试。
 */
@SpringBootTest
@ActiveProfiles("test")
class ContestScoreboardLatestEndpointTest {

    @Autowired private ContestsController controller;
    @Autowired private ContestRepository contests;
    @Autowired private RegistrationFormRepository forms;
    @Autowired private OjConfigRepository ojConfigs;
    @Autowired private ContestScoreboardStoreService storeService;
    @Autowired private ScoreboardCacheService cacheService;
    @Autowired private ScoreboardService scoreboardService;
    @Autowired private AppProperties appProperties;
    @Autowired private ObjectMapper objectMapper;

    @MockitoSpyBean private OjScoreboardFactory ojScoreboardFactory;
    @MockitoSpyBean private ContestArchiveService contestArchiveService;

    private MockMvc mockMvc;
    private final List<Long> createdContestIds = new ArrayList<>();
    private final List<Long> createdFormIds = new ArrayList<>();
    private final List<Long> createdOjIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        reset(ojScoreboardFactory, contestArchiveService);
        this.mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                .build();
    }

    @AfterEach
    void tearDown() {
        for (Long cid : createdContestIds) {
            try {
                contests.deleteById(cid);
            } catch (Exception ignored) {
            }
            cleanupContestDir(cid);
        }
        createdContestIds.clear();
        for (Long fid : createdFormIds) {
            try {
                forms.deleteById(fid);
            } catch (Exception ignored) {
            }
        }
        createdFormIds.clear();
        for (Long oid : createdOjIds) {
            try {
                ojConfigs.deleteById(oid);
            } catch (Exception ignored) {
            }
        }
        createdOjIds.clear();
    }

    private void cleanupContestDir(Long contestId) {
        Path dir = appProperties.dataDirPath().resolve(String.valueOf(contestId));
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    private Long createForm(String name) {
        RegistrationForm f = new RegistrationForm();
        f.setName(name + "-" + System.nanoTime());
        f.setFields(new ArrayList<>());
        f.setSourceGroups(new HashMap<>());
        f.setCreatedAt(LocalDateTime.now());
        f.setUpdatedAt(LocalDateTime.now());
        Long id = forms.save(f).getId();
        createdFormIds.add(id);
        return id;
    }

    private Long createOjConfig() {
        OjConfig cfg = OjConfig.builder()
                .name("oj-" + System.nanoTime())
                .baseUrl("http://127.0.0.1:1/mock-oj")
                .username("admin")
                .password("secret")
                .ojType("domjudge")
                .isActive(true)
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .build();
        Long id = ojConfigs.save(cfg).getId();
        createdOjIds.add(id);
        return id;
    }

    private Contest createContest(String status, Long formId, Long ojConfigId, String ojContestId) {
        Contest c = new Contest();
        c.setName("SBTest-" + status + "-" + System.nanoTime());
        c.setPrefix("SBT" + (Math.abs(System.nanoTime()) % 100000));
        c.setStatus(status);
        c.setFormId(formId);
        c.setOjConfigId(ojConfigId);
        c.setOjContestId(ojContestId);
        c.setPasswordLength(10);
        c.setPenaltyTime(20);
        c.setIsPublic(true);
        c.setExportFields(new ArrayList<>());
        c.setCreatedAt(LocalDateTime.now());
        c.setUpdatedAt(LocalDateTime.now());
        Contest saved = contests.save(c);
        createdContestIds.add(saved.getId());
        return saved;
    }

    private OjScoreboardBase.RawScoreboardData buildRawDataWithCeAndPending() {
        var pA = new OjScoreboardBase.ScoreboardProblem("pA", "A", "Problem A", "#ff0000");
        var teams = new LinkedHashMap<String, OjScoreboardBase.ScoreboardTeam>();
        teams.put("t_ac", new OjScoreboardBase.ScoreboardTeam("t_ac", "AC队", "t_ac", "东华大学"));
        teams.put("t_ce", new OjScoreboardBase.ScoreboardTeam("t_ce", "仅CE队", "t_ce", "东华大学"));
        teams.put("t_pending", new OjScoreboardBase.ScoreboardTeam("t_pending", "判题中队", "t_pending", "东华大学"));
        teams.put("t_zero", new OjScoreboardBase.ScoreboardTeam("t_zero", "零提交队", "t_zero", "东华大学"));

        var rows = List.of(
                new OjScoreboardBase.ScoreboardRow(1, "t_ac", 1, 15,
                        List.of(new OjScoreboardBase.ProblemResult("pA", 1, 0, true, 15, true))),
                // 仅 CE 队伍在 DOMjudge scoreboard 里 num_judged=0, num_pending=0
                new OjScoreboardBase.ScoreboardRow(2, "t_ce", 0, 0,
                        List.of(new OjScoreboardBase.ProblemResult("pA", 0, 0, false, 0, false))),
                new OjScoreboardBase.ScoreboardRow(2, "t_pending", 0, 0,
                        List.of(new OjScoreboardBase.ProblemResult("pA", 0, 1, false, 0, false))),
                new OjScoreboardBase.ScoreboardRow(2, "t_zero", 0, 0,
                        List.of(new OjScoreboardBase.ProblemResult("pA", 0, 0, false, 0, false)))
        );

        var state = new OjScoreboardBase.ScoreboardState(
                "2026-12-10T09:00:00+08:00", null, null, null, null);
        return new OjScoreboardBase.RawScoreboardData(rows, teams, List.of(pA), state, "1:00:00");
    }

    private Map<String, Object> buildStoredRow(String teamId, String teamName, int solved, int numJudged, boolean includeTracking) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("rank", solved > 0 ? 1 : 2);
        row.put("team_id", teamId);
        row.put("team_name", teamName);
        row.put("organization", "东华大学");
        row.put("num_solved", solved);
        row.put("total_time", solved > 0 ? 20 : 0);
        row.put("problems", List.of(Map.of(
                "problem_id", "pA",
                "num_judged", numJudged,
                "num_pending", 0,
                "solved", solved > 0,
                "time", solved > 0 ? 20 : 0,
                "first_to_solve", solved > 0
        )));
        row.put("registration_data", Map.of());
        if (includeTracking) {
            row.put("has_submitted", numJudged > 0);
            row.put("submission_count", numJudged);
        }
        return row;
    }

    @Test
    @SuppressWarnings("unchecked")
    void archivedAndArchivingNeverCallOj_andEnrichLegacyArchiveMissingHasSubmitted() throws Exception {
        Long formId = createForm("arch-form");
        Long ojId = createOjConfig();
        Contest archived = createContest("archived", formId, ojId, "dj-arch");

        // 构造老版本归档：rows 中缺少 has_submitted / submission_count，
        // 但 event_feed 里有仅 CE 提交的队伍 t_ce
        Map<String, Object> legacySb = new LinkedHashMap<>();
        legacySb.put("rows", List.of(
                buildStoredRow("t_ac", "AC队", 1, 1, false),
                buildStoredRow("t_ce", "仅CE队", 0, 0, false),
                buildStoredRow("t_zero", "零提交队", 0, 0, false)
        ));
        legacySb.put("problems", List.of(Map.of("id", "pA", "label", "A", "name", "A")));
        legacySb.put("contest_time", "5:00:00");
        legacySb.put("state", Map.of("finalized", "2026-12-10T15:00:00+08:00"));
        legacySb.put("medal_config", Map.of("mode", "percent", "gold", 10, "silver", 20, "bronze", 30));

        String ndjson = "{\"type\":\"submissions\",\"data\":{\"id\":\"s1\",\"team_id\":\"t_ac\",\"problem_id\":\"pA\"}}\n"
                + "{\"type\":\"submissions\",\"data\":{\"id\":\"s2\",\"team_id\":\"t_ce\",\"problem_id\":\"pA\"}}\n";

        Map<String, Object> archivePayload = new LinkedHashMap<>();
        archivePayload.put("saved_at", "2026-12-10T15:10:00+08:00");
        archivePayload.put("scoreboard", legacySb);
        archivePayload.put("event_feed", ndjson);
        doReturn(archivePayload).when(contestArchiveService).read(archived.getId());

        MvcResult res = mockMvc.perform(get("/api/contests/{id}/scoreboard/latest", archived.getId())
                        .param("refresh", "true")) // 即使前端传 refresh=true，归档态也绝不打 OJ
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("archived"))
                .andExpect(jsonPath("$.archived").value(true))
                .andExpect(jsonPath("$.from_cache").value(true))
                .andExpect(jsonPath("$.stale_fallback").value(false))
                .andExpect(jsonPath("$.fetched_at").value("2026-12-10T15:10:00+08:00"))
                .andReturn();

        // 绝不调用 OJ 适配器
        verify(ojScoreboardFactory, never()).getScoreboardAdapter(any());

        Map<String, Object> body = objectMapper.readValue(res.getResponse().getContentAsString(), new TypeReference<>() {});
        Map<String, Object> sb = (Map<String, Object>) body.get("scoreboard");
        List<Map<String, Object>> rows = (List<Map<String, Object>>) sb.get("rows");
        Map<String, Map<String, Object>> byTeam = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            byTeam.put(String.valueOf(r.get("team_id")), r);
        }
        assertThat(byTeam.get("t_ac").get("has_submitted")).isEqualTo(true);
        assertThat(byTeam.get("t_ac").get("submission_count")).isEqualTo(1);
        assertThat(byTeam.get("t_ce").get("has_submitted")).isEqualTo(true);
        assertThat(byTeam.get("t_ce").get("submission_count")).isEqualTo(1);
        assertThat(byTeam.get("t_zero").get("has_submitted")).isEqualTo(false);
        assertThat(byTeam.get("t_zero").get("submission_count")).isEqualTo(0);

        // archiving 状态同样绝不调用 OJ
        Contest archiving = createContest("archiving", createForm("archiving-form"), ojId, "dj-archiving");
        doReturn(archivePayload).when(contestArchiveService).read(archiving.getId());
        mockMvc.perform(get("/api/contests/{id}/scoreboard/latest", archiving.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.archived").value(true))
                .andExpect(jsonPath("$.source").value("archived"));
        verify(ojScoreboardFactory, never()).getScoreboardAdapter(any());
    }

    @Test
    void finishedContestUsesLocalStoreWhenRefreshFalse_andCallsOjWhenRefreshTrue() throws Exception {
        Long formId = createForm("fin-form");
        Long ojId = createOjConfig();
        Contest finished = createContest("finished", formId, ojId, "dj-fin");

        Map<String, Object> localSb = new LinkedHashMap<>();
        localSb.put("rows", List.of(buildStoredRow("t_cached", "本地缓存队", 2, 2, true)));
        localSb.put("problems", List.of(Map.of("id", "pA", "label", "A", "name", "A")));
        localSb.put("contest_time", "5:00:00");
        localSb.put("state", Map.of("ended", "2026-12-10T14:00:00+08:00"));
        storeService.saveLatest(finished.getId(), localSb, "auto_refresh", Set.of("t_cached"));

        // 1. refresh=false：秒读本地存储，0 次 OJ 调用
        mockMvc.perform(get("/api/contests/{id}/scoreboard/latest", finished.getId())
                        .param("refresh", "false"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.from_cache").value(true))
                .andExpect(jsonPath("$.stale_fallback").value(false))
                .andExpect(jsonPath("$.source").value("auto_refresh"))
                .andExpect(jsonPath("$.scoreboard.rows[0].team_id").value("t_cached"));

        verify(ojScoreboardFactory, never()).getScoreboardAdapter(any());

        // 2. refresh=true：主动拉取 OJ 并原子更新本地存储
        OjScoreboardBase.OjScoreboardAdapter adapter = mock(OjScoreboardBase.OjScoreboardAdapter.class);
        doReturn(adapter).when(ojScoreboardFactory).getScoreboardAdapter("domjudge");
        when(adapter.fetchScoreboard(anyString(), anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(buildRawDataWithCeAndPending());
        when(adapter.fetchSubmissions(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(List.of(
                        new OjScoreboardBase.SubmissionRun("t_ac", "pA", "0:15:00", "correct", "s1", "AC", "j1"),
                        new OjScoreboardBase.SubmissionRun("t_ce", "pA", "0:20:00", "incorrect", "s2", "CE", "j2")
                ));

        mockMvc.perform(get("/api/contests/{id}/scoreboard/latest", finished.getId())
                        .param("refresh", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.from_cache").value(false))
                .andExpect(jsonPath("$.stale_fallback").value(false))
                .andExpect(jsonPath("$.source").value("manual_refresh"))
                .andExpect(jsonPath("$.scoreboard.rows[0].team_id").value("t_ac"));

        verify(adapter, times(1)).fetchScoreboard(anyString(), anyString(), anyString(), anyString(), anyBoolean());
        var updatedStore = storeService.loadLatest(finished.getId());
        assertThat(updatedStore).isPresent();
        assertThat(updatedStore.get().meta().get("source")).isEqualTo("manual_refresh");
    }

    @Test
    void runningContestLiveFetch_andStaleFallbackToLatestStoreThenResolverCache() throws Exception {
        Long ojId = createOjConfig();
        Contest running = createContest("running", createForm("run-form"), ojId, "dj-run");

        OjScoreboardBase.OjScoreboardAdapter adapter = mock(OjScoreboardBase.OjScoreboardAdapter.class);
        doReturn(adapter).when(ojScoreboardFactory).getScoreboardAdapter("domjudge");
        when(adapter.fetchScoreboard(anyString(), anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(buildRawDataWithCeAndPending());
        when(adapter.fetchSubmissions(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(List.of(
                        new OjScoreboardBase.SubmissionRun("t_ac", "pA", "0:15:00", "correct", "s1", "AC", "j1"),
                        new OjScoreboardBase.SubmissionRun("t_ce", "pA", "0:20:00", "incorrect", "s2", "CE", "j2"),
                        new OjScoreboardBase.SubmissionRun("t_pending", "pA", "0:25:00", "pending", "s3", null, null)
                ));

        // 1. 正常实时拉取并原子写入 latest.json
        mockMvc.perform(get("/api/contests/{id}/scoreboard/latest", running.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.from_cache").value(false))
                .andExpect(jsonPath("$.stale_fallback").value(false))
                .andExpect(jsonPath("$.source").value("oj_live"))
                .andExpect(jsonPath("$.has_pending").value(true));

        assertThat(storeService.loadLatest(running.getId())).isPresent();

        // 2. OJ 抛异常（模拟 502 / 超时）-> 一级降级读本地 latest.json
        doThrow(new RuntimeException("502 Bad Gateway"))
                .when(adapter).fetchScoreboard(anyString(), anyString(), anyString(), anyString(), anyBoolean());

        mockMvc.perform(get("/api/contests/{id}/scoreboard/latest", running.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.from_cache").value(true))
                .andExpect(jsonPath("$.stale_fallback").value(true))
                .andExpect(jsonPath("$.source").value("oj_live"))
                .andExpect(jsonPath("$.warning").value(org.hamcrest.Matchers.containsString("无法连接 OJ")));

        // 3. 本地无 latest.json，但有 Resolver draft 缓存 -> 二级降级到 resolver_draft
        Contest runningNoLatest = createContest("running", createForm("run-res-form"), ojId, "dj-run2");
        Map<String, Object> draftSb = new LinkedHashMap<>();
        draftSb.put("rows", List.of(buildStoredRow("t_draft", "草稿队伍", 1, 1, false)));
        draftSb.put("problems", List.of(Map.of("id", "pA", "label", "A", "name", "A")));
        draftSb.put("contest_time", "2:00:00");
        draftSb.put("state", Map.of());
        cacheService.saveDraft(runningNoLatest.getId(), draftSb, "{}\n", List.of());

        mockMvc.perform(get("/api/contests/{id}/scoreboard/latest", runningNoLatest.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.from_cache").value(true))
                .andExpect(jsonPath("$.stale_fallback").value(true))
                .andExpect(jsonPath("$.source").value("resolver_draft"))
                .andExpect(jsonPath("$.warning").value(org.hamcrest.Matchers.containsString("无法连接 OJ")))
                .andExpect(jsonPath("$.scoreboard.rows[0].team_id").value("t_draft"))
                .andExpect(jsonPath("$.scoreboard.rows[0].has_submitted").value(true));
    }

    @Test
    void nonArchivedContestWithoutOjReturns400() throws Exception {
        Contest noOj = createContest("running", createForm("no-oj-form"), null, null);

        mockMvc.perform(get("/api/contests/{id}/scoreboard/latest", noOj.getId()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("未关联 OJ")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildScoreboardDataWithSubmissionTrackingRecognizesCeOnlyAndPendingTeams() {
        Long ojId = createOjConfig();
        Contest c = createContest("running", createForm("ce-form"), ojId, "dj-ce");

        OjScoreboardBase.OjScoreboardAdapter adapter = mock(OjScoreboardBase.OjScoreboardAdapter.class);
        doReturn(adapter).when(ojScoreboardFactory).getScoreboardAdapter("domjudge");
        when(adapter.fetchScoreboard(anyString(), anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(buildRawDataWithCeAndPending());
        when(adapter.fetchSubmissions(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(List.of(
                        new OjScoreboardBase.SubmissionRun("t_ac", "pA", "0:15:00", "correct", "s1", "AC", "j1"),
                        new OjScoreboardBase.SubmissionRun("t_ce", "pA", "0:18:00", "incorrect", "s2", "CE", "j2"),
                        new OjScoreboardBase.SubmissionRun("t_pending", "pA", "0:22:00", "pending", "s3", null, null)
                ));

        Map<String, Object> data = scoreboardService.buildScoreboardDataWithSubmissionTracking(c.getId());
        List<Map<String, Object>> rows = (List<Map<String, Object>>) data.get("rows");
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            byId.put(String.valueOf(r.get("team_id")), r);
        }

        assertThat(byId.get("t_ac").get("has_submitted")).isEqualTo(true);
        assertThat(byId.get("t_ac").get("submission_count")).isEqualTo(1);
        // 仅 CE 队伍（num_judged=0, num_pending=0）仍被准确识别为有提交
        assertThat(byId.get("t_ce").get("has_submitted")).isEqualTo(true);
        assertThat(byId.get("t_ce").get("submission_count")).isEqualTo(1);
        // pending 队伍被识别为有提交
        assertThat(byId.get("t_pending").get("has_submitted")).isEqualTo(true);
        assertThat(byId.get("t_pending").get("submission_count")).isEqualTo(1);
        assertThat(ContestScoreboardStoreService.computeHasPending(data)).isTrue();
        // 0 提交队伍
        assertThat(byId.get("t_zero").get("has_submitted")).isEqualTo(false);
        assertThat(byId.get("t_zero").get("submission_count")).isEqualTo(0);

        // 当提交列表接口不可用时，不中断主流程，平滑回退按 problems 计数判定
        when(adapter.fetchSubmissions(anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new RuntimeException("submissions endpoint disabled"));
        Map<String, Object> fallbackData = scoreboardService.buildScoreboardDataWithSubmissionTracking(c.getId());
        List<Map<String, Object>> fbRows = (List<Map<String, Object>>) fallbackData.get("rows");
        Map<String, Map<String, Object>> fbById = new LinkedHashMap<>();
        for (Map<String, Object> r : fbRows) {
            fbById.put(String.valueOf(r.get("team_id")), r);
        }
        assertThat(fbById.get("t_ac").get("has_submitted")).isEqualTo(true);
        assertThat(fbById.get("t_pending").get("has_submitted")).isEqualTo(true);
        assertThat(fbById.get("t_zero").get("has_submitted")).isEqualTo(false);
    }

    @Test
    void contestListItemResponseIncludesFormIdAndOjFields() throws Exception {
        Long formWithOj = createForm("list-oj-form");
        Long ojId = createOjConfig();
        Contest withOj = createContest("running", formWithOj, ojId, "dj-list-1");

        Long formNoOj = createForm("list-no-oj-form");
        Contest withoutOj = createContest("preparing", formNoOj, ojId, "   "); // blank oj_contest_id -> has_oj=false

        // DTO 直接校验
        ContestListItemResponse dtoWithOj = ContestListItemResponse.fromContest(withOj, "F1", 10L);
        assertThat(dtoWithOj.getFormId()).isEqualTo(formWithOj);
        assertThat(dtoWithOj.getOjConfigId()).isEqualTo(ojId);
        assertThat(dtoWithOj.getOjContestId()).isEqualTo("dj-list-1");
        assertThat(dtoWithOj.isHasOj()).isTrue();

        ContestListItemResponse dtoNoOj = ContestListItemResponse.fromContest(withoutOj, "F2", 0L);
        assertThat(dtoNoOj.getFormId()).isEqualTo(formNoOj);
        assertThat(dtoNoOj.isHasOj()).isFalse();

        // HTTP JSON 序列化 snake_case 契约校验
        MvcResult res = mockMvc.perform(get("/api/contests/"))
                .andExpect(status().isOk())
                .andReturn();
        List<Map<String, Object>> list = objectMapper.readValue(res.getResponse().getContentAsString(), new TypeReference<>() {});
        Map<String, Object> itemWithOj = list.stream()
                .filter(m -> Long.valueOf(String.valueOf(m.get("id"))).equals(withOj.getId()))
                .findFirst().orElseThrow();
        assertThat(Long.valueOf(String.valueOf(itemWithOj.get("form_id")))).isEqualTo(formWithOj);
        assertThat(Long.valueOf(String.valueOf(itemWithOj.get("oj_config_id")))).isEqualTo(ojId);
        assertThat(itemWithOj.get("oj_contest_id")).isEqualTo("dj-list-1");
        assertThat(itemWithOj.get("has_oj")).isEqualTo(true);

        Map<String, Object> itemNoOj = list.stream()
                .filter(m -> Long.valueOf(String.valueOf(m.get("id"))).equals(withoutOj.getId()))
                .findFirst().orElseThrow();
        assertThat(Long.valueOf(String.valueOf(itemNoOj.get("form_id")))).isEqualTo(formNoOj);
        assertThat(itemNoOj.get("has_oj")).isEqualTo(false);
    }

    @Test
    void putAutoRefreshRejectsFinishedArchivingArchivedAndNoOj_andAcceptsRunning() throws Exception {
        Long ojId = createOjConfig();
        Contest finished = createContest("finished", createForm("ar-fin"), ojId, "dj-ar-1");
        Contest archiving = createContest("archiving", createForm("ar-ing"), ojId, "dj-ar-2");
        Contest archived = createContest("archived", createForm("ar-ed"), ojId, "dj-ar-3");
        Contest noOj = createContest("running", createForm("ar-nooj"), null, null);
        Contest running = createContest("running", createForm("ar-run"), ojId, "dj-ar-4");

        String enableBody = "{\"enabled\":true,\"interval_sec\":30}";
        for (Contest rejected : List.of(finished, archiving, archived, noOj)) {
            mockMvc.perform(put("/api/contests/{id}/scoreboard/auto-refresh", rejected.getId())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(enableBody))
                    .andExpect(status().isBadRequest());
        }

        // running + OJ 可以关闭或开启并夹紧间隔
        mockMvc.perform(put("/api/contests/{id}/scoreboard/auto-refresh", running.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true,\"interval_sec\":5}")) // 低于最小值 15 会被夹紧为 15
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.auto_refresh.enabled").value(true))
                .andExpect(jsonPath("$.auto_refresh.interval_sec").value(15));

        mockMvc.perform(put("/api/contests/{id}/scoreboard/auto-refresh", running.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false,\"interval_sec\":60}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.auto_refresh.enabled").value(false))
                .andExpect(jsonPath("$.auto_refresh.interval_sec").value(60));
    }
}

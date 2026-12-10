package com.contesthelper.controller;

import com.contesthelper.config.AdminOnlyFilter;
import com.contesthelper.config.AppProperties;
import com.contesthelper.config.AuthSessionFilter;
import com.contesthelper.model.Contest;
import com.contesthelper.model.OjConfig;
import com.contesthelper.model.RegistrationForm;
import com.contesthelper.repository.ContestRepository;
import com.contesthelper.repository.OjConfigRepository;
import com.contesthelper.repository.RegistrationFormRepository;
import com.contesthelper.service.ContestArchiveService;
import com.contesthelper.service.DomjudgeClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * PlatformRollcallController 全 7 个端点契约、snake_case 序列化、
 * 400/404 边界、.rboard.json 导出、DB 零污染及 AdminOnlyFilter 权限拦截测试。
 */
@SpringBootTest
@ActiveProfiles("test")
class PlatformRollcallControllerTest {

    @Autowired private WebApplicationContext wac;
    @Autowired private ContestRepository contests;
    @Autowired private RegistrationFormRepository forms;
    @Autowired private OjConfigRepository ojConfigs;
    @Autowired private AppProperties appProperties;
    @Autowired private ObjectMapper objectMapper;

    @MockitoBean private DomjudgeClient domjudgeClient;
    @MockitoBean private ContestArchiveService contestArchiveService;

    private MockMvc mockMvc;
    private final List<Long> createdContestIds = new ArrayList<>();
    private final List<Long> createdFormIds = new ArrayList<>();
    private final List<Long> createdOjIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        reset(domjudgeClient, contestArchiveService);
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .addFilters(new AuthSessionFilter(), new AdminOnlyFilter())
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

    private MockHttpSession adminSession() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute(AuthSessionFilter.SESSION_USER_ID, 1L);
        s.setAttribute(AuthSessionFilter.SESSION_USER_ROLE, "ADMIN");
        return s;
    }

    private MockHttpSession operatorSession() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute(AuthSessionFilter.SESSION_USER_ID, 2L);
        s.setAttribute(AuthSessionFilter.SESSION_USER_ROLE, "OPERATOR");
        return s;
    }

    private Long createForm() {
        RegistrationForm f = new RegistrationForm();
        f.setName("rc-form-" + System.nanoTime());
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
                .name("rc-oj-" + System.nanoTime())
                .baseUrl("http://127.0.0.1:1/mock-dj")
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

    private Contest createContest(String name, String status, Long formId, Long ojConfigId, String ojContestId) {
        Contest c = new Contest();
        c.setName(name);
        c.setPrefix("RC" + (Math.abs(System.nanoTime()) % 100000));
        c.setStatus(status);
        c.setFormId(formId);
        c.setOjConfigId(ojConfigId);
        c.setOjContestId(ojContestId);
        c.setFreezeDuration("1:00:00");
        c.setMedalConfig(new LinkedHashMap<>(Map.of("mode", "count", "gold", 1, "silver", 1, "bronze", 1)));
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

    private void stubDomjudge(String ojCid) throws Exception {
        String prefix = "/api/v4/contests/" + ojCid;
        when(domjudgeClient.getJson(anyString(), anyString(), anyString(), contains(prefix), anyInt()))
                .thenAnswer(inv -> {
                    String url = inv.getArgument(3, String.class);
                    if (url.endsWith(prefix)) {
                        return Map.of(
                                "id", ojCid,
                                "name", "DJ-" + ojCid,
                                "start_time", "2026-12-10T09:00:00+08:00",
                                "duration", "5:00:00.000",
                                "scoreboard_freeze_duration", "1:00:00.000",
                                "penalty_time", 20
                        );
                    }
                    if (url.contains("/scoreboard")) {
                        Map<String, Object> st = new LinkedHashMap<>();
                        st.put("started", "2026-12-10T09:00:00+08:00");
                        st.put("ended", null);
                        st.put("finalized", null);
                        return Map.of("state", st, "rows", List.of());
                    }
                    if (url.endsWith("/problems")) {
                        return List.of(Map.of("id", "p1", "label", "A", "name", "Alpha", "ordinal", 1));
                    }
                    if (url.endsWith("/groups")) {
                        return List.of(Map.of("id", "g1", "name", "正式组", "sortorder", 0, "hidden", false));
                    }
                    if (url.endsWith("/teams")) {
                        return List.of(
                                Map.of("id", "t1", "name", "队伍一", "group_ids", List.of("g1")),
                                Map.of("id", "t2", "name", "队伍二", "group_ids", List.of("g1"))
                        );
                    }
                    if (url.endsWith("/judgement-types")) {
                        return List.of(Map.of("id", "AC", "penalty", false));
                    }
                    if (url.endsWith("/submissions")) {
                        return List.of(
                                Map.of("id", "s1", "team_id", "t1", "problem_id", "p1", "contest_time", "0:25:00.000"),
                                Map.of("id", "s2", "team_id", "t2", "problem_id", "p1", "contest_time", "4:20:00.000")
                        );
                    }
                    if (url.endsWith("/judgements")) {
                        return List.of(
                                Map.of("id", "j1", "submission_id", "s1", "judgement_type_id", "AC", "valid", true),
                                Map.of("id", "j2", "submission_id", "s2", "judgement_type_id", "AC", "valid", true)
                        );
                    }
                    return List.of();
                });
        when(domjudgeClient.getJson(anyString(), anyString(), anyString(), contains("/api/v4/organizations"), anyInt()))
                .thenReturn(List.of());
    }

    @Test
    void allSevenEndpointsContractSnakeCaseExportAndDbImmutability() throws Exception {
        Long formId = createForm();
        Long ojId = createOjConfig();
        Contest c = createContest("2026 新生赛测试", "running", formId, ojId, "dj-ctrl-1");
        stubDomjudge("dj-ctrl-1");
        MockHttpSession admin = adminSession();

        // 1. 无快照时 GET /{id} 与 export-json 返回 404
        mockMvc.perform(get("/api/rollcall/contests/{id}", c.getId()).session(admin))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/rollcall/contests/{id}/export-json", c.getId()).session(admin))
                .andExpect(status().isNotFound());

        // 2. GET /api/rollcall/contests 列表返回 snake_case 字段
        mockMvc.perform(get("/api/rollcall/contests").session(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.contest_id == " + c.getId() + ")].contest_name").value("2026 新生赛测试"))
                .andExpect(jsonPath("$[?(@.contest_id == " + c.getId() + ")].has_oj").value(true))
                .andExpect(jsonPath("$[?(@.contest_id == " + c.getId() + ")].has_snapshot").value(false))
                .andExpect(jsonPath("$[?(@.contest_id == " + c.getId() + ")].default_freeze_minutes").value(60));

        // 3. POST /{id}/sync 同步成功
        mockMvc.perform(post("/api/rollcall/contests/{id}/sync", c.getId()).session(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pending_count").value(1))
                .andExpect(jsonPath("$.pending_judgements").value(0))
                .andExpect(jsonPath("$.meta.contest_id").value(c.getId()))
                .andExpect(jsonPath("$.meta.has_snapshot").value(true))
                .andExpect(jsonPath("$.meta.has_raw_feed").value(true))
                .andExpect(jsonPath("$.meta.data_revision").value(1))
                .andExpect(jsonPath("$.meta.source").value("oj_sync"))
                .andExpect(jsonPath("$.meta.team_count").value(2))
                .andExpect(jsonPath("$.meta.problem_count").value(1))
                .andExpect(jsonPath("$.meta.freeze_enabled").value(true))
                .andExpect(jsonPath("$.meta.freeze_minutes").value(60));

        // 4. GET /{id} 返回 {meta, data}
        mockMvc.perform(get("/api/rollcall/contests/{id}", c.getId()).session(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.contest_id").value(c.getId()))
                .andExpect(jsonPath("$.meta.data_revision").value(1))
                .andExpect(jsonPath("$.data.schema").value("rollboard/1"))
                .andExpect(jsonPath("$.data.teams.length()").value(2));

        // 5. PUT /{id}/auto-refresh 开启并夹紧过小间隔（5 -> 15）
        mockMvc.perform(put("/api/rollcall/contests/{id}/auto-refresh", c.getId())
                        .session(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true,\"interval_sec\":5}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.auto_refresh_enabled").value(true))
                .andExpect(jsonPath("$.meta.auto_refresh_interval_sec").value(15));

        // 6. PUT /{id}/rules 离线微调，不污染 DB 中的 Contest 表
        String rulesBody = """
                {
                  "title": "现场微调标题",
                  "freeze_minutes": 30,
                  "group_rules": [{"id":"g1","name":"正式组","role":"official","merge_into":""}],
                  "medal_config": {"mode":"count","gold":2,"silver":0,"bronze":0}
                }
                """;
        mockMvc.perform(put("/api/rollcall/contests/{id}/rules", c.getId())
                        .session(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rulesBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.has_rule_override").value(true))
                .andExpect(jsonPath("$.meta.source").value("offline_recalc"))
                .andExpect(jsonPath("$.meta.freeze_minutes").value(30))
                .andExpect(jsonPath("$.meta.default_freeze_minutes").value(60))
                .andExpect(jsonPath("$.meta.data_revision").value(2));

        // 核验 DB 中 Contest 行原封未动
        Contest reloadedFromDb = contests.findById(c.getId()).orElseThrow();
        assertThat(reloadedFromDb.getName()).isEqualTo("2026 新生赛测试");
        assertThat(reloadedFromDb.getFreezeDuration()).isEqualTo("1:00:00");
        assertThat(reloadedFromDb.getMedalConfig().get("gold")).isEqualTo(1);

        // 7. GET /{id}/export-json 导出 .rboard.json 附件（使用覆盖标题）
        MvcResult exportRes = mockMvc.perform(get("/api/rollcall/contests/{id}/export-json", c.getId()).session(admin))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CONTENT_TYPE, org.hamcrest.Matchers.containsString("application/json")))
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, org.hamcrest.Matchers.containsString(".rboard.json")))
                .andReturn();
        Map<?, ?> exportedJson = objectMapper.readValue(exportRes.getResponse().getContentAsByteArray(), Map.class);
        assertThat(exportedJson.get("schema")).isEqualTo("rollboard/1");

        // 8. 清空 title="" 提交 PUT /{id}/rules -> 还原为平台原名
        mockMvc.perform(put("/api/rollcall/contests/{id}/rules", c.getId())
                        .session(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"\",\"freeze_minutes\":30}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.rule_override.title").value("2026 新生赛测试"))
                .andExpect(jsonPath("$.meta.data_revision").value(3));

        // 9. DELETE /{id}/rules 恢复平台默认
        mockMvc.perform(delete("/api/rollcall/contests/{id}/rules", c.getId()).session(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.has_rule_override").value(false))
                .andExpect(jsonPath("$.meta.freeze_minutes").value(60))
                .andExpect(jsonPath("$.meta.data_revision").value(4));
    }

    @Test
    void returns400ForArchivedOrUnboundOjEndpoints() throws Exception {
        Long ojId = createOjConfig();
        Contest noOj = createContest("未绑定OJ赛", "preparing", createForm(), null, null);
        Contest archived = createContest("已归档赛", "archived", createForm(), ojId, "dj-arch");
        Contest archiving = createContest("归档中赛", "archiving", createForm(), ojId, "dj-archiving");
        MockHttpSession admin = adminSession();

        // 未绑定 OJ：sync 和 auto-refresh 均返回 400
        mockMvc.perform(post("/api/rollcall/contests/{id}/sync", noOj.getId()).session(admin))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put("/api/rollcall/contests/{id}/auto-refresh", noOj.getId())
                        .session(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true,\"interval_sec\":30}"))
                .andExpect(status().isBadRequest());

        // archived & archiving：auto-refresh 返回 400
        mockMvc.perform(put("/api/rollcall/contests/{id}/auto-refresh", archived.getId())
                        .session(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true,\"interval_sec\":30}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put("/api/rollcall/contests/{id}/auto-refresh", archiving.getId())
                        .session(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true,\"interval_sec\":30}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void adminOnlyFilterBlocksOperatorWith403AndUnauthenticatedWith401() throws Exception {
        Long formId = createForm();
        Contest c = createContest("鉴权测试赛", "running", formId, null, null);
        MockHttpSession operator = operatorSession();

        // 未登录 -> 401
        mockMvc.perform(get("/api/rollcall/contests"))
                .andExpect(status().isUnauthorized());

        // OPERATOR 访问全部 7 个平台比赛滚榜接口 -> 一律 403
        mockMvc.perform(get("/api/rollcall/contests").session(operator))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("非管理员，禁止执行此操作"));

        mockMvc.perform(get("/api/rollcall/contests/{id}", c.getId()).session(operator))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/rollcall/contests/{id}/sync", c.getId()).session(operator))
                .andExpect(status().isForbidden());

        mockMvc.perform(put("/api/rollcall/contests/{id}/auto-refresh", c.getId())
                        .session(operator)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(put("/api/rollcall/contests/{id}/rules", c.getId())
                        .session(operator)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"freeze_minutes\":30}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(delete("/api/rollcall/contests/{id}/rules", c.getId()).session(operator))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/rollcall/contests/{id}/export-json", c.getId()).session(operator))
                .andExpect(status().isForbidden());

        // ADMIN 可正常访问
        mockMvc.perform(get("/api/rollcall/contests").session(adminSession()))
                .andExpect(status().isOk());
    }
}

package com.contesthelper.controller;

import com.contesthelper.config.AppProperties;
import com.contesthelper.exception.GlobalExceptionHandler;
import com.contesthelper.model.Contest;
import com.contesthelper.model.LiveTrackerSession;
import com.contesthelper.model.OjConfig;
import com.contesthelper.model.RegistrationForm;
import com.contesthelper.repository.ContestRepository;
import com.contesthelper.repository.LiveTrackerSessionRepository;
import com.contesthelper.repository.OjConfigRepository;
import com.contesthelper.repository.RegistrationFormRepository;
import com.contesthelper.service.EventFeedService;
import com.contesthelper.service.LiveTrackerService;
import com.contesthelper.service.OjScoreboardBase;
import com.contesthelper.service.OjScoreboardFactory;
import com.contesthelper.service.PlatformRollcallService;
import com.contesthelper.service.PushTaskService;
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
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 控制器级三方互通与生命周期清理集成测试：
 * <ul>
 *   <li>维度 4：GET /scoreboard/latest 与 POST /scoreboard/fetch 刷新后触发
 *       {@code platformRollcallService.syncFromExternalRefresh(contestId, "scoreboard_sync")}，
 *       且滚榜异常绝不影响榜单 HTTP 主流程</li>
 *   <li>维度 7：PUT /status 归档（直接 archived 与带 OJ 进入 archiving 两条分支）调用
 *       {@code liveTrackerService.disableAutoRefreshForContest} 并落库关闭自动轮询；
 *       DELETE /api/contests/{id} 调用 {@code platformRollcallService.cleanupMemoryForContest} 与
 *       {@code liveTrackerService.cleanupSessionsForDeletedContest} 并删除 DB 会话与磁盘会话目录</li>
 * </ul>
 */
@SpringBootTest
@ActiveProfiles("test")
class ThreeWayLifecycleAndScoreboardSyncControllerTest {

    @Autowired private ContestsController controller;
    @Autowired private ContestRepository contests;
    @Autowired private RegistrationFormRepository forms;
    @Autowired private OjConfigRepository ojConfigs;
    @Autowired private LiveTrackerSessionRepository liveTrackerSessions;
    @Autowired private AppProperties appProperties;
    @Autowired private ObjectMapper objectMapper;

    @MockitoSpyBean private PlatformRollcallService platformRollcallService;
    @MockitoSpyBean private LiveTrackerService liveTrackerService;
    @MockitoSpyBean private OjScoreboardFactory ojScoreboardFactory;
    @MockitoSpyBean private EventFeedService eventFeedService;
    @MockitoSpyBean private PushTaskService pushTaskService;

    private MockMvc mockMvc;
    private final List<Long> createdSessionIds = new ArrayList<>();
    private final List<Long> createdContestIds = new ArrayList<>();
    private final List<Long> createdFormIds = new ArrayList<>();
    private final List<Long> createdOjIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        reset(platformRollcallService, liveTrackerService, ojScoreboardFactory, eventFeedService, pushTaskService);
        this.mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                .build();
    }

    @AfterEach
    void tearDown() {
        for (Long sid : createdSessionIds) {
            try { liveTrackerService.deleteSession(sid); } catch (Exception ignored) {}
            cleanupDir(sessionDir(sid));
        }
        createdSessionIds.clear();
        for (Long cid : createdContestIds) {
            try { platformRollcallService.cleanupMemoryForContest(cid); } catch (Exception ignored) {}
            try { contests.deleteById(cid); } catch (Exception ignored) {}
            cleanupDir(appProperties.dataDirPath().resolve(String.valueOf(cid)));
        }
        createdContestIds.clear();
        for (Long fid : createdFormIds) {
            try { forms.deleteById(fid); } catch (Exception ignored) {}
        }
        createdFormIds.clear();
        for (Long oid : createdOjIds) {
            try { ojConfigs.deleteById(oid); } catch (Exception ignored) {}
        }
        createdOjIds.clear();
    }

    private Path sessionDir(Long sessionId) {
        return appProperties.dataDirPath().resolve("live-tracker").resolve("session-" + sessionId);
    }

    private void cleanupDir(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }

    private Long createForm(String prefix) {
        RegistrationForm f = new RegistrationForm();
        f.setName(prefix + "-" + System.nanoTime());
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
        c.setName("TWCtrl-" + status + "-" + System.nanoTime());
        c.setPrefix("TWC" + (Math.abs(System.nanoTime()) % 100000));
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

    private LiveTrackerSession createLiveSessionForContest(Long contestId, boolean autoRefreshEnabled) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("source_type", "contest");
        req.put("contest_id", contestId);
        req.put("mode", "live");
        req.put("catchup_mode", "all");
        req.put("auto_refresh_enabled", autoRefreshEnabled);
        LiveTrackerSession s = liveTrackerService.createSession(req);
        createdSessionIds.add(s.getId());
        return s;
    }

    private OjScoreboardBase.RawScoreboardData sampleRawScoreboard() {
        var pA = new OjScoreboardBase.ScoreboardProblem("pA", "A", "Problem A", "#ff0000");
        var teams = new LinkedHashMap<String, OjScoreboardBase.ScoreboardTeam>();
        teams.put("t1", new OjScoreboardBase.ScoreboardTeam("t1", "Team 1", "t1", "东华大学"));
        var rows = List.of(new OjScoreboardBase.ScoreboardRow(
                1, "t1", 1, 15,
                List.of(new OjScoreboardBase.ProblemResult("pA", 1, 0, true, 15, true))));
        var state = new OjScoreboardBase.ScoreboardState(
                "2026-12-10T09:00:00+08:00", null, null, null, null);
        return new OjScoreboardBase.RawScoreboardData(rows, teams, List.of(pA), state, "1:00:00");
    }

    // ==================== 维度 4：getLatestScoreboard 与 fetchRealScoreboard 写穿滚榜 + 异常隔离 ====================

    @Test
    void getLatestScoreboardAndFetchRealScoreboardTriggerRollcallWriteThrough_andIsolateRollcallFailure() throws Exception {
        Long ojId = createOjConfig();
        Contest running = createContest("running", createForm("tw-sb"), ojId, "dj-tw-sb");

        OjScoreboardBase.OjScoreboardAdapter adapter = mock(OjScoreboardBase.OjScoreboardAdapter.class);
        doReturn(adapter).when(ojScoreboardFactory).getScoreboardAdapter("domjudge");
        when(adapter.fetchScoreboard(anyString(), anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(sampleRawScoreboard());
        when(adapter.fetchSubmissions(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(List.of(new OjScoreboardBase.SubmissionRun(
                        "t1", "pA", "0:15:00", "correct", "s1", "AC", "j1")));

        Map<String, Object> fakeRendered = new LinkedHashMap<>();
        fakeRendered.put("content", "{}\n");
        fakeRendered.put("warnings", List.of());
        fakeRendered.put("freeze_enabled", true);
        fakeRendered.put("freeze_at_contest_time_sec", 14400);
        fakeRendered.put("hidden_for_resolve_count", 0);
        doReturn(fakeRendered).when(eventFeedService).renderEventFeed(eq(running.getId()), any(), anyBoolean());

        // 1. 正常场景：GET /scoreboard/latest?refresh=true 触发滚榜写穿
        doReturn(true).when(platformRollcallService).syncFromExternalRefresh(running.getId(), "scoreboard_sync");
        mockMvc.perform(get("/api/contests/{id}/scoreboard/latest", running.getId())
                        .param("refresh", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("manual_refresh"))
                .andExpect(jsonPath("$.scoreboard.rows[0].team_id").value("t1"));
        verify(platformRollcallService, times(1)).syncFromExternalRefresh(running.getId(), "scoreboard_sync");

        // 2. 滚榜抛异常：GET /scoreboard/latest?refresh=true 仍必须正常返回 200 及完整榜单
        doThrow(new RuntimeException("simulated rollcall failure"))
                .when(platformRollcallService).syncFromExternalRefresh(running.getId(), "scoreboard_sync");
        mockMvc.perform(get("/api/contests/{id}/scoreboard/latest", running.getId())
                        .param("refresh", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("manual_refresh"))
                .andExpect(jsonPath("$.scoreboard.rows[0].team_id").value("t1"));
        verify(platformRollcallService, times(2)).syncFromExternalRefresh(running.getId(), "scoreboard_sync");

        // 3. 正常场景：POST /scoreboard/fetch 触发滚榜写穿
        clearInvocations(platformRollcallService);
        doReturn(true).when(platformRollcallService).syncFromExternalRefresh(running.getId(), "scoreboard_sync");
        mockMvc.perform(post("/api/contests/{id}/scoreboard/fetch", running.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("draft"))
                .andExpect(jsonPath("$.scoreboard.rows[0].team_id").value("t1"));
        verify(platformRollcallService, times(1)).syncFromExternalRefresh(running.getId(), "scoreboard_sync");

        // 4. 滚榜抛异常：POST /scoreboard/fetch 仍必须正常返回 200 及 draft 榜单
        doThrow(new RuntimeException("simulated rollcall failure on fetch"))
                .when(platformRollcallService).syncFromExternalRefresh(running.getId(), "scoreboard_sync");
        mockMvc.perform(post("/api/contests/{id}/scoreboard/fetch", running.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("draft"))
                .andExpect(jsonPath("$.scoreboard.rows[0].team_id").value("t1"));
        verify(platformRollcallService, times(2)).syncFromExternalRefresh(running.getId(), "scoreboard_sync");
    }

    // ==================== 维度 7：updateContestStatus 归档自动停用 LiveTracker 自动轮询 ====================

    @Test
    void updateContestStatusArchiveAndArchivingBothDisableLiveTrackerAutoRefresh() throws Exception {
        // 1. 无 OJ 比赛：finished -> archived 直接归档分支
        Contest noOjContest = createContest("finished", createForm("tw-arch-nooj"), null, null);
        Contest unrelatedContest = createContest("running", createForm("tw-arch-keep"), null, null);
        LiveTrackerSession sTargetNoOj = createLiveSessionForContest(noOjContest.getId(), true);
        LiveTrackerSession sUnrelated = createLiveSessionForContest(unrelatedContest.getId(), true);
        assertThat(liveTrackerSessions.findById(sTargetNoOj.getId()).orElseThrow().getAutoRefreshEnabled()).isTrue();

        mockMvc.perform(put("/api/contests/{id}/status", noOjContest.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"archived\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("archived"));

        verify(liveTrackerService, times(1)).disableAutoRefreshForContest(noOjContest.getId());
        assertThat(liveTrackerSessions.findById(sTargetNoOj.getId()).orElseThrow().getAutoRefreshEnabled()).isFalse();
        assertThat(liveTrackerSessions.findById(sUnrelated.getId()).orElseThrow().getAutoRefreshEnabled())
                .as("归档比赛绝不能误停用无关比赛的实时追踪会话")
                .isTrue();

        // 2. 有 OJ 比赛：finished -> archiving 异步清理分支
        Long ojId = createOjConfig();
        Contest withOjContest = createContest("finished", createForm("tw-arch-oj"), ojId, "dj-arch-oj");
        LiveTrackerSession sTargetWithOj = createLiveSessionForContest(withOjContest.getId(), true);
        doReturn(true).when(pushTaskService).startCleanupTask(withOjContest.getId());

        mockMvc.perform(put("/api/contests/{id}/status", withOjContest.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"archived\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("archiving"));

        verify(liveTrackerService, times(1)).disableAutoRefreshForContest(withOjContest.getId());
        assertThat(liveTrackerSessions.findById(sTargetWithOj.getId()).orElseThrow().getAutoRefreshEnabled()).isFalse();
    }

    // ==================== 维度 7：deleteContest 清理滚榜内存 + 删除关联实时追踪会话及磁盘目录 ====================

    @Test
    void deleteContestCleansRollcallMemoryAndDeletesAssociatedLiveTrackerSessionsAndDiskDirs() throws Exception {
        Contest toDelete = createContest("archived", createForm("tw-del-a"), null, null);
        Contest toKeep = createContest("running", createForm("tw-del-keep"), null, null);

        LiveTrackerSession sDel1 = createLiveSessionForContest(toDelete.getId(), true);
        LiveTrackerSession sDel2 = createLiveSessionForContest(toDelete.getId(), false);
        LiveTrackerSession sKeep = createLiveSessionForContest(toKeep.getId(), true);

        // 在三个会话对应的磁盘目录写入文件，验证删除比赛时真实清理目标目录且不误删无关目录
        Path dirDel1 = sessionDir(sDel1.getId());
        Path dirDel2 = sessionDir(sDel2.getId());
        Path dirKeep = sessionDir(sKeep.getId());
        Files.createDirectories(dirDel1);
        Files.createDirectories(dirDel2);
        Files.createDirectories(dirKeep);
        Files.writeString(dirDel1.resolve("dataset.json"), "{\"session\":1}", StandardCharsets.UTF_8);
        Files.writeString(dirDel2.resolve("dataset.json"), "{\"session\":2}", StandardCharsets.UTF_8);
        Files.writeString(dirKeep.resolve("dataset.json"), "{\"session\":3}", StandardCharsets.UTF_8);

        mockMvc.perform(delete("/api/contests/{id}", toDelete.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(toDelete.getId()));

        verify(platformRollcallService, times(1)).cleanupMemoryForContest(toDelete.getId());
        verify(liveTrackerService, times(1)).cleanupSessionsForDeletedContest(toDelete.getId());

        // 比赛已删 + 关联的两个 LiveTracker 会话 DB 行与磁盘目录全部清理干净
        assertThat(contests.findById(toDelete.getId())).isEmpty();
        assertThat(liveTrackerSessions.findById(sDel1.getId())).isEmpty();
        assertThat(liveTrackerSessions.findById(sDel2.getId())).isEmpty();
        assertThat(Files.exists(dirDel1)).as("会话 1 磁盘目录必须被彻底删除").isFalse();
        assertThat(Files.exists(dirDel2)).as("会话 2 磁盘目录必须被彻底删除").isFalse();

        // 无关比赛的会话与磁盘目录毫发无伤
        assertThat(liveTrackerSessions.findById(sKeep.getId())).isPresent();
        assertThat(Files.exists(dirKeep.resolve("dataset.json"))).isTrue();
    }
}

package com.contesthelper.service;

import com.contesthelper.config.AppProperties;
import com.contesthelper.exception.ApiException;
import com.contesthelper.model.Contest;
import com.contesthelper.model.LiveTrackerSession;
import com.contesthelper.repository.ContestRepository;
import com.contesthelper.repository.LiveTrackerSessionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 比赛独立最新榜单持久化存储（ContestScoreboardStoreService）与生命周期自动更新调度器
 * （ContestScoreboardAutoRefreshScheduler）单元测试。
 */
class ContestScoreboardStoreAndSchedulerTest {

    @TempDir
    Path tempDir;

    private AppProperties props;
    private ObjectMapper mapper;
    private ContestScoreboardStoreService storeService;
    private ContestRepository contestRepo;
    private ScoreboardService scoreboardService;
    private LiveTrackerSessionRepository liveTrackerSessionRepo;
    private ContestScoreboardAutoRefreshScheduler scheduler;

    @BeforeEach
    void setUp() {
        props = new AppProperties();
        props.setDataDir(tempDir.toString());
        mapper = new ObjectMapper();
        storeService = new ContestScoreboardStoreService(props, mapper);
        contestRepo = mock(ContestRepository.class);
        scoreboardService = mock(ScoreboardService.class);
        liveTrackerSessionRepo = mock(LiveTrackerSessionRepository.class);
        scheduler = new ContestScoreboardAutoRefreshScheduler(
                contestRepo, storeService, scoreboardService, liveTrackerSessionRepo);
    }

    private Contest contest(Long id, String status, Long ojConfigId, String ojContestId) {
        Contest c = new Contest();
        c.setId(id);
        c.setName("2026 新生赛 #" + id);
        c.setStatus(status);
        c.setOjConfigId(ojConfigId);
        c.setOjContestId(ojContestId);
        return c;
    }

    private Map<String, Object> sampleScoreboard(Map<String, Object> state, boolean hasPendingProblem) {
        Map<String, Object> prob = new LinkedHashMap<>();
        prob.put("problem_id", "A");
        prob.put("num_judged", 1);
        prob.put("num_pending", hasPendingProblem ? 1 : 0);
        prob.put("solved", !hasPendingProblem);
        prob.put("time", hasPendingProblem ? 0 : 12);
        prob.put("first_to_solve", !hasPendingProblem);

        Map<String, Object> row = new LinkedHashMap<>();
        row.put("rank", 1);
        row.put("team_id", "t1");
        row.put("team_name", "Team One");
        row.put("num_solved", hasPendingProblem ? 0 : 1);
        row.put("total_time", hasPendingProblem ? 0 : 12);
        row.put("problems", List.of(prob));
        row.put("has_submitted", true);
        row.put("submission_count", 1);

        Map<String, Object> sb = new LinkedHashMap<>();
        sb.put("rows", List.of(row));
        sb.put("problems", List.of(Map.of("id", "A", "label", "A", "name", "Hello")));
        sb.put("contest_time", "1:00:00");
        sb.put("state", state);
        return sb;
    }

    @Test
    void saveLatestAndLoadLatestAreAtomicAndRecordAttemptFailurePreservesSnapshot() {
        long contestId = 101L;
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("started", "2026-12-10T09:00:00+08:00");
        state.put("frozen", null);
        state.put("ended", null);
        state.put("thawed", null);
        state.put("finalized", null);
        Map<String, Object> sb = sampleScoreboard(state, false);

        Map<String, Object> savedMeta = storeService.saveLatest(contestId, sb, "oj_live", Set.of("t1", "t_ce"));

        assertThat(savedMeta.get("fetched_at")).isNotNull();
        assertThat(savedMeta.get("source")).isEqualTo("oj_live");
        assertThat(savedMeta.get("has_pending")).isEqualTo(false);
        assertThat(savedMeta.get("last_attempt_ok")).isEqualTo(true);
        assertThat(savedMeta.get("last_error")).isNull();
        @SuppressWarnings("unchecked")
        List<String> submitted = (List<String>) savedMeta.get("submitted_team_ids");
        assertThat(submitted).containsExactlyInAnyOrder("t1", "t_ce");

        // 原子写入不应残留 .tmp 文件
        Path dir = storeService.getScoreboardDir(contestId);
        assertThat(Files.exists(dir.resolve("latest.json"))).isTrue();
        assertThat(Files.exists(dir.resolve("meta.json"))).isTrue();
        assertThat(Files.exists(dir.resolve("latest.json.tmp"))).isFalse();
        assertThat(Files.exists(dir.resolve("meta.json.tmp"))).isFalse();

        String originalFetchedAt = String.valueOf(savedMeta.get("fetched_at"));

        // 拉取失败只记录错误，绝不覆盖 latest.json 与 fetched_at
        storeService.recordAttemptFailure(contestId, "502 Bad Gateway from DOMjudge");

        Optional<ContestScoreboardStoreService.StoredScoreboard> loadedOpt = storeService.loadLatest(contestId);
        assertThat(loadedOpt).isPresent();
        var loaded = loadedOpt.get();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) loaded.scoreboard().get("rows");
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("team_id")).isEqualTo("t1");

        assertThat(loaded.meta().get("fetched_at")).isEqualTo(originalFetchedAt);
        assertThat(loaded.meta().get("source")).isEqualTo("oj_live");
        assertThat(loaded.meta().get("last_attempt_ok")).isEqualTo(false);
        assertThat(String.valueOf(loaded.meta().get("last_error"))).contains("502 Bad Gateway");
    }

    @Test
    void evaluateAndAutoStop_finalizedStopsWithContestFinalized() {
        Contest c = contest(201L, "running", 1L, "c201");
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("started", "2026-12-10T09:00:00+08:00");
        state.put("ended", "2026-12-10T14:00:00+08:00");
        state.put("finalized", "2026-12-10T14:15:00+08:00");
        Map<String, Object> sb = sampleScoreboard(state, true); // 即使有 pending，finalized 也立即停机

        String reason = storeService.evaluateAndAutoStopIfTerminal(c, sb);

        assertThat(reason).isEqualTo("contest_finalized");
        Map<String, Object> status = storeService.getAutoRefreshStatus(c, false);
        assertThat(status.get("enabled")).isEqualTo(false);
        assertThat(status.get("auto_stopped_reason")).isEqualTo("contest_finalized");
    }

    @Test
    void evaluateAndAutoStop_endedWithoutPendingStops_endedWithPendingKeepsRunning() {
        Contest c = contest(202L, "running", 1L, "c202");

        // 1. ended != null 且 has_pending == true -> 绝不停止，继续等待判完
        Map<String, Object> endedState = new LinkedHashMap<>();
        endedState.put("started", "2026-12-10T09:00:00+08:00");
        endedState.put("ended", "2026-12-10T14:00:00+08:00");
        endedState.put("finalized", null);
        Map<String, Object> sbWithPending = sampleScoreboard(endedState, true);

        String reasonPending = storeService.evaluateAndAutoStopIfTerminal(c, sbWithPending);
        assertThat(reasonPending).isNull();
        Map<String, Object> statusWhilePending = storeService.getAutoRefreshStatus(c, false);
        assertThat(statusWhilePending.get("enabled")).isEqualTo(true);
        assertThat(statusWhilePending.get("auto_stopped_reason")).isNull();

        // 2. ended != null 且 has_pending == false -> 自动停机并记录 contest_ended_no_pending
        Map<String, Object> sbNoPending = sampleScoreboard(endedState, false);
        String reasonDone = storeService.evaluateAndAutoStopIfTerminal(c, sbNoPending);
        assertThat(reasonDone).isEqualTo("contest_ended_no_pending");
        Map<String, Object> statusAfterDone = storeService.getAutoRefreshStatus(c, false);
        assertThat(statusAfterDone.get("enabled")).isEqualTo(false);
        assertThat(statusAfterDone.get("auto_stopped_reason")).isEqualTo("contest_ended_no_pending");
    }

    @Test
    void onContestStatusChanged_respectsExplicitDisableAndStopsOnTerminalStatuses() {
        Contest c = contest(203L, "running", 1L, "c203");

        // running 且未显式关闭 -> 默认开启
        assertThat(storeService.getAutoRefreshStatus(c, false).get("enabled")).isEqualTo(true);

        // 用户显式关闭
        storeService.updateAutoRefreshConfig(c, false, 60);
        assertThat(storeService.getAutoRefreshStatus(c, false).get("enabled")).isEqualTo(false);
        assertThat(storeService.getAutoRefreshStatus(c, false).get("interval_sec")).isEqualTo(60);

        // 再次切换到 running：因用户显式关闭过，绝不被强行重新打开
        storeService.onContestStatusChanged(c, "running");
        assertThat(storeService.getAutoRefreshStatus(c, false).get("enabled")).isEqualTo(false);

        // 切到 finished -> 自动关闭并记录 contest_status_finished
        c.setStatus("finished");
        storeService.onContestStatusChanged(c, "finished");
        Map<String, Object> finishedStatus = storeService.getAutoRefreshStatus(c, false);
        assertThat(finishedStatus.get("enabled")).isEqualTo(false);
        assertThat(finishedStatus.get("auto_stopped_reason")).isEqualTo("contest_status_finished");

        // 切到 archiving / archived -> 记录 contest_archived
        c.setStatus("archiving");
        storeService.onContestStatusChanged(c, "archiving");
        assertThat(storeService.getAutoRefreshStatus(c, false).get("auto_stopped_reason")).isEqualTo("contest_archived");

        c.setStatus("archived");
        storeService.onContestStatusChanged(c, "archived");
        assertThat(storeService.getAutoRefreshStatus(c, false).get("auto_stopped_reason")).isEqualTo("contest_archived");
    }

    @Test
    void onContestStatusChanged_unexplicitAutoStoppedContestReEnablesWhenBackToRunning() {
        Contest c = contest(204L, "running", 1L, "c204");
        storeService.onContestStatusChanged(c, "running");
        assertThat(storeService.getAutoRefreshStatus(c, false).get("enabled")).isEqualTo(true);

        c.setStatus("finished");
        storeService.onContestStatusChanged(c, "finished");
        assertThat(storeService.getAutoRefreshStatus(c, false).get("enabled")).isEqualTo(false);
        assertThat(storeService.getAutoRefreshStatus(c, false).get("auto_stopped_reason")).isEqualTo("contest_status_finished");

        // 从 finished 切回 running，用户从未显式关闭 -> 自动重新开启并清空旧停机原因
        c.setStatus("running");
        storeService.onContestStatusChanged(c, "running");
        Map<String, Object> status = storeService.getAutoRefreshStatus(c, false);
        assertThat(status.get("enabled")).isEqualTo(true);
        assertThat(status.get("auto_stopped_reason")).isNull();
    }

    @Test
    void updateAutoRefreshConfigRejectsTerminalOrNoOjContests() {
        Contest finished = contest(205L, "finished", 1L, "c205");
        assertThatThrownBy(() -> storeService.updateAutoRefreshConfig(finished, true, 30))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("已结束");

        Contest archiving = contest(206L, "archiving", 1L, "c206");
        assertThatThrownBy(() -> storeService.updateAutoRefreshConfig(archiving, true, 30))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("归档");

        Contest archived = contest(207L, "archived", 1L, "c207");
        assertThatThrownBy(() -> storeService.updateAutoRefreshConfig(archived, false, 30))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("归档");

        Contest noOj = contest(208L, "running", null, null);
        assertThatThrownBy(() -> storeService.updateAutoRefreshConfig(noOj, true, 30))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("未关联 OJ");
    }

    @Test
    void schedulerSkipsContestWhenDelegatedToActiveLiveTrackerSession() {
        Contest c = contest(301L, "running", 1L, "c301");
        when(contestRepo.findAllByOrderByIdDesc()).thenReturn(List.of(c));

        LiveTrackerSession activeTracker = LiveTrackerSession.builder()
                .id(11L)
                .sourceType("contest")
                .contestId(301L)
                .mode("live")
                .autoRefreshEnabled(true)
                .lastSyncAt(LocalDateTime.now(ZoneOffset.UTC).minusSeconds(10))
                .botConfig(new LinkedHashMap<>())
                .build();
        when(liveTrackerSessionRepo.findByModeAndAutoRefreshEnabledTrue("live"))
                .thenReturn(List.of(activeTracker));

        assertThat(scheduler.isDelegatedToLiveTracker(301L)).isTrue();
        Map<String, Object> status = storeService.getAutoRefreshStatus(c, scheduler.isDelegatedToLiveTracker(301L));
        assertThat(status.get("delegated_to_live_tracker")).isEqualTo(true);

        scheduler.tick();

        verify(scoreboardService, never()).buildScoreboardDataWithSubmissionTracking(anyLong());
    }

    @Test
    void schedulerRunsAndAutoStopsWhenNotDelegated_andEmergencyStoppedTrackerDoesNotDelegate() {
        Contest c = contest(302L, "running", 1L, "c302");
        when(contestRepo.findAllByOrderByIdDesc()).thenReturn(List.of(c));

        // 急停状态的实时追踪会话不应算作委派
        Map<String, Object> botCfg = new LinkedHashMap<>();
        botCfg.put("emergency_stopped", true);
        LiveTrackerSession stoppedTracker = LiveTrackerSession.builder()
                .id(12L)
                .sourceType("contest")
                .contestId(302L)
                .mode("live")
                .autoRefreshEnabled(true)
                .lastSyncAt(LocalDateTime.now(ZoneOffset.UTC).minusSeconds(5))
                .botConfig(botCfg)
                .build();
        when(liveTrackerSessionRepo.findByModeAndAutoRefreshEnabledTrue("live"))
                .thenReturn(List.of(stoppedTracker));

        assertThat(scheduler.isDelegatedToLiveTracker(302L)).isFalse();

        Map<String, Object> finalizedState = new LinkedHashMap<>();
        finalizedState.put("started", "2026-12-10T09:00:00+08:00");
        finalizedState.put("ended", "2026-12-10T14:00:00+08:00");
        finalizedState.put("finalized", "2026-12-10T14:20:00+08:00");
        when(scoreboardService.buildScoreboardDataWithSubmissionTracking(302L))
                .thenReturn(sampleScoreboard(finalizedState, false));

        scheduler.tick();

        verify(scoreboardService, times(1)).buildScoreboardDataWithSubmissionTracking(302L);
        var stored = storeService.loadLatest(302L);
        assertThat(stored).isPresent();
        assertThat(stored.get().meta().get("source")).isEqualTo("auto_refresh");
        // 终态落盘后已自动停机
        assertThat(storeService.getAutoRefreshStatus(c, false).get("enabled")).isEqualTo(false);
        assertThat(storeService.getAutoRefreshStatus(c, false).get("auto_stopped_reason")).isEqualTo("contest_finalized");
        assertThat(storeService.isDueForAutoRefresh(c, Instant.now().plusSeconds(3600))).isFalse();
    }

    @Test
    void schedulerFailureIsSilentAndPreservesPreviousSnapshot() {
        Contest c = contest(303L, "running", 1L, "c303");
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("started", "2026-12-10T09:00:00+08:00");
        Map<String, Object> initialMeta = storeService.saveLatest(303L, sampleScoreboard(state, false), "oj_live", Set.of("t1"));
        String originalFetchedAt = String.valueOf(initialMeta.get("fetched_at"));

        // 手动将 last_attempt_at 调早，确保到期触发
        storeService.updateAutoRefreshConfig(c, true, 15);
        // 通过修改 meta.json 里的 last_attempt_at 为 60 秒前
        try {
            Path metaPath = storeService.getScoreboardDir(303L).resolve("meta.json");
            @SuppressWarnings("unchecked")
            Map<String, Object> meta = mapper.readValue(Files.readString(metaPath), LinkedHashMap.class);
            meta.put("last_attempt_at", "2026-01-01T00:00:00+08:00");
            Files.writeString(metaPath, mapper.writeValueAsString(meta));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        when(contestRepo.findAllByOrderByIdDesc()).thenReturn(List.of(c));
        when(liveTrackerSessionRepo.findByModeAndAutoRefreshEnabledTrue("live")).thenReturn(List.of());
        when(scoreboardService.buildScoreboardDataWithSubmissionTracking(303L))
                .thenThrow(new RuntimeException("DOMjudge connection refused"));

        // 不抛异常（完全静默）
        scheduler.tick();

        verify(scoreboardService, times(1)).buildScoreboardDataWithSubmissionTracking(303L);
        var loaded = storeService.loadLatest(303L);
        assertThat(loaded).isPresent();
        assertThat(loaded.get().meta().get("fetched_at")).isEqualTo(originalFetchedAt);
        assertThat(loaded.get().meta().get("last_attempt_ok")).isEqualTo(false);
        assertThat(String.valueOf(loaded.get().meta().get("last_error"))).contains("connection refused");
    }
}

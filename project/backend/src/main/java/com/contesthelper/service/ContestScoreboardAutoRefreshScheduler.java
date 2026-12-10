package com.contesthelper.service;

import com.contesthelper.model.Contest;
import com.contesthelper.model.LiveTrackerSession;
import com.contesthelper.repository.ContestRepository;
import com.contesthelper.repository.LiveTrackerSessionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 比赛最新榜单生命周期感知后台自动更新调度器。
 *
 * <ul>
 *   <li>每 5 秒扫描所有关联了 OJ 且未归档/未结束的比赛</li>
 *   <li>若同比赛存在活跃的 live 模式「平台比赛」实时追踪会话，跳过重复拉取（由实时追踪被动回写）</li>
 *   <li>同比赛防重入；拉取失败完全静默，绝不覆盖旧快照</li>
 *   <li>检测到终态时在落盘后自动停止后台轮询</li>
 * </ul>
 */
@Component
public class ContestScoreboardAutoRefreshScheduler {

    private static final Logger log = LoggerFactory.getLogger(ContestScoreboardAutoRefreshScheduler.class);
    private static final long LIVE_TRACKER_ACTIVE_WINDOW_SEC = 120L;

    private final ContestRepository contests;
    private final ContestScoreboardStoreService storeService;
    private final ScoreboardService scoreboardService;
    private final LiveTrackerSessionRepository liveTrackerSessions;
    private final ConcurrentHashMap<Long, AtomicBoolean> inFlight = new ConcurrentHashMap<>();

    public ContestScoreboardAutoRefreshScheduler(ContestRepository contests,
                                                 ContestScoreboardStoreService storeService,
                                                 ScoreboardService scoreboardService,
                                                 LiveTrackerSessionRepository liveTrackerSessions) {
        this.contests = contests;
        this.storeService = storeService;
        this.scoreboardService = scoreboardService;
        this.liveTrackerSessions = liveTrackerSessions;
    }

    @Scheduled(fixedDelay = 5000, initialDelay = 8000)
    public void tick() {
        List<Contest> allContests;
        try {
            allContests = contests.findAllByOrderByIdDesc();
        } catch (Exception e) {
            log.debug("读取比赛列表失败，跳过本轮榜单自动更新调度: {}", e.getMessage());
            return;
        }

        Instant now = Instant.now();
        for (Contest contest : allContests) {
            if (!ContestScoreboardStoreService.hasOjBinding(contest)) {
                continue;
            }
            if (List.of("finished", "archiving", "archived").contains(contest.getStatus())) {
                continue;
            }
            if (!storeService.isDueForAutoRefresh(contest, now)) {
                continue;
            }
            if (isDelegatedToLiveTracker(contest.getId())) {
                continue;
            }
            AtomicBoolean guard = inFlight.computeIfAbsent(contest.getId(), k -> new AtomicBoolean(false));
            if (!guard.compareAndSet(false, true)) {
                continue;
            }
            try {
                Map<String, Object> scoreboard = scoreboardService.buildScoreboardDataWithSubmissionTracking(contest.getId());
                Set<String> submittedTeamIds = ScoreboardService.extractSubmittedTeamIds(scoreboard);
                storeService.saveLatest(contest.getId(), scoreboard, "auto_refresh", submittedTeamIds);
                storeService.evaluateAndAutoStopIfTerminal(contest, scoreboard);
            } catch (Exception e) {
                storeService.recordAttemptFailure(contest.getId(), e.getMessage());
                log.debug("比赛 {} 后台自动更新榜单失败（已静默忽略）: {}", contest.getId(), e.getMessage());
            } finally {
                guard.set(false);
            }
        }
    }

    /**
     * 判断指定比赛的榜单自动更新是否正由活跃的 live 模式「平台比赛」实时追踪会话代为回写。
     */
    public boolean isDelegatedToLiveTracker(Long contestId) {
        if (contestId == null) {
            return false;
        }
        List<LiveTrackerSession> activeSessions;
        try {
            activeSessions = liveTrackerSessions.findByModeAndAutoRefreshEnabledTrue("live");
        } catch (Exception e) {
            return false;
        }
        LocalDateTime nowUtc = LocalDateTime.now(ZoneOffset.UTC);
        for (LiveTrackerSession s : activeSessions) {
            if (!"contest".equals(s.getSourceType()) || !contestId.equals(s.getContestId())) {
                continue;
            }
            if (isEmergencyStopped(s)) {
                continue;
            }
            if (isRecentlySyncedOrFresh(s, nowUtc)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isEmergencyStopped(LiveTrackerSession s) {
        if (s.getBotConfig() == null) {
            return false;
        }
        Object v = s.getBotConfig().get("emergency_stopped");
        return Boolean.TRUE.equals(v) || "true".equalsIgnoreCase(String.valueOf(v));
    }

    private static boolean isRecentlySyncedOrFresh(LiveTrackerSession s, LocalDateTime nowUtc) {
        if (s.getLastSyncAt() != null) {
            long ageSec = Duration.between(s.getLastSyncAt(), nowUtc).getSeconds();
            if (ageSec <= LIVE_TRACKER_ACTIVE_WINDOW_SEC) {
                return true;
            }
        }
        if (Boolean.TRUE.equals(s.getLastAttemptOk()) && s.getLastAttemptAt() != null) {
            long ageSec = Duration.between(s.getLastAttemptAt(), nowUtc).getSeconds();
            if (ageSec <= LIVE_TRACKER_ACTIVE_WINDOW_SEC) {
                return true;
            }
        }
        // 新建会话刚开启自动刷新、尚未完成首次轮询时也视作活跃
        if (s.getLastSyncAt() == null && s.getLastAttemptAt() == null && s.getCreatedAt() != null) {
            long ageSec = Duration.between(s.getCreatedAt(), nowUtc).getSeconds();
            return ageSec <= LIVE_TRACKER_ACTIVE_WINDOW_SEC;
        }
        return false;
    }
}

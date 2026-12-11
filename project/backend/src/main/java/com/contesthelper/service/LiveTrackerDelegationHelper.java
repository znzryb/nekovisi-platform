package com.contesthelper.service;

import com.contesthelper.model.LiveTrackerSession;
import com.contesthelper.repository.LiveTrackerSessionRepository;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 实时追踪（LiveTracker）120s 活跃窗口委派判定统一工具。
 *
 * <p>供比赛最新榜单自动刷新调度器、平台比赛滚榜自动刷新调度器以及滚榜元数据视图共用，
 * 保证三处对“某场平台比赛是否正由活跃 live 模式实时追踪会话代为拉取并回写”的判定 100% 一致：
 * <ul>
 *   <li>{@code mode == "live"} 且 {@code autoRefreshEnabled == true}</li>
 *   <li>{@code sourceType == "contest"} 且 {@code contestId} 匹配</li>
 *   <li>未处于急停态（{@code !emergency_stopped}）</li>
 *   <li>最近 120s 内有成功同步、最近 120s 内有成功尝试，或新建后 120s 内尚未完成首次轮询</li>
 * </ul>
 */
public final class LiveTrackerDelegationHelper {

    public static final long LIVE_TRACKER_ACTIVE_WINDOW_SEC = 120L;

    private LiveTrackerDelegationHelper() {
    }

    /** 判断指定平台比赛当前是否正由活跃的 live 模式实时追踪会话代为轮询。 */
    public static boolean isDelegatedToLiveTracker(LiveTrackerSessionRepository repo, Long contestId) {
        return isDelegatedToLiveTracker(repo, contestId, Instant.now());
    }

    /** 判断指定平台比赛在 {@code now} 时刻是否正由活跃的 live 模式实时追踪会话代为轮询。 */
    public static boolean isDelegatedToLiveTracker(LiveTrackerSessionRepository repo,
                                                   Long contestId,
                                                   Instant now) {
        if (repo == null || contestId == null) {
            return false;
        }
        List<LiveTrackerSession> activeSessions;
        try {
            activeSessions = repo.findByModeAndAutoRefreshEnabledTrue("live");
        } catch (Exception e) {
            return false;
        }
        if (activeSessions == null || activeSessions.isEmpty()) {
            return false;
        }
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now != null ? now : Instant.now(), ZoneOffset.UTC);
        for (LiveTrackerSession s : activeSessions) {
            if (isActiveDelegationSession(s, nowUtc) && contestId.equals(s.getContestId())) {
                return true;
            }
        }
        return false;
    }

    /** 批量查询当前所有处于活跃委派窗口内的平台比赛 ID 集合（用于列表视图避免 N+1 查询）。 */
    public static Set<Long> findDelegatedContestIds(LiveTrackerSessionRepository repo, Instant now) {
        if (repo == null) {
            return Set.of();
        }
        List<LiveTrackerSession> activeSessions;
        try {
            activeSessions = repo.findByModeAndAutoRefreshEnabledTrue("live");
        } catch (Exception e) {
            return Set.of();
        }
        if (activeSessions == null || activeSessions.isEmpty()) {
            return Set.of();
        }
        LocalDateTime nowUtc = LocalDateTime.ofInstant(now != null ? now : Instant.now(), ZoneOffset.UTC);
        Set<Long> out = new LinkedHashSet<>();
        for (LiveTrackerSession s : activeSessions) {
            if (isActiveDelegationSession(s, nowUtc) && s.getContestId() != null) {
                out.add(s.getContestId());
            }
        }
        return out;
    }

    private static boolean isActiveDelegationSession(LiveTrackerSession s, LocalDateTime nowUtc) {
        if (s == null) {
            return false;
        }
        if (!"contest".equals(s.getSourceType()) || s.getContestId() == null) {
            return false;
        }
        if (isEmergencyStopped(s)) {
            return false;
        }
        return isRecentlySyncedOrFresh(s, nowUtc);
    }

    public static boolean isEmergencyStopped(LiveTrackerSession s) {
        if (s == null || s.getBotConfig() == null) {
            return false;
        }
        Object v = s.getBotConfig().get("emergency_stopped");
        return Boolean.TRUE.equals(v) || "true".equalsIgnoreCase(String.valueOf(v));
    }

    public static boolean isRecentlySyncedOrFresh(LiveTrackerSession s, LocalDateTime nowUtc) {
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

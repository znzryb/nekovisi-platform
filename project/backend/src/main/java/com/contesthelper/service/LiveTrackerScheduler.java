package com.contesthelper.service;

import com.contesthelper.model.Contest;
import com.contesthelper.model.LiveTrackerSession;
import com.contesthelper.repository.ContestRepository;
import com.contesthelper.repository.LiveTrackerSessionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 实时榜单追踪后台静默自动轮询调度器。
 *
 * <ul>
 *   <li>每 3 秒扫描开启了 {@code autoRefreshEnabled} 且处于 {@code live} 模式的会话</li>
 *   <li>按单会话 {@code autoRefreshIntervalSec}（5s..60s）节流触发</li>
 *   <li>同会话防重入；拉取失败静默保留上次成功数据、绝不关停自动更新</li>
 * </ul>
 */
@Component
public class LiveTrackerScheduler {

    private static final Logger log = LoggerFactory.getLogger(LiveTrackerScheduler.class);

    private final LiveTrackerSessionRepository sessions;
    private final LiveTrackerService trackerService;
    private final ContestRepository contests;
    private final ConcurrentHashMap<Long, AtomicBoolean> inFlight = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, LocalDateTime> lastReplayReminderAt = new ConcurrentHashMap<>();

    public LiveTrackerScheduler(LiveTrackerSessionRepository sessions,
                                LiveTrackerService trackerService) {
        this(sessions, trackerService, null);
    }

    @Autowired
    public LiveTrackerScheduler(LiveTrackerSessionRepository sessions,
                                LiveTrackerService trackerService,
                                @Nullable ContestRepository contests) {
        this.sessions = sessions;
        this.trackerService = trackerService;
        this.contests = contests;
    }

    @Scheduled(fixedDelay = 2000, initialDelay = 4000)
    public void tick() {
        List<LiveTrackerSession> active;
        try {
            active = sessions.findByModeAndAutoRefreshEnabledTrue("live");
        } catch (Exception e) {
            log.debug("读取实时追踪会话失败，跳过本轮调度: {}", e.getMessage());
            return;
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        for (LiveTrackerSession s : active) {
            if ("contest".equals(s.getSourceType()) && s.getContestId() != null && contests != null) {
                Contest contest;
                try {
                    contest = contests.findById(s.getContestId()).orElse(null);
                } catch (Exception e) {
                    log.debug("查询实时追踪会话 {} 关联比赛 {} 失败，跳过本轮轮询: {}",
                            s.getId(), s.getContestId(), e.getMessage());
                    continue;
                }
                if (contest == null || PlatformRollcallService.isArchivedStatus(contest.getStatus())) {
                    try {
                        int disabled = trackerService.disableAutoRefreshForContest(s.getContestId());
                        log.info("关联比赛 {} 已不存在或已归档，自动停用实时追踪自动轮询（{} 个会话）",
                                s.getContestId(), disabled);
                    } catch (Exception e) {
                        log.warn("自动停用比赛 {} 的实时追踪自动轮询失败（已忽略）: {}",
                                s.getContestId(), e.getMessage());
                    }
                    continue;
                }
            }
            if ("rollcall_slot".equals(s.getSourceType())) {
                // 滚榜离线槽位无远端可拉（除非槽位本身更新，此时可手动或随槽位拉取）；跳过高频空轮询，按常规间隔也可同步槽位
            }
            if (!isDue(s, now)) {
                continue;
            }
            AtomicBoolean guard = inFlight.computeIfAbsent(s.getId(), k -> new AtomicBoolean(false));
            if (!guard.compareAndSet(false, true)) {
                continue;
            }
            try {
                trackerService.syncSession(s.getId(), true);
                trackerService.checkReminders(s.getId());
            } catch (Throwable t) {
                log.debug("实时追踪会话 {} 自动轮询异常（已静默忽略）: {}", s.getId(), t.getMessage());
            } finally {
                guard.set(false);
            }
        }

        // 回放模式开启「发往测试群」时，同样运行统一的积压/超时提醒引擎（单会话隔离 + 节流防重入）
        List<LiveTrackerSession> replays;
        try {
            replays = sessions.findByMode("replay");
        } catch (Exception e) {
            log.debug("读取回放追踪会话失败，跳过本轮提醒调度: {}", e.getMessage());
            return;
        }
        for (LiveTrackerSession s : replays) {
            if (s.getBotConfig() == null) continue;
            Object modeVal = s.getBotConfig().get("replay_send_mode");
            String sendMode = modeVal == null ? "test_group_throttled" : String.valueOf(modeVal).trim();
            if ("silent".equalsIgnoreCase(sendMode)) {
                continue;
            }
            if ("true".equalsIgnoreCase(String.valueOf(s.getBotConfig().getOrDefault("emergency_stopped", "false")))) {
                continue;
            }
            LocalDateTime prev = lastReplayReminderAt.get(s.getId());
            if (prev != null && Duration.between(prev, now).getSeconds() < 10) {
                continue;
            }
            AtomicBoolean guard = inFlight.computeIfAbsent(s.getId(), k -> new AtomicBoolean(false));
            if (!guard.compareAndSet(false, true)) {
                continue;
            }
            try {
                lastReplayReminderAt.put(s.getId(), now);
                trackerService.checkReminders(s.getId());
            } catch (Throwable t) {
                log.debug("回放会话 {} 提醒检查异常（已静默忽略）: {}", s.getId(), t.getMessage());
            } finally {
                guard.set(false);
            }
        }
    }

    static boolean isDue(LiveTrackerSession s, LocalDateTime now) {
        int interval = s.getAutoRefreshIntervalSec() == null ? 10 : Math.max(2, Math.min(60, s.getAutoRefreshIntervalSec()));
        LocalDateTime lastRef = s.getLastAttemptAt() != null ? s.getLastAttemptAt() : s.getLastSyncAt();
        if (lastRef == null) return true;
        return Duration.between(lastRef, now).getSeconds() >= interval;
    }
}

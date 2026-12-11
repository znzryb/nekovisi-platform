package com.contesthelper.service;

import com.contesthelper.model.Contest;
import com.contesthelper.repository.ContestRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 平台比赛滚榜后台静默自动更新调度器。
 *
 * <ul>
 *   <li>每 5 秒扫描全部平台比赛，重启后端后自动恢复磁盘中开启了自动更新的比赛</li>
 *   <li>按单比赛 {@code autoRefreshIntervalSec}（15s..3600s）节流触发</li>
 *   <li>按比赛 ID 维度的 {@link AtomicBoolean} 防重入，避免慢 OJ 堆积并发请求</li>
 *   <li>若同比赛存在活跃的 live 模式「平台比赛」实时追踪会话（120s 活跃窗口），自动委派避让跳过重复轮询</li>
 *   <li>比赛进入 {@code archiving}/{@code archived} 时自动跳过并关闭 {@code auto_refresh_enabled}</li>
 *   <li>单比赛拉取失败完全静默，绝不中断其他比赛调度，绝不关闭自动更新开关</li>
 * </ul>
 */
@Component
public class PlatformRollcallAutoRefreshScheduler {

    private static final Logger log = LoggerFactory.getLogger(PlatformRollcallAutoRefreshScheduler.class);

    private final ContestRepository contests;
    private final PlatformRollcallService platformRollcallService;
    private final ConcurrentHashMap<Long, AtomicBoolean> inFlight = new ConcurrentHashMap<>();

    public PlatformRollcallAutoRefreshScheduler(ContestRepository contests,
                                                PlatformRollcallService platformRollcallService) {
        this.contests = contests;
        this.platformRollcallService = platformRollcallService;
    }

    @Scheduled(fixedDelay = 5000, initialDelay = 7000)
    public void tick() {
        List<Contest> allContests;
        try {
            allContests = contests.findAllByOrderByIdDesc();
        } catch (Exception e) {
            log.debug("读取平台比赛列表失败，跳过本轮滚榜自动更新调度: {}", e.getMessage());
            return;
        }

        long nowEpochSec = Instant.now().getEpochSecond();
        for (Contest contest : allContests) {
            if (contest == null || contest.getId() == null) {
                continue;
            }
            Long contestId = contest.getId();

            if (PlatformRollcallService.isArchivedStatus(contest.getStatus())) {
                try {
                    platformRollcallService.disableAutoRefreshIfArchived(contest);
                } catch (Throwable t) {
                    log.debug("关闭已归档比赛 {} 滚榜自动更新失败（已忽略）: {}", contestId, t.getMessage());
                }
                continue;
            }

            if (!PlatformRollcallService.hasOjBinding(contest)) {
                continue;
            }

            PlatformRollcallService.PlatformRollcallMeta stored;
            try {
                stored = platformRollcallService.readStoredSnapshotMeta(contestId).orElse(null);
            } catch (Throwable t) {
                log.debug("读取比赛 {} 滚榜元数据失败（已跳过）: {}", contestId, t.getMessage());
                continue;
            }
            if (stored == null || !stored.autoRefreshEnabled()) {
                continue;
            }
            if (!isDue(stored, nowEpochSec)) {
                continue;
            }
            if (platformRollcallService.isDelegatedToLiveTracker(contestId)) {
                continue;
            }

            AtomicBoolean guard = inFlight.computeIfAbsent(contestId, k -> new AtomicBoolean(false));
            if (!guard.compareAndSet(false, true)) {
                continue;
            }
            try {
                platformRollcallService.syncContest(contestId, true);
            } catch (Throwable t) {
                // 双重兜底：绝不让单场异常中断调度线程或关闭自动更新
                log.debug("平台比赛 {} 滚榜后台自动更新异常（已静默忽略）: {}", contestId, t.getMessage());
            } finally {
                guard.set(false);
            }
        }
    }

    static boolean isDue(PlatformRollcallService.PlatformRollcallMeta meta, long nowEpochSec) {
        String lastRef = meta.lastAttemptAt() != null ? meta.lastAttemptAt() : meta.lastSuccessAt();
        if (lastRef == null || lastRef.isBlank()) {
            return true;
        }
        try {
            long lastEpochSec = OffsetDateTime.parse(lastRef).toEpochSecond();
            int intervalSec = PlatformRollcallService.clampIntervalSec(meta.autoRefreshIntervalSec());
            return (nowEpochSec - lastEpochSec) >= intervalSec;
        } catch (Exception e) {
            return true;
        }
    }
}

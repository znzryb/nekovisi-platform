package com.contesthelper.service;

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
 * 滚榜槽位后台静默自动更新调度器。
 *
 * <p>核心原则：
 * <ul>
 *   <li>每 5 秒检查一次磁盘上的 8 个槽位；重启后端后自动恢复之前开启了自动更新的槽位</li>
 *   <li>按单槽配置的 {@code autoRefreshIntervalSec}（15s..3600s）节流触发</li>
 *   <li>同槽防重入（避免慢 OJ 堆积并发请求）</li>
 *   <li>拉取失败完全静默：保留已有离线快照、绝不关闭 {@code autoRefreshEnabled}</li>
 * </ul>
 */
@Component
public class RollcallAutoRefreshScheduler {

    private static final Logger log = LoggerFactory.getLogger(RollcallAutoRefreshScheduler.class);

    private final RollcallSlotService slotService;
    private final OjDirectRollcallService directService;
    private final ConcurrentHashMap<Integer, AtomicBoolean> inFlight = new ConcurrentHashMap<>();

    public RollcallAutoRefreshScheduler(RollcallSlotService slotService,
                                        OjDirectRollcallService directService) {
        this.slotService = slotService;
        this.directService = directService;
    }

    @Scheduled(fixedDelay = 5000, initialDelay = 5000)
    public void tick() {
        List<RollcallSlotService.SlotMeta> slots;
        try {
            slots = slotService.listSlots();
        } catch (Exception e) {
            log.debug("读取滚榜槽位列表失败，跳过本轮调度: {}", e.getMessage());
            return;
        }

        long nowEpochSec = Instant.now().getEpochSecond();
        for (RollcallSlotService.SlotMeta meta : slots) {
            if (!meta.isAutoRefreshOn()) {
                continue;
            }
            if (!isDue(meta, nowEpochSec)) {
                continue;
            }
            AtomicBoolean guard = inFlight.computeIfAbsent(meta.slot(), k -> new AtomicBoolean(false));
            if (!guard.compareAndSet(false, true)) {
                continue;
            }
            try {
                directService.refreshSlotFromOj(meta.slot(), true);
            } catch (Throwable t) {
                // 双重兜底：绝不让单槽异常中断调度线程或关闭自动更新
                log.debug("槽位 {} 后台自动更新异常（已静默忽略）: {}", meta.slot(), t.getMessage());
            } finally {
                guard.set(false);
            }
        }
    }

    static boolean isDue(RollcallSlotService.SlotMeta meta, long nowEpochSec) {
        String lastRef = meta.lastAttemptAt() != null ? meta.lastAttemptAt() : meta.lastSuccessAt();
        if (lastRef == null || lastRef.isBlank()) {
            return true;
        }
        try {
            long lastEpochSec = OffsetDateTime.parse(lastRef).toEpochSecond();
            return (nowEpochSec - lastEpochSec) >= meta.effectiveIntervalSec();
        } catch (Exception e) {
            return true;
        }
    }
}

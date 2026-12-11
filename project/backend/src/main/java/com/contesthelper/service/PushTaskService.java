package com.contesthelper.service;

import com.contesthelper.exception.ApiException;
import com.contesthelper.model.Contest;
import com.contesthelper.repository.ContestAccountRepository;
import com.contesthelper.repository.ContestRepository;
import lombok.Getter;
import lombok.Setter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 推送任务后台管理 — 对应 services/push_task.py。
 * 用后台线程执行推送/归档清理，前端轮询状态。
 *
 * <p>推送与清理的具体 OJ 操作委托给 {@link ContestPushService}（对应 contest_push.py 的 Java 移植）；
 * 本类的任务调度逻辑（线程管理、进度回调、状态跟踪）是 OJ 无关的。
 */
@Service
public class PushTaskService {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(PushTaskService.class);

    private static final DateTimeFormatter ISO_LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS");

    /** 推送任务状态 — 对应 PushTaskStatus（idle / running / completed / failed） */
    @Getter
    @Setter
    public static class PushTaskStatus {
        private Long contestId;
        private String accountType;
        private volatile String status = "idle";
        private int total;
        private int success;
        private int failed;
        private List<String> errors = new ArrayList<>();
        private String startedAt;
        private String finishedAt;
    }

    /** 归档清理任务状态 — 对应 CleanupTaskStatus（idle / running / completed / failed） */
    @Getter
    @Setter
    public static class CleanupTaskStatus {
        private Long contestId;
        private volatile String status = "idle";
        private int deleted;
        private int failed;
        private List<String> errors = new ArrayList<>();
        private String startedAt;
        private String finishedAt;
    }

    // 全局任务状态存储
    private final Map<String, PushTaskStatus> tasks = new ConcurrentHashMap<>();
    private final Map<Long, CleanupTaskStatus> cleanupTasks = new ConcurrentHashMap<>();

    private final ContestPushService contestPushService;
    private final ContestRepository contests;
    private final ContestAccountRepository contestAccounts;
    private final RegistrationFormGuard formGuard;
    private final TransactionTemplate transactionTemplate;
    private final ContestArchiveService archives;
    private final LiveTrackerService liveTrackerService;

    public PushTaskService(ContestPushService contestPushService,
                           ContestRepository contests,
                           ContestAccountRepository contestAccounts,
                           RegistrationFormGuard formGuard,
                           PlatformTransactionManager txManager, ContestArchiveService archives) {
        this(contestPushService, contests, contestAccounts, formGuard, txManager, archives, null);
    }

    @Autowired
    public PushTaskService(ContestPushService contestPushService,
                           ContestRepository contests,
                           ContestAccountRepository contestAccounts,
                           RegistrationFormGuard formGuard,
                           PlatformTransactionManager txManager,
                           ContestArchiveService archives,
                           @Nullable LiveTrackerService liveTrackerService) {
        this.contestPushService = contestPushService;
        this.contests = contests;
        this.contestAccounts = contestAccounts;
        this.formGuard = formGuard;
        this.transactionTemplate = new TransactionTemplate(txManager);
        this.archives = archives;
        this.liveTrackerService = liveTrackerService;
    }

    // ==================== 推送任务 ====================

    private String taskKey(Long contestId, String accountType) {
        return contestId + ":" + accountType;
    }

    /** 获取推送任务状态（不存在则创建 idle 任务）— 对应 get_push_status */
    public PushTaskStatus getPushStatus(Long contestId, String accountType) {
        String key = taskKey(contestId, accountType);
        return tasks.computeIfAbsent(key, k -> {
            PushTaskStatus t = new PushTaskStatus();
            t.setContestId(contestId);
            t.setAccountType(accountType);
            return t;
        });
    }

    /** 启动后台推送任务。如果已在运行则返回 False — 对应 start_push_task */
    public boolean startPushTask(Long contestId, String accountType, boolean force) {
        if (!List.of("contest", "warmup", "all").contains(accountType)) throw ApiException.badRequest("无效账号类型");
        String key = taskKey(contestId, accountType);
        Boolean reserved = transactionTemplate.execute(tx -> {
            Contest current = contests.findLockedById(contestId).orElseThrow(() -> ApiException.notFound("比赛不存在"));
            if (!List.of("preparing", "running").contains(current.getStatus())) throw ApiException.conflict("比赛当前状态不允许推送");
            if (force && "running".equals(current.getStatus())) throw ApiException.conflict("比赛进行中不能删除重建账号");
            synchronized (tasks) {
                if (tasks.values().stream().anyMatch(t -> contestId.equals(t.getContestId()) && "running".equals(t.getStatus()))
                        || "running".equals(getCleanupStatus(contestId).getStatus())) return false;
                PushTaskStatus existing = tasks.get(key);
                if (existing != null && "running".equals(existing.getStatus())) {
                    return false; // 已在运行
                }
                PushTaskStatus task = new PushTaskStatus();
                task.setContestId(contestId);
                task.setAccountType(accountType);
                task.setStatus("running");
                task.setStartedAt(nowIso());
                tasks.put(key, task);
            }
            return true;
        });
        if (!Boolean.TRUE.equals(reserved)) return false;

        // 在后台线程执行
        Thread thread = new Thread(() -> runPush(contestId, accountType, key, force),
                "contest-push-" + contestId + "-" + accountType);
        thread.setDaemon(true);
        thread.start();
        return true;
    }

    public boolean hasRunningPush(Long contestId) {
        return tasks.values().stream().anyMatch(t -> contestId.equals(t.getContestId()) && "running".equals(t.getStatus()));
    }

    /** 后台线程执行推送 — 对应 _run_push */
    private void runPush(Long contestId, String accountType, String key, boolean force) {
        try {
            Map<String, Object> result;
            if ("all".equals(accountType)) {
                // 推送正赛 + 热身赛，累加进度
                Contest contest = contests.findById(contestId).orElse(null);
                Map<String, Object> combined = new LinkedHashMap<>();
                combined.put("success", 0);
                combined.put("failed", 0);
                combined.put("errors", new ArrayList<String>());

                // 预计算总数（force 模式下全部已生成账号都会被重推，不能只数当前 pending）
                long totalPending;
                if (force) {
                    long contestCount = contestAccounts.findByContestIdAndAccountType(contestId, "contest").size();
                    long warmupCount = (contest != null && contest.getOjWarmupId() != null && !contest.getOjWarmupId().isBlank())
                            ? contestAccounts.findByContestIdAndAccountType(contestId, "warmup").size()
                            : 0L;
                    totalPending = contestCount + warmupCount;
                } else {
                    totalPending = contestAccounts.countByContestIdAndPushStatusIn(
                            contestId, List.of("pending", "failed", "pushing"));
                }
                synchronized (tasks) {
                    PushTaskStatus task = tasks.get(key);
                    if (task != null) {
                        task.setTotal((int) totalPending);
                    }
                }

                // 正赛
                try {
                    Map<String, Object> r = contestPushService.pushContestToDomjudge(contestId, "contest", force,
                            (success, failed, total, errors) ->
                                    updateCombinedProgress(key, combined, totalPending, success, failed, errors));
                    combined.put("success", (Integer) combined.get("success") + toInt(r.get("success")));
                    combined.put("failed", (Integer) combined.get("failed") + toInt(r.get("failed")));
                    addAllErrors(combined, r.get("errors"));
                } catch (Exception e) {
                    addError(combined, "正赛推送异常: " + truncate(e.getMessage(), 100));
                }

                // 热身赛（仅当配置了 oj_warmup_id）
                if (contest != null && contest.getOjWarmupId() != null && !contest.getOjWarmupId().isBlank()) {
                    try {
                        Map<String, Object> r = contestPushService.pushContestToDomjudge(contestId, "warmup", force,
                                (success, failed, total, errors) ->
                                        updateCombinedProgress(key, combined, totalPending, success, failed, errors));
                        combined.put("success", (Integer) combined.get("success") + toInt(r.get("success")));
                        combined.put("failed", (Integer) combined.get("failed") + toInt(r.get("failed")));
                        addAllErrors(combined, r.get("errors"));
                    } catch (Exception e) {
                        addError(combined, "热身赛推送异常: " + truncate(e.getMessage(), 100));
                    }
                } else {
                    // 热身赛未同步（无 oj_warmup_id），告知用户并把未推送的 warmup 计入失败
                    long warmupPending = contestAccounts.countByContestIdAndPushStatusInAndAccountType(
                            contestId, List.of("pending", "failed"), "warmup");
                    if (warmupPending > 0) {
                        addError(combined,
                                "热身赛未同步到 DOMjudge（oj_warmup_id 为空），" + warmupPending + " 个 warmup 账号被跳过。"
                                        + "请在比赛概览中先同步热身赛，再推送。");
                        combined.put("failed", (Integer) combined.get("failed") + (int) warmupPending);
                        updateCombinedProgress(key, combined, totalPending,
                                (Integer) combined.get("success"),
                                (Integer) combined.get("failed"),
                                (List<String>) combined.get("errors"));
                    }
                }
                result = combined;
            } else {
                result = contestPushService.pushContestToDomjudge(contestId, accountType, force,
                        (success, failed, total, errors) -> {
                            synchronized (tasks) {
                                PushTaskStatus task = tasks.get(key);
                                if (task != null) {
                                    task.setSuccess(success);
                                    task.setFailed(failed);
                                    task.setTotal(total);
                                    task.setErrors(lastN(errors, 10)); // 只保留最近10条
                                }
                            }
                        });
            }

            synchronized (tasks) {
                PushTaskStatus task = tasks.get(key);
                if (task != null) {
                    task.setSuccess(toInt(result.get("success")));
                    task.setFailed(toInt(result.get("failed")));
                    task.setErrors(castErrors(result.get("errors")));
                    task.setTotal(task.getSuccess() + task.getFailed());
                    task.setFinishedAt(nowIso());
                    task.setStatus(task.getErrors().isEmpty() ? "completed" : "failed");
                }
            }
        } catch (Exception e) {
            failPush(key, e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /** "all" 模式下的合并进度回调（对应 combined_progress_cb） */
    private void updateCombinedProgress(String key, Map<String, Object> combined, long totalPending,
                                        int success, int failed, List<String> errors) {
        synchronized (tasks) {
            PushTaskStatus task = tasks.get(key);
            if (task != null) {
                // 已完成的子推送（combined）作为偏移量，叠加当前子推送的进度
                task.setSuccess((Integer) combined.get("success") + success);
                task.setFailed((Integer) combined.get("failed") + failed);
                task.setTotal((int) totalPending);
                task.setErrors(lastN(errors, 10)); // 只保留最近10条
            }
        }
    }

    private void failPush(String key, String message) {
        synchronized (tasks) {
            PushTaskStatus task = tasks.get(key);
            if (task != null) {
                task.setErrors(List.of(message));
                task.setFinishedAt(nowIso());
                task.setStatus("failed");
            }
        }
    }

    // ==================== 归档清理任务 ====================

    /** 获取归档清理任务状态（不存在则创建 idle 任务）— 对应 get_cleanup_status */
    public CleanupTaskStatus getCleanupStatus(Long contestId) {
        return cleanupTasks.computeIfAbsent(contestId, id -> {
            CleanupTaskStatus t = new CleanupTaskStatus();
            t.setContestId(id);
            return t;
        });
    }

    /**
     * 启动后台归档清理任务。如果已在运行则返回 False — 对应 start_cleanup_task。
     *
     * <p>⚠️ 状态守卫（2026-10-03 补，B2）：原先**无条件**启动后台线程，
     * 对 preparing/running/finished 的比赛也照跑。而 {@link #runCleanup} 会
     * 无条件 setStatus("archived") —— 于是 {@code POST /api/contests/{id}/cleanup}
     * 成为绕过状态机的后门：preparing 的比赛调一次 cleanup 就变 archived，
     * 而且这条路径**不冻结报名表**（冻结原先只在 ContestsController.updateContestStatus
     * 一处），归档比赛的历史数据照样能被改。cleanupContestEntities 遇到
     * {@code ojConfigId == null} 时返回正常 map 不抛异常，所以这条路径 100% 可达。
     *
     * <p>现在只有 {@code archiving}（以及幂等的 archived）能启动。
     *
     * @return true 已启动；false 已在运行
     * @throws ApiException 400 比赛不存在或状态不允许
     */
    public synchronized boolean startCleanupTask(Long contestId) {
        synchronized (tasks) {
            if (tasks.values().stream().anyMatch(t -> contestId.equals(t.getContestId()) && "running".equals(t.getStatus()))) {
                throw ApiException.conflict("账号推送尚未结束，不能启动清理");
            }
        }
        Contest contest = contests.findById(contestId)
                .orElseThrow(() -> ApiException.notFound("比赛不存在"));
        String status = contest.getStatus();
        if ("archived".equals(status)) {
            // 已归档：清理已由归档流程完成，重复调用无意义（幂等放行但不重跑）
            log.info("[Cleanup] 比赛已归档，忽略重复 cleanup 启动 contestId={}", contestId);
            return false;
        }
        if (!"archiving".equals(status)) {
            throw ApiException.badRequest(
                    "只能对正在归档（archiving）的比赛执行清理，当前状态是「" + status
                            + "」。请先通过 PUT /api/contests/{id}/status 归档该比赛");
        }
        synchronized (cleanupTasks) {
            CleanupTaskStatus existing = cleanupTasks.get(contestId);
            if (existing != null && "running".equals(existing.getStatus())) {
                return false;
            }
            CleanupTaskStatus task = new CleanupTaskStatus();
            task.setContestId(contestId);
            task.setStatus("running");
            task.setStartedAt(nowIso());
            cleanupTasks.put(contestId, task);
        }

        Runnable launch = () -> {
            Thread thread = new Thread(() -> runCleanup(contestId), "contest-cleanup-" + contestId);
            thread.setDaemon(true);
            thread.start();
        };
        // The worker must not observe the old finished state before archiving commits.
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCommit() { launch.run(); }
                        @Override public void afterCompletion(int status) {
                            if (status != STATUS_COMMITTED) failCleanup(contestId, "归档启动事务已回滚");
                        }
                    });
        } else launch.run();
        return true;
    }

    /** 后台线程执行归档清理 — 对应 _run_cleanup */
    private void runCleanup(Long contestId) {
        Long formId = null;
        try {
            Contest contest = contests.findById(contestId).orElse(null);
            formId = contest == null ? null : contest.getFormId();
            archives.ensureArchive(contestId);
            Map<String, Object> result = contestPushService.cleanupContestEntities(contestId);
            synchronized (cleanupTasks) {
                CleanupTaskStatus task = cleanupTasks.get(contestId);
                if (task != null) {
                    task.setDeleted(toInt(result.get("deleted")));
                    task.setFailed(toInt(result.get("failed")));
                    task.setErrors(castErrors(result.get("errors")));
                }
            }
            if (toInt(result.get("failed")) > 0 || !castErrors(result.get("errors")).isEmpty()) {
                throw new IllegalStateException("清理未完成：" + String.join("；", castErrors(result.get("errors"))));
            }

            // 归档的唯一入口：状态 → archived 与冻结报名表必须原子完成。
            // 原先只有 status→archived 在这里（B2，绕过了 ContestsController 的冻结），
            // 冻结单独在 ContestsController:376 —— 两者分离 = 任何只走其中一条的
            // 路径都会产生「已归档但表没冻」或「表冻了但没归档」的不一致状态。
            //
            // 这里用 transactionTemplate 而不是调本类的 @Transactional archiveContest：
            // runCleanup 跑在裸 daemon 线程上，**自调用绕过 Spring 代理**，
            // @Transactional 根本不生效（Round 4 B5 同一个坑）。守卫抛异常时
            // 状态与冻结必须一起回滚，所以必须是真事务。
            transactionTemplate.executeWithoutResult(tx -> {
                Contest current = contests.findLockedById(contestId).orElseThrow();
                if (!"archiving".equals(current.getStatus())) throw new java.util.concurrent.CancellationException("归档已取消");
                doArchive(contestId);
            });

            if (liveTrackerService != null) {
                try {
                    int disabled = liveTrackerService.disableAutoRefreshForContest(contestId);
                    if (disabled > 0) {
                        log.info("[Cleanup] 比赛归档完成，已自动停用 {} 个实时追踪会话的自动轮询 contestId={}",
                                disabled, contestId);
                    }
                } catch (Exception ex) {
                    log.warn("[Cleanup] 比赛归档完成后自动停用实时追踪失败（已忽略） contestId={} cause={}",
                            contestId, ex.getMessage());
                }
            }

            synchronized (cleanupTasks) {
                CleanupTaskStatus task = cleanupTasks.get(contestId);
                if (task != null) {
                    task.setDeleted(toInt(result.get("deleted")));
                    task.setFailed(toInt(result.get("failed")));
                    task.setErrors(castErrors(result.get("errors")));
                    task.setFinishedAt(nowIso());
                    task.setStatus("completed");
                }
            }
        } catch (Exception e) {
            // 清理失败：状态从 archiving 退回 finished，**并且必须解冻报名表**。
            //
            // B1：原先只回滚 status。0 场归档比赛 + 1 场 finished 比赛 +
            // form.frozen=true 会永久成立 —— unfreezeIfUnreferenced 的全仓唯一
            // 调用点是 deleteContest（要等用户手动删比赛），而 finished 比赛
            // 通常不会被删，于是这张表被永久锁死：改不了、删不掉、没有恢复入口。
            rollbackArchiving(contestId, formId);
            failCleanup(contestId, e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /**
     * 归档收敛点：状态置 archived + 冻结报名表，在同一事务内。
     *
     * <p>唯一入口。ContestsController.updateContestStatus（无 OJ 实体的即时归档）
     * 与本类的 runCleanup（异步归档）都走它，冻结语义只有一处定义。
     *
     * <p>本方法**必须经 Spring 代理调用**（由 controller 调用）才有事务；
     * runCleanup 走的是 {@link #doArchive}（同一个方法体，但由调用方显式开事务）。
     */
    @Transactional
    public void archiveContest(Long contestId) {
        archives.ensureArchive(contestId);
        doArchive(contestId);
    }

    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void resumeInterruptedCleanup() {
        for (Contest c : contests.findByStatus("archiving")) {
            try { startCleanupTask(c.getId()); }
            catch (Exception e) { log.error("无法恢复归档任务 contestId={}", c.getId(), e); }
        }
    }

    /**
     * 归档的实际逻辑（状态 + 冻结，B3 守卫）。调用方负责开事务。
     *
     * @throws com.contesthelper.exception.ApiException 比赛不存在（404）
     * @throws com.contesthelper.exception.ApiException 表被其他未归档比赛占用（409）
     */
    private void doArchive(Long contestId) {
        Contest contest = contests.findById(contestId)
                .orElseThrow(() -> ApiException.notFound("比赛不存在"));
        // B3 守卫：冻结前确认没有其他未归档比赛占用这张表。放在事务内，
        // 抛异常时状态改动一起回滚（守卫在改状态**之前**）。
        formGuard.assertNoOtherOccupyingContestBeforeFreeze(contest.getFormId(), contestId);
        formGuard.freeze(contest.getFormId());
        contest.setStatus("archived");
        contest.setUpdatedAt(LocalDateTime.now());
        contests.save(contest);
        log.info("[Contest] 归档完成并冻结报名表 contestId={} formId={}",
                contestId, contest.getFormId());
    }

    /**
     * 归档失败回滚：archiving → finished，且**同步解冻报名表**（B1）。
     *
     * <p>两件事必须一起做。状态退回 finished 意味着"归档没发生"，
     * 冻结也就没有存在理由；只退状态不解冻会留下永久锁死的表。
     *
     * <p>解冻用 {@link RegistrationFormGuard#unfreeze}（无条件）而不是
     * {@code unfreezeIfUnreferenced}：这张表此刻可能正被**本场** finished 比赛
     * 引用着，而 unfreezeIfUnreferenced 查"还有没有占用者"必然查到自己 →
     * 拒绝解冻 → 表被两条路径都放弃，bug 原样复现。
     */
    private void rollbackArchiving(Long contestId, Long formId) {
        try {
            transactionTemplate.executeWithoutResult(status -> {
                contests.findById(contestId).ifPresent(c -> {
                    if ("archiving".equals(c.getStatus())) {
                        c.setStatus("finished");
                        c.setUpdatedAt(LocalDateTime.now());
                    }
                });
            });
        } catch (Exception rollbackEx) {
            log.error("[Cleanup] 归档回滚状态失败 contestId={} cause={}", contestId, rollbackEx.getMessage());
        }
        // 解冻在**独立事务**里：状态回滚与解冻不能同生共死，
        // 否则任一侧失败另一侧也被回滚，表还是锁死。
        try {
            formGuard.unfreeze(formId);
        } catch (Exception unfreezeEx) {
            log.error("[Cleanup] 归档回滚解冻报名表失败 contestId={} formId={} cause={}",
                    contestId, formId, unfreezeEx.getMessage());
        }
    }

    private void failCleanup(Long contestId, String message) {
        synchronized (cleanupTasks) {
            CleanupTaskStatus task = cleanupTasks.get(contestId);
            if (task != null) {
                task.setErrors(List.of(message));
                task.setFinishedAt(nowIso());
                task.setStatus("failed");
            }
        }
    }

    // ==================== 工具 ====================

    private String nowIso() {
        return OffsetDateTime.now(ZoneOffset.UTC).format(ISO_LOCAL);
    }

    @SuppressWarnings("unchecked")
    private List<String> castErrors(Object o) {
        if (o instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object item : list) {
                out.add(item == null ? "" : String.valueOf(item));
            }
            return out;
        }
        return new ArrayList<>();
    }

    /** 只保留最后 N 条错误（对应 errors[-10:]） */
    private List<String> lastN(List<String> errors, int n) {
        if (errors == null) {
            return new ArrayList<>();
        }
        return errors.size() <= n ? new ArrayList<>(errors)
                : new ArrayList<>(errors.subList(errors.size() - n, errors.size()));
    }

    private int toInt(Object o) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        if (o != null) {
            try {
                return Integer.parseInt(String.valueOf(o));
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
    }

    @SuppressWarnings("unchecked")
    private void addAllErrors(Map<String, Object> combined, Object errors) {
        if (errors instanceof List<?> list) {
            ((List<String>) combined.get("errors")).addAll(castErrors(list));
        }
    }

    private void addError(Map<String, Object> combined, String message) {
        @SuppressWarnings("unchecked")
        List<String> errors = (List<String>) combined.get("errors");
        errors.add(message);
    }

    private String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}

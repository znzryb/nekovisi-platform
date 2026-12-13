package com.contesthelper.controller;

import com.contesthelper.config.AppProperties;
import com.contesthelper.dto.*;
import com.contesthelper.exception.ApiException;
import com.contesthelper.model.*;
import com.contesthelper.repository.*;
import com.contesthelper.service.*;
import com.contesthelper.util.*;
import jakarta.servlet.http.HttpServletResponse;
import com.contesthelper.dto.ExportFieldsUpdateRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.lang.Nullable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.net.URLEncoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;

/**
 * 比赛管理路由 — 对应 routers/contests.py。
 */
@RestController
@RequestMapping("/api/contests")
public class ContestsController {

    private static final Logger log = LoggerFactory.getLogger(ContestsController.class);
    private static final Pattern PREFIX_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]+$");

    /**
     * 用于把"落库"包进独立短事务（同步 OJ 的远程 HTTP 必须在事务外）。
     * 模式与 PushTaskService 一致。
     */
    private final TransactionTemplate transactionTemplate;

    private final ContestRepository contests;
    private final RegistrationFormGuard registrationFormGuard;
    private final ContestRoomRepository contestRooms;
    private final GroupRoomMappingRepository groupMappings;
    private final SeatAssignmentRepository seatAssignments;
    private final ContestAccountRepository contestAccounts;
    private final ContestOjEntityRepository ojEntities;
    private final RegistrationRepository registrations;
    private final RegistrationFormRepository forms;
    private final RoomRepository rooms;
    private final SeatRepository seats;
    private final OjConfigRepository ojConfigs;

    private final SeatAssignmentService seatAssignmentService;
    private final ContestAccountService contestAccountService;
    private final ContestExportService contestExportService;
    private final ContestPushService contestPushService;
    private final PushTaskService pushTaskService;
    private final PushVerifyService pushVerifyService;
    private final ScoreboardService scoreboardService;
    private final ScoreboardCacheService scoreboardCacheService;
    private final ContestScoreboardStoreService contestScoreboardStoreService;
    private final ContestScoreboardAutoRefreshScheduler scoreboardAutoRefreshScheduler;
    private final EventFeedService eventFeedService;
    private final MockContestService mockContestService;
    private final ResolverService resolverService;
    private final DomjudgeContestService domjudgeContestService;
    private final DomjudgeWebClientFactory webClientFactory;
    private final DomjudgeClient domjudge;
    private final OjScoreboardFactory ojScoreboardFactory;
    private final ContestRoomMappingService contestRoomMappingService;
    private final ContestResponseAssembler contestResponseAssembler;
    private final ContestArchiveService contestArchiveService;
    private final AppProperties appProperties;
    private final PlatformRollcallService platformRollcallService;
    private final LiveTrackerService liveTrackerService;

    public ContestsController(ContestRepository contests,
                              ContestRoomRepository contestRooms,
                              GroupRoomMappingRepository groupMappings,
                              SeatAssignmentRepository seatAssignments,
                              ContestAccountRepository contestAccounts,
                              ContestOjEntityRepository ojEntities,
                              RegistrationRepository registrations,
                              RegistrationFormRepository forms,
                              RoomRepository rooms,
                              SeatRepository seats,
                              OjConfigRepository ojConfigs,
                              SeatAssignmentService seatAssignmentService,
                              ContestAccountService contestAccountService,
                              ContestExportService contestExportService,
                              ContestPushService contestPushService,
                              PushTaskService pushTaskService,
                              PushVerifyService pushVerifyService,
                              ScoreboardService scoreboardService,
                              ScoreboardCacheService scoreboardCacheService,
                              ContestScoreboardStoreService contestScoreboardStoreService,
                              ContestScoreboardAutoRefreshScheduler scoreboardAutoRefreshScheduler,
                              EventFeedService eventFeedService,
                              MockContestService mockContestService,
                              ResolverService resolverService,
                              DomjudgeContestService domjudgeContestService,
                              DomjudgeWebClientFactory webClientFactory,
                              DomjudgeClient domjudge,
                              OjScoreboardFactory ojScoreboardFactory,
                              ContestRoomMappingService contestRoomMappingService,
                              ContestResponseAssembler contestResponseAssembler,
                              ContestArchiveService contestArchiveService,
                              AppProperties appProperties,
                              RegistrationFormGuard registrationFormGuard,
                              PlatformTransactionManager txManager) {
        this(contests, contestRooms, groupMappings, seatAssignments, contestAccounts, ojEntities,
                registrations, forms, rooms, seats, ojConfigs, seatAssignmentService,
                contestAccountService, contestExportService, contestPushService, pushTaskService,
                pushVerifyService, scoreboardService, scoreboardCacheService,
                contestScoreboardStoreService, scoreboardAutoRefreshScheduler, eventFeedService,
                mockContestService, resolverService, domjudgeContestService, webClientFactory,
                domjudge, ojScoreboardFactory, contestRoomMappingService, contestResponseAssembler,
                contestArchiveService, appProperties, registrationFormGuard, txManager, null, null);
    }

    @Autowired
    public ContestsController(ContestRepository contests,
                              ContestRoomRepository contestRooms,
                              GroupRoomMappingRepository groupMappings,
                              SeatAssignmentRepository seatAssignments,
                              ContestAccountRepository contestAccounts,
                              ContestOjEntityRepository ojEntities,
                              RegistrationRepository registrations,
                              RegistrationFormRepository forms,
                              RoomRepository rooms,
                              SeatRepository seats,
                              OjConfigRepository ojConfigs,
                              SeatAssignmentService seatAssignmentService,
                              ContestAccountService contestAccountService,
                              ContestExportService contestExportService,
                              ContestPushService contestPushService,
                              PushTaskService pushTaskService,
                              PushVerifyService pushVerifyService,
                              ScoreboardService scoreboardService,
                              ScoreboardCacheService scoreboardCacheService,
                              ContestScoreboardStoreService contestScoreboardStoreService,
                              ContestScoreboardAutoRefreshScheduler scoreboardAutoRefreshScheduler,
                              EventFeedService eventFeedService,
                              MockContestService mockContestService,
                              ResolverService resolverService,
                              DomjudgeContestService domjudgeContestService,
                              DomjudgeWebClientFactory webClientFactory,
                              DomjudgeClient domjudge,
                              OjScoreboardFactory ojScoreboardFactory,
                              ContestRoomMappingService contestRoomMappingService,
                              ContestResponseAssembler contestResponseAssembler,
                              ContestArchiveService contestArchiveService,
                              AppProperties appProperties,
                              RegistrationFormGuard registrationFormGuard,
                              PlatformTransactionManager txManager,
                              @Nullable PlatformRollcallService platformRollcallService,
                              @Nullable LiveTrackerService liveTrackerService) {
        this.transactionTemplate = new TransactionTemplate(txManager);
        this.contests = contests;
        this.registrationFormGuard = registrationFormGuard;
        this.contestRooms = contestRooms;
        this.groupMappings = groupMappings;
        this.seatAssignments = seatAssignments;
        this.contestAccounts = contestAccounts;
        this.ojEntities = ojEntities;
        this.registrations = registrations;
        this.forms = forms;
        this.rooms = rooms;
        this.seats = seats;
        this.ojConfigs = ojConfigs;
        this.seatAssignmentService = seatAssignmentService;
        this.contestAccountService = contestAccountService;
        this.contestExportService = contestExportService;
        this.contestPushService = contestPushService;
        this.pushTaskService = pushTaskService;
        this.pushVerifyService = pushVerifyService;
        this.scoreboardService = scoreboardService;
        this.scoreboardCacheService = scoreboardCacheService;
        this.contestScoreboardStoreService = contestScoreboardStoreService;
        this.scoreboardAutoRefreshScheduler = scoreboardAutoRefreshScheduler;
        this.eventFeedService = eventFeedService;
        this.mockContestService = mockContestService;
        this.resolverService = resolverService;
        this.domjudgeContestService = domjudgeContestService;
        this.webClientFactory = webClientFactory;
        this.domjudge = domjudge;
        this.ojScoreboardFactory = ojScoreboardFactory;
        this.contestRoomMappingService = contestRoomMappingService;
        this.contestResponseAssembler = contestResponseAssembler;
        this.contestArchiveService = contestArchiveService;
        this.appProperties = appProperties;
        this.platformRollcallService = platformRollcallService;
        this.liveTrackerService = liveTrackerService;
    }

    // Valid state transitions
    private static final Map<String, List<String>> VALID_TRANSITIONS = Map.of(
            "preparing", List.of("running"),
            "running", List.of("preparing", "finished"),
            "finished", List.of("running", "archived"),
            "archiving", List.of("finished"),
            "archived", List.of());

    private Contest requireContest(Long contestId) {
        return contests.findById(contestId)
                .orElseThrow(() -> ApiException.notFound("比赛不存在"));
    }

    // ==================== Helper ====================

    /** 构建完整比赛响应（含计算字段）— 委派给 ContestResponseAssembler */
    private ContestResponse buildContestResponse(Contest contest) {
        return contestResponseAssembler.assemble(contest);
    }

    // ==================== Contest CRUD ====================

    @GetMapping("/")
    public List<ContestListItemResponse> listContests() {
        List<Contest> all = contests.findAllByOrderByIdDesc();
        // Round 7 m2: 收集所有 form_id → findAllById 批量取 form_name（1 次 SQL）
        // 同时 registrations.countByFormIdIn(formIds) 批量取报名数（1 次 SQL）
        // 之前每个 contest 都查 1 次 form + 1 次 count → N×2 SQL
        java.util.Set<Long> formIds = all.stream()
            .map(Contest::getFormId)
            .filter(id -> id != null)
            .collect(java.util.stream.Collectors.toSet());
        java.util.Map<Long, RegistrationForm> formMap = formIds.isEmpty() ? java.util.Map.of()
            : forms.findAllById(formIds).stream()
                .collect(java.util.stream.Collectors.toMap(RegistrationForm::getId, f -> f));
        java.util.Map<Long, Long> regCountMap = formIds.isEmpty() ? java.util.Map.of()
            : registrations.countByFormIdIn(formIds);

        List<ContestListItemResponse> out = new ArrayList<>();
        for (Contest c : all) {
            RegistrationForm form = c.getFormId() != null ? formMap.get(c.getFormId()) : null;
            String formName = form == null ? "" : form.getName();
            long regCount = c.getFormId() != null ? regCountMap.getOrDefault(c.getFormId(), 0L) : 0L;
            out.add(ContestListItemResponse.fromContest(c, formName, regCount));
        }
        return out;
    }

    @PostMapping("/")
    // 不加 @Transactional：本地写入用 transactionTemplate 开短事务，
    // 同步 OJ 的远程 HTTP 必须在事务外（Round 4 B5）。
    public ContestResponse createContest(@Valid @RequestBody ContestCreate data) {
        // 校验 form 存在
        // form_id 缺失（null）必须先挡掉：forms.existsById(null) 会让 Hibernate 抛
        // "The given id must not be null"（InvalidDataAccessApiUsageException），
        // 被 GlobalExceptionHandler 兜成 **HTTP 500**。实测：POST /api/contests
        // 不传 form_id 稳定 500。
        // 语义上这是客户端漏传字段，应回 400 + 可操作提示，不能算服务端错误
        // （plan 第十二章 12.2「API 返回 500 但语义是客户端错误」= P0）。
        if (data.getFormId() == null) {
            throw ApiException.badRequest("form_id 不能为空：必须关联一张报名表");
        }
        if (!forms.existsById(data.getFormId())) {
            throw ApiException.badRequest("关联的报名表不存在");
        }
        // 校验 room_ids 存在
        if (data.getRoomIds() != null && !data.getRoomIds().isEmpty()) {
            Set<Long> missing = validateRooms(data.getRoomIds());
            if (!missing.isEmpty()) {
                throw ApiException.badRequest("机房 ID " + missing + " 不存在");
            }
        }
        // 校验 oj_config_id 存在：之前不校验，绑一个不存在的 id 建赛会 200 成功，
        // 之后每次同步才发现「OJ 配置不存在」——错误被推迟到很后面才暴露。
        // 实测：oj_config_id=999997 建赛返回 200（ADV14）。
        if (data.getOjConfigId() != null && !ojConfigs.existsById(data.getOjConfigId())) {
            throw ApiException.badRequest("OJ 配置 " + data.getOjConfigId() + " 不存在");
        }
        // 一表一比赛：报名表不能同时被两场比赛用，否则改表会同时影响两边。
        //
        // ⚠️ 校验**必须落在写库事务内**（B6）。原先在校验与 transactionTemplate
        // 之间没有边界：两个并发 POST 同 form_id 都能查到"无人占用"并双双通过，
        // 然后各自建赛成功 —— 一表两比赛。应用层校验只能"大概率不并发"，
        // 硬保证靠 V8 的 uq_contests_form_id 部分唯一索引；把校验放进同一事务
        // 是为了让两个请求尽量共用同一个快照，让索引冲突而不是"双通过"成为结局。
        String trimmedPrefix = data.getPrefix() == null ? "" : data.getPrefix().trim();
        if (!PREFIX_PATTERN.matcher(trimmedPrefix).matches()) {
            throw ApiException.badRequest("比赛前缀只能包含英文字母、数字、下划线或连字符");
        }
        LocalDateTime now = LocalDateTime.now();
        Contest contest = new Contest();
        contest.setName(data.getName());
        contest.setPrefix(trimmedPrefix);
        contest.setStatus("preparing");
        contest.setFormId(data.getFormId());
        contest.setOjConfigId(data.getOjConfigId());
        contest.setOjContestId(isSet(data.getOjContestId()) ? data.getOjContestId() : null);
        contest.setOjWarmupId(isSet(data.getOjWarmupId()) ? data.getOjWarmupId() : null);
        contest.setPasswordLength(data.getPasswordLength() == null ? 10 : data.getPasswordLength());
        contest.setStartTime(data.getStartTime());
        contest.setDuration(data.getDuration());
        contest.setFreezeDuration(data.getFreezeDuration());
        contest.setPenaltyTime(data.getPenaltyTime() == null ? 20 : data.getPenaltyTime());
        contest.setWarmupStartTime(data.getWarmupStartTime());
        contest.setWarmupDuration(data.getWarmupDuration());
        contest.setIsPublic(data.getIsPublic() == null ? true : data.getIsPublic());
        contest.setExportFields(new ArrayList<>());
        contest.setCreatedAt(now);
        contest.setUpdatedAt(now);
        final Contest toSave = contest;
        // 短事务：只包本地写库（比赛 + 机房关联），立刻提交后释放连接。
        // 远程 HTTP 同步必须在此之外 —— 原先 @Transactional 覆盖整个方法，
        // 导致同步期间一直持有 Hikari 连接（Round 4 B5）。
        try {
            contest = transactionTemplate.execute(tx -> {
                // 占用校验放进事务：与 INSERT 同一事务，冲突由唯一索引兜底。
                registrationFormGuard.assertNotUsedByOccupyingContest(data.getFormId(), null);
                assertUniqueOjIdentity(toSave);
                Contest saved = contests.save(toSave);
                if (data.getRoomIds() != null) {
                    for (Long roomId : data.getRoomIds()) {
                        ContestRoom cr = new ContestRoom();
                        cr.setContestId(saved.getId());
                        cr.setRoomId(roomId);
                        contestRooms.save(cr);
                    }
                }
                return saved;
            });
        } catch (DataIntegrityViolationException e) {
            // 唯一索引 uq_contests_form_id 冲突：并发建赛，两个请求同时查到"无人占用"。
            // 语义上是客户端业务冲突（这张表已被别人抢了），不是服务端错误 ——
            // 不能落到 GlobalExceptionHandler 的 500 兜底里。
            log.info("[Contests] 建赛唯一约束冲突 formId={} cause={}", data.getFormId(), e.getMessage());
            throw ApiException.conflict(
                    "该报名表正被另一场比赛使用（并发建赛冲突），一张报名表只能被一场比赛使用。"
                            + "请刷新后查看已存在的比赛，或为本次比赛另建一张报名表");
        }
        if (contest == null) {
            throw ApiException.badRequest("创建比赛失败：本地事务未返回结果");
        }

        // 自动同步到 DOMjudge（如果有 OJ 配置和时间信息）—— 事务已提交，此处无事务包裹。
        // 失败只记录不影响创建：本地比赛已落库，用户可稍后手动 create-oj-contests 重试。
        if (contest.getOjConfigId() != null && contest.getStartTime() != null && contest.getDuration() != null) {
            try {
                syncContestToOj(contest);
            } catch (Exception e) {
                // 静默吞掉会导致"比赛建好了却没同步到 OJ"这类问题无法排查，
                // 且 create-oj-contests 的 errors 字段被绕过，调用方看不到任何线索。
                log.warn("[Contests] 创建比赛后同步 DOMjudge 失败 contestId={} name={} cause={}",
                        contest.getId(), contest.getName(), e.getMessage(), e);
            }
        }
        return buildContestResponse(contest);
    }

    private Set<Long> validateRooms(List<Long> roomIds) {
        Set<Long> existing = new HashSet<>();
        for (Long id : roomIds) {
            if (rooms.existsById(id)) {
                existing.add(id);
            }
        }
        Set<Long> missing = new HashSet<>(roomIds);
        missing.removeAll(existing);
        return missing;
    }

    @GetMapping("/{contestId}")
    public ContestResponse getContest(@PathVariable Long contestId) {
        return buildContestResponse(requireContest(contestId));
    }

    @PutMapping("/{contestId}")
    @Transactional
    public ContestResponse updateContest(@PathVariable Long contestId, @Valid @RequestBody ContestUpdate data) {
        Contest contest = requireContest(contestId);
        // Bug-5/6 修复：archived 比赛任何字段都不允许修改（先前守卫仅拦截 finished/archived 基本字段）
        if (List.of("finished", "archiving", "archived").contains(contest.getStatus())) {
            throw ApiException.badRequest("已结束或归档中的比赛不允许修改基本信息");
        }
        if (data.getPrefix() != null) {
            String trimmedPrefix = data.getPrefix().trim();
            if (!PREFIX_PATTERN.matcher(trimmedPrefix).matches()) {
                throw ApiException.badRequest("比赛前缀只能包含英文字母、数字、下划线或连字符");
            }
            data.setPrefix(trimmedPrefix);
        }
        // 与 createContest 同样校验 oj_config_id 存在（ADV14 同源）。
        // 放在状态守卫**之后**：finished/archived 比赛改 OJ 应该是「已结束不允许
        // 修改」而不是「OJ 配置不存在」—— 顺序反了会给出误导性的错误信息。
        if (data.getOjConfigId() != null && !ojConfigs.existsById(data.getOjConfigId())) {
            throw ApiException.badRequest("OJ 配置 " + data.getOjConfigId() + " 不存在");
        }
        // 注：ContestUpdate 没有 formId 字段，即比赛**不支持改绑报名表**，
        // 所以 updateContest 不需要一表一比赛校验（form_id 建后不变，
        // 归档/删除时的冻结逻辑不受影响）。若将来加 formId，这里要补
        // assertNotUsedByActiveContest(formId, contestId)。
        boolean identityChange = (data.getPrefix() != null && !java.util.Objects.equals(data.getPrefix(), contest.getPrefix()))
                || (data.isOjConfigIdPresent() && !java.util.Objects.equals(data.getOjConfigId(), contest.getOjConfigId()))
                || (data.getOjContestId() != null && !java.util.Objects.equals(data.getOjContestId(), java.util.Objects.toString(contest.getOjContestId(), "")))
                || (data.getOjWarmupId() != null && !java.util.Objects.equals(data.getOjWarmupId(), java.util.Objects.toString(contest.getOjWarmupId(), "")));
        if (identityChange && (!"preparing".equals(contest.getStatus())
                || !contestAccounts.findByContestId(contestId).isEmpty()
                || contest.getOjContestId() != null || contest.getOjWarmupId() != null
                || ojEntities.countByContestId(contestId) > 0)) {
            throw ApiException.conflict("比赛身份已被账号或 OJ 使用，不能修改前缀或 OJ 绑定");
        }
        Contest proposed = new Contest();
        proposed.setId(contestId);
        proposed.setPrefix(data.getPrefix() == null ? contest.getPrefix() : data.getPrefix());
        proposed.setOjConfigId(data.isOjConfigIdPresent() ? data.getOjConfigId() : contest.getOjConfigId());
        proposed.setOjContestId(data.getOjContestId() == null ? contest.getOjContestId() : data.getOjContestId());
        proposed.setOjWarmupId(data.getOjWarmupId() == null ? contest.getOjWarmupId() : data.getOjWarmupId());
        assertUniqueOjIdentity(proposed);
        if (data.getName() != null) contest.setName(data.getName());
        if (data.getPrefix() != null) contest.setPrefix(data.getPrefix());
        if (data.isOjConfigIdPresent()) contest.setOjConfigId(data.getOjConfigId());
        if (data.getOjContestId() != null) contest.setOjContestId(data.getOjContestId().isEmpty() ? null : data.getOjContestId());
        if (data.getOjWarmupId() != null) contest.setOjWarmupId(data.getOjWarmupId().isEmpty() ? null : data.getOjWarmupId());
        if (data.getPasswordLength() != null) contest.setPasswordLength(data.getPasswordLength());
        if (data.getStartTime() != null) contest.setStartTime(data.getStartTime().isEmpty() ? null : data.getStartTime());
        if (data.getDuration() != null) contest.setDuration(data.getDuration().isEmpty() ? null : data.getDuration());
        if (data.getFreezeDuration() != null) contest.setFreezeDuration(data.getFreezeDuration().isEmpty() ? null : data.getFreezeDuration());
        if (data.getPenaltyTime() != null) contest.setPenaltyTime(data.getPenaltyTime());
        if (data.getWarmupStartTime() != null) contest.setWarmupStartTime(data.getWarmupStartTime().isEmpty() ? null : data.getWarmupStartTime());
        if (data.getWarmupDuration() != null) contest.setWarmupDuration(data.getWarmupDuration().isEmpty() ? null : data.getWarmupDuration());
        if (data.getIsPublic() != null) contest.setIsPublic(data.getIsPublic());
        contest.setUpdatedAt(LocalDateTime.now());
        contest = contests.save(contest);
        return buildContestResponse(contest);
    }

    @DeleteMapping("/{contestId}")
    // 不加 @Transactional：cleanupOjBeforeDelete 里的 ContestPushService
    // .cleanupContestEntities 是一串远程 HTTP（DJ 侧删 user/team/category/
    // organization/contest，各自还有重试），照 B5（Round 4）的既定模式必须排在
    // 事务外，否则整个清理期间一直占着 Hikari 连接。真正的删除放进
    // transactionTemplate 短事务，模式与 createContest / syncContestToOj 一致。
    public ContestResponse deleteContest(@PathVariable Long contestId) {
        // ── 1. 只读 + 守卫（无事务，不持连接）──
        Contest snapshot = requireContest(contestId);
        if (pushTaskService.hasRunningPush(contestId)) throw ApiException.conflict("账号推送尚未结束，不能删除比赛");
        if ("archiving".equals(snapshot.getStatus())) {
            // 这条守卫与 OJ 残留无关，必须保留：archiving 意味着 PushTaskService
            // 的后台 cleanup 任务正在跑（startCleanupTask 只认 archiving），
            // 此刻删比赛会和那个任务抢同一批实体、也会抢它要冻结的报名表。
            throw ApiException.badRequest("比赛正在归档清理中，请等待归档完成后再删除");
        }
        // ── 2. 「先清后删」：声称同步过 OJ 就在删之前去 DJ 上再删一遍 ──
        // 判据与 updateContestStatus 里的 claimsOj 同一套三条件（id / warmup id /
        // entities 清单），任一成立就走清理。清理走**同步**调用而不是
        // startCleanupTask：后者对 archived 直接 return false（"清理已由归档流程
        // 完成"），于是 archived + oj_contest_id 还在的比赛永远清不掉 OJ 数据。
        // 这里必须直调 ContestPushService.cleanupContestEntities —— 它的第 4 步
        // 直接按 contest.getOjContestId()/getOjWarmupId() 去 DJ 删比赛，不依赖
        // contest_oj_entities 清单，所以「entities 空但 id 还在」也清得掉。
        boolean claimsOj = snapshot.getOjContestId() != null
                || snapshot.getOjWarmupId() != null
                || ojEntities.countByContestId(contestId) > 0;
        if (claimsOj) {
            cleanupOjBeforeDelete(snapshot);
        }
        // ── 3. 短事务：组装响应 + 级联清理子表 + 删比赛 + flush + 解冻报名表 ──
        ContestResponse deletedResponse = transactionTemplate.execute(tx -> {
            Contest contest = requireContest(contestId);
            ContestResponse resp = buildContestResponse(contest);
            contestAccounts.deleteByContestId(contestId);
            seatAssignments.deleteByContestId(contestId);
            groupMappings.deleteByContestId(contestId);
            contestRooms.deleteByContestId(contestId);
            ojEntities.deleteByContestId(contestId);
            contests.delete(contest);
            // 解冻报名表：**必须放在 delete 之后**，并显式 flush 让删除对后续查询可见。
            contests.flush();
            registrationFormGuard.unfreezeIfUnreferenced(contest.getFormId());
            return resp;
        });
        cleanupContestFiles(contestId);
        if (platformRollcallService != null) {
            try {
                platformRollcallService.cleanupMemoryForContest(contestId);
            } catch (Exception ex) {
                log.warn("[Contests] 删除比赛后清理滚榜内存状态失败（已忽略） contestId={} cause={}",
                        contestId, ex.getMessage());
            }
        }
        if (liveTrackerService != null) {
            try {
                int cleaned = liveTrackerService.cleanupSessionsForDeletedContest(contestId);
                if (cleaned > 0) {
                    log.info("[Contests] 删除比赛后已清理 {} 个关联实时追踪会话 contestId={}", cleaned, contestId);
                }
            } catch (Exception ex) {
                log.warn("[Contests] 删除比赛后清理关联实时追踪会话失败（已忽略） contestId={} cause={}",
                        contestId, ex.getMessage());
            }
        }
        return deletedResponse;
    }

    private void cleanupContestFiles(Long contestId) {
        if (appProperties == null || contestId == null) return;
        Path dir = appProperties.dataDirPath().resolve(String.valueOf(contestId));
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        } catch (Exception e) {
            log.warn("[Contests] 删除比赛本地目录失败 contestId={} dir={} cause={}", contestId, dir, e.getMessage());
        }
    }

    /** Preserve tracking and credentials until remote cleanup has actually succeeded. */
    private void cleanupOjBeforeDelete(Contest contest) {
        Map<String, Object> result;
        try { result = contestPushService.cleanupContestEntities(contest.getId()); }
        catch (Exception e) { throw ApiException.conflict("远端清理失败，已保留比赛供重试：" + e.getMessage()); }
        if (result == null || toInt(result.get("failed")) > 0
                || (result.get("errors") instanceof List<?> errors && !errors.isEmpty())) {
            throw ApiException.conflict("远端清理未完成，已保留比赛及实体追踪，请修复 OJ 连接后重试");
        }
    }

    private void assertUniqueOjIdentity(Contest candidate) {
        if (candidate.getOjConfigId() == null) return;
        Set<String> ids = ojIdentityIds(candidate);
        for (Contest other : contests.findAllByOrderByIdDesc()) {
            if (java.util.Objects.equals(other.getId(), candidate.getId())
                    || !java.util.Objects.equals(other.getOjConfigId(), candidate.getOjConfigId())) continue;
            Set<String> overlap = new HashSet<>(ids);overlap.retainAll(ojIdentityIds(other));
            if (!overlap.isEmpty()) throw ApiException.conflict("同一 OJ 上的比赛身份与「" + other.getName() + "」冲突，请使用独立前缀和 OJ 比赛 ID");
        }
    }

    private Set<String> ojIdentityIds(Contest c) {
        Set<String> ids = new HashSet<>(List.of(c.getPrefix(), c.getPrefix() + "-warmup"));
        if (isSet(c.getOjContestId())) ids.add(c.getOjContestId());
        if (isSet(c.getOjWarmupId())) ids.add(c.getOjWarmupId());
        return ids;
    }

    private static int toInt(Object o) {
        return (o instanceof Number n) ? n.intValue() : 0;
    }

    // ==================== Status ====================

    @PutMapping("/{contestId}/status")
    @Transactional
    public ContestResponse updateContestStatus(@PathVariable Long contestId,
                                                   @Valid @RequestBody ContestStatusUpdate data) {
        Contest contest = contests.findLockedById(contestId).orElseThrow(() -> ApiException.notFound("比赛不存在"));
        if (pushTaskService.hasRunningPush(contestId)) throw ApiException.conflict("账号推送尚未结束，请等待完成后再切换比赛状态");
        List<String> allowed = VALID_TRANSITIONS.getOrDefault(contest.getStatus(), List.of());
        if (!allowed.contains(data.getStatus())) {
            throw ApiException.badRequest("不允许从「" + contest.getStatus() + "」切换到「" + data.getStatus() + "」");
        }
        if ("archived".equals(data.getStatus())) {
            // 归档的唯一入口在 PushTaskService.doArchive（状态 archived + 冻结报名表
            // 同一事务）。原先这里只做 freeze、状态改动散在两个方法里（B2），
            // 于是 POST /{id}/cleanup 那条后门路径只改状态不冻结。
            //
            // 守卫（表被其他未归档比赛占用 → 409）也在入口内，抛异常时状态与
            // 冻结一起回滚。注意 updateContestStatus 自身是 @Transactional，
            // 走代理调 archiveContest 会加入当前事务（REQUIRED），行为一致。
            long ojEntityCount = ojEntities.countByContestId(contestId);
            // 判据是「**或**」而不是单看 entities。
            //
            // 单看 ojEntityCount > 0 会漏掉两类真实存在的脏数据：手写/导入的比赛、
            // 以及同步静默失败的比赛 —— 它们 contest_oj_entities 是空的，但
            // oj_contest_id 仍留在库里。此时走 else 直接 archiveContest，
            // 结果是「库里声称同步过、DOMjudge 上的比赛与队伍永远不会被删」，
            // 而且 deleteContest 又因为 ojContestId != null 永久拒绝删除
            // （VALID_TRANSITIONS 里 archived → 空，状态也回不去）—— 死局。
            //
            // 反过来单看 ojContestId 也不够：entities 表才是"到底要删哪些
            // user/team"的唯一清单，历史上 entities 有行而 id 已被清掉的比赛
            // 仍需要走清理才能删掉账号。两个条件任一满足就走清理路径，
            // 由 cleanupContestEntities 自己判断远端到底可不可达。
            boolean claimsOj = contest.getOjContestId() != null
                    || contest.getOjWarmupId() != null
                    || ojEntityCount > 0;
            if (claimsOj) {
                // Keep remote references recoverable; never archive an unreachable OJ as success.
                String missingOjConfig = describeUnreachableOjConfig(contest.getOjConfigId());
                if (missingOjConfig != null) {
                    throw ApiException.badRequest(missingOjConfig);
                }
                // 有 OJ 数据要清：先置中间态 archiving 并启动异步 cleanup。
                // 冻结由 cleanup 成功后经同一入口完成 —— 中间态期间**不冻结**，
                // 否则清理失败回滚时要先解冻（这正是 B1 的成因）。
                contest.setStatus("archiving");
                contest.setUpdatedAt(LocalDateTime.now());
                contests.save(contest);
                if (!pushTaskService.startCleanupTask(contestId)) {
                    throw ApiException.conflict("上一次清理任务尚未结束，请等待任务停止后重试");
                }
                notifyScoreboardStoreStatusChanged(contest, "archiving");
                disableLiveTrackerAutoRefreshOnArchive(contestId);
                return buildContestResponse(contest);
            } else {
                pushTaskService.archiveContest(contestId);
                Contest archivedContest = requireContest(contestId);
                notifyScoreboardStoreStatusChanged(archivedContest, "archived");
                disableLiveTrackerAutoRefreshOnArchive(contestId);
                return buildContestResponse(archivedContest);
            }
        }
        contest.setStatus(data.getStatus());
        contest.setUpdatedAt(LocalDateTime.now());
        contests.save(contest);
        notifyScoreboardStoreStatusChanged(contest, data.getStatus());
        return buildContestResponse(contest);
    }

    private void notifyScoreboardStoreStatusChanged(Contest contest, String newStatus) {
        try {
            contestScoreboardStoreService.onContestStatusChanged(contest, newStatus);
        } catch (Exception e) {
            log.warn("[Contests] 联动更新榜单自动更新状态失败 contestId={} newStatus={} cause={}",
                    contest.getId(), newStatus, e.getMessage());
        }
    }

    private void disableLiveTrackerAutoRefreshOnArchive(Long contestId) {
        if (liveTrackerService == null || contestId == null) {
            return;
        }
        Runnable action = () -> {
            try {
                int disabled = liveTrackerService.disableAutoRefreshForContest(contestId);
                if (disabled > 0) {
                    log.info("[Contests] 比赛进入归档，已自动停用 {} 个实时追踪会话的自动轮询 contestId={}",
                            disabled, contestId);
                }
            } catch (Exception ex) {
                log.warn("[Contests] 归档时自动停用实时追踪失败（已忽略） contestId={} cause={}",
                        contestId, ex.getMessage());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            // 事务提交、DB 行锁与 Hikari 连接释放后再操作 sessionLocks，避免持行锁等待内存锁导致死锁或连接池耗尽
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private void writeThroughRollcallFromScoreboard(Contest contest) {
        if (platformRollcallService == null || contest == null
                || PlatformRollcallService.isArchivedStatus(contest.getStatus())) {
            return;
        }
        try {
            platformRollcallService.syncFromExternalRefresh(contest.getId(), "scoreboard_sync");
        } catch (Exception ex) {
            log.warn("[Contests] 榜单刷新写穿滚榜失败（已忽略，不影响榜单返回） contestId={} cause={}",
                    contest.getId(), ex.getMessage());
        }
    }

    /**
     * 「声称同步过 OJ、但配置已不可达」的可执行报错；配置可用时返回 null。
     *
     * <p>与 {@code syncContestToOj} 里那个纯兜底的 {@code "OJ 配置不存在"} 分开：
     * 那个只是防止 findById(null) 炸在持久层；这里是在**写状态之前**拦住一次
     * 注定失败的归档，所以文案必须给恢复动作。
     */
    private String describeUnreachableOjConfig(Long ojConfigId) {
        if (ojConfigId != null && ojConfigs.existsById(ojConfigId)) {
            return null;
        }
        String reason = ojConfigId == null
                ? "该比赛记录了 OJ 比赛 ID，但未关联 OJ 实例（OJ 配置已被删除或解绑）"
                : "该比赛记录了 OJ 比赛 ID，但它关联的 OJ 配置（id=" + ojConfigId + "）已不存在";
        return "无法归档：" + reason
                + "，OJ 数据无法清理。请恢复原 OJ 配置与连接后重试；已保留本地比赛和追踪记录。";
    }

    // ==================== Room Association ====================

    @PutMapping("/{contestId}/rooms")
    @Transactional
    public ContestResponse updateContestRooms(@PathVariable Long contestId,
                                                  @Valid @RequestBody List<@NotNull Long> roomIds) {
        Contest updated = contestRoomMappingService.updateContestRooms(contestId, roomIds);
        return buildContestResponse(updated);
    }

    // ==================== Group-Room Mappings ====================

    @GetMapping("/{contestId}/group-mappings")
    public List<Map<String, Object>> getGroupMappings(@PathVariable Long contestId) {
        return contestRoomMappingService.getGroupMappings(contestId);
    }

    @PutMapping("/{contestId}/group-mappings")
    @Transactional
    public ContestResponse updateGroupMappings(@PathVariable Long contestId,
                                                   @Valid @RequestBody GroupRoomMappingUpdate data) {
        Contest updated = contestRoomMappingService.updateGroupMappings(contestId, data);
        return buildContestResponse(updated);
    }

    // ==================== Seat Assignment ====================

    @PostMapping("/{contestId}/assign-seats")
    @Transactional
    public Map<String, Object> assignSeats(@PathVariable Long contestId,
                                           @RequestParam(defaultValue = "false") boolean force,
                                           @RequestParam(defaultValue = "random") String mode) {
        Contest contest = contests.findLockedById(contestId).orElseThrow(() -> ApiException.notFound("比赛不存在"));
        if (pushTaskService.hasRunningPush(contestId)) throw ApiException.conflict("账号正在同步，请完成后再调整座位");
        if (force && !"preparing".equals(contest.getStatus())) {
            throw ApiException.badRequest("只有赛前状态可以全量重分配");
        }
        if (!force && List.of("finished", "archiving", "archived").contains(contest.getStatus())) {
            throw ApiException.badRequest("比赛已结束，无法分配座位");
        }
        return seatAssignmentService.assignSeatsForContest(contestId, force, mode);
    }

    @GetMapping("/{contestId}/seat-assignments")
    public Map<String, Object> getSeatAssignments(@PathVariable Long contestId) {
        Contest contest = requireContest(contestId);
        List<SeatAssignment> assignments = seatAssignments.findByContestId(contestId);
        List<Long> contestRoomIds = new ArrayList<>();
        for (ContestRoom cr : contestRooms.findByContestId(contestId)) {
            contestRoomIds.add(cr.getRoomId());
        }

        List<Registration> allRegs = registrations.findByFormIdOrderByIdAsc(contest.getFormId());
        RegistrationForm form = forms.findById(contest.getFormId()).orElse(null);
        Map<String, Object> sourceGroups = (form != null && form.getSourceGroups() != null) ? form.getSourceGroups() : Map.of();

        // 正赛账号映射（registration_id → ContestAccount），用于座位明细和未分配池展示账号状态
        Map<Long, ContestAccount> contestAccByReg = new HashMap<>();
        for (ContestAccount acc : contestAccounts.findByContestIdAndAccountType(contestId, "contest")) {
            if (acc.getRegistrationId() != null) {
                contestAccByReg.putIfAbsent(acc.getRegistrationId(), acc);
            }
        }

        // N+1 修复：批量查所有 seat/room/registration（避免 N×3 次 findById）
        Set<Long> seatIds = new HashSet<>();
        Set<Long> assignedRegIds = new HashSet<>();
        for (SeatAssignment a : assignments) {
            if (a.getSeatId() != null) seatIds.add(a.getSeatId());
            if (a.getRegistrationId() != null) assignedRegIds.add(a.getRegistrationId());
        }
        Map<Long, Seat> seatMap = seatIds.isEmpty() ? Map.of()
            : seats.findAllById(seatIds).stream().collect(Collectors.toMap(Seat::getId, s -> s));
        Map<Long, Registration> regMap = allRegs.stream().collect(Collectors.toMap(Registration::getId, r -> r, (a, b) -> a));
        // 补充：contest_rooms 关联的房间也需要单独查（不在 assignment 中）
        Set<Long> allRoomIds = new HashSet<>(contestRoomIds);
        allRoomIds.addAll(
            seatMap.values().stream().map(Seat::getRoomId).distinct().toList()
        );
        Map<Long, Room> roomMap = allRoomIds.isEmpty() ? Map.of()
            : rooms.findAllById(allRoomIds).stream()
                .collect(Collectors.toMap(Room::getId, r -> r));

        Map<Long, List<Map<String, Object>>> roomGroups = new LinkedHashMap<>();
        for (SeatAssignment a : assignments) {
            if (a.getSeatId() == null) continue;
            Seat seat = seatMap.get(a.getSeatId());
            if (seat == null) continue;
            Room room = roomMap.get(seat.getRoomId());
            if (room == null) continue;
            Map<String, Object> regData = new LinkedHashMap<>();
            if (a.getRegistrationId() != null) {
                Registration reg = regMap.get(a.getRegistrationId());
                if (reg != null) {
                    regData = new LinkedHashMap<>(reg.getData());
                    regData.put("__source__", reg.getSource());
                }
            }
            ContestAccount acc = a.getRegistrationId() == null ? null : contestAccByReg.get(a.getRegistrationId());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", a.getId());
            item.put("seat_id", seat.getId());
            item.put("seat_label", seat.getSeatNo() == null ? seat.getLabel() : seat.getSeatNo().toString());
            item.put("seat_no", seat.getSeatNo());
            item.put("seat_coordinate", seat.getLabel());
            item.put("room_id", room.getId());
            item.put("room_name", room.getName());
            item.put("registration_id", a.getRegistrationId() == null ? 0 : a.getRegistrationId());
            item.put("registration_data", regData);
            item.put("account_username", acc == null ? null : acc.getUsername());
            item.put("push_status", acc == null ? null : acc.getPushStatus());
            roomGroups.computeIfAbsent(room.getId(), k -> new ArrayList<>()).add(item);
        }

        List<Map<String, Object>> roomsResponse = new ArrayList<>();
        for (Long roomId : contestRoomIds) {
            Room room = roomMap.get(roomId);
            if (room == null) continue;
            List<Seat> roomSeats = seats.findByRoomIdOrderBySortOrder(roomId);
            long totalSeats = roomSeats.stream()
                    .filter(s -> s.getSeatNo() != null && s.getSeatNo() > 0 && !s.isDisabled())
                    .count();
            long disabledSeatsCount = roomSeats.stream().filter(Seat::isDisabled).count();
            List<Map<String, Object>> groupAssignments = new ArrayList<>(roomGroups.getOrDefault(roomId, List.of()));
            // 按座位编号递增排序（未编号的置后，同号按 seat_id 稳定排序），避免随机排座后列表乱序
            groupAssignments.sort(Comparator
                    .comparing((Map<String, Object> it) -> (Integer) it.get("seat_no"), Comparator.nullsLast(Integer::compareTo))
                    .thenComparing(it -> ((Number) it.get("seat_id")).longValue()));
            List<Map<String, Object>> seatLayout = new ArrayList<>(roomSeats.size());
            for (Seat s : roomSeats) {
                Map<String, Object> sm = new LinkedHashMap<>();
                sm.put("id", s.getId());
                sm.put("x", s.getX());
                sm.put("y", s.getY());
                sm.put("seat_no", s.getSeatNo());
                sm.put("disabled", s.isDisabled());
                sm.put("disabled_reason", s.getDisabledReason());
                seatLayout.add(sm);
            }
            Map<String, Object> rg = new LinkedHashMap<>();
            rg.put("room_id", roomId);
            rg.put("room_name", room.getName());
            rg.put("total_seats", totalSeats);
            rg.put("disabled_count", disabledSeatsCount);
            rg.put("assigned_count", groupAssignments.size());
            rg.put("assignments", groupAssignments);
            rg.put("seats", seatLayout);
            SeatAvailabilityCalculator.AvailabilityResult av = SeatAvailabilityCalculator.compute(roomSeats);
            rg.put("assignable", av.assignable);
            rg.put("assignable_issue", av.assignableIssue);
            roomsResponse.add(rg);
        }

        List<Map<String, Object>> unassignedList = new ArrayList<>();
        for (Registration reg : allRegs) {
            if (assignedRegIds.contains(reg.getId())) continue;
            String src = reg.getSource() == null ? "" : reg.getSource();
            String grp = sourceGroups.get(src) == null ? "" : String.valueOf(sourceGroups.get(src));
            Map<String, Object> regData = new LinkedHashMap<>(reg.getData() == null ? Map.of() : reg.getData());
            regData.put("__source__", src);
            ContestAccount acc = contestAccByReg.get(reg.getId());
            Map<String, Object> u = new LinkedHashMap<>();
            u.put("registration_id", reg.getId());
            u.put("source", src);
            u.put("group", grp);
            u.put("registration_data", regData);
            u.put("account_username", acc == null ? null : acc.getUsername());
            u.put("push_status", acc == null ? null : acc.getPushStatus());
            unassignedList.add(u);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rooms", roomsResponse);
        out.put("unassigned_count", unassignedList.size());
        out.put("unassigned", unassignedList);
        return out;
    }

    @PutMapping("/{contestId}/seat-assignments/manual")
    @Transactional
    public Map<String, Object> manualAssignSeat(@PathVariable Long contestId,
                                                @RequestBody Map<String, Object> payload) {
        if (pushTaskService.hasRunningPush(contestId)) {
            throw ApiException.conflict("账号正在同步，请完成后再调整座位");
        }
        Long registrationId = toLong(payload.get("registration_id"));
        Long seatId = toLong(payload.get("seat_id"));
        boolean swapIfOccupied = payload.get("swap_if_occupied") == null
                || Boolean.TRUE.equals(payload.get("swap_if_occupied"))
                || "true".equalsIgnoreCase(String.valueOf(payload.get("swap_if_occupied")));
        return seatAssignmentService.manualAssignOrSwap(contestId, registrationId, seatId, swapIfOccupied);
    }

    @DeleteMapping("/{contestId}/seat-assignments/{assignmentId}")
    @Transactional
    public Map<String, Object> unassignSingleSeat(@PathVariable Long contestId,
                                                  @PathVariable Long assignmentId) {
        if (pushTaskService.hasRunningPush(contestId)) {
            throw ApiException.conflict("账号正在同步，请完成后再调整座位");
        }
        return seatAssignmentService.unassignSeat(contestId, assignmentId);
    }

    // ==================== Contest Participants (Unified Incremental Management) ====================

    @GetMapping("/{contestId}/participants")
    public Map<String, Object> listParticipants(@PathVariable Long contestId) {
        Contest contest = requireContest(contestId);
        RegistrationForm form = forms.findById(contest.getFormId())
                .orElseThrow(() -> ApiException.notFound("关联的报名表不存在"));
        List<Registration> allRegs = registrations.findByFormIdOrderByIdAsc(contest.getFormId());
        Map<String, Object> sourceGroups = form.getSourceGroups() == null ? Map.of() : form.getSourceGroups();
        Set<String> starredGroups = new HashSet<>(form.getStarredGroups() == null ? List.of() : form.getStarredGroups());

        List<SeatAssignment> allSa = seatAssignments.findByContestId(contestId);
        Map<Long, SeatAssignment> saByReg = new HashMap<>();
        Set<Long> seatIds = new HashSet<>();
        for (SeatAssignment sa : allSa) {
            if (sa.getRegistrationId() != null) saByReg.put(sa.getRegistrationId(), sa);
            if (sa.getSeatId() != null) seatIds.add(sa.getSeatId());
        }
        Map<Long, Seat> seatMap = seatIds.isEmpty() ? Map.of()
                : seats.findAllById(seatIds).stream().collect(Collectors.toMap(Seat::getId, s -> s));
        Set<Long> roomIds = seatMap.values().stream().map(Seat::getRoomId).collect(Collectors.toSet());
        Map<Long, Room> roomMap = roomIds.isEmpty() ? Map.of()
                : rooms.findAllById(roomIds).stream().collect(Collectors.toMap(Room::getId, r -> r));

        Map<Long, ContestAccount> contestAccByReg = new HashMap<>();
        Map<Long, ContestAccount> warmupAccByReg = new HashMap<>();
        for (ContestAccount acc : contestAccounts.findByContestIdOrderByIdAsc(contestId)) {
            if (acc.getRegistrationId() == null) continue;
            if ("contest".equals(acc.getAccountType())) {
                contestAccByReg.putIfAbsent(acc.getRegistrationId(), acc);
            } else if ("warmup".equals(acc.getAccountType())) {
                warmupAccByReg.putIfAbsent(acc.getRegistrationId(), acc);
            }
        }

        int seatedCount = 0;
        int accountCount = 0;
        int pendingPushCount = 0;
        int pushedCount = 0;
        int failedCount = 0;
        LinkedHashSet<String> sources = new LinkedHashSet<>();

        List<Map<String, Object>> items = new ArrayList<>(allRegs.size());
        for (Registration reg : allRegs) {
            String src = reg.getSource() == null ? "" : reg.getSource();
            if (!src.isBlank()) sources.add(src);
            String grp = sourceGroups.get(src) == null ? "" : String.valueOf(sourceGroups.get(src));
            boolean starred = !grp.isBlank() && starredGroups.contains(grp);
            Map<String, Object> data = reg.getData() == null ? Map.of() : reg.getData();
            String displayName = ContestAccountService.displayName(data, form.getFields() == null ? List.of() : form.getFields());

            SeatAssignment sa = saByReg.get(reg.getId());
            Seat seat = (sa != null && sa.getSeatId() != null) ? seatMap.get(sa.getSeatId()) : null;
            Room room = seat != null ? roomMap.get(seat.getRoomId()) : null;
            if (seat != null) seatedCount++;

            ContestAccount cAcc = contestAccByReg.get(reg.getId());
            ContestAccount wAcc = warmupAccByReg.get(reg.getId());
            if (cAcc != null) {
                accountCount++;
                switch (cAcc.getPushStatus() == null ? "" : cAcc.getPushStatus()) {
                    case "pushed" -> pushedCount++;
                    case "failed" -> failedCount++;
                    case "pending", "pushing" -> pendingPushCount++;
                    default -> { }
                }
            }

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("registration_id", reg.getId());
            item.put("source", src);
            item.put("group", grp);
            item.put("starred", starred);
            item.put("display_name", displayName);
            item.put("data", data);
            item.put("seat_assignment_id", sa == null ? null : sa.getId());
            item.put("room_id", room == null ? null : room.getId());
            item.put("room_name", room == null ? null : room.getName());
            item.put("seat_id", seat == null ? null : seat.getId());
            item.put("seat_label", seat == null ? null : (seat.getSeatNo() == null ? seat.getLabel() : seat.getSeatNo().toString()));
            item.put("seat_no", seat == null ? null : seat.getSeatNo());
            item.put("contest_account_id", cAcc == null ? null : cAcc.getId());
            item.put("username", cAcc == null ? null : cAcc.getUsername());
            item.put("password", cAcc == null ? null : cAcc.getPassword());
            item.put("push_status", cAcc == null ? null : cAcc.getPushStatus());
            item.put("push_error", cAcc == null ? null : cAcc.getPushError());
            item.put("pushed_at", cAcc == null || cAcc.getPushedAt() == null ? null : cAcc.getPushedAt().toString());
            item.put("warmup_username", wAcc == null ? null : wAcc.getUsername());
            item.put("warmup_push_status", wAcc == null ? null : wAcc.getPushStatus());
            item.put("created_at", reg.getCreatedAt() == null ? null : reg.getCreatedAt().toString());
            items.add(item);
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", allRegs.size());
        summary.put("seated_count", seatedCount);
        summary.put("unseated_count", Math.max(0, allRegs.size() - seatedCount));
        summary.put("account_count", accountCount);
        summary.put("missing_account_count", Math.max(0, allRegs.size() - accountCount));
        summary.put("pending_push_count", pendingPushCount);
        summary.put("pushed_count", pushedCount);
        summary.put("failed_count", failedCount);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("form_id", form.getId());
        out.put("form_name", form.getName());
        out.put("fields", form.getFields() == null ? List.of() : form.getFields());
        out.put("sources", new ArrayList<>(sources));
        out.put("source_groups", sourceGroups);
        out.put("starred_groups", form.getStarredGroups() == null ? List.of() : form.getStarredGroups());
        out.put("summary", summary);
        out.put("participants", items);
        return out;
    }

    /**
     * 比赛内一站式新增增量选手：写入报名表 + 可选自动/手动落座 + 可选立即生成增量账号。
     */
    @PostMapping("/{contestId}/participants")
    @Transactional
    public Map<String, Object> addContestParticipant(@PathVariable Long contestId,
                                                     @RequestBody Map<String, Object> payload) {
        Contest contest = contests.findLockedById(contestId)
                .orElseThrow(() -> ApiException.notFound("比赛不存在"));
        if (!List.of("preparing", "running").contains(contest.getStatus())) {
            throw ApiException.badRequest("比赛已结束或正在归档，无法新增选手");
        }
        if (pushTaskService.hasRunningPush(contestId)) {
            throw ApiException.conflict("账号正在同步，请完成后再新增选手");
        }
        RegistrationForm form = registrationFormGuard.requireWritable(contest.getFormId());

        String source = payload.get("source") == null ? "" : String.valueOf(payload.get("source")).trim();
        @SuppressWarnings("unchecked")
        Map<String, Object> rawData = payload.get("data") instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, Object>) m) : new LinkedHashMap<>();
        List<String> validationErrors = validateRegistrationData(form.getFields(), rawData);
        if (!validationErrors.isEmpty()) {
            throw ApiException.badRequest(String.join("；", validationErrors));
        }

        Registration rec = new Registration();
        rec.setFormId(form.getId());
        rec.setSource(source);
        rec.setData(rawData);
        rec.setCreatedAt(LocalDateTime.now());
        rec.setUpdatedAt(LocalDateTime.now());
        rec = registrations.saveAndFlush(rec);

        String seatMode = payload.get("seat_mode") == null ? "auto" : String.valueOf(payload.get("seat_mode")).trim();
        String autoMode = payload.get("auto_mode") == null ? "sequential" : String.valueOf(payload.get("auto_mode")).trim();
        Long manualSeatId = toLong(payload.get("seat_id"));
        boolean generateAccount = payload.get("generate_account") == null
                || Boolean.TRUE.equals(payload.get("generate_account"))
                || "true".equalsIgnoreCase(String.valueOf(payload.get("generate_account")));

        List<String> warnings = new ArrayList<>();
        if ("manual".equals(seatMode) && manualSeatId != null) {
            seatAssignmentService.manualAssignOrSwap(contestId, rec.getId(), manualSeatId, false);
        } else if ("auto".equals(seatMode)) {
            Map<String, Object> seatRes = seatAssignmentService.assignSeatsForContest(contestId, false, autoMode);
            if (seatRes.get("errors") instanceof List<?> errs) {
                for (Object err : errs) warnings.add(String.valueOf(err));
            }
        }

        int generatedCount = 0;
        if (generateAccount) {
            Map<String, Object> accRes = contestAccountService.generateContestAccounts(contestId);
            if (accRes.get("generated_count") instanceof Number n) generatedCount = n.intValue();
            if (accRes.get("errors") instanceof List<?> errs) {
                for (Object err : errs) warnings.add(String.valueOf(err));
            }
        }

        SeatAssignment sa = seatAssignments.findByContestIdAndRegistrationId(contestId, rec.getId()).orElse(null);
        Seat seat = (sa != null && sa.getSeatId() != null) ? seats.findById(sa.getSeatId()).orElse(null) : null;
        Room room = seat != null ? rooms.findById(seat.getRoomId()).orElse(null) : null;
        ContestAccount acc = contestAccounts.findByContestIdAndRegistrationIdIn(contestId, List.of(rec.getId()))
                .stream().filter(a -> "contest".equals(a.getAccountType())).findFirst().orElse(null);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("registration_id", rec.getId());
        out.put("display_name", ContestAccountService.displayName(rawData, form.getFields() == null ? List.of() : form.getFields()));
        out.put("room_name", room == null ? null : room.getName());
        out.put("seat_label", seat == null ? null : (seat.getSeatNo() == null ? seat.getLabel() : seat.getSeatNo().toString()));
        out.put("username", acc == null ? null : acc.getUsername());
        out.put("password", acc == null ? null : acc.getPassword());
        out.put("generated_accounts", generatedCount);
        out.put("warnings", warnings);
        return out;
    }

    /**
     * 比赛内受控编辑选手报名信息：姓名/学校变更时自动同步正赛与热身赛账号的 display_name 并标记待推送。
     */
    @PatchMapping("/{contestId}/participants/{registrationId}")
    @Transactional
    public Map<String, Object> updateContestParticipant(@PathVariable Long contestId,
                                                        @PathVariable Long registrationId,
                                                        @RequestBody Map<String, Object> payload) {
        Contest contest = contests.findLockedById(contestId)
                .orElseThrow(() -> ApiException.notFound("比赛不存在"));
        if (!List.of("preparing", "running").contains(contest.getStatus())) {
            throw ApiException.badRequest("比赛已结束或正在归档，报名信息只读");
        }
        RegistrationForm form = registrationFormGuard.requireWritable(contest.getFormId());
        Registration rec = registrations.findByFormIdAndId(form.getId(), registrationId)
                .orElseThrow(() -> ApiException.notFound("选手报名记录不存在"));

        Map<String, Object> merged = new LinkedHashMap<>(rec.getData() == null ? Map.of() : rec.getData());
        if (payload.get("data") instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                merged.put(String.valueOf(e.getKey()), e.getValue());
            }
        }
        List<String> validationErrors = validateRegistrationData(form.getFields(), merged);
        if (!validationErrors.isEmpty()) {
            throw ApiException.badRequest(String.join("；", validationErrors));
        }

        List<Object> fieldDefs = form.getFields() == null ? List.of() : form.getFields();
        String newDisplay = ContestAccountService.displayName(merged, fieldDefs);
        String oldDisplay = ContestAccountService.displayName(rec.getData() == null ? Map.of() : rec.getData(), fieldDefs);
        String schoolKey = ContestPushService.findSchoolKey(fieldDefs);
        boolean remoteChanged = !Objects.equals(newDisplay, oldDisplay)
                || (schoolKey != null && !Objects.equals(merged.get(schoolKey),
                        (rec.getData() == null ? Map.of() : rec.getData()).get(schoolKey)));

        int markedPending = 0;
        if (remoteChanged) {
            if (pushTaskService.hasRunningPush(contestId)) {
                throw ApiException.conflict("账号正在同步，请完成后再修改姓名或学校");
            }
            for (ContestAccount acc : contestAccounts.findByContestIdAndRegistrationIdIn(contestId, List.of(registrationId))) {
                acc.setDisplayName(newDisplay);
                acc.setPushStatus("pending");
                acc.setPushError(null);
                contestAccounts.save(acc);
                markedPending++;
            }
        }

        rec.setData(merged);
        rec.setUpdatedAt(LocalDateTime.now());
        registrations.save(rec);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("registration_id", registrationId);
        out.put("display_name", newDisplay);
        out.put("accounts_marked_pending", markedPending);
        return out;
    }

    /**
     * 一键增量补齐：自动为尚未排座的新选手分配座位，并为尚未生成账号的选手补齐账号。
     */
    @PostMapping("/{contestId}/incremental-sync")
    @Transactional
    public Map<String, Object> incrementalSync(@PathVariable Long contestId,
                                               @RequestParam(defaultValue = "sequential") String mode) {
        Contest contest = contests.findLockedById(contestId)
                .orElseThrow(() -> ApiException.notFound("比赛不存在"));
        if (!List.of("preparing", "running").contains(contest.getStatus())) {
            throw ApiException.badRequest("比赛已结束或正在归档，无法执行增量补齐");
        }
        if (pushTaskService.hasRunningPush(contestId)) {
            throw ApiException.conflict("账号正在同步，请完成后再执行增量补齐");
        }
        Map<String, Object> seatRes = seatAssignmentService.assignSeatsForContest(contestId, false, mode);
        Map<String, Object> accRes = contestAccountService.generateContestAccounts(contestId);

        List<String> warnings = new ArrayList<>();
        if (seatRes.get("errors") instanceof List<?> errs) {
            for (Object e : errs) warnings.add(String.valueOf(e));
        }
        if (accRes.get("errors") instanceof List<?> errs) {
            for (Object e : errs) warnings.add(String.valueOf(e));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("assigned_seats", seatRes.getOrDefault("assigned_count", 0));
        out.put("generated_accounts", accRes.getOrDefault("generated_count", 0));
        out.put("warnings", warnings);
        return out;
    }

    private static Long toLong(Object val) {
        if (val == null) return null;
        if (val instanceof Number n) return n.longValue();
        try {
            String s = String.valueOf(val).trim();
            return s.isEmpty() ? null : Long.parseLong(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> validateRegistrationData(List<Object> fields, Map<String, Object> data) {
        List<String> errors = new ArrayList<>();
        if (fields == null) return errors;
        for (Object fObj : fields) {
            if (!(fObj instanceof Map<?, ?> field)) continue;
            String key = field.get("key") == null ? "" : String.valueOf(field.get("key"));
            String label = field.get("label") == null ? key : String.valueOf(field.get("label"));
            boolean required = Boolean.TRUE.equals(field.get("required"));
            Object value = data.get(key);
            if (required && (value == null || String.valueOf(value).isBlank())) {
                errors.add("字段「" + label + "」为必填项");
            }
        }
        return errors;
    }

    @DeleteMapping("/{contestId}/seat-assignments")
    @Transactional
    public Map<String, Object> clearSeatAssignments(@PathVariable Long contestId) {
        Contest contest = contests.findLockedById(contestId).orElseThrow(() -> ApiException.notFound("比赛不存在"));
        if (pushTaskService.hasRunningPush(contestId)) throw ApiException.conflict("账号正在同步，请完成后再调整座位");
        if (!"preparing".equals(contest.getStatus())) {
            throw ApiException.badRequest("只有赛前状态可以清除座位分配");
        }
        List<SeatAssignment> all = seatAssignments.findByContestId(contestId);
        contestAccounts.clearSeatAssignmentIds(contestId);
        seatAssignments.deleteAll(all);
        return Map.of("ok", true, "deleted_count", all.size());
    }


    // ==================== DOMjudge Contest Creation ====================

    /**
     * 启动账号推送任务 — 对应 routers/contests.py push_to_oj。
     *
     * <p>恢复说明：e6c7bab（拆 ContestAccountPushController）删除了本端点，
     * 其 commit message 声称"复杂端点保留在 ContestsController"但实际漏掉，
     * 导致 push-to-oj / fix-push 路由消失（405），而 frontend-vue/src/api/contests.ts
     * 仍在调用 —— 账号推送功能整体断裂。此处按原实现恢复。
     */
    @PostMapping("/{contestId}/push-to-oj")
    public Map<String, Object> pushToOj(@PathVariable Long contestId,
                                        @RequestParam(name = "account_type", defaultValue = "all") String accountType,
                                        @RequestParam(defaultValue = "false") boolean force) {
        Contest contest = requireContest(contestId);
        if (contest.getOjConfigId() == null) {
            throw ApiException.badRequest("比赛未关联 OJ 实例");
        }
        if (List.of("finished", "archiving", "archived").contains(contest.getStatus())) {
            throw ApiException.badRequest("已结束/归档的比赛不能推送");
        }
        if (List.of("contest", "all").contains(accountType) && contest.getOjContestId() == null) {
            throw ApiException.badRequest("请先设置正赛比赛 ID（在比赛概览中同步到 DOMjudge）");
        }
        if ("warmup".equals(accountType) && contest.getOjWarmupId() == null) {
            throw ApiException.badRequest("请先设置热身赛比赛 ID（在比赛概览中同步到 DOMjudge）");
        }
        boolean started = pushTaskService.startPushTask(contestId, accountType, force);
        if (!started) {
            throw ApiException.conflict("推送任务正在进行中");
        }
        return Map.of("ok", true, "message", "推送任务已启动");
    }

    /** 修复推送不一致：重置问题账号为 pending + 删除 OJ 端孤儿 — 对应 routers/contests.py fix_push */
    @PostMapping("/{contestId}/fix-push")
    // Round 11 / R11-A-008：去掉 @Transactional。
    // fixPushInternal 内含远程 HTTP（DOMjudge Web 重置 + 删除孤儿），长事务
    // 长时间持有 Hikari 连接 + 跨资源原子性失效（Round 4 B5 复发点）。
    // 本地写入（重置 pending / 标记孤儿）走 transactionTemplate 短事务，与
    // createOjContests / syncContestToOj 同口径。
    public Map<String, Object> fixPush(@PathVariable Long contestId,
                                       @RequestParam(name = "account_type", defaultValue = "contest") String accountType) {
        return fixPushInternal(contestId, accountType);
    }

    @PostMapping("/{contestId}/create-oj-contests")
    // 不加 @Transactional：内含两次远程 HTTP（create/update + Web 设置），
    // 长事务会一直占着 Hikari 连接（Round 4 B5）。落库走短事务。
    public Map<String, Object> createOjContests(@PathVariable Long contestId) {
        Contest contest = requireContest(contestId);
        if (List.of("archiving", "archived").contains(contest.getStatus())) {
            throw ApiException.badRequest("归档中的比赛不能同步到 OJ");
        }
        if (contest.getOjConfigId() == null) {
            throw ApiException.badRequest("比赛未关联 OJ 实例");
        }
        return syncContestToOj(contest);
    }

    /** 检查本平台比赛配置/状态与 DOMjudge 实况（/state + 时间参数）的差异。 */
    @GetMapping("/{contestId}/oj-status")
    public Map<String, Object> getOjStatus(@PathVariable Long contestId) {
        Contest contest = requireContest(contestId);
        return domjudgeContestService.inspectOjContestStatus(contest);
    }

    /** 按 DOMjudge 实时比赛状态（未开赛/进行中/封榜/已结束）对齐本地状态（不绕过归档清理）。 */
    @PostMapping("/{contestId}/sync-status-from-oj")
    public ContestResponse syncStatusFromOj(@PathVariable Long contestId) {
        Contest contest = requireContest(contestId);
        if (List.of("archiving", "archived").contains(contest.getStatus())) {
            throw ApiException.badRequest("归档中或已归档的比赛不能从 OJ 反向同步状态");
        }
        if (pushTaskService.hasRunningPush(contestId)) {
            throw ApiException.conflict("账号推送尚未结束，请等待完成后再对齐状态");
        }
        Map<String, Object> info = domjudgeContestService.inspectOjContestStatus(contest);
        if (!Boolean.TRUE.equals(info.get("reachable"))) {
            throw ApiException.badRequest(String.valueOf(info.getOrDefault("error", "无法连接 DOMjudge")));
        }
        String recommended = info.get("recommended_status") == null ? null : String.valueOf(info.get("recommended_status"));
        if (recommended == null || !List.of("preparing", "running", "finished").contains(recommended)) {
            throw ApiException.badRequest("DOMjudge 尚未创建正赛或无法获取比赛状态");
        }
        final boolean[] statusChanged = {false};
        Contest updated = transactionTemplate.execute(st -> {
            Contest locked = contests.findLockedById(contestId).orElseThrow(() -> ApiException.notFound("比赛不存在"));
            if (List.of("archiving", "archived").contains(locked.getStatus())) {
                throw ApiException.badRequest("归档中或已归档的比赛不能修改状态");
            }
            if (!recommended.equals(locked.getStatus())) {
                locked.setStatus(recommended);
                locked.setUpdatedAt(LocalDateTime.now());
                locked = contests.save(locked);
                statusChanged[0] = true;
            }
            return locked;
        });
        if (statusChanged[0]) {
            notifyScoreboardStoreStatusChanged(updated, recommended);
        }
        return buildContestResponse(updated);
    }

    /** 同步比赛到 DOMjudge（创建或更新）— 对应 _sync_contest_to_oj */
    // 不加 @Transactional：此方法内含多次远程 HTTP（createOrUpdate + applyContestWebSettings），
    // 加事务会长时间持有连接。且它由 create-oj-contests / createContest 内部自调用，
    // 自调用本就绕过 Spring 代理，@Transactional 本就是空标注（Round 4 B5 复发点）。
    public Map<String, Object> syncContestToOj(Contest contest) {
        // findById(null) 会抛 Hibernate 的 InvalidDataAccessApiUsageException → 500。
        // 未关联 OJ 的比赛是正常业务状态（建比赛时可以不选 OJ），必须当"没有配置"
        // 处理而不是让它炸在持久层。
        if (contest.getOjConfigId() == null) {
            // 目前两个调用方（createContest L251、createOjContests）都提前判过
            // ojConfigId != null，所以这里是防御性兜底，不会被走到。
            // 保留的原因：syncContestToOj 是 public 方法，将来新增调用点时
            // findById(null) 会抛 Hibernate 异常 → 500。返回体必须带 errors 键，
            // 与下面所有分支的 schema 保持一致（下游会读 resp.errors）。
            Map<String, Object> noOj = new LinkedHashMap<>();
            noOj.put("contest", null);
            noOj.put("warmup", null);
            noOj.put("errors", List.of("比赛未关联 OJ 实例，跳过同步"));
            return noOj;
        }
        OjConfig ojConfig = ojConfigs.findById(contest.getOjConfigId()).orElse(null);
        if (ojConfig == null) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("contest", null);
            e.put("warmup", null);
            e.put("errors", List.of("OJ 配置不存在"));
            return e;
        }
        Map<String, Object> results = new LinkedHashMap<>();
        results.put("contest", null);
        results.put("warmup", null);
        List<String> errors = new ArrayList<>();
        results.put("errors", errors);

        // 本次同步是否真的拿到了新的 OJ id —— 用局部变量记录，
        // 不能用 contest.getOjContestId() 判断：那是实体上的值，
        // 同步全部失败时读到的仍是数据库里的旧值，会白白多发一次写库。
        boolean syncedContest = false;
        boolean syncedWarmup = false;

        // 判定「时间配全了没」统一走 isSet：不是只查 != null。
        // updateContest 会把 "" 归一成 null，但 createContest 是原样透传
        // （ContestCreate.startTime 无规范化），所以库里确实可能存着 ""。
        // 拿 "" 去 formatTimeForDj 会生成一个非法的 start_time 发给 DOMjudge，
        // 报出来的是 DJ 侧的 400，跟「用户根本没配时间」完全是两回事。
        boolean contestTimeReady = isSet(contest.getStartTime()) && isSet(contest.getDuration());
        boolean warmupTimeReady = isSet(contest.getWarmupStartTime()) && isSet(contest.getWarmupDuration());

        // 时间没配全的分支**必须在这里就把缺什么说清楚**。原先是两个 if 静默跳过：
        // 比赛没配时间时两个 if 都不进、不写库，直接返回 200 + errors:[]，
        // 调用方完全看不出同步根本没发生（oj_contest_id 仍是 NULL，
        // DOMjudge 上什么都没有），而 create-oj-contests 的全部价值就是这一步。
        // 抛 400 不行 —— syncContestToOj 也被 createContest 内部调用
        // （建赛时给 oj_config_id 但还没定时间是正常用法），抛异常会打断建赛；
        // errors 才是本方法既有的、下游已经在读的失败通道。
        String missingContestTime = describeMissingTimeFields("正赛", contest.getStartTime(), contest.getDuration(),
                "start_time", "duration", true);
        if (missingContestTime != null) {
            errors.add(missingContestTime);
        }
        String missingWarmupTime = describeMissingTimeFields("热身赛",
                contest.getWarmupStartTime(), contest.getWarmupDuration(),
                "warmup_start_time", "warmup_duration", false);
        if (missingWarmupTime != null) {
            errors.add(missingWarmupTime);
        }

        if (contestTimeReady) {
            Map<String, Object> contestData = domjudgeContestService.buildContestJson(contest, "contest");
            Map<String, Object> result = domjudgeContestService.createOrUpdateDomjudgeContest(ojConfig, contestData);
            if (Boolean.TRUE.equals(result.get("ok"))) {
                contest.setOjContestId(String.valueOf(result.get("contest_id")));
                results.put("contest", result.get("contest_id"));
                String settingsError = applyContestWebSettings(ojConfig, String.valueOf(result.get("contest_id")), null);
                if (settingsError != null) errors.add(settingsError);
                syncedContest = true;
            } else {
                errors.add("正赛: " + result.get("error"));
            }
        }
        if (warmupTimeReady) {
            Map<String, Object> warmupData = domjudgeContestService.buildContestJson(contest, "warmup");
            Map<String, Object> result = domjudgeContestService.createOrUpdateDomjudgeContest(ojConfig, warmupData);
            if (Boolean.TRUE.equals(result.get("ok"))) {
                contest.setOjWarmupId(String.valueOf(result.get("contest_id")));
                results.put("warmup", result.get("contest_id"));
                String settingsError = applyContestWebSettings(ojConfig, String.valueOf(result.get("contest_id")), null);
                if (settingsError != null) errors.add(settingsError);
                syncedWarmup = true;
            } else {
                errors.add("热身赛: " + result.get("error"));
            }
        }
        // 定向 UPDATE：只写 oj_contest_id / oj_warmup_id 两列。
        // 不能用 contests.save(contest) —— Contest 无 @DynamicUpdate，merge 是全列
        // UPDATE，会把远程 HTTP 期间（最长 30s）的并发修改（改名/改时间/改状态）
        // 用旧快照覆盖回去。定向 UPDATE 无论快照多旧都只碰这两列。
        if (syncedContest || syncedWarmup) {
            transactionTemplate.execute(tx -> {
                contests.updateOjIds(contest.getId(), contest.getOjContestId(),
                        contest.getOjWarmupId(), LocalDateTime.now());
                return null;
            });
        }
        return results;
    }

    /**
     * 字段是否「有值」：null 与空白串都算没值。
     *
     * <p>只查 {@code != null} 是不够的：ContestUpdate 会把 "" 归一成 null，
     * 但 ContestCreate 是原样透传的（无规范化），所以库里真可能存着 ""。
     */
    private boolean isSet(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * 描述「同步时间没配全」这件事，缺哪个字段要一个一个点名。
     *
     * <p>{@code required} 区分「必配」与「选配」：正赛时间必配（不配就同步不出
     * 正赛比赛），热身赛时间选配（很多比赛就没有热身赛）。
     * **选配项两个字段都为空时必须沉默** —— 报了就是噪音：用户什么都没做错，
     * 却在"同步到 DOMjudge"后收到一条"缺 warmup_start_time"的告警，
     * 而他并不需要热身赛。只有选配项**配了一半**（说明用户本来就想同步它）
     * 才提示"没配全"，否则那次同步是坏的、但没人知道。
     *
     * @return 缺字段时的可执行提示（去比赛概览的哪个字段补什么）；
     *         配齐、或选配项整体未启用时返回 null
     */
    private String describeMissingTimeFields(String label, String startTime, String duration,
                                             String startFieldName, String durationFieldName,
                                             boolean required) {
        boolean startMissing = !isSet(startTime);
        boolean durationMissing = !isSet(duration);
        if (!startMissing && !durationMissing) {
            return null;
        }
        if (!required && startMissing && durationMissing) {
            return null;   // 选配项整体没启用 = 不打算同步它，沉默
        }
        String missing;
        if (startMissing && durationMissing) {
            missing = startFieldName + " 与 " + durationFieldName;
        } else if (startMissing) {
            missing = startFieldName;
        } else {
            missing = durationFieldName;
        }
        // 文案要点明：① 缺什么字段（用 API 字段名，前端表单能对上）
        //        ② 这个比赛本来就没被同步（所以 DOMjudge 上什么都没有）
        //        ③ 去哪配。
        return label + ": 未同步到 OJ —— 缺少比赛时间配置（缺 " + missing
                + "）。请在比赛概览的时间配置中补齐后重新点击「同步到 DOMjudge」。";
    }

    /** 创建比赛后通过 Web 界面设置 — 对应 _apply_contest_web_settings */
    private String applyContestWebSettings(OjConfig ojConfig, String contestExtId, List<String> groupIds) {
        try {
            Object data = domjudge.getJson(ojConfig.getBaseUrl(), ojConfig.getUsername(), ojConfig.getPassword(),
                    "/api/v4/contests/" + contestExtId, 10);
            String cid = null;
            if (data instanceof Map<?, ?> m && m.get("cid") != null) {
                cid = String.valueOf(m.get("cid"));
            }
            if (cid == null) return "OJ 比赛已同步，但无法确认内部 ID，Web 设置未完成，请重试同步";
            var wc = webClientFactory.get(ojConfig.getId(), ojConfig.getBaseUrl(), ojConfig.getUsername(), ojConfig.getPassword());
            Map<String, Object> settings = new LinkedHashMap<>();
            settings.put("openToAllTeams", false);
            settings.put("medalsEnabled", false);
            if (groupIds != null) {
                settings.put("teamCategoryIds", groupIds);
            }
            Map<String, Object> updated = wc.updateContestSettings(Integer.parseInt(cid), settings);
            if (updated == null || !Boolean.TRUE.equals(updated.get("ok"))) return "OJ 比赛已同步，但参赛范围设置失败，请重试同步";
            return null;
        } catch (Exception e) {
            // Web 设置失败不影响比赛创建/同步（比赛已在 DJ 侧建好），
            // 但必须留痕：openToAllTeams / medals 没关掉是真实的安全与业务问题。
            log.warn("[Contests] 同步后设置 DOMjudge Web 选项失败 contestExtId={} cause={}",
                    contestExtId, e.getMessage(), e);
            return "OJ 比赛已同步，但 Web 设置未完成，请检查连接后重试";
        }
    }

    // ==================== Export ====================

    @GetMapping("/{contestId}/export-check")
    public Map<String, Object> checkExportReadiness(@PathVariable Long contestId) {
        Contest contest = requireContest(contestId);
        RegistrationForm form = forms.findById(contest.getFormId()).orElse(null);
        Map<String, Object> sourceGroups = form == null ? new LinkedHashMap<>() : form.getSourceGroups();
        long totalRegistrations = registrations.countByFormId(contest.getFormId());
        List<SeatAssignment> assignments = seatAssignments.findByContestId(contestId);
        long assignedCount = assignments.stream().filter(a -> a.getRegistrationId() != null).count();
        long unassignedCount = totalRegistrations - assignedCount;

        List<String> warnings = new ArrayList<>();
        Map<String, Integer> groupUnassigned = new LinkedHashMap<>();
        if (unassignedCount > 0) {
            Set<Long> assignedRegIds = new HashSet<>();
            for (SeatAssignment a : assignments) {
                if (a.getRegistrationId() != null) {
                    assignedRegIds.add(a.getRegistrationId());
                }
            }
            List<Registration> unassignedRegs = registrations.findByFormIdOrderByIdAsc(contest.getFormId());
            for (Registration reg : unassignedRegs) {
                if (assignedRegIds.contains(reg.getId())) continue;
                String group = sourceGroups == null || sourceGroups.isEmpty()
                        ? "__default__"
                        : String.valueOf(sourceGroups.getOrDefault(reg.getSource(), "__default__"));
                groupUnassigned.merge(group, 1, Integer::sum);
            }
            for (Map.Entry<String, Integer> e : groupUnassigned.entrySet()) {
                String label = "__default__".equals(e.getKey()) ? "未分组" : e.getKey();
                warnings.add("「" + label + "」有 " + e.getValue() + " 人未分配座位");
            }
        }
        List<Map<String, Object>> roomStats = new ArrayList<>();
        for (ContestRoom cr : contestRooms.findByContestId(contestId)) {
            Room room = rooms.findById(cr.getRoomId()).orElse(null);
            if (room == null) continue;
            List<Seat> roomSeats = seats.findByRoomIdOrderBySortOrder(room.getId());
            Set<Long> seatIds = new HashSet<>();
            long numberedSeats = 0;
            for (Seat s : roomSeats) {
                seatIds.add(s.getId());
                if (s.getSeatNo() != null && s.getSeatNo() > 0 && !s.isDisabled()) {
                    numberedSeats++;
                }
            }
            long peopleInRoom = assignments.stream()
                    .filter(a -> a.getSeatId() != null && seatIds.contains(a.getSeatId())).count();
            Map<String, Object> rs = new LinkedHashMap<>();
            rs.put("room_id", room.getId());
            rs.put("room_name", room.getName());
            rs.put("total_seats", numberedSeats);
            rs.put("assigned", peopleInRoom);
            roomStats.add(rs);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total_registrations", totalRegistrations);
        out.put("assigned_count", assignedCount);
        out.put("unassigned_count", unassignedCount);
        out.put("warnings", warnings);
        out.put("room_stats", roomStats);
        return out;
    }

    @PostMapping("/{contestId}/export")
    public void exportPrintTable(@PathVariable Long contestId, @Valid @RequestBody ExportRequest data,
                                 HttpServletResponse response) throws Exception {
        Contest contest = requireContest(contestId);
        byte[] content;
        String mediaType;
        String filename;
        if ("excel".equals(data.getFormat())) {
            content = contestExportService.exportPrintTableExcel(contestId, data.getFields(), data.getRoomIds(), data.getAccountType());
            filename = contest.getName() + "_打印表.xlsx";
            mediaType = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        } else {
            content = contestExportService.exportPrintTablePdf(contestId, data.getFields(), data.getRoomIds(), data.getAccountType());
            filename = contest.getName() + "_打印表.pdf";
            mediaType = "application/pdf";
        }
        String encoded = URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");
        response.setContentType(mediaType);
        response.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + encoded);
        response.getOutputStream().write(content);
    }

    @PutMapping("/{contestId}/export-fields")
    @Transactional
    public Map<String, Object> updateExportFields(@PathVariable Long contestId,
                                                 @Valid @RequestBody ExportFieldsUpdateRequest req) {
        Contest contest = requireContest(contestId);
        // 走 DTO 的写入侧校验（双保险：Bean Validation 只在 MVC 层生效）
        contest.setExportFields(req.toEntityFields());
        contest.setUpdatedAt(LocalDateTime.now());
        contests.save(contest);
        return Map.of("ok", true);
    }

    // ==================== Scoreboard ====================

    @GetMapping("/{contestId}/scoreboard")
    public Map<String, Object> getScoreboard(@PathVariable Long contestId,
                                             @RequestParam(defaultValue = "false") boolean refresh) {
        Contest contest = requireContest(contestId);
        if ("archived".equals(contest.getStatus())) {
            return loadArchivedScoreboard(contest, null);
        }
        try {
            Map<String, Object> data = scoreboardService.buildScoreboardData(contestId);
            applyMedalsToScoreboard(contestId, data);
            return data;
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        } catch (ApiException e) {
            // 业务异常（未关联 OJ / OJ 比赛 ID 为空 / 比赛不存在…）必须原样透出。
            // 它本身就是 RuntimeException，会被下面这个 catch (Exception) 吃掉并
            // 统一转成 "OJ 服务不可用" —— 而「没配 OJ 比赛 ID」和「OJ 连不上」
            // 是两件完全不同的事，前者被报成后者会让人白排查网络（实测：颁奖页
            // oj_contest_id 为空却提示 "OJ 服务不可用"，而 OJ 本身完全正常）。
            throw e;
        } catch (Exception e) {
            throw ApiException.badGateway(e, log);
        }
    }

    /** 从不可变归档档案中读取终榜（兼容历史未写入 medal/group 的旧归档） */
    private Map<String, Object> loadArchivedScoreboard(Contest contest, Map<String, Object> medalConfigOverride) {
        return loadArchivedScoreboard(contest, contestArchiveService.read(contest.getId()), medalConfigOverride);
    }

    /** 复用已读取的 archive 对象组装终榜，避免重复读盘与 SHA-256 校验 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> loadArchivedScoreboard(Contest contest,
                                                       Map<String, Object> archive,
                                                       Map<String, Object> medalConfigOverride) {
        Object rawSb = archive.get("scoreboard");
        if (!(rawSb instanceof Map<?, ?> sbMap)) {
            throw ApiException.notFound("该已归档比赛未包含终榜数据");
        }
        Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) sbMap);
        boolean needsRecalc = medalConfigOverride != null || !copy.containsKey("medal_config");
        if (needsRecalc) {
            scoreboardService.attachGroupsAndMedals(contest, copy, medalConfigOverride);
        }
        scoreboardService.enrichSubmissionTracking(copy, archive);
        copy.put("archived", true);
        return copy;
    }

    /**
     * 按比赛生命周期智能读取最新榜单（含降级兜底、抓取时间与自动更新状态）。
     *
     * <ul>
     *   <li>archiving / archived：仅读取不可变归档终榜，绝不请求 OJ</li>
     *   <li>finished 且 !refresh 且本地已有最新榜单存储：秒读本地存储</li>
     *   <li>其余情况：实时向 OJ 拉取并原子落盘；OJ 不可达时自动降级读取本地存储或既有缓存</li>
     * </ul>
     */
    @GetMapping("/{contestId}/scoreboard/latest")
    public Map<String, Object> getLatestScoreboard(@PathVariable Long contestId,
                                                   @RequestParam(defaultValue = "false") boolean refresh) {
        Contest contest = requireContest(contestId);
        String status = contest.getStatus();
        boolean delegated = scoreboardAutoRefreshScheduler.isDelegatedToLiveTracker(contestId);

        // 1. archiving / archived：绝不联系 OJ，直接读归档终榜
        if ("archiving".equals(status) || "archived".equals(status)) {
            try {
                Map<String, Object> archive = contestArchiveService.read(contestId);
                Map<String, Object> archivedSb = loadArchivedScoreboard(contest, archive, null);
                String savedAt = archive.get("saved_at") == null ? null : String.valueOf(archive.get("saved_at"));
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("scoreboard", archivedSb);
                out.put("source", "archived");
                out.put("from_cache", true);
                out.put("archived", true);
                out.put("stale_fallback", false);
                out.put("fetched_at", savedAt);
                out.put("has_pending", false);
                out.put("warning", null);
                out.put("auto_refresh", contestScoreboardStoreService.getAutoRefreshStatus(contest, false));
                return out;
            } catch (ApiException e) {
                if ("archiving".equals(status)) {
                    Optional<ContestScoreboardStoreService.StoredScoreboard> localDuringArchive =
                            contestScoreboardStoreService.loadLatest(contestId);
                    if (localDuringArchive.isPresent()) {
                        var stored = localDuringArchive.get();
                        Map<String, Object> sb = new LinkedHashMap<>(stored.scoreboard());
                        scoreboardService.enrichSubmissionTracking(sb, null);
                        Map<String, Object> meta = stored.meta();
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("scoreboard", sb);
                        out.put("source", meta.get("source"));
                        out.put("from_cache", true);
                        out.put("archived", true);
                        out.put("stale_fallback", false);
                        out.put("fetched_at", meta.get("fetched_at"));
                        out.put("has_pending", Boolean.TRUE.equals(meta.get("has_pending")));
                        out.put("warning", null);
                        out.put("auto_refresh", contestScoreboardStoreService.getAutoRefreshStatus(contest, false));
                        return out;
                    }
                }
                throw e;
            }
        }

        // 2. finished 且 !refresh 且本地已有最新榜单存储：秒读本地（若奖项规则已变化则纯离线重算奖牌）
        if ("finished".equals(status) && !refresh) {
            Optional<ContestScoreboardStoreService.StoredScoreboard> storedOpt =
                    contestScoreboardStoreService.loadLatest(contestId);
            if (storedOpt.isPresent()) {
                var stored = storedOpt.get();
                Map<String, Object> sb = new LinkedHashMap<>(stored.scoreboard());
                scoreboardService.attachGroupsAndMedals(contest, sb, null);
                scoreboardService.enrichSubmissionTracking(sb, null);
                Map<String, Object> meta = stored.meta();
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("scoreboard", sb);
                out.put("source", meta.get("source"));
                out.put("from_cache", true);
                out.put("archived", false);
                out.put("stale_fallback", false);
                out.put("fetched_at", meta.get("fetched_at"));
                out.put("has_pending", Boolean.TRUE.equals(meta.get("has_pending")));
                out.put("warning", null);
                out.put("auto_refresh", contestScoreboardStoreService.getAutoRefreshStatus(contest, delegated));
                return out;
            }
        }

        // 3. running / preparing，或 refresh=true，或本地无存储：校验 OJ 关联后尝试实时拉取
        if (!ContestScoreboardStoreService.hasOjBinding(contest)) {
            throw ApiException.badRequest("比赛未关联 OJ，暂无榜单数据");
        }

        try {
            Map<String, Object> sb = scoreboardService.buildScoreboardDataWithSubmissionTracking(contestId);
            Set<String> submittedTeamIds = ScoreboardService.extractSubmittedTeamIds(sb);
            String src = refresh ? "manual_refresh" : "oj_live";
            Map<String, Object> meta = contestScoreboardStoreService.saveLatest(contestId, sb, src, submittedTeamIds);
            contestScoreboardStoreService.evaluateAndAutoStopIfTerminal(contest, sb);
            writeThroughRollcallFromScoreboard(contest);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("scoreboard", sb);
            out.put("source", meta.get("source"));
            out.put("from_cache", false);
            out.put("archived", false);
            out.put("stale_fallback", false);
            out.put("fetched_at", meta.get("fetched_at"));
            out.put("has_pending", Boolean.TRUE.equals(meta.get("has_pending")));
            out.put("warning", null);
            out.put("auto_refresh", contestScoreboardStoreService.getAutoRefreshStatus(contest, delegated));
            return out;
        } catch (Exception e) {
            contestScoreboardStoreService.recordAttemptFailure(contestId, e.getMessage());

            // 降级 1：本地最新榜单存储
            Optional<ContestScoreboardStoreService.StoredScoreboard> fallbackLatest =
                    contestScoreboardStoreService.loadLatest(contestId);
            if (fallbackLatest.isPresent()) {
                var stored = fallbackLatest.get();
                Map<String, Object> sb = new LinkedHashMap<>(stored.scoreboard());
                scoreboardService.attachGroupsAndMedals(contest, sb, null);
                scoreboardService.enrichSubmissionTracking(sb, null);
                Map<String, Object> meta = stored.meta();
                String fetchedAt = meta.get("fetched_at") == null ? "未知时间" : String.valueOf(meta.get("fetched_at"));
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("scoreboard", sb);
                out.put("source", meta.get("source"));
                out.put("from_cache", true);
                out.put("archived", false);
                out.put("stale_fallback", true);
                out.put("fetched_at", meta.get("fetched_at"));
                out.put("has_pending", Boolean.TRUE.equals(meta.get("has_pending")));
                out.put("warning", "无法连接 OJ，当前显示本地缓存榜单（抓取于 " + fetchedAt + "）");
                out.put("auto_refresh", contestScoreboardStoreService.getAutoRefreshStatus(contest, delegated));
                return out;
            }

            // 降级 2：Resolver 缓存（last_good / draft）
            Map<String, Object> cacheStatus = scoreboardCacheService.loadCacheStatus(contestId);
            if (cacheStatus.get("scoreboard") instanceof Map<?, ?> cachedSbRaw) {
                @SuppressWarnings("unchecked")
                Map<String, Object> cachedSb = new LinkedHashMap<>((Map<String, Object>) cachedSbRaw);
                scoreboardService.attachGroupsAndMedals(contest, cachedSb, null);
                scoreboardService.enrichSubmissionTracking(cachedSb, null);
                String curDef = String.valueOf(cacheStatus.get("current_default"));
                String fetchedAt = null;
                if (cacheStatus.get(curDef) instanceof Map<?, ?> cm && cm.get("created_at") != null) {
                    fetchedAt = String.valueOf(cm.get("created_at"));
                }
                String displayTime = (fetchedAt == null || fetchedAt.isBlank()) ? "未知时间" : fetchedAt;
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("scoreboard", cachedSb);
                out.put("source", "resolver_" + curDef);
                out.put("from_cache", true);
                out.put("archived", false);
                out.put("stale_fallback", true);
                out.put("fetched_at", fetchedAt);
                out.put("has_pending", ContestScoreboardStoreService.computeHasPending(cachedSb));
                out.put("warning", "无法连接 OJ，当前显示本地缓存榜单（抓取于 " + displayTime + "）");
                out.put("auto_refresh", contestScoreboardStoreService.getAutoRefreshStatus(contest, delegated));
                return out;
            }

            if (e instanceof IllegalArgumentException iae) {
                throw ApiException.badRequest(iae.getMessage());
            }
            if (e instanceof ApiException ae) {
                throw ae;
            }
            throw ApiException.badGateway(e, log);
        }
    }

    @GetMapping("/{contestId}/scoreboard/auto-refresh")
    public Map<String, Object> getScoreboardAutoRefresh(@PathVariable Long contestId) {
        Contest contest = requireContest(contestId);
        boolean delegated = scoreboardAutoRefreshScheduler.isDelegatedToLiveTracker(contestId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("auto_refresh", contestScoreboardStoreService.getAutoRefreshStatus(contest, delegated));
        out.put("latest_store", contestScoreboardStoreService.getLatestSummary(contestId));
        return out;
    }

    @PutMapping("/{contestId}/scoreboard/auto-refresh")
    public Map<String, Object> updateScoreboardAutoRefresh(@PathVariable Long contestId,
                                                           @RequestBody(required = false) Map<String, Object> body) {
        Contest contest = requireContest(contestId);
        Boolean enabled = null;
        Integer intervalSec = null;
        if (body != null) {
            if (body.get("enabled") instanceof Boolean b) {
                enabled = b;
            } else if (body.get("enabled") != null) {
                enabled = Boolean.parseBoolean(String.valueOf(body.get("enabled")));
            }
            if (body.get("interval_sec") instanceof Number n) {
                intervalSec = n.intValue();
            } else if (body.get("interval_sec") != null && !String.valueOf(body.get("interval_sec")).isBlank()) {
                try {
                    intervalSec = Integer.parseInt(String.valueOf(body.get("interval_sec")).trim());
                } catch (NumberFormatException e) {
                    throw ApiException.badRequest("interval_sec 必须是整数");
                }
            }
        }
        contestScoreboardStoreService.updateAutoRefreshConfig(contest, enabled, intervalSec);
        boolean delegated = scoreboardAutoRefreshScheduler.isDelegatedToLiveTracker(contestId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("auto_refresh", contestScoreboardStoreService.getAutoRefreshStatus(contest, delegated));
        return out;
    }

    /** 对 scoreboard 数据应用奖牌计算 — 对应 _apply_medals_to_scoreboard */
    private void applyMedalsToScoreboard(Long contestId, Map<String, Object> data) {
        applyMedalsToScoreboard(contestId, data, null);
    }

    private void applyMedalsToScoreboard(Long contestId, Map<String, Object> data, Map<String, Object> medalOverride) {
        Contest contest = requireContest(contestId);
        scoreboardService.attachGroupsAndMedals(contest, data, medalOverride);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> castRows(Object o) {
        return (List<Map<String, Object>>) o;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> castMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    @PostMapping("/{contestId}/scoreboard/fetch")
    public Map<String, Object> fetchRealScoreboard(
            @PathVariable Long contestId,
            @RequestParam(name = "allow_pending", defaultValue = "false") boolean allowPending) {
        Contest contest = requireContest(contestId);
        try {
            OjScoreboardBase.RawScoreboardData raw = scoreboardService.fetchScoreboardFromOj(contestId, false);
            Map<String, Object> payload = scoreboardService.buildScoreboardDataWithSubmissionTracking(contestId, false, raw);
            Map<String, Object> rendered = eventFeedService.renderEventFeed(contestId, raw, allowPending);
            @SuppressWarnings("unchecked")
            List<String> warnings = rendered.get("warnings") instanceof List<?> l
                    ? (List<String>) l : new ArrayList<>();
            scoreboardCacheService.saveDraft(contestId, payload, String.valueOf(rendered.get("content")), warnings);
            boolean latestSaved = false;
            try {
                Set<String> submittedTeamIds = ScoreboardService.extractSubmittedTeamIds(payload);
                contestScoreboardStoreService.saveLatest(contestId, payload, "scoreboard_fetch", submittedTeamIds);
                contestScoreboardStoreService.evaluateAndAutoStopIfTerminal(contest, payload);
                latestSaved = true;
            } catch (Exception storeEx) {
                log.warn("[Contests] 同步更新比赛最新榜单存储失败 contestId={} cause={}", contestId, storeEx.getMessage());
            }
            if (latestSaved) {
                writeThroughRollcallFromScoreboard(contest);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("source", "draft");
            out.put("scoreboard", payload);
            out.put("warnings", warnings);
            // A 修复：回传冻结期诊断信息。
            // freeze_enabled=false 且 hidden_for_resolve_count=0 意味着 Resolver 会报
            // "Resolving 0 pending submissions"（滚榜空转）—— 前端据此提示用户设置 freeze_duration，
            // 而不是让操作者对着不动的榜单猜原因。
            out.put("freeze_enabled", rendered.get("freeze_enabled"));
            out.put("freeze_at_contest_time_sec", rendered.get("freeze_at_contest_time_sec"));
            out.put("hidden_for_resolve_count", rendered.get("hidden_for_resolve_count"));
            return out;
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        } catch (ApiException e) {
            // 同 getScoreboard：业务异常原样透出，不被泛化的 502 掩盖
            throw e;
        } catch (Exception e) {
            throw ApiException.badGateway(e, log);
        }
    }

    @GetMapping("/{contestId}/scoreboard/cache")
    @SuppressWarnings("unchecked")
    public Map<String, Object> getScoreboardCache(@PathVariable Long contestId) {
        Contest contest = requireContest(contestId);
        Map<String, Object> out = new LinkedHashMap<>(scoreboardCacheService.loadCacheStatus(contestId));
        if (!List.of("archiving", "archived").contains(contest.getStatus())
                && out.get("scoreboard") instanceof Map<?, ?> cachedSbRaw) {
            Map<String, Object> cachedSb = new LinkedHashMap<>((Map<String, Object>) cachedSbRaw);
            scoreboardService.attachGroupsAndMedals(contest, cachedSb, null);
            out.put("scoreboard", cachedSb);
        }
        boolean delegated = scoreboardAutoRefreshScheduler.isDelegatedToLiveTracker(contestId);
        out.put("auto_refresh", contestScoreboardStoreService.getAutoRefreshStatus(contest, delegated));
        out.put("latest_store", contestScoreboardStoreService.getLatestSummary(contestId));
        return out;
    }

    @PostMapping("/{contestId}/scoreboard/restore-last-good")
    @SuppressWarnings("unchecked")
    public Map<String, Object> restoreLastGood(@PathVariable Long contestId) {
        Contest contest = requireContest(contestId);
        try {
            Map<String, Object> restored = new LinkedHashMap<>(scoreboardCacheService.restoreLastGoodScoreboard(contestId));
            if (!List.of("archiving", "archived").contains(contest.getStatus())
                    && restored.get("scoreboard") instanceof Map<?, ?> restoredSbRaw) {
                Map<String, Object> sb = new LinkedHashMap<>((Map<String, Object>) restoredSbRaw);
                scoreboardService.attachGroupsAndMedals(contest, sb, null);
                restored.put("scoreboard", sb);
            }
            return restored;
        } catch (Exception e) {
            throw ApiException.notFound("无可用的上次成功数据");
        }
    }

    @GetMapping("/{contestId}/scoreboard/resolver-data")
    public Map<String, Object> getResolverData(@PathVariable Long contestId) {
        requireContest(contestId);
        try {
            return scoreboardService.buildResolverData(contestId);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        } catch (ApiException e) {
            // 同 getScoreboard：业务异常原样透出
            throw e;
        } catch (Exception e) {
            throw ApiException.badGateway(e, log);
        }
    }

    @PostMapping("/{contestId}/scoreboard/export")
    public void exportScoreboard(@PathVariable Long contestId, @RequestBody(required = false) ScoreboardExportRequest data,
                                 HttpServletResponse response) throws Exception {
        Contest contest = requireContest(contestId);
        Map<String, Object> medalOverride = (data != null && data.getMedalConfig() != null)
                ? medalToMap(data.getMedalConfig()) : null;
        if (medalOverride != null) {
            com.contesthelper.service.MedalPolicy.validate(medalOverride);
        }
        Map<String, Object> scoreboardData;
        if ("archived".equals(contest.getStatus())) {
            scoreboardData = loadArchivedScoreboard(contest, medalOverride);
        } else {
            try {
                scoreboardData = scoreboardService.buildScoreboardData(contestId);
                applyMedalsToScoreboard(contestId, scoreboardData, medalOverride);
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest(e.getMessage());
            } catch (ApiException e) {
                throw e;
            } catch (Exception e) {
                throw ApiException.badGateway(e, log);
            }
        }
        List<Map<String, Object>> rowsWithMedals = castRows(scoreboardData.get("rows"));
        byte[] content = scoreboardService.exportScoreboardExcel(rowsWithMedals,
                castListOfMaps(scoreboardData.get("problems")), contest.getName());
        String filename = contest.getName() + "_榜单.xlsx";
        String encoded = URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");
        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        response.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + encoded);
        response.getOutputStream().write(content);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> castListOfMaps(Object o) {
        return o instanceof List<?> l ? (List<Map<String, Object>>) l : new ArrayList<>();
    }

    private Map<String, Object> medalToMap(MedalConfigRequest c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", c.getMode());
        m.put("gold", c.getGold());
        m.put("silver", c.getSilver());
        m.put("bronze", c.getBronze());
        if (c.getGroups() instanceof Map<?, ?> grpMap) {
            if (!grpMap.isEmpty()) {
                m.put("groups", c.getGroups());
            }
        } else if (c.getGroups() != null) {
            m.put("groups", c.getGroups());
        }
        return m;
    }

    @PutMapping("/{contestId}/medal-config")
    public Map<String, Object> updateMedalConfig(@PathVariable Long contestId, @Valid @RequestBody MedalConfigRequest config) {
        Contest contest = requireContest(contestId);
        Map<String, Object> normalized = medalToMap(config);
        com.contesthelper.service.MedalPolicy.validate(normalized);
        if (List.of("archiving", "archived").contains(contest.getStatus())) throw ApiException.conflict("归档期间奖项配置只读");
        contest.setMedalConfig(normalized);
        contest.setUpdatedAt(LocalDateTime.now());
        // saveAndFlush 在独立仓储事务内立即提交 DB，提交后再在事务外做本地文件刷新，杜绝 DB 锁与文件内存锁 AB-BA 反转
        Contest saved = contests.saveAndFlush(contest);
        // 联动纯离线原地刷新本地最新榜单（不改写 meta.json 中的 fetched_at / last_attempt_*）与非覆盖滚榜快照
        try {
            contestScoreboardStoreService.rewriteLatestScoreboardInPlace(
                    contestId, sb -> scoreboardService.attachGroupsAndMedals(saved, sb, null));
        } catch (Exception e) {
            log.warn("比赛 {} 更新奖项配置后刷新本地最新榜单失败（已忽略）: {}", contestId, e.getMessage());
        }
        try {
            if (platformRollcallService != null) {
                platformRollcallService.refreshDefaultRollcallAfterConfigChange(saved);
            }
        } catch (Exception e) {
            log.warn("比赛 {} 更新奖项配置后刷新非覆盖滚榜快照失败（已忽略）: {}", contestId, e.getMessage());
        }
        return Map.of("ok", true, "medal_config", saved.getMedalConfig());
    }

    @GetMapping("/{contestId}/scoreboard/xcpcio")
    public Map<String, Object> getXcpcioData(@PathVariable Long contestId) {
        requireContest(contestId);
        return scoreboardService.buildXcpcioData(contestId);
    }

    // ==================== Mock 数据生成 ====================

    @PostMapping("/{contestId}/mock-generate")
    // Round 11 / R11-A-009：去掉 @Transactional。
    // mockGenerate 内含 fetchScoreboard（远程 HTTP）+ writeEventFeed（DB 写），
    // 长事务会一直占 Hikari 连接（Round 4 B5）。DB 写入用 transactionTemplate。
    public Map<String, Object> mockGenerate(@PathVariable Long contestId) {
        Contest contest = requireContest(contestId);
        if (contest.getOjConfigId() == null) {
            throw ApiException.badRequest("比赛未关联 OJ 实例");
        }
        if (contest.getOjContestId() == null) {
            throw ApiException.badRequest("比赛未关联 OJ 比赛 ID");
        }
        OjConfig ojConfig = ojConfigs.findById(contest.getOjConfigId())
                .orElseThrow(() -> ApiException.badRequest("OJ 配置不存在"));

        OjScoreboardBase.OjScoreboardAdapter adapter = ojScoreboardFactory.getScoreboardAdapter(ojConfig.getOjType());
        OjScoreboardBase.RawScoreboardData raw;
        try {
            raw = adapter.fetchScoreboard(ojConfig.getBaseUrl(), ojConfig.getUsername(), ojConfig.getPassword(),
                    contest.getOjContestId(), false);
        } catch (Exception e) {
            throw ApiException.badGateway(e, log);
        }
        if (raw.teams().isEmpty()) {
            throw ApiException.badRequest("比赛无队伍数据");
        }
        if (raw.problems().isEmpty()) {
            throw ApiException.badRequest("比赛无题目数据");
        }

        ScoreboardService.TeamGroupMapping tgm = scoreboardService.buildTeamGroupMapping(contest,
                new ArrayList<>(raw.teams().keySet()));
        List<String> groupNames = tgm.groupNames();
        Map<String, String> teamGroupMap = tgm.teamGroupMap();

        int durationMinutes = parseDurationToMinutes(contest.getDuration());
        int freezeMinutes = parseDurationToMinutes(contest.getFreezeDuration());

        List<Map<String, Object>> mockTeams = new ArrayList<>();
        for (String tid : raw.teams().keySet()) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("id", tid);
            t.put("group", teamGroupMap.get(tid));
            mockTeams.add(t);
        }
        List<Map<String, Object>> mockProblems = new ArrayList<>();
        for (OjScoreboardBase.ScoreboardProblem p : raw.problems()) {
            mockProblems.add(Map.of("id", p.label(), "label", p.label()));
        }
        List<Map<String, Object>> submissions = mockContestService.generateMockSubmissions(
                mockTeams, mockProblems, durationMinutes, freezeMinutes, null);

        int penaltyTime = contest.getPenaltyTime() == null ? 20 : contest.getPenaltyTime();

        // ---- _build_mock_scoreboard 逻辑 ----
        List<Map<String, Object>> problemList = new ArrayList<>();
        for (OjScoreboardBase.ScoreboardProblem p : raw.problems()) {
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("id", p.label());
            pm.put("label", p.label());
            pm.put("name", p.name());
            problemList.add(pm);
        }
        List<String> problemIds = raw.problems().stream().map(OjScoreboardBase.ScoreboardProblem::label).toList();

        List<Map<String, Object>> teamResults = new ArrayList<>();
        for (Map.Entry<String, OjScoreboardBase.ScoreboardTeam> entry : raw.teams().entrySet()) {
            String tid = entry.getKey();
            OjScoreboardBase.ScoreboardTeam team = entry.getValue();
            List<Map<String, Object>> teamProblems = new ArrayList<>();
            int numSolved = 0;
            int totalTime = 0;
            for (String pid : problemIds) {
                List<Map<String, Object>> teamProbSubs = submissions.stream()
                        .filter(s -> tid.equals(s.get("team_id")) && pid.equals(s.get("problem_id")))
                        .sorted(Comparator.comparingDouble(
                                s -> contestTimeToSeconds(String.valueOf(s.get("contest_time")))))
                        .toList();
                boolean solved = false;
                int timeMin = 0;
                int numJudged = 0;
                int waBeforeAc = 0;
                for (Map<String, Object> sub : teamProbSubs) {
                    if ("AC".equals(sub.get("judgement_type_id"))) {
                        solved = true;
                        numJudged = waBeforeAc + 1;
                        timeMin = (int) (contestTimeToSeconds(String.valueOf(sub.get("contest_time"))) / 60);
                        break;
                    } else {
                        waBeforeAc++;
                    }
                }
                Map<String, Object> pp = new LinkedHashMap<>();
                if (solved) {
                    numSolved++;
                    totalTime += timeMin + penaltyTime * waBeforeAc;
                    pp.put("problem_id", pid);
                    pp.put("num_judged", numJudged);
                    pp.put("num_pending", 0);
                    pp.put("solved", true);
                    pp.put("time", timeMin);
                    pp.put("first_to_solve", false);
                } else {
                    numJudged = waBeforeAc;
                    pp.put("problem_id", pid);
                    pp.put("num_judged", numJudged);
                    pp.put("num_pending", 0);
                    pp.put("solved", false);
                    pp.put("time", 0);
                    pp.put("first_to_solve", false);
                }
                teamProblems.add(pp);
            }
            Map<String, Object> tr = new LinkedHashMap<>();
            tr.put("team_id", tid);
            String teamName = team.name() != null && !team.name().isBlank() ? team.name()
                    : (team.displayName() != null && !team.displayName().isBlank() ? team.displayName() : tid);
            tr.put("team_name", teamName);
            tr.put("organization", team.organization() == null ? "" : team.organization());
            tr.put("num_solved", numSolved);
            tr.put("total_time", totalTime);
            tr.put("problems", teamProblems);
            tr.put("group", teamGroupMap.get(tid));
            tr.put("registration_data", new LinkedHashMap<>());
            teamResults.add(tr);
        }
        // first_to_solve 标记
        for (String pid : problemIds) {
            Integer earliestTime = null;
            String earliestTeam = null;
            for (Map<String, Object> tr : teamResults) {
                for (Object ppObj : (List<?>) tr.get("problems")) {
                    Map<String, Object> pp = castMap2(ppObj);
                    if (pid.equals(pp.get("problem_id")) && Boolean.TRUE.equals(pp.get("solved"))) {
                        int t = ((Number) pp.get("time")).intValue();
                        if (earliestTime == null || t < earliestTime) {
                            earliestTime = t;
                            earliestTeam = String.valueOf(tr.get("team_id"));
                        }
                    }
                }
            }
            if (earliestTeam != null) {
                for (Map<String, Object> tr : teamResults) {
                    if (earliestTeam.equals(tr.get("team_id"))) {
                        for (Object ppObj : (List<?>) tr.get("problems")) {
                            Map<String, Object> pp = castMap2(ppObj);
                            if (pid.equals(pp.get("problem_id"))) {
                                pp.put("first_to_solve", true);
                            }
                        }
                    }
                }
            }
        }
        // 排序：num_solved DESC, total_time ASC
        teamResults.sort(Comparator.comparingInt((Map<String, Object> r) -> (int) r.get("num_solved")).reversed()
                .thenComparingInt(r -> (int) r.get("total_time")));
        Set<String> starredGroups = scoreboardService.getStarredGroups(contest);
        // rank（打星队不占正式名次，正式队同分同名次）
        int officialCount = 0;
        Integer prevSolved = null;
        Integer prevTime = null;
        int prevRank = 0;
        for (Map<String, Object> row : teamResults) {
            String grp = row.get("group") == null ? "" : String.valueOf(row.get("group")).trim();
            boolean isStarred = !grp.isEmpty() && starredGroups.contains(grp);
            row.put("starred", isStarred);
            if (isStarred) {
                row.put("rank", null);
            } else {
                officialCount++;
                int solved = ((Number) row.get("num_solved")).intValue();
                int time = ((Number) row.get("total_time")).intValue();
                int assignedRank = (prevSolved != null && prevSolved == solved && prevTime != null && prevTime == time)
                        ? prevRank : officialCount;
                row.put("rank", assignedRank);
                prevSolved = solved;
                prevTime = time;
                prevRank = assignedRank;
            }
        }

        // ---- 奖牌计算（统一复用 MedalPolicy 默认分组策略，优先取有队伍的非打星正式组，不覆盖显式全局配置） ----
        boolean hasGroup = !groupNames.isEmpty()
                && teamGroupMap.values().stream().anyMatch(v -> v != null && !v.isBlank());
        List<String> officialGroupNames = com.contesthelper.service.MedalPolicy.extractOfficialGroupsFromRows(teamResults);
        if (officialGroupNames.isEmpty() && hasGroup) {
            officialGroupNames = groupNames.stream()
                    .filter(g -> g != null && !g.isBlank() && !starredGroups.contains(g.trim()))
                    .map(String::trim)
                    .distinct()
                    .toList();
        }
        Map<String, Object> medalConfig = com.contesthelper.service.MedalPolicy.resolveEffectiveConfig(
                contest.getMedalConfig(), officialGroupNames);
        List<Map<String, Object>> rows = scoreboardService.calculateMedals(teamResults, medalConfig);

        // ---- event feed ----
        List<Map<String, Object>> groupsForFeed = null;
        Map<String, String> teamGroupsForFeed = null;
        if (!groupNames.isEmpty()) {
            groupsForFeed = new ArrayList<>();
            Map<String, String> nameToGid = new LinkedHashMap<>();
            for (int i = 0; i < groupNames.size(); i++) {
                String g = groupNames.get(i);
                String gid = "group-g" + (i + 1);
                nameToGid.put(g, gid);
                Map<String, Object> gf = new LinkedHashMap<>();
                gf.put("id", gid);
                gf.put("name", g);
                if (starredGroups.contains(g)) {
                    gf.put("starred", true);
                }
                groupsForFeed.add(gf);
            }
            if (hasGroup) {
                teamGroupsForFeed = new LinkedHashMap<>();
                for (Map.Entry<String, String> e : teamGroupMap.entrySet()) {
                    if (e.getValue() != null && !e.getValue().isBlank() && nameToGid.containsKey(e.getValue())) {
                        teamGroupsForFeed.put(e.getKey(), nameToGid.get(e.getValue()));
                    }
                }
            }
        }
        List<Map<String, Object>> awards = scoreboardService.buildGroupedAwards(rows,
                groupNames.isEmpty() ? null : groupNames);

        List<OjScoreboardBase.SubmissionRun> mockSubmissionRuns = new ArrayList<>();
        for (Map<String, Object> s : submissions) {
            boolean correct = "AC".equals(s.get("judgement_type_id"));
            mockSubmissionRuns.add(new OjScoreboardBase.SubmissionRun(
                    String.valueOf(s.get("team_id")),
                    String.valueOf(s.get("problem_id")),
                    String.valueOf(s.get("contest_time")),
                    correct ? "correct" : "incorrect",
                    String.valueOf(s.get("submission_id")),
                    String.valueOf(s.get("judgement_type_id")),
                    "j-" + s.get("submission_id")));
        }
        try {
            eventFeedService.writeEventFeed(contestId, false, groupsForFeed, teamGroupsForFeed,
                    awards, mockSubmissionRuns, null);
        } catch (Exception ignored) {
            // event feed 生成失败不阻塞返回 mock scoreboard
        }

        Map<String, Object> scoreboardResult = new LinkedHashMap<>();
        scoreboardResult.put("rows", rows);
        scoreboardResult.put("problems", problemList);
        scoreboardResult.put("contest_time", contest.getDuration() == null ? "5:00:00" : contest.getDuration());
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("started", contest.getStartTime());
        state.put("frozen", null);
        state.put("ended", null);
        state.put("finalized", null);
        scoreboardResult.put("state", state);
        scoreboardResult.put("medal_config", medalConfig);
        scoreboardResult.put("mock", true);

        // Round 12.5 修复：mock-generate 与 fetchRealScoreboard (ContestsController:1085) 行为对齐，
        // 把 mock scoreboard + event feed 写到 draft 缓存，否则后续 /scoreboard/cache 读到空。
        // 关键：fetchRealScoreboard 用 renderEventFeed（拿 content 字符串） + saveDraft；
        // 原 mockGenerate 用 writeEventFeed（直接写文件） —— 不返回 content，无法 saveDraft。
        // 改用 renderEventFeed 拿到 content；文件由 saveDraft 一并写入。
        try {
            EventFeedService.RenderResult rendered = eventFeedService.renderEventFeed(
                    contestId, false, groupsForFeed, teamGroupsForFeed,
                    awards, mockSubmissionRuns, null);
            scoreboardCacheService.saveDraft(contestId, scoreboardResult, rendered.content());
        } catch (Exception ignored) {
            // draft 缓存失败不阻塞返回 mock scoreboard
        }

        return scoreboardResult;
    }

    // ==================== ICPC Resolver ====================

    @PostMapping("/{contestId}/resolver/start")
    public Map<String, Object> startContestResolver(@PathVariable Long contestId,
                                                    @RequestBody(required = false) ResolverStartRequest data) {
        ResolverStartRequest req = data == null ? new ResolverStartRequest() : data;
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("speed", req.getSpeed());
        options.put("display", req.getDisplay());
        options.put("test", req.getTest());
        options.put("single_step", req.getSingleStep());
        options.put("light", req.getLight());
        options.put("info", req.getInfo());
        String source = req.getSource() != null ? req.getSource() : (Boolean.TRUE.equals(req.getSkipFeed()) ? "mock" : "live");
        Map<String, Object> result = resolverService.startResolverForContest(contestId, options,
                Boolean.TRUE.equals(req.getSkipFeed()), source);
        if (!Boolean.TRUE.equals(result.get("ok"))) {
            throw new ApiException(500, String.valueOf(result.get("error")));
        }
        return result;
    }

    @PostMapping("/{contestId}/resolver/stop")
    public Map<String, Object> stopContestResolver(@PathVariable Long contestId) {
        Map<String, Object> result = resolverService.stopResolver();
        if (!Boolean.TRUE.equals(result.get("ok"))) {
            throw new ApiException(500, String.valueOf(result.get("error")));
        }
        return result;
    }

    @GetMapping("/{contestId}/resolver/status")
    public Map<String, Object> getContestResolverStatus(@PathVariable Long contestId) {
        return resolverService.getResolverStatus();
    }

    /**
     * 外部 ICPC Resolver 的环境诊断（2026-10-04）。
     *
     * <p>供滚榜配置页判断「外部 Resolver」入口是否可用、以及为什么不可用。
     * Resolver 是 Java/SWT 桌面程序，在无头服务器/容器里有三个已实测的阻塞点
     * （无 X 显示、google.com 探测无超时、缺 GUI 共享库），本端点把它们显式化，
     * 避免用户点了「启动滚榜」只看到空窗口却在猜原因。
     *
     * <p>注意：这是<b>全局</b>诊断（依赖运行环境而非某场比赛），路径挂在 contest 下
     * 只是为了复用既有路由前缀。
     */
    @GetMapping("/{contestId}/resolver/environment")
    public Map<String, Object> getResolverEnvironment(@PathVariable Long contestId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("installed", resolverService.isInstalled());
        out.put("blockers", resolverService.diagnoseEnvironment());
        out.put("font", resolverService.resolveFont());
        out.put("usable", resolverService.isInstalled()
                && resolverService.diagnoseEnvironment().isEmpty());
        return out;
    }

    // ==================== 辅助方法 ====================

    /** 将 'H:MM:SS' 或 'H:MM' 格式的时长转为分钟数 — 对应 _parse_duration_to_minutes */
    private int parseDurationToMinutes(String duration) {
        if (duration == null || duration.isBlank()) {
            return 300;
        }
        String[] parts = duration.trim().split(":");
        try {
            if (parts.length >= 2) {
                return Integer.parseInt(parts[0]) * 60 + Integer.parseInt(parts[1]);
            }
            return 300;
        } catch (NumberFormatException e) {
            return 300;
        }
    }

    /** 将 H:MM:SS.000 格式转为总秒数 — 对应 _contest_time_to_seconds */
    private double contestTimeToSeconds(String t) {
        String[] parts = t.split(":");
        int h = Integer.parseInt(parts[0]);
        int m = Integer.parseInt(parts[1]);
        String[] secParts = parts[2].split("\\.");
        int s = Integer.parseInt(secParts[0]);
        int ms = secParts.length > 1 ? Integer.parseInt(secParts[1]) : 0;
        return h * 3600 + m * 60 + s + ms / 1000.0;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> castMap2(Object o) {
        return (Map<String, Object>) o;
    }

    /** 移除实体跟踪记录 — 对应 _untrack_entity */
    private void untrack(Long contestId, String entityType, String entityId) {
        List<ContestOjEntity> entities = ojEntities.findByContestIdAndEntityType(contestId, entityType);
        for (ContestOjEntity e : entities) {
            if (entityId.equals(e.getEntityId())) {
                ojEntities.delete(e);
            }
        }
    }

    /** Requeue owned accounts without discarding their remote ownership or deleting resources. */
    public Map<String, Object> fixPushInternal(Long contestId, String accountType) {
        if (!List.of("contest", "warmup", "all").contains(accountType)) throw ApiException.badRequest("无效账号类型");
        return transactionTemplate.execute(tx -> {
            Contest contest = contests.findLockedById(contestId).orElseThrow(() -> ApiException.notFound("比赛不存在"));
            if (!List.of("preparing", "running").contains(contest.getStatus())) throw ApiException.conflict("当前比赛状态不允许修复账号同步");
            if (contest.getOjConfigId() == null || !ojConfigs.existsById(contest.getOjConfigId())) throw ApiException.badRequest("OJ 配置不存在");
            if (pushTaskService.hasRunningPush(contestId)) throw ApiException.conflict("账号正在同步，请完成后再修复");
            int fixed = 0;
            for (String type : "all".equals(accountType) ? List.of("contest", "warmup") : List.of(accountType)) {
                fixed += contestAccounts.markPendingForSync(contestId, type);
            }
            return Map.<String, Object>of("fixed", fixed, "deleted_orphans", 0, "errors", List.of(),
                    "message", "已保留原远端身份并标记待同步；未删除孤儿或共享资源");
        });
    }
}

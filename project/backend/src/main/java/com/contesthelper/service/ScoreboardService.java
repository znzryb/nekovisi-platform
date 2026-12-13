package com.contesthelper.service;

import com.contesthelper.exception.ApiException;
import com.contesthelper.model.Contest;
import com.contesthelper.model.ContestAccount;
import com.contesthelper.model.GroupRoomMapping;
import com.contesthelper.model.OjConfig;
import com.contesthelper.model.Registration;
import com.contesthelper.model.RegistrationForm;
import com.contesthelper.model.Seat;
import com.contesthelper.model.SeatAssignment;
import com.contesthelper.repository.ContestAccountRepository;
import com.contesthelper.repository.ContestRepository;
import com.contesthelper.repository.GroupRoomMappingRepository;
import com.contesthelper.repository.OjConfigRepository;
import com.contesthelper.repository.RegistrationFormRepository;
import com.contesthelper.repository.RegistrationRepository;
import com.contesthelper.repository.SeatAssignmentRepository;
import com.contesthelper.repository.SeatRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.DefaultIndexedColorMap;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.awt.Color;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 比赛榜单服务 — 通过 OJ 适配器拉取 scoreboard，奖牌计算，Excel 导出。
 *
 * OJ 无关的业务逻辑在本类中实现，OJ 特定的 API 调用委托给适配器。
 * 添加新 OJ 支持时无需修改本类。
 * 对应 Python services/contest_scoreboard.py。
 */
@Service
public class ScoreboardService {

    private static final Logger log = LoggerFactory.getLogger(ScoreboardService.class);
    private static final ObjectMapper NDJSON_MAPPER = new ObjectMapper();

    private final ContestRepository contests;
    private final OjConfigRepository ojConfigs;
    private final ContestAccountRepository contestAccounts;
    private final RegistrationRepository registrations;
    private final RegistrationFormRepository registrationForms;
    private final GroupRoomMappingRepository groupRoomMappings;
    private final SeatAssignmentRepository seatAssignments;
    private final SeatRepository seats;
    private final OjScoreboardFactory adapterFactory;

    public ScoreboardService(ContestRepository contests, OjConfigRepository ojConfigs,
                             ContestAccountRepository contestAccounts, RegistrationRepository registrations,
                             RegistrationFormRepository registrationForms, GroupRoomMappingRepository groupRoomMappings,
                             SeatAssignmentRepository seatAssignments, SeatRepository seats,
                             OjScoreboardFactory adapterFactory) {
        this.contests = contests;
        this.ojConfigs = ojConfigs;
        this.contestAccounts = contestAccounts;
        this.registrations = registrations;
        this.registrationForms = registrationForms;
        this.groupRoomMappings = groupRoomMappings;
        this.seatAssignments = seatAssignments;
        this.seats = seats;
        this.adapterFactory = adapterFactory;
    }

    // ==================== OJ 数据拉取（适配器分发） ====================

    /** 获取 OJ 配置 — 对应 _get_oj_config */
    public OjConfig getOjConfig(Contest contest) {
        if (contest.getOjConfigId() == null) {
            throw ApiException.badRequest("比赛未关联 OJ 配置");
        }
        return ojConfigs.findById(contest.getOjConfigId())
                .orElseThrow(() -> ApiException.badRequest("OJ 配置不存在"));
    }

    /**
     * 通过适配器从 OJ 拉取 scoreboard 数据（OJ 无关）— 对应 fetch_scoreboard_from_oj。
     *
     * 根据 oj_config.oj_type 自动选择对应适配器。
     */
    public OjScoreboardBase.RawScoreboardData fetchScoreboardFromOj(Long contestId) {
        return fetchScoreboardFromOj(contestId, false);
    }

    /** 通过适配器从 OJ 拉取 scoreboard 数据（public 参数控制是否调用 public 接口） */
    public OjScoreboardBase.RawScoreboardData fetchScoreboardFromOj(Long contestId, boolean publicBoard) {
        Contest contest = contests.findById(contestId)
                .orElseThrow(() -> ApiException.badRequest("比赛不存在"));
        if (contest.getOjContestId() == null || contest.getOjContestId().isBlank()) {
            throw ApiException.badRequest("比赛未关联 OJ 比赛 ID");
        }

        OjConfig ojConfig = getOjConfig(contest);
        OjScoreboardBase.OjScoreboardAdapter adapter = adapterFactory.getScoreboardAdapter(ojConfig.getOjType());

        return adapter.fetchScoreboard(
                ojConfig.getBaseUrl(),
                ojConfig.getUsername(),
                ojConfig.getPassword(),
                contest.getOjContestId(),
                publicBoard);
    }

    /** 通过适配器从 OJ 拉取提交记录（resolver 需要）— 对应 fetch_submissions_from_oj */
    public List<OjScoreboardBase.SubmissionRun> fetchSubmissionsFromOj(Long contestId) {
        Contest contest = contests.findById(contestId)
                .orElseThrow(() -> ApiException.badRequest("比赛不存在"));
        if (contest.getOjContestId() == null || contest.getOjContestId().isBlank()) {
            throw ApiException.badRequest("比赛未关联 OJ 比赛 ID");
        }

        OjConfig ojConfig = getOjConfig(contest);
        OjScoreboardBase.OjScoreboardAdapter adapter = adapterFactory.getScoreboardAdapter(ojConfig.getOjType());

        return adapter.fetchSubmissions(
                ojConfig.getBaseUrl(),
                ojConfig.getUsername(),
                ojConfig.getPassword(),
                contest.getOjContestId());
    }

    // ==================== 数据组装 ====================

    /** 组装完整榜单数据（默认非 public）— 对应 build_scoreboard_data */
    public Map<String, Object> buildScoreboardData(Long contestId) {
        return buildScoreboardData(contestId, false, null);
    }

    /**
     * 组装完整榜单数据：OJ 排名 + 关联本地报名信息 — 对应 build_scoreboard_data。
     *
     * @param contestId   比赛 ID
     * @param publicBoard 是否调用 public scoreboard 接口
     * @param raw         可选外部传入的 raw scoreboard 数据；传入时跳过对 fetchScoreboardFromOj 的调用，
     *                    用于在 scoreboard + event feed 共用同一份 raw 时避免双拉 OJ。
     * @return {"rows": [...], "problems": [...], "contest_time": "...", "state": {...}}
     */
    public Map<String, Object> buildScoreboardData(Long contestId, boolean publicBoard,
                                                   OjScoreboardBase.RawScoreboardData raw) {
        if (raw == null) {
            raw = fetchScoreboardFromOj(contestId, publicBoard);
        }
        Contest contest = contests.findById(contestId).orElse(null);

        // 建立 username → registration_data 映射
        Map<String, Map<String, Object>> regMap = buildRegistrationDataMap(contest);

        // 问题列表
        List<Map<String, Object>> problemList = new ArrayList<>();
        for (OjScoreboardBase.ScoreboardProblem p : raw.problems()) {
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("id", p.id());
            pm.put("label", p.label());
            pm.put("name", p.name());
            if (p.color() != null && !p.color().isBlank()) {
                pm.put("color", p.color());
            }
            problemList.add(pm);
        }

        // 组装行数据
        List<Map<String, Object>> rows = new ArrayList<>();
        for (OjScoreboardBase.ScoreboardRow row : raw.rows()) {
            String teamId = row.teamId();
            OjScoreboardBase.ScoreboardTeam teamInfo = raw.teams().get(teamId);
            String teamName = teamInfo != null ? teamInfo.name() : "Team " + teamId;
            String orgName = teamInfo != null ? teamInfo.organization() : "";

            // 尝试通过 username 关联报名数据
            // 适配器返回的 team display_name 可能就是 username
            String username = teamInfo != null ? teamInfo.displayName() : "";
            Map<String, Object> regData = regMap.getOrDefault(teamId, Map.of());
            if (regData.isEmpty()) regData = regMap.getOrDefault(username, Map.of());
            if (regData.isEmpty() && teamInfo != null) {
                regData = regMap.getOrDefault(teamInfo.name(), Map.of());
            }

            Map<String, Object> rowMap = new LinkedHashMap<>();
            rowMap.put("rank", row.rank());
            rowMap.put("team_id", teamId);
            rowMap.put("team_name", teamName);
            rowMap.put("organization", orgName);
            rowMap.put("num_solved", row.numSolved());
            rowMap.put("total_time", row.totalTime());
            rowMap.put("problems", problemResultList(row.problems()));
            rowMap.put("registration_data", regData);
            rows.add(rowMap);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rows", rows);
        result.put("problems", problemList);
        result.put("contest_time", raw.contestTime());
        result.put("state", stateToMap(raw.state()));
        return result;
    }

    /**
     * 组装完整榜单数据并附加分组、奖牌与真实提交追踪（has_submitted / submission_count）。
     *
     * <p>会尝试拉取 OJ 全量提交列表（含 AC / WA / pending / 仅 CE），
     * 若提交列表接口不可用则自动降级为按 problems 中 num_judged + num_pending 统计，不中断主流程。
     */
    public Map<String, Object> buildScoreboardDataWithSubmissionTracking(Long contestId) {
        return buildScoreboardDataWithSubmissionTracking(contestId, false, null);
    }

    /** 支持传入已拉取的 RawScoreboardData 重载，避免重复打 OJ。 */
    @SuppressWarnings("unchecked")
    public Map<String, Object> buildScoreboardDataWithSubmissionTracking(Long contestId,
                                                                         boolean publicBoard,
                                                                         OjScoreboardBase.RawScoreboardData raw) {
        Map<String, Object> data = buildScoreboardData(contestId, publicBoard, raw);
        Contest contest = contests.findById(contestId).orElse(null);
        if (contest != null) {
            attachGroupsAndMedals(contest, data, null);
        }

        Map<String, Integer> subCountByTeam = null;
        boolean hasPendingFromRuns = false;
        try {
            List<OjScoreboardBase.SubmissionRun> runs = fetchSubmissionsFromOj(contestId);
            if (runs != null) {
                subCountByTeam = new HashMap<>();
                for (OjScoreboardBase.SubmissionRun run : runs) {
                    if (run == null || run.teamId() == null || run.teamId().isBlank()) {
                        continue;
                    }
                    subCountByTeam.merge(run.teamId(), 1, Integer::sum);
                    if ("pending".equalsIgnoreCase(run.status())
                            || (run.judgementTypeId() == null || run.judgementTypeId().isBlank())) {
                        hasPendingFromRuns = true;
                    }
                }
            }
        } catch (Exception e) {
            log.debug("拉取比赛 {} 提交列表用于有提交队伍统计失败，回退按榜单题目计数判定: {}", contestId, e.getMessage());
        }

        if (data.get("rows") instanceof List<?> rawRows) {
            for (Object rowObj : rawRows) {
                if (!(rowObj instanceof Map<?, ?> rawRow)) {
                    continue;
                }
                Map<String, Object> row = (Map<String, Object>) rawRow;
                int attemptSum = sumProblemsAttemptCount(row);
                int subCount;
                if (subCountByTeam != null) {
                    String tid = strOrEmpty(row.get("team_id"));
                    subCount = Math.max(subCountByTeam.getOrDefault(tid, 0), attemptSum);
                } else {
                    subCount = attemptSum;
                }
                row.put("submission_count", subCount);
                row.put("has_submitted", subCount > 0);
            }
        }
        if (hasPendingFromRuns && !ContestScoreboardStoreService.computeHasPending(data)) {
            data.put("has_pending", true);
        }
        return data;
    }

    /**
     * 将「平台比赛」实时追踪已拉取的 LiveTrackerDataset 直接转换为标准榜单 Map，
     * 供 LiveTrackerService 同步成功后被动回写 ContestScoreboardStoreService（避免重复请求 OJ）。
     */
    public Map<String, Object> buildScoreboardFromLiveTrackerDataset(Contest contest, LiveTrackerDataset ds) {
        return buildScoreboardFromLiveTrackerDataset(contest, ds, null);
    }

    /** 支持透传 DOMjudge 原始 state（started/frozen/ended/thawed/finalized）的重载。 */
    public Map<String, Object> buildScoreboardFromLiveTrackerDataset(Contest contest,
                                                                     LiveTrackerDataset ds,
                                                                     Map<String, Object> ojState) {
        if (ds == null) {
            throw new IllegalArgumentException("LiveTrackerDataset 不能为空");
        }
        int penaltyTime = ds.penaltyTime() > 0
                ? ds.penaltyTime()
                : (contest != null && contest.getPenaltyTime() != null ? contest.getPenaltyTime() : 20);
        Map<String, Map<String, Object>> regMap = buildRegistrationDataMap(contest);

        List<LiveTrackerDataset.ProblemItem> dsProblems = ds.problems() == null ? List.of() : ds.problems();
        List<Map<String, Object>> problemList = new ArrayList<>();
        for (LiveTrackerDataset.ProblemItem p : dsProblems) {
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("id", p.id());
            pm.put("label", p.label());
            pm.put("name", p.name());
            if (p.color() != null && !p.color().isBlank()) {
                pm.put("color", p.color());
            }
            problemList.add(pm);
        }

        // 按 (teamId, problemId) 归组提交并按时间顺序排序，同时统计每队真实总提交数（含 CE / pending）
        // 与 DOMjudge 榜单及滚榜口径一致：过滤赛前（<0）与赛后（>durationSec）提交
        int durationSec = ds.durationSec();
        Map<String, Integer> subCountByTeam = new HashMap<>();
        Map<String, Map<String, List<LiveTrackerDataset.SubmissionItem>>> subsByTeamProb = new HashMap<>();
        if (ds.submissions() != null) {
            for (LiveTrackerDataset.SubmissionItem sub : ds.submissions()) {
                if (sub == null || sub.teamId() == null || sub.teamId().isBlank()) {
                    continue;
                }
                if (sub.timeSec() < 0 || (durationSec > 0 && sub.timeSec() > durationSec)) {
                    continue;
                }
                subCountByTeam.merge(sub.teamId(), 1, Integer::sum);
                if (sub.problemId() != null && !sub.problemId().isBlank()) {
                    subsByTeamProb
                            .computeIfAbsent(sub.teamId(), k -> new HashMap<>())
                            .computeIfAbsent(sub.problemId(), k -> new ArrayList<>())
                            .add(sub);
                }
            }
        }
        for (Map<String, List<LiveTrackerDataset.SubmissionItem>> perProb : subsByTeamProb.values()) {
            for (List<LiveTrackerDataset.SubmissionItem> list : perProb.values()) {
                list.sort(LiveTrackerRuleEngine::compareSub);
            }
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Integer> earliestAcSecByProb = new HashMap<>();
        Map<String, List<Map<String, Object>>> solvedCellsByProb = new HashMap<>();

        List<LiveTrackerDataset.TeamItem> dsTeams = ds.teams() == null ? List.of() : ds.teams();
        // 优先使用平台比赛的 source_groups / group_room_mappings 分组映射，避免 DOMjudge 原始分组名或未映射的 reg.source 覆盖平台分组口径
        Map<String, String> platformGroupByTeam = Map.of();
        if (contest != null) {
            List<String> visibleTeamIds = new ArrayList<>();
            for (LiveTrackerDataset.TeamItem team : dsTeams) {
                if (team != null && !team.hidden()) {
                    String tid = strOrEmpty(team.id());
                    if (!tid.isEmpty()) {
                        visibleTeamIds.add(tid);
                    }
                }
            }
            if (!visibleTeamIds.isEmpty()) {
                TeamGroupMapping mapping = buildTeamGroupMapping(contest, visibleTeamIds);
                if (mapping != null && mapping.teamGroupMap() != null) {
                    platformGroupByTeam = mapping.teamGroupMap();
                }
            }
        }

        for (LiveTrackerDataset.TeamItem team : dsTeams) {
            if (team == null || team.hidden()) {
                continue;
            }
            String teamId = strOrEmpty(team.id());
            String teamName = team.name() != null && !team.name().isBlank()
                    ? team.name()
                    : (team.displayName() != null && !team.displayName().isBlank() ? team.displayName() : teamId);
            String orgName = team.org() == null ? "" : team.org();

            Map<String, List<LiveTrackerDataset.SubmissionItem>> teamSubsMap =
                    subsByTeamProb.getOrDefault(teamId, Map.of());

            int numSolved = 0;
            int totalTime = 0;
            List<Map<String, Object>> teamProblems = new ArrayList<>();

            for (LiveTrackerDataset.ProblemItem prob : dsProblems) {
                String pid = prob.id();
                List<LiveTrackerDataset.SubmissionItem> pSubs = teamSubsMap.getOrDefault(pid, List.of());
                boolean solved = false;
                int penaltyCount = 0;
                int numPending = 0;
                int solvedTimeMin = 0;
                int solvedTimeSec = Integer.MAX_VALUE;

                for (LiveTrackerDataset.SubmissionItem sub : pSubs) {
                    if (sub.solved()) {
                        solved = true;
                        solvedTimeSec = Math.max(0, sub.timeSec());
                        solvedTimeMin = solvedTimeSec / 60;
                        break;
                    }
                    String verdict = sub.verdict() == null ? "" : sub.verdict().trim();
                    if (verdict.isEmpty() || "PENDING".equalsIgnoreCase(verdict)) {
                        numPending++;
                    } else if (sub.penalty()) {
                        penaltyCount++;
                    }
                }

                int numJudged = solved ? (penaltyCount + 1) : penaltyCount;
                Map<String, Object> cell = new LinkedHashMap<>();
                cell.put("problem_id", pid);
                cell.put("num_judged", numJudged);
                cell.put("num_pending", numPending);
                cell.put("solved", solved);
                cell.put("time", solved ? solvedTimeMin : 0);
                cell.put("first_to_solve", false);
                teamProblems.add(cell);

                if (solved) {
                    numSolved++;
                    totalTime += solvedTimeMin + penaltyTime * penaltyCount;
                    Integer prevBest = earliestAcSecByProb.get(pid);
                    if (prevBest == null || solvedTimeSec < prevBest) {
                        earliestAcSecByProb.put(pid, solvedTimeSec);
                        List<Map<String, Object>> bestCells = new ArrayList<>();
                        bestCells.add(cell);
                        solvedCellsByProb.put(pid, bestCells);
                    } else if (solvedTimeSec == prevBest) {
                        solvedCellsByProb.computeIfAbsent(pid, k -> new ArrayList<>()).add(cell);
                    }
                }
            }

            Map<String, Object> regData = regMap.getOrDefault(teamId, Map.of());
            if (regData.isEmpty() && team.displayName() != null) {
                regData = regMap.getOrDefault(team.displayName(), Map.of());
            }
            if (regData.isEmpty() && team.name() != null) {
                regData = regMap.getOrDefault(team.name(), Map.of());
            }

            int subCount = subCountByTeam.getOrDefault(teamId, 0);
            Map<String, Object> rowMap = new LinkedHashMap<>();
            rowMap.put("rank", 0);
            rowMap.put("team_id", teamId);
            rowMap.put("team_name", teamName);
            rowMap.put("organization", orgName);
            rowMap.put("num_solved", numSolved);
            rowMap.put("total_time", totalTime);
            rowMap.put("problems", teamProblems);
            rowMap.put("registration_data", regData);
            String platformGroup = platformGroupByTeam.get(teamId);
            String resolvedGroup = (platformGroup != null && !platformGroup.isBlank())
                    ? platformGroup.trim()
                    : (team.group() != null && !team.group().isBlank() ? team.group().trim() : null);
            if (resolvedGroup != null) {
                rowMap.put("group", resolvedGroup);
            }
            rowMap.put("starred", team.starred());
            rowMap.put("submission_count", subCount);
            rowMap.put("has_submitted", subCount > 0);
            rows.add(rowMap);
        }

        // 标记每题首 A
        for (List<Map<String, Object>> bestCells : solvedCellsByProb.values()) {
            for (Map<String, Object> cell : bestCells) {
                cell.put("first_to_solve", true);
            }
        }

        // 按 ICPC 规则排序：解题数降序，罚时升序，队名升序
        rows.sort(Comparator
                .comparingInt((Map<String, Object> r) -> toInt(r.get("num_solved"), 0)).reversed()
                .thenComparingInt(r -> toInt(r.get("total_time"), 0))
                .thenComparing(r -> strOrEmpty(r.get("team_name"))));

        // 赋初始名次（后续 attachGroupsAndMedals 会在存在打星队时自动重算正式名次）
        Integer prevSolved = null;
        Integer prevTime = null;
        int prevRank = 0;
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> r = rows.get(i);
            int s = toInt(r.get("num_solved"), 0);
            int t = toInt(r.get("total_time"), 0);
            int rank = (prevSolved != null && prevSolved == s && prevTime != null && prevTime == t)
                    ? prevRank : (i + 1);
            r.put("rank", rank);
            prevSolved = s;
            prevTime = t;
            prevRank = rank;
        }

        Map<String, Object> stateMap = new LinkedHashMap<>();
        if (ojState != null && !ojState.isEmpty()) {
            stateMap.put("started", ojState.get("started"));
            stateMap.put("frozen", ojState.get("frozen"));
            stateMap.put("ended", ojState.get("ended"));
            stateMap.put("thawed", ojState.get("thawed"));
            stateMap.put("finalized", ojState.get("finalized"));
        } else {
            stateMap.put("started", ds.startedAt());
            stateMap.put("frozen", ds.frozen() ? (ds.syncedAt() != null ? ds.syncedAt() : "frozen") : null);
            stateMap.put("ended", null);
            stateMap.put("thawed", null);
            stateMap.put("finalized", null);
        }

        String contestTime = "";
        if (ds.contestTimeSec() != null) {
            int sec = Math.max(0, ds.contestTimeSec());
            contestTime = String.format("%d:%02d:%02d", sec / 3600, (sec % 3600) / 60, sec % 60);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rows", rows);
        result.put("problems", problemList);
        result.put("contest_time", contestTime);
        result.put("state", stateMap);

        if (contest != null) {
            attachGroupsAndMedals(contest, result, null);
        }
        return result;
    }

    /**
     * 为历史归档或旧缓存榜单补齐 has_submitted / submission_count 字段。
     * 若传入了 archive（归档全量数据），优先从 archive.event_feed / archive.rollcall 中提取全量提交计数（含 CE/pending），
     * 否则按 problems 中 num_judged + num_pending 补齐。
     */
    @SuppressWarnings("unchecked")
    public void enrichSubmissionTracking(Map<String, Object> scoreboard, Map<String, Object> archive) {
        if (scoreboard == null || !(scoreboard.get("rows") instanceof List<?> rawRows)) {
            return;
        }
        boolean anyMissing = false;
        for (Object rObj : rawRows) {
            if (rObj instanceof Map<?, ?> rm
                    && (rm.get("has_submitted") == null || rm.get("submission_count") == null)) {
                anyMissing = true;
                break;
            }
        }
        if (!anyMissing) {
            return;
        }

        Map<String, Integer> archiveSubCounts = extractArchiveSubmissionCounts(archive);
        for (Object rObj : rawRows) {
            if (!(rObj instanceof Map<?, ?> rawRow)) {
                continue;
            }
            Map<String, Object> row = (Map<String, Object>) rawRow;
            if (row.get("has_submitted") != null && row.get("submission_count") != null) {
                continue;
            }
            String tid = strOrEmpty(row.get("team_id"));
            int attemptSum = sumProblemsAttemptCount(row);
            int archiveCount = archiveSubCounts.getOrDefault(tid, 0);
            int count = Math.max(archiveCount, attemptSum);
            if (row.get("submission_count") == null) {
                row.put("submission_count", count);
            }
            if (row.get("has_submitted") == null) {
                row.put("has_submitted", count > 0);
            }
        }
    }

    /** 从榜单 rows 中提取所有有提交队伍 ID 集合。 */
    public static Set<String> extractSubmittedTeamIds(Map<String, Object> scoreboard) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (scoreboard == null || !(scoreboard.get("rows") instanceof List<?> rows)) {
            return out;
        }
        for (Object rObj : rows) {
            if (!(rObj instanceof Map<?, ?> row)) {
                continue;
            }
            String tid = strOrEmpty(row.get("team_id"));
            if (tid.isEmpty()) {
                continue;
            }
            boolean hasSub = Boolean.TRUE.equals(row.get("has_submitted"))
                    || toInt(row.get("submission_count"), 0) > 0
                    || sumProblemsAttemptCount(row) > 0;
            if (hasSub) {
                out.add(tid);
            }
        }
        return out;
    }

    private Map<String, Map<String, Object>> buildRegistrationDataMap(Contest contest) {
        Map<String, Map<String, Object>> regMap = new LinkedHashMap<>();
        if (contest == null || contestAccounts == null) {
            return regMap;
        }
        List<ContestAccount> accounts = contestAccounts.findByContestId(contest.getId());
        RegistrationForm form = contest.getFormId() != null && registrationForms != null
                ? registrationForms.findById(contest.getFormId()).orElse(null)
                : null;
        for (ContestAccount acc : accounts) {
            if (acc.getRegistrationId() != null && registrations != null) {
                Registration reg = registrations.findById(acc.getRegistrationId()).orElse(null);
                if (reg != null) {
                    Map<String, Object> labeledData = new LinkedHashMap<>();
                    if (form != null && form.getFields() != null && !form.getFields().isEmpty()) {
                        for (Object fieldObj : form.getFields()) {
                            if (!(fieldObj instanceof Map<?, ?> fieldDef)) {
                                continue;
                            }
                            String fk = strOrEmpty(fieldDef.get("key"));
                            String fl = fieldDef.get("label") != null ? String.valueOf(fieldDef.get("label")) : fk;
                            Map<String, Object> regData = reg.getData() == null ? Map.of() : reg.getData();
                            labeledData.put(fl, regData.getOrDefault(fk, ""));
                        }
                    } else if (reg.getData() != null) {
                        labeledData.putAll(reg.getData());
                    }
                    regMap.put(acc.getUsername(), labeledData);
                }
            }
        }
        return regMap;
    }

    private static int sumProblemsAttemptCount(Map<?, ?> row) {
        if (row == null || !(row.get("problems") instanceof List<?> probs)) {
            return 0;
        }
        int sum = 0;
        for (Object pObj : probs) {
            if (pObj instanceof Map<?, ?> p) {
                sum += Math.max(0, toInt(p.get("num_judged"), 0))
                        + Math.max(0, toInt(p.get("num_pending"), 0));
            }
        }
        return sum;
    }

    private static Map<String, Integer> extractArchiveSubmissionCounts(Map<String, Object> archive) {
        Map<String, Integer> counts = new HashMap<>();
        if (archive == null) {
            return counts;
        }
        Object eventFeedObj = archive.get("event_feed");
        if (eventFeedObj instanceof String ndjson && !ndjson.isBlank()) {
            Map<String, String> teamBySubId = new LinkedHashMap<>();
            int anonymousIdx = 0;
            for (String line : ndjson.split("\\R")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                try {
                    Map<String, Object> ev = NDJSON_MAPPER.readValue(
                            trimmed, new TypeReference<Map<String, Object>>() { });
                    if (!"submissions".equals(ev.get("type"))) {
                        continue;
                    }
                    if (!(ev.get("data") instanceof Map<?, ?> data)) {
                        continue;
                    }
                    String teamId = strOrEmpty(data.get("team_id"));
                    if (teamId.isEmpty()) {
                        continue;
                    }
                    String subId = strOrEmpty(data.get("id"));
                    if (subId.isEmpty()) {
                        subId = "__anon_" + (anonymousIdx++);
                    }
                    teamBySubId.put(subId, teamId);
                } catch (Exception ignored) {
                }
            }
            for (String tid : teamBySubId.values()) {
                counts.merge(tid, 1, Integer::sum);
            }
        }
        if (counts.isEmpty() && archive.get("rollcall") instanceof Map<?, ?> rollcall
                && rollcall.get("submissions") instanceof List<?> subs) {
            for (Object sObj : subs) {
                if (sObj instanceof Map<?, ?> sm) {
                    String tid = strOrEmpty(sm.get("team_id"));
                    if (!tid.isEmpty()) {
                        counts.merge(tid, 1, Integer::sum);
                    }
                }
            }
        }
        return counts;
    }

    // ==================== 奖牌计算 ====================

    /** 根据奖牌配置计算每行的奖项（默认配置）— 对应 calculate_medals */
    public List<Map<String, Object>> calculateMedals(List<Map<String, Object>> rows) {
        return calculateMedals(rows, null);
    }

    /**
     * 为榜单数据附加队伍分组（按比赛配置）并计算奖牌与 medal_config。
     * 供实时榜单、榜单导出与归档快照共用，确保分组奖牌口径完全一致。
     */
    @SuppressWarnings("unchecked")
    public void attachGroupsAndMedals(Contest contest, Map<String, Object> data, Map<String, Object> medalConfigOverride) {
        if (contest == null || data == null || !(data.get("rows") instanceof List<?> rawList)) {
            return;
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Object item : rawList) {
            if (item instanceof Map<?, ?> m) {
                rows.add(new LinkedHashMap<>((Map<String, Object>) m));
            }
        }
        Map<String, Object> medalConfig = medalConfigOverride != null ? medalConfigOverride : contest.getMedalConfig();
        List<String> teamIds = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            teamIds.add(String.valueOf(row.get("team_id")));
        }
        TeamGroupMapping mapping = buildTeamGroupMapping(contest, teamIds);
        Set<String> starredGroups = getStarredGroups(contest);
        if (mapping != null && mapping.groupNames() != null && !mapping.groupNames().isEmpty()
                && mapping.teamGroupMap() != null) {
            boolean anyGroup = mapping.teamGroupMap().values().stream().anyMatch(v -> v != null && !v.isBlank());
            if (anyGroup) {
                for (Map<String, Object> row : rows) {
                    String tid = String.valueOf(row.get("team_id"));
                    if (row.get("group") == null || String.valueOf(row.get("group")).isBlank()) {
                        row.put("group", mapping.teamGroupMap().get(tid));
                    }
                }
            }
        }
        boolean anyStarred = false;
        for (Map<String, Object> row : rows) {
            String grp = row.get("group") == null ? "" : String.valueOf(row.get("group")).trim();
            boolean starred = Boolean.TRUE.equals(row.get("starred"))
                    || (!grp.isEmpty() && starredGroups.contains(grp));
            row.put("starred", starred);
            if (starred) {
                anyStarred = true;
            }
        }
        if (anyStarred) {
            // 打星队不占正式名次：保留原始顺序，为非打星队重算连续正式名次（同题同罚时同名次），打星队 rank 置 null
            int officialCount = 0;
            Integer prevSolved = null;
            Integer prevTime = null;
            int prevRank = 0;
            for (Map<String, Object> row : rows) {
                if (Boolean.TRUE.equals(row.get("starred"))) {
                    row.put("rank", null);
                } else {
                    officialCount++;
                    int solved = toInt(row.get("num_solved"), 0);
                    int totalTime = toInt(row.get("total_time"), 0);
                    int assignedRank;
                    if (prevSolved != null && prevSolved == solved && prevTime != null && prevTime == totalTime) {
                        assignedRank = prevRank;
                    } else {
                        assignedRank = officialCount;
                    }
                    row.put("rank", assignedRank);
                    prevSolved = solved;
                    prevTime = totalTime;
                    prevRank = assignedRank;
                }
            }
        }
        List<String> officialGroups = MedalPolicy.extractOfficialGroupsFromRows(rows);
        if (officialGroups.isEmpty() && mapping != null && mapping.groupNames() != null) {
            officialGroups = mapping.groupNames().stream()
                    .filter(g -> g != null && !g.isBlank() && !starredGroups.contains(g.trim()))
                    .map(String::trim)
                    .distinct()
                    .toList();
        }
        Map<String, Object> effectiveMedalConfig = MedalPolicy.resolveEffectiveConfig(medalConfig, officialGroups);
        data.put("rows", calculateMedals(rows, effectiveMedalConfig));
        data.put("medal_config", effectiveMedalConfig);
    }

    /** 读取比赛关联报名表中配置的打星组别集合。 */
    public Set<String> getStarredGroups(Contest contest) {
        if (contest == null || contest.getFormId() == null) {
            return Set.of();
        }
        RegistrationForm form = registrationForms.findById(contest.getFormId()).orElse(null);
        if (form == null || form.getStarredGroups() == null || form.getStarredGroups().isEmpty()) {
            return Set.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String g : form.getStarredGroups()) {
            if (g != null && !g.isBlank()) {
                out.add(g.trim());
            }
        }
        return out;
    }

    /**
     * 根据奖牌配置计算每行的奖项 — 对应 calculate_medals。
     *
     * medal_config:
     *   mode: "percent" | "count"
     *   gold: 10 (独立10%或10人)
     *   silver: 20 (独立20%或20人)
     *   bronze: 30 (独立30%或30人)
     *   groups: (可选) 分组配置，各组独立计算奖牌
     *       {"组名": {"gold": %, "gold_max": N, "silver": %, "silver_max": N, "bronze": %, "bronze_max": N}}
     *
     * @return rows 的副本，每行增加 "medal" 字段 ("gold"/"silver"/"bronze"/null)
     */
    public List<Map<String, Object>> calculateMedals(List<Map<String, Object>> rows,
                                                     Map<String, Object> medalConfig) {
        return MedalPolicy.calculate(rows, medalConfig);
    }

    public List<Map<String, Object>> calculateGroupMedals(List<Map<String, Object>> rows,
                                                          Map<String, Object> medalConfig) {
        return MedalPolicy.calculate(rows, medalConfig);
    }

    public record TeamGroupMapping(List<String> groupNames, Map<String, String> teamGroupMap) {
    }

    /**
     * 构建 team_id → group_name 映射 — 对应 build_team_group_mapping。
     *
     * 映射路径（优先级从高到低）：
     * 1. source_groups：team_id → ContestAccount.username → Registration.source → source_groups → group_name
     * 2. 座位分配：team_id → ContestAccount → SeatAssignment → Seat.room_id → GroupRoomMapping → group_name
     *
     * @param contest Contest 对象（需要 group_mappings、form_id）
     * @param teamIds 队伍 ID 列表（通常对应 ContestAccount.username）
     * @return (group_names, {team_id: group_name | null})
     */
    @SuppressWarnings("unchecked")
    public TeamGroupMapping buildTeamGroupMapping(Contest contest, List<String> teamIds) {
        List<GroupRoomMapping> mappings = groupRoomMappings.findByContestId(contest.getId());
        LinkedHashSet<String> groupNameSet = new LinkedHashSet<>();
        for (GroupRoomMapping gm : mappings) {
            groupNameSet.add(gm.getGroupName());
        }
        List<String> groupNames = new ArrayList<>(groupNameSet);
        Map<String, String> teamGroupMap = new LinkedHashMap<>();

        RegistrationForm form = contest.getFormId() != null
                ? registrationForms.findById(contest.getFormId()).orElse(null) : null;
        Map<String, Object> sourceGroups = form != null && form.getSourceGroups() != null
                ? form.getSourceGroups() : Map.of();
        for (Object value : sourceGroups.values()) {
            if (value != null && !String.valueOf(value).isBlank()) groupNameSet.add(String.valueOf(value));
        }
        groupNames = new ArrayList<>(groupNameSet);
        if (groupNames.isEmpty()) {
            for (String tid : teamIds) teamGroupMap.put(tid, null);
            return new TeamGroupMapping(groupNames, teamGroupMap);
        }

        // 查询比赛账号（仅 account_type == "contest"）
        List<ContestAccount> accounts = contestAccounts.findByContestId(contest.getId()).stream()
                .filter(a -> "contest".equals(a.getAccountType()))
                .toList();

        // 路径 1: source_groups 映射
        if (!sourceGroups.isEmpty()) {
            Map<String, Long> usernameToRegId = new HashMap<>();
            for (ContestAccount acc : accounts) {
                if (acc.getRegistrationId() != null) {
                    usernameToRegId.put(acc.getUsername(), acc.getRegistrationId());
                }
            }

            Map<Long, String> regIdToSource = new HashMap<>();
            if (!usernameToRegId.isEmpty()) {
                List<Registration> regs = registrations.findAllById(usernameToRegId.values());
                for (Registration r : regs) {
                    regIdToSource.put(r.getId(), r.getSource());
                }
            }

            for (String tid : teamIds) {
                Long regId = usernameToRegId.get(tid);
                if (regId != null) {
                    String source = regIdToSource.getOrDefault(regId, "");
                    Object group = sourceGroups.get(source);
                    teamGroupMap.put(tid, group != null ? String.valueOf(group) : null);
                } else {
                    teamGroupMap.put(tid, null);
                }
            }
        }

        // 路径 2: 如果 source_groups 没有产生有效映射，尝试座位分配
        boolean hasValidGroup = false;
        for (String v : teamGroupMap.values()) {
            if (v != null && !v.isEmpty()) {
                hasValidGroup = true;
                break;
            }
        }
        if (!hasValidGroup && !groupNames.isEmpty()) {
            Map<Long, String> roomToGroup = new HashMap<>();
            for (GroupRoomMapping gm : mappings) {
                roomToGroup.put(gm.getRoomId(), gm.getGroupName());
            }

            Map<String, String> usernameToGroup = new HashMap<>();
            for (ContestAccount acc : accounts) {
                if (acc.getSeatAssignmentId() != null) {
                    SeatAssignment seatAssignment = seatAssignments.findById(acc.getSeatAssignmentId()).orElse(null);
                    if (seatAssignment != null && seatAssignment.getSeatId() != null) {
                        Seat seat = seats.findById(seatAssignment.getSeatId()).orElse(null);
                        if (seat != null && roomToGroup.containsKey(seat.getRoomId())) {
                            usernameToGroup.put(acc.getUsername(), roomToGroup.get(seat.getRoomId()));
                        }
                    }
                }
            }

            for (String tid : teamIds) {
                teamGroupMap.put(tid, usernameToGroup.get(tid));
            }
        }

        // 填充未映射的队伍
        for (String tid : teamIds) {
            if (!teamGroupMap.containsKey(tid)) {
                teamGroupMap.put(tid, null);
            }
        }

        return new TeamGroupMapping(groupNames, teamGroupMap);
    }

    /** 从带 medal+group 字段的 rows 构建 awards 列表（无分组）— 对应 build_grouped_awards */
    public List<Map<String, Object>> buildGroupedAwards(List<Map<String, Object>> rows) {
        return buildGroupedAwards(rows, null);
    }

    /**
     * 从带 medal+group 字段的 rows 构建 awards 列表 — 对应 build_grouped_awards。
     *
     * 无分组时（group_names 为空）：
     *   [{"id": "gold-medal", "citation": "Gold Medal", "team_ids": [...]}]
     *
     * 有分组时：
     *   [{"id": "gold-medal-g1", "citation": "Gold Medal - 大学组", "team_ids": [...]}]
     *
     * Award ID 使用 ASCII-safe 格式，中文组名放 citation。
     *
     * @param rows       带 medal 字段（和可选 group 字段）的 scoreboard rows
     * @param groupNames 组名列表，顺序决定 g1/g2/... 编号
     * @return awards 列表，每个 award 包含 id, citation, team_ids
     */
    public List<Map<String, Object>> buildGroupedAwards(List<Map<String, Object>> rows,
                                                        List<String> groupNames) {
        Map<String, String> citations = Map.of(
                "gold", "Gold Medal",
                "silver", "Silver Medal",
                "bronze", "Bronze Medal");
        List<String> medalTypes = List.of("gold", "silver", "bronze");

        if (groupNames == null || groupNames.isEmpty()) {
            // 无分组：扁平模式
            List<Map<String, Object>> awards = new ArrayList<>();
            Map<String, List<String>> medalTeams = new LinkedHashMap<>();
            for (String m : medalTypes) {
                medalTeams.put(m, new ArrayList<>());
            }

            for (Map<String, Object> row : rows) {
                Object medal = row.get("medal");
                if (medal != null && medalTeams.containsKey(String.valueOf(medal))) {
                    medalTeams.get(String.valueOf(medal)).add(String.valueOf(row.get("team_id")));
                }
            }

            for (String medalType : medalTypes) {
                List<String> teamIds = medalTeams.get(medalType);
                if (!teamIds.isEmpty()) {
                    Map<String, Object> award = new LinkedHashMap<>();
                    award.put("id", medalType + "-medal");
                    award.put("citation", citations.get(medalType));
                    award.put("team_ids", teamIds);
                    awards.add(award);
                }
            }
            return awards;
        }

        // 有分组：按组生成独立 award 条目
        List<Map<String, Object>> awards = new ArrayList<>();
        Map<String, Integer> nameToIdx = new LinkedHashMap<>();
        for (int i = 0; i < groupNames.size(); i++) {
            nameToIdx.put(groupNames.get(i), i + 1);
        }

        for (String medalType : medalTypes) {
            for (String groupName : groupNames) {
                int gIdx = nameToIdx.get(groupName);
                List<String> teamIds = new ArrayList<>();
                for (Map<String, Object> row : rows) {
                    Object medal = row.get("medal");
                    Object group = row.get("group");
                    if (medal != null && String.valueOf(medal).equals(medalType)
                            && group != null && String.valueOf(group).equals(groupName)) {
                        teamIds.add(String.valueOf(row.get("team_id")));
                    }
                }
                if (!teamIds.isEmpty()) {
                    Map<String, Object> award = new LinkedHashMap<>();
                    award.put("id", medalType + "-medal-g" + gIdx);
                    award.put("citation", citations.get(medalType) + " - " + groupName);
                    award.put("team_ids", teamIds);
                    awards.add(award);
                }
            }
        }
        return awards;
    }

    // ==================== Excel 导出 ====================

    /** 导出榜单为 Excel（默认比赛名）— 对应 export_scoreboard_excel */
    public byte[] exportScoreboardExcel(List<Map<String, Object>> rows, List<Map<String, Object>> problems) {
        return exportScoreboardExcel(rows, problems, "比赛");
    }

    /**
     * 导出榜单为 Excel — 对应 export_scoreboard_excel。
     *
     * 列：排名 | 队伍名 | 学校 | 解题数 | 总罚时 | 奖项 | 各题状态 | 报名信息字段
     *
     * @param contestName 比赛名（与 Python 签名一致，当前未用于表格内容）
     */
    public byte[] exportScoreboardExcel(List<Map<String, Object>> rows, List<Map<String, Object>> problems,
                                        String contestName) {
        try (XSSFWorkbook wb = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSSFSheet sheet = wb.createSheet("榜单");

            // 边框样式（对应 openpyxl thin_border）
            CellStyle thinBorder = wb.createCellStyle();
            thinBorder.setBorderTop(BorderStyle.THIN);
            thinBorder.setBorderBottom(BorderStyle.THIN);
            thinBorder.setBorderLeft(BorderStyle.THIN);
            thinBorder.setBorderRight(BorderStyle.THIN);

            // 表头样式：加粗 + 居中 + 边框
            CellStyle headerStyle = wb.createCellStyle();
            headerStyle.cloneStyleFrom(thinBorder);
            Font headerFont = wb.createFont();
            headerFont.setBold(true);
            headerStyle.setFont(headerFont);
            headerStyle.setAlignment(HorizontalAlignment.CENTER);

            // 奖牌填充色（对应 medal_fills）
            Map<String, CellStyle> medalFills = new HashMap<>();
            medalFills.put("gold", medalFillStyle(wb, thinBorder, 0xFF, 0xD7, 0x00));
            medalFills.put("silver", medalFillStyle(wb, thinBorder, 0xC0, 0xC0, 0xC0));
            medalFills.put("bronze", medalFillStyle(wb, thinBorder, 0xCD, 0x7F, 0x32));

            Map<String, String> medalLabels = Map.of("gold", "金奖", "silver", "银奖", "bronze", "铜奖");

            // 收集报名信息字段
            List<String> regFields = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                Object regDataObj = r.get("registration_data");
                if (regDataObj instanceof Map<?, ?> rm) {
                    for (Object key : rm.keySet()) {
                        String k = String.valueOf(key);
                        if (!regFields.contains(k)) {
                            regFields.add(k);
                        }
                    }
                }
            }

            // 表头
            List<String> headers = new ArrayList<>(List.of("排名", "队伍名", "学校", "解题数", "总罚时", "奖项"));
            for (Map<String, Object> p : problems) {
                headers.add(String.valueOf(p.get("label")));
            }
            headers.addAll(regFields);

            int[] colMaxLen = new int[headers.size()];
            Row headerRow = sheet.createRow(0);
            for (int col = 0; col < headers.size(); col++) {
                Cell cell = headerRow.createCell(col);
                cell.setCellValue(headers.get(col));
                cell.setCellStyle(headerStyle);
                colMaxLen[col] = Math.max(colMaxLen[col], headers.get(col).length());
            }

            // 数据行
            for (int rowIdx = 0; rowIdx < rows.size(); rowIdx++) {
                Map<String, Object> rowData = rows.get(rowIdx);
                boolean starred = Boolean.TRUE.equals(rowData.get("starred"));
                Object medal = starred ? null : rowData.get("medal");

                List<Object> values = new ArrayList<>();
                values.add(starred ? "*" : rowData.get("rank"));
                values.add(rowData.get("team_name"));
                values.add(rowData.get("organization"));
                values.add(rowData.get("num_solved"));
                values.add(rowData.get("total_time"));
                String medalLabel = starred
                        ? "打星"
                        : (medal != null ? medalLabels.getOrDefault(String.valueOf(medal), "") : "");
                values.add(medalLabel);

                // 各题状态
                Map<String, Map<String, Object>> problemMap = new HashMap<>();
                Object problemsObj = rowData.get("problems");
                if (problemsObj instanceof List<?> pl) {
                    for (Object po : pl) {
                        if (po instanceof Map<?, ?> pm) {
                            problemMap.put(String.valueOf(pm.get("problem_id")), (Map<String, Object>) pm);
                        }
                    }
                }
                for (Map<String, Object> prob : problems) {
                    Map<String, Object> pData = problemMap.getOrDefault(String.valueOf(prob.get("id")), Map.of());
                    String cellVal;
                    if (boolVal(pData.get("solved"))) {
                        int timeVal = toInt(pData.get("time"), 0);
                        int attempts = toInt(pData.get("num_judged"), 1);
                        cellVal = String.valueOf(timeVal) + (attempts > 1 ? " (" + attempts + ")" : "");
                        if (boolVal(pData.get("first_to_solve"))) {
                            cellVal = "★" + cellVal;
                        }
                    } else if (toInt(pData.get("num_judged"), 0) > 0) {
                        cellVal = "-" + toInt(pData.get("num_judged"), 0);
                    } else {
                        cellVal = "";
                    }
                    values.add(cellVal);
                }

                // 报名信息
                Object regDataObj = rowData.get("registration_data");
                Map<String, Object> regData = regDataObj instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
                for (String field : regFields) {
                    Object v = regData.get(field);
                    values.add(v == null ? "" : String.valueOf(v));
                }

                Row row = sheet.createRow(rowIdx + 1);
                for (int colOffset = 0; colOffset < values.size(); colOffset++) {
                    Cell cell = row.createCell(colOffset);
                    Object value = values.get(colOffset);
                    if (value instanceof Number n) {
                        cell.setCellValue(n.doubleValue());
                    } else {
                        cell.setCellValue(value == null ? "" : String.valueOf(value));
                    }
                    cell.setCellStyle(thinBorder);
                    // 奖牌行前 6 列填充颜色（对应 Python: if medal and col_offset < 6）
                    if (medal != null && colOffset < 6) {
                        CellStyle fill = medalFills.get(String.valueOf(medal));
                        if (fill != null) {
                            cell.setCellStyle(fill);
                        }
                    }
                    int len = String.valueOf(value == null ? "" : value).length();
                    if (len > colMaxLen[colOffset]) {
                        colMaxLen[colOffset] = len;
                    }
                }
            }

            // 自动列宽（对应 Python 自动列宽逻辑）
            for (int c = 0; c < colMaxLen.length; c++) {
                int adjustedWidth = Math.min(colMaxLen[c] + 4, 30);
                sheet.setColumnWidth(c, adjustedWidth * 256);
            }

            wb.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException("导出 Excel 失败: " + e.getMessage(), e);
        }
    }

    // ==================== Resolver 数据 ====================

    /**
     * 构建 resolver 所需的完整数据包 — 对应 build_resolver_data。
     *
     * @return {"config": {比赛配置}, "teams": {team_id: {name, organization, ...}},
     *          "runs": [{team_id, problem_id, contest_time, status}, ...],
     *          "problems": [...], "medal_config": {...}, "scoreboard": {完整排名}}
     */
    public Map<String, Object> buildResolverData(Long contestId) {
        Contest contest = contests.findById(contestId)
                .orElseThrow(() -> ApiException.badRequest("比赛不存在"));

        // 通过适配器拉取数据
        OjScoreboardBase.RawScoreboardData raw = fetchScoreboardFromOj(contestId, false);
        List<OjScoreboardBase.SubmissionRun> runs = fetchSubmissionsFromOj(contestId);

        Map<String, Object> teamsInfo = new LinkedHashMap<>();
        for (Map.Entry<String, OjScoreboardBase.ScoreboardTeam> e : raw.teams().entrySet()) {
            OjScoreboardBase.ScoreboardTeam t = e.getValue();
            Map<String, Object> tm = new LinkedHashMap<>();
            tm.put("name", t.name());
            tm.put("display_name", t.displayName());
            tm.put("organization", t.organization());
            teamsInfo.put(e.getKey(), tm);
        }

        List<Map<String, Object>> problemList = new ArrayList<>();
        for (OjScoreboardBase.ScoreboardProblem p : raw.problems()) {
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("id", p.id());
            pm.put("label", p.label());
            pm.put("name", p.name());
            problemList.add(pm);
        }

        // 将 runs 转为 dict 列表
        List<Map<String, Object>> runsDicts = new ArrayList<>();
        for (OjScoreboardBase.SubmissionRun r : runs) {
            runsDicts.add(submissionRunToMap(r));
        }

        // 将 scoreboard rows 转为 dict（前端需要原始 scoreboard 格式）
        List<Map<String, Object>> scoreboardRows = new ArrayList<>();
        for (OjScoreboardBase.ScoreboardRow row : raw.rows()) {
            Map<String, Object> sm = new LinkedHashMap<>();
            sm.put("rank", row.rank());
            sm.put("team_id", row.teamId());
            Map<String, Object> score = new LinkedHashMap<>();
            score.put("num_solved", row.numSolved());
            score.put("total_time", row.totalTime());
            sm.put("score", score);
            sm.put("problems", problemResultList(row.problems()));
            scoreboardRows.add(sm);
        }

        Map<String, Object> config = new LinkedHashMap<>();
        config.put("contest_name", contest.getName());
        config.put("duration", contest.getDuration());
        config.put("freeze_duration", contest.getFreezeDuration());
        config.put("penalty_time", contest.getPenaltyTime());

        Map<String, Object> scoreboard = new LinkedHashMap<>();
        scoreboard.put("rows", scoreboardRows);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("config", config);
        result.put("teams", teamsInfo);
        result.put("runs", runsDicts);
        result.put("problems", problemList);
        result.put("medal_config", contest.getMedalConfig());
        result.put("scoreboard", scoreboard);
        return result;
    }

    // ==================== XCPCIO 格式转换 ====================

    /** 将 "H:MM:SS" 格式转为秒数 — 对应 _parse_duration_to_seconds */
    public static int parseDurationToSeconds(String duration) {
        if (duration == null || duration.isBlank()) {
            return 18000; // 默认 5 小时
        }
        String[] parts = duration.split(":");
        if (parts.length == 3) {
            return Integer.parseInt(parts[0]) * 3600 + Integer.parseInt(parts[1]) * 60
                    + (int) Float.parseFloat(parts[2]);
        }
        if (parts.length == 2) {
            return Integer.parseInt(parts[0]) * 3600 + Integer.parseInt(parts[1]) * 60;
        }
        return 18000;
    }

    /** 将 contest_time "H:MM:SS.xxx" 转为秒数 — 对应 _parse_contest_time_to_seconds */
    public static int parseContestTimeToSeconds(String ct) {
        if (ct == null || ct.isBlank()) {
            return 0;
        }
        String[] parts = ct.split(":");
        if (parts.length < 3) {
            return 0;
        }
        return Integer.parseInt(parts[0]) * 3600 + Integer.parseInt(parts[1]) * 60
                + (int) Float.parseFloat(parts[2]);
    }

    /**
     * 构建 XCPCIO Board 所需的数据格式 — 对应 build_xcpcio_data。
     *
     * XCPCIO 需要 3 个 JSON：
     * - config: 比赛配置
     * - teams: 队伍信息 {team_id: {name, organization, ...}}
     * - runs: 提交记录 [{team_id, problem_id, timestamp, status}]
     *
     * @return {"config": {...}, "teams": {...}, "runs": [...]}
     */
    public Map<String, Object> buildXcpcioData(Long contestId) {
        Contest contest = contests.findById(contestId)
                .orElseThrow(() -> ApiException.badRequest("比赛不存在"));

        OjScoreboardBase.RawScoreboardData raw = fetchScoreboardFromOj(contestId, false);
        List<OjScoreboardBase.SubmissionRun> runs = fetchSubmissionsFromOj(contestId);

        int durationSec = parseDurationToSeconds(contest.getDuration());
        int freezeSec = (contest.getFreezeDuration() != null && !contest.getFreezeDuration().isBlank())
                ? parseDurationToSeconds(contest.getFreezeDuration()) : 0;

        // XCPCIO config
        Map<String, Object> xcpcioConfig = new LinkedHashMap<>();
        xcpcioConfig.put("contest_name", contest.getName());
        xcpcioConfig.put("start_time", contest.getStartTime() == null ? "" : contest.getStartTime());
        xcpcioConfig.put("end_time", ""); // XCPCIO 通过 duration 计算
        xcpcioConfig.put("frozen_time", freezeSec);
        // XCPCIO 用秒
        xcpcioConfig.put("penalty", (contest.getPenaltyTime() == null ? 0 : contest.getPenaltyTime()) * 60);
        List<String> problemIds = new ArrayList<>();
        for (OjScoreboardBase.ScoreboardProblem p : raw.problems()) {
            problemIds.add(p.label());
        }
        xcpcioConfig.put("problem_id", problemIds);
        xcpcioConfig.put("group", Map.of());
        Map<String, Object> statusTimeDisplay = new LinkedHashMap<>();
        statusTimeDisplay.put("correct", "min");
        statusTimeDisplay.put("incorrect", "min");
        xcpcioConfig.put("status_time_display", statusTimeDisplay);
        xcpcioConfig.put("medal", Map.of());

        TeamGroupMapping tgm = buildTeamGroupMapping(contest, new ArrayList<>(raw.teams().keySet()));
        Set<String> starredGroups = getStarredGroups(contest);
        Map<String, String> teamGroupMap = tgm != null && tgm.teamGroupMap() != null ? tgm.teamGroupMap() : Map.of();

        // 奖牌配置转换
        if (contest.getMedalConfig() != null) {
            Map<String, Object> mc = contest.getMedalConfig();
            // XCPCIO 用 {"gold": N, "silver": N, "bronze": N} 表示人数
            // 如果是百分比模式，需要先计算实际人数（排除打星队）
            int solvedCount = 0;
            for (OjScoreboardBase.ScoreboardRow row : raw.rows()) {
                String grp = teamGroupMap.get(row.teamId());
                boolean isStarred = grp != null && starredGroups.contains(grp);
                if (!isStarred && row.numSolved() > 0) {
                    solvedCount++;
                }
            }
            Map<String, Object> medal = new LinkedHashMap<>();
            if ("percent".equals(String.valueOf(mc.get("mode")))) {
                int gPct = toInt(mc.get("gold"), 0);
                int sPct = toInt(mc.get("silver"), 0);
                int bPct = toInt(mc.get("bronze"), 0);
                medal.put("gold", gPct > 0 ? (int) Math.round(solvedCount * gPct / 100.0) : 0);
                medal.put("silver", sPct > 0 ? (int) Math.round(solvedCount * sPct / 100.0) : 0);
                medal.put("bronze", bPct > 0 ? (int) Math.round(solvedCount * bPct / 100.0) : 0);
            } else {
                medal.put("gold", toInt(mc.get("gold"), 0));
                medal.put("silver", toInt(mc.get("silver"), 0));
                medal.put("bronze", toInt(mc.get("bronze"), 0));
            }
            xcpcioConfig.put("medal", medal);
        }

        // XCPCIO teams: {team_id: {name, organization, official, ...}}
        Map<String, Object> xcpcioTeams = new LinkedHashMap<>();
        for (Map.Entry<String, OjScoreboardBase.ScoreboardTeam> e : raw.teams().entrySet()) {
            OjScoreboardBase.ScoreboardTeam team = e.getValue();
            String name = (team.name() != null && !team.name().isBlank())
                    ? team.name()
                    : (team.displayName() != null && !team.displayName().isBlank() ? team.displayName() : e.getKey());
            String grp = teamGroupMap.get(e.getKey());
            boolean isStarred = grp != null && starredGroups.contains(grp);
            Map<String, Object> tm = new LinkedHashMap<>();
            tm.put("name", name);
            tm.put("organization", team.organization());
            tm.put("official", isStarred ? 0 : 1);
            xcpcioTeams.put(e.getKey(), tm);
        }

        // XCPCIO runs: [{team_id, problem_id(index), timestamp(秒), status}]
        // problem_id 在 XCPCIO 中是题目的索引（0-based）
        Map<String, Integer> problemLabelToIdx = new HashMap<>();
        Map<String, Integer> problemIdToIdx = new HashMap<>();
        for (int i = 0; i < raw.problems().size(); i++) {
            problemLabelToIdx.put(raw.problems().get(i).label(), i);
            // 也建立 id -> idx 映射（DOMjudge 返回的是 problem id 而非 label）
            problemIdToIdx.put(raw.problems().get(i).id(), i);
        }

        List<Map<String, Object>> xcpcioRuns = new ArrayList<>();
        for (OjScoreboardBase.SubmissionRun run : runs) {
            // 尝试用 problem_id 映射到索引
            Integer pidIdx = problemIdToIdx.get(run.problemId());
            if (pidIdx == null) {
                pidIdx = problemLabelToIdx.getOrDefault(run.problemId(), 0);
            }

            int timestamp = parseContestTimeToSeconds(run.contestTime());

            Map<String, Object> rm = new LinkedHashMap<>();
            rm.put("team_id", run.teamId());
            rm.put("problem_id", pidIdx);
            rm.put("timestamp", timestamp);
            rm.put("status", run.status());
            xcpcioRuns.add(rm);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("config", xcpcioConfig);
        result.put("teams", xcpcioTeams);
        result.put("runs", xcpcioRuns);
        return result;
    }

    // ==================== 私有辅助 ====================

    /** asdict(ProblemResult) — key 与 Python dataclass 完全一致 */
    private static List<Map<String, Object>> problemResultList(List<OjScoreboardBase.ProblemResult> problems) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (OjScoreboardBase.ProblemResult p : problems) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("problem_id", p.problemId());
            m.put("num_judged", p.numJudged());
            m.put("num_pending", p.numPending());
            m.put("solved", p.solved());
            m.put("time", p.time());
            m.put("first_to_solve", p.firstToSolve());
            out.add(m);
        }
        return out;
    }

    /** asdict(ScoreboardState) — 缺失字段为 null（Python asdict 保留 None） */
    private static Map<String, Object> stateToMap(OjScoreboardBase.ScoreboardState s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("started", s == null ? null : s.started());
        m.put("frozen", s == null ? null : s.frozen());
        m.put("ended", s == null ? null : s.ended());
        m.put("thawed", s == null ? null : s.thawed());
        m.put("finalized", s == null ? null : s.finalized());
        return m;
    }

    /** asdict(SubmissionRun) — key 与 Python dataclass 完全一致 */
    private static Map<String, Object> submissionRunToMap(OjScoreboardBase.SubmissionRun r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("team_id", r.teamId());
        m.put("problem_id", r.problemId());
        m.put("contest_time", r.contestTime());
        m.put("status", r.status());
        m.put("submission_id", r.submissionId());
        m.put("judgement_type_id", r.judgementTypeId());
        m.put("judgement_id", r.judgementId());
        return m;
    }

    /** 带边框 + 实心填充色的单元格样式（对应 medal_fills） */
    private static CellStyle medalFillStyle(XSSFWorkbook wb, CellStyle base, int r, int g, int b) {
        CellStyle s = wb.createCellStyle();
        s.cloneStyleFrom(base);
        s.setFillForegroundColor(new XSSFColor(new Color(r, g, b), new DefaultIndexedColorMap()));
        s.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        return s;
    }

    private static String strOrEmpty(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static int toInt(Object o, int def) {
        if (o == null) {
            return def;
        }
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static boolean boolVal(Object o) {
        if (o == null) {
            return false;
        }
        if (o instanceof Boolean b) {
            return b;
        }
        return "true".equalsIgnoreCase(String.valueOf(o));
    }
}

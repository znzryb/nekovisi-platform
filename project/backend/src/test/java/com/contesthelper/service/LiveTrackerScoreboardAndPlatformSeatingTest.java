package com.contesthelper.service;

import com.contesthelper.config.AppProperties;
import com.contesthelper.model.Contest;
import com.contesthelper.model.ContestAccount;
import com.contesthelper.model.ContestRoom;
import com.contesthelper.model.LiveTrackerSession;
import com.contesthelper.model.OjConfig;
import com.contesthelper.model.Registration;
import com.contesthelper.model.RegistrationForm;
import com.contesthelper.model.Room;
import com.contesthelper.model.Seat;
import com.contesthelper.model.SeatAssignment;
import com.contesthelper.repository.ContestAccountRepository;
import com.contesthelper.repository.ContestRepository;
import com.contesthelper.repository.ContestRoomRepository;
import com.contesthelper.repository.OjConfigRepository;
import com.contesthelper.repository.RegistrationFormRepository;
import com.contesthelper.repository.RegistrationRepository;
import com.contesthelper.repository.RoomRepository;
import com.contesthelper.repository.SeatAssignmentRepository;
import com.contesthelper.repository.SeatRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 集成测试：
 * 1. LiveTrackerService.syncSession (source_type="contest") 被动回写 ContestScoreboardStoreService，
 *    验证 source="live_tracker"、source_groups 重命名分组、打星队、奖牌与 registration_data 与
 *    ScoreboardService.buildScoreboardData + attachGroupsAndMedals 口径完全一致。
 * 2. LiveTrackerService.getSessionState (source_type="contest") 在 OJ 返回 404 尚无 dataset.json 时，
 *    仍完整返回平台机房 2D 布局、座位、teams、platform_seat_summary、dataset_has_oj_data=false、
 *    has_custom_seat_map=false；并支持赛前临时 CSV 覆盖座位表与清空恢复平台排座。
 */
@SpringBootTest
@ActiveProfiles("test")
class LiveTrackerScoreboardAndPlatformSeatingTest {

    @Autowired private LiveTrackerService liveTrackerService;
    @Autowired private ScoreboardService scoreboardService;
    @Autowired private ContestScoreboardStoreService scoreboardStoreService;
    @Autowired private ContestRepository contests;
    @Autowired private RegistrationFormRepository forms;
    @Autowired private RegistrationRepository registrations;
    @Autowired private ContestAccountRepository contestAccounts;
    @Autowired private RoomRepository rooms;
    @Autowired private SeatRepository seats;
    @Autowired private ContestRoomRepository contestRooms;
    @Autowired private SeatAssignmentRepository seatAssignments;
    @Autowired private OjConfigRepository ojConfigs;
    @Autowired private AppProperties appProperties;
    @Autowired private ObjectMapper objectMapper;

    private final List<Long> createdSessionIds = new ArrayList<>();
    private final List<Long> createdContestIds = new ArrayList<>();
    private final List<Long> createdFormIds = new ArrayList<>();
    private final List<Long> createdRoomIds = new ArrayList<>();
    private final List<Long> createdOjIds = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (Long sid : createdSessionIds) {
            try { liveTrackerService.deleteSession(sid); } catch (Exception ignored) {}
        }
        createdSessionIds.clear();
        for (Long cid : createdContestIds) {
            try { contestAccounts.deleteByContestId(cid); } catch (Exception ignored) {}
            try { seatAssignments.deleteByContestId(cid); } catch (Exception ignored) {}
            try { contestRooms.deleteByContestId(cid); } catch (Exception ignored) {}
            try { contests.deleteById(cid); } catch (Exception ignored) {}
            cleanupContestDir(cid);
        }
        createdContestIds.clear();
        for (Long fid : createdFormIds) {
            try { registrations.deleteByFormId(fid); } catch (Exception ignored) {}
            try { forms.deleteById(fid); } catch (Exception ignored) {}
        }
        createdFormIds.clear();
        for (Long rid : createdRoomIds) {
            try { seats.deleteByRoomId(rid); } catch (Exception ignored) {}
            try { rooms.deleteById(rid); } catch (Exception ignored) {}
        }
        createdRoomIds.clear();
        for (Long oid : createdOjIds) {
            try { ojConfigs.deleteById(oid); } catch (Exception ignored) {}
        }
        createdOjIds.clear();
    }

    private void cleanupContestDir(Long contestId) {
        Path dir = appProperties.dataDirPath().resolve(String.valueOf(contestId));
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) {}
            });
        } catch (Exception ignored) {}
    }

    private record ContestFixture(
            Contest contest,
            RegistrationForm form,
            Room roomA,
            Room roomB,
            Seat seatA1,
            Seat seatA2,
            Seat seatB1,
            OjConfig ojConfig
    ) {}

    private ContestFixture buildContestFixture(String ojBaseUrl, String ojContestId) {
        LocalDateTime now = LocalDateTime.now();

        // 1. 报名表：配置 source_groups 重命名映射与 starred_groups
        RegistrationForm form = new RegistrationForm();
        form.setName("LT-Form-" + System.nanoTime());
        form.setFields(List.of(
                Map.of("key", "name", "label", "姓名", "type", "text", "required", true),
                Map.of("key", "school", "label", "学校", "type", "text", "required", false)
        ));
        Map<String, Object> sourceGroups = new LinkedHashMap<>();
        sourceGroups.put("raw_dhu", "本校组");
        sourceGroups.put("raw_star", "打星组");
        form.setSourceGroups(sourceGroups);
        form.setStarredGroups(List.of("打星组"));
        form.setCreatedAt(now);
        form.setUpdatedAt(now);
        form = forms.save(form);
        createdFormIds.add(form.getId());

        // 2. 3 名报名选手（含 1 名打星、1 名普通、1 名尚未生成账号的报名选手用于赛前兜底测试）
        Registration reg1 = saveReg(form.getId(), "raw_dhu", Map.of("name", "张三", "school", "东华大学"));
        Registration reg2 = saveReg(form.getId(), "raw_star", Map.of("name", "李四星", "school", "特邀打星"));
        Registration reg3 = saveReg(form.getId(), "raw_dhu", Map.of("name", "王五CE", "school", "东华大学"));

        // 3. 2 间机房 + 座位
        Room roomA = saveRoom("1号楼 141-" + (System.nanoTime() % 10000));
        Room roomB = saveRoom("1号楼 242-" + (System.nanoTime() % 10000));
        Seat seatA1 = saveSeat(roomA.getId(), 1, 1, 1, "1-1");
        Seat seatA2 = saveSeat(roomA.getId(), 2, 1, 2, "2-1");
        Seat seatB1 = saveSeat(roomB.getId(), 1, 1, 10, "1-1");

        // 4. OJ 配置
        OjConfig oj = OjConfig.builder()
                .name("FakeDJ-" + System.nanoTime())
                .baseUrl(ojBaseUrl)
                .username("admin")
                .password("pass")
                .ojType("domjudge")
                .isActive(true)
                .createdAt(now)
                .updatedAt(now)
                .build();
        oj = ojConfigs.save(oj);
        createdOjIds.add(oj.getId());

        // 5. 比赛（配置 count 模式奖牌：本校组第 1 名金奖）
        Contest c = new Contest();
        c.setName("2026 平台测试赛");
        c.setPrefix("LT" + (Math.abs(System.nanoTime()) % 100000));
        c.setStatus("running");
        c.setFormId(form.getId());
        c.setOjConfigId(oj.getId());
        c.setOjContestId(ojContestId);
        c.setPasswordLength(10);
        c.setDuration("5:00:00");
        c.setPenaltyTime(20);
        c.setIsPublic(true);
        c.setExportFields(new ArrayList<>());
        c.setMedalConfig(Map.of("mode", "count", "gold", 1, "silver", 1, "bronze", 1));
        c.setCreatedAt(now);
        c.setUpdatedAt(now);
        c = contests.save(c);
        createdContestIds.add(c.getId());

        // 6. 关联机房 + 排座 + 账号
        ContestRoom crA = new ContestRoom();
        crA.setContestId(c.getId());
        crA.setRoomId(roomA.getId());
        contestRooms.save(crA);
        ContestRoom crB = new ContestRoom();
        crB.setContestId(c.getId());
        crB.setRoomId(roomB.getId());
        contestRooms.save(crB);

        SeatAssignment sa1 = saveAssignment(c.getId(), seatA1.getId(), reg1.getId());
        SeatAssignment sa2 = saveAssignment(c.getId(), seatA2.getId(), reg2.getId());
        saveAssignment(c.getId(), seatB1.getId(), reg3.getId());

        saveAccount(c.getId(), "team_official", "正式队一", reg1.getId(), sa1.getId());
        saveAccount(c.getId(), "team_starred", "打星队二", reg2.getId(), sa2.getId());
        saveAccount(c.getId(), "team_ce", "仅CE队三", reg3.getId(), null);

        return new ContestFixture(c, form, roomA, roomB, seatA1, seatA2, seatB1, oj);
    }

    private Registration saveReg(Long formId, String source, Map<String, Object> data) {
        Registration r = new Registration();
        r.setFormId(formId);
        r.setSource(source);
        r.setData(new LinkedHashMap<>(data));
        r.setCreatedAt(LocalDateTime.now());
        r.setUpdatedAt(LocalDateTime.now());
        return registrations.save(r);
    }

    private Room saveRoom(String name) {
        Room r = new Room();
        r.setName(name);
        r.setCreatedAt(LocalDateTime.now());
        r.setUpdatedAt(LocalDateTime.now());
        Room saved = rooms.save(r);
        createdRoomIds.add(saved.getId());
        return saved;
    }

    private Seat saveSeat(Long roomId, int x, int y, int seatNo, String label) {
        Seat s = new Seat();
        s.setRoomId(roomId);
        s.setX(x);
        s.setY(y);
        s.setSeatNo(seatNo);
        s.setLabel(label);
        s.setSortOrder(seatNo);
        s.setDisabled(false);
        s.setCreatedAt(LocalDateTime.now());
        return seats.save(s);
    }

    private SeatAssignment saveAssignment(Long contestId, Long seatId, Long regId) {
        SeatAssignment sa = new SeatAssignment();
        sa.setContestId(contestId);
        sa.setSeatId(seatId);
        sa.setRegistrationId(regId);
        sa.setCreatedAt(LocalDateTime.now());
        return seatAssignments.save(sa);
    }

    private ContestAccount saveAccount(Long contestId, String username, String displayName, Long regId, Long seatAssignId) {
        ContestAccount acc = new ContestAccount();
        acc.setContestId(contestId);
        acc.setAccountType("contest");
        acc.setUsername(username);
        acc.setPassword("pwd1234567");
        acc.setDisplayName(displayName);
        acc.setRegistrationId(regId);
        acc.setSeatAssignmentId(seatAssignId);
        acc.setPushStatus("pushed");
        acc.setCreatedAt(LocalDateTime.now());
        return contestAccounts.save(acc);
    }

    private LiveTrackerSession createContestTrackerSession(Long contestId) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("source_type", "contest");
        req.put("contest_id", contestId);
        req.put("mode", "live");
        req.put("catchup_mode", "all");
        req.put("auto_refresh_enabled", false);
        LiveTrackerSession s = liveTrackerService.createSession(req);
        createdSessionIds.add(s.getId());
        return s;
    }

    private static void respondJson(com.sun.net.httpserver.HttpExchange exchange, int code, Object payload, ObjectMapper mapper) throws IOException {
        byte[] bytes = mapper.writeValueAsBytes(payload);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(code, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Test
    @SuppressWarnings("unchecked")
    void syncSessionWritesBackContestLatestScoreboardWithGroupStarredMedalAndRegDataParity() throws Exception {
        String cid = "dj2026";
        HttpServer fakeDj = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            fakeDj.createContext("/api/v4/contests/" + cid + "/problems", ex -> respondJson(ex, 200, List.of(
                    Map.of("id", "pA", "label", "A", "name", "A+B", "ordinal", 0, "rgb", "#ff0000"),
                    Map.of("id", "pB", "label", "B", "name", "Tree", "ordinal", 1, "rgb", "#00ff00")
            ), objectMapper));

            fakeDj.createContext("/api/v4/contests/" + cid + "/groups", ex -> respondJson(ex, 200, List.of(
                    // DOMjudge 侧故意用原始名称 Participants，验证回写以平台 source_groups 重命名映射为准
                    Map.of("id", "g_part", "name", "Participants", "hidden", false, "sortorder", 0)
            ), objectMapper));

            fakeDj.createContext("/api/v4/organizations", ex -> respondJson(ex, 200, List.of(
                    Map.of("id", "dhu", "name", "东华大学")
            ), objectMapper));

            fakeDj.createContext("/api/v4/contests/" + cid + "/teams", ex -> respondJson(ex, 200, List.of(
                    Map.of("id", "team_starred", "name", "打星队二", "display_name", "team_starred",
                            "organization_id", "dhu", "group_ids", List.of("g_part"), "hidden", false),
                    Map.of("id", "team_official", "name", "正式队一", "display_name", "team_official",
                            "organization_id", "dhu", "group_ids", List.of("g_part"), "hidden", false),
                    Map.of("id", "team_ce", "name", "仅CE队三", "display_name", "team_ce",
                            "organization_id", "dhu", "group_ids", List.of("g_part"), "hidden", false)
            ), objectMapper));

            fakeDj.createContext("/api/v4/contests/" + cid + "/state", ex -> respondJson(ex, 200, Map.of(
                    "started", "2026-12-10T09:00:00+08:00"
            ), objectMapper));

            // 打星队过 2 题排在最前，正式队过 1 题（应获正式 rank=1 和 gold），仅 CE 队只有 1 次 CE 提交
            fakeDj.createContext("/api/v4/contests/" + cid + "/submissions", ex -> respondJson(ex, 200, List.of(
                    Map.of("id", "sub1", "team_id", "team_starred", "problem_id", "pA", "contest_time", "0:05:00.000"),
                    Map.of("id", "sub2", "team_id", "team_starred", "problem_id", "pB", "contest_time", "0:10:00.000"),
                    Map.of("id", "sub3", "team_id", "team_official", "problem_id", "pA", "contest_time", "0:12:00.000"),
                    Map.of("id", "sub4", "team_id", "team_ce", "problem_id", "pA", "contest_time", "0:20:00.000")
            ), objectMapper));

            fakeDj.createContext("/api/v4/contests/" + cid + "/judgements", ex -> respondJson(ex, 200, List.of(
                    Map.of("id", "j1", "submission_id", "sub1", "judgement_type_id", "AC", "valid", true),
                    Map.of("id", "j2", "submission_id", "sub2", "judgement_type_id", "AC", "valid", true),
                    Map.of("id", "j3", "submission_id", "sub3", "judgement_type_id", "AC", "valid", true),
                    Map.of("id", "j4", "submission_id", "sub4", "judgement_type_id", "CE", "valid", true)
            ), objectMapper));

            fakeDj.createContext("/api/v4/contests/" + cid, ex -> respondJson(ex, 200, Map.of(
                    "id", cid, "name", "2026 平台测试赛", "duration", "5:00:00", "penalty_time", 20,
                    "start_time", "2026-12-10T09:00:00+08:00"
            ), objectMapper));

            fakeDj.start();
            String baseUrl = "http://127.0.0.1:" + fakeDj.getAddress().getPort();

            ContestFixture fx = buildContestFixture(baseUrl, cid);
            LiveTrackerSession session = createContestTrackerSession(fx.contest().getId());

            // 触发实时追踪同步
            liveTrackerService.syncSession(session.getId(), true);

            // 验证自动回写到 ContestScoreboardStoreService
            var storedOpt = scoreboardStoreService.loadLatest(fx.contest().getId());
            assertThat(storedOpt).isPresent();
            var stored = storedOpt.get();
            assertThat(stored.meta().get("source")).isEqualTo("live_tracker");
            assertThat(stored.meta().get("fetched_at")).isNotNull();

            List<Map<String, Object>> ltRows = (List<Map<String, Object>>) stored.scoreboard().get("rows");
            Map<String, Map<String, Object>> ltByTeam = new LinkedHashMap<>();
            for (Map<String, Object> r : ltRows) {
                ltByTeam.put(String.valueOf(r.get("team_id")), r);
            }

            // 用同等原始数据通过 buildScoreboardData + attachGroupsAndMedals 构造参照基准
            var rawTeams = new LinkedHashMap<String, OjScoreboardBase.ScoreboardTeam>();
            rawTeams.put("team_starred", new OjScoreboardBase.ScoreboardTeam("team_starred", "打星队二", "team_starred", "东华大学"));
            rawTeams.put("team_official", new OjScoreboardBase.ScoreboardTeam("team_official", "正式队一", "team_official", "东华大学"));
            rawTeams.put("team_ce", new OjScoreboardBase.ScoreboardTeam("team_ce", "仅CE队三", "team_ce", "东华大学"));
            var rawRows = List.of(
                    new OjScoreboardBase.ScoreboardRow(1, "team_starred", 2, 15, List.of(
                            new OjScoreboardBase.ProblemResult("pA", 1, 0, true, 5, true),
                            new OjScoreboardBase.ProblemResult("pB", 1, 0, true, 10, true)
                    )),
                    new OjScoreboardBase.ScoreboardRow(2, "team_official", 1, 12, List.of(
                            new OjScoreboardBase.ProblemResult("pA", 1, 0, true, 12, false),
                            new OjScoreboardBase.ProblemResult("pB", 0, 0, false, 0, false)
                    )),
                    new OjScoreboardBase.ScoreboardRow(3, "team_ce", 0, 0, List.of(
                            new OjScoreboardBase.ProblemResult("pA", 0, 0, false, 0, false),
                            new OjScoreboardBase.ProblemResult("pB", 0, 0, false, 0, false)
                    ))
            );
            var raw = new OjScoreboardBase.RawScoreboardData(
                    rawRows,
                    rawTeams,
                    List.of(
                            new OjScoreboardBase.ScoreboardProblem("pA", "A", "A+B", "#ff0000"),
                            new OjScoreboardBase.ScoreboardProblem("pB", "B", "Tree", "#00ff00")
                    ),
                    new OjScoreboardBase.ScoreboardState("2026-12-10T09:00:00+08:00", null, null, null, null),
                    "0:20:00"
            );
            Map<String, Object> refSb = scoreboardService.buildScoreboardData(fx.contest().getId(), false, raw);
            scoreboardService.attachGroupsAndMedals(fx.contest(), refSb, null);
            Map<String, Map<String, Object>> refByTeam = new LinkedHashMap<>();
            for (Map<String, Object> r : (List<Map<String, Object>>) refSb.get("rows")) {
                refByTeam.put(String.valueOf(r.get("team_id")), r);
            }

            // 逐队核对：分组（source_groups 重命名后）、打星、正式名次、奖牌、registration_data 完全一致！
            for (String tid : List.of("team_starred", "team_official", "team_ce")) {
                Map<String, Object> lt = ltByTeam.get(tid);
                Map<String, Object> ref = refByTeam.get(tid);
                assertThat(lt).as("team %s should exist in live_tracker scoreboard", tid).isNotNull();
                assertThat(lt.get("group")).as("group for %s", tid).isEqualTo(ref.get("group"));
                assertThat(lt.get("starred")).as("starred for %s", tid).isEqualTo(ref.get("starred"));
                assertThat(lt.get("rank")).as("rank for %s", tid).isEqualTo(ref.get("rank"));
                assertThat(lt.get("medal")).as("medal for %s", tid).isEqualTo(ref.get("medal"));
                assertThat(lt.get("registration_data")).as("registration_data for %s", tid).isEqualTo(ref.get("registration_data"));
            }

            // 显式断言关键值，防止两边同时错
            assertThat(ltByTeam.get("team_starred").get("group")).isEqualTo("打星组");
            assertThat(ltByTeam.get("team_starred").get("starred")).isEqualTo(true);
            assertThat(ltByTeam.get("team_starred").get("rank")).isNull();
            assertThat(ltByTeam.get("team_starred").get("medal")).isNull();

            assertThat(ltByTeam.get("team_official").get("group")).isEqualTo("本校组");
            assertThat(ltByTeam.get("team_official").get("starred")).isEqualTo(false);
            assertThat(ltByTeam.get("team_official").get("rank")).isEqualTo(1);
            assertThat(ltByTeam.get("team_official").get("medal")).isEqualTo("gold");
            assertThat((Map<String, Object>) ltByTeam.get("team_official").get("registration_data"))
                    .containsEntry("姓名", "张三")
                    .containsEntry("学校", "东华大学");

            // 仅 CE 队也被准确标记 has_submitted=true, submission_count=1
            assertThat(ltByTeam.get("team_ce").get("has_submitted")).isEqualTo(true);
            assertThat(ltByTeam.get("team_ce").get("submission_count")).isEqualTo(1);
        } finally {
            fakeDj.stop(0);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void getSessionStateProvidesPlatformSeatingBeforeOjReady_andSupportsTempCsvOverrideAndRestore() throws Exception {
        // 模拟 OJ 全程返回 404（赛前尚未拉通、磁盘尚无 dataset.json）
        HttpServer fakeDj404 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            fakeDj404.createContext("/", ex -> respondJson(ex, 404, Map.of("message", "Contest not found"), objectMapper));
            fakeDj404.start();
            String baseUrl = "http://127.0.0.1:" + fakeDj404.getAddress().getPort();

            ContestFixture fx = buildContestFixture(baseUrl, "not-ready-404");
            LiveTrackerSession session = createContestTrackerSession(fx.contest().getId());

            // 1. 尚无 dataset.json 时调用 getSessionState -> 直接从平台数据库返回机房与排座
            Map<String, Object> state = liveTrackerService.getSessionState(session.getId());
            assertThat(state.get("dataset_has_oj_data")).isEqualTo(false);
            assertThat(state.get("has_custom_seat_map")).isEqualTo(false);

            LiveTrackerDataset ds = (LiveTrackerDataset) state.get("dataset");
            assertThat(ds).isNotNull();
            assertThat(ds.rooms()).hasSize(2);
            assertThat(ds.rooms().stream().map(LiveTrackerDataset.RoomLayoutItem::roomName).toList())
                    .containsExactlyInAnyOrder(fx.roomA().getName(), fx.roomB().getName());
            assertThat(ds.teams()).hasSize(3);
            assertThat(ds.teams().stream().filter(t -> t.seatNo() != null).count()).isEqualTo(3);

            Map<String, Object> summary = (Map<String, Object>) state.get("platform_seat_summary");
            assertThat(summary).isNotNull();
            assertThat(summary.get("contest_id")).isEqualTo(fx.contest().getId());
            assertThat(summary.get("contest_name")).isEqualTo("2026 平台测试赛");
            assertThat(((Number) summary.get("total_participants")).longValue()).isEqualTo(3L);
            assertThat(((Number) summary.get("assigned_count")).longValue()).isEqualTo(3L);
            assertThat(((Number) summary.get("room_count")).intValue()).isEqualTo(2);
            assertThat((List<String>) summary.get("room_names"))
                    .containsExactlyInAnyOrder(fx.roomA().getName(), fx.roomB().getName());

            // 2. 赛前（OJ 404）仍支持导入临时 CSV 覆盖本会话座位表
            String csv = "账号,队名,机房,座号\n"
                    + "team_official,正式队一," + fx.roomB().getName() + ",10\n";
            Map<String, Object> importRes = liveTrackerService.importSeatMapFromPayload(
                    session.getId(), Map.of("text", csv));
            assertThat(((Number) importRes.get("matched_count")).intValue()).isGreaterThanOrEqualTo(1);

            Map<String, Object> overriddenState = liveTrackerService.getSessionState(session.getId());
            assertThat(overriddenState.get("dataset_has_oj_data")).isEqualTo(false);
            assertThat(overriddenState.get("has_custom_seat_map")).isEqualTo(true);
            LiveTrackerDataset overriddenDs = (LiveTrackerDataset) overriddenState.get("dataset");
            LiveTrackerDataset.TeamItem overriddenOfficial = overriddenDs.teams().stream()
                    .filter(t -> "team_official".equals(t.id())).findFirst().orElseThrow();
            assertThat(overriddenOfficial.roomName()).isEqualTo(fx.roomB().getName());
            assertThat(overriddenOfficial.seatNo()).isEqualTo(10);

            // 确认临时覆盖未篡改数据库原排座
            List<SeatAssignment> dbAssigns = seatAssignments.findByContestId(fx.contest().getId());
            assertThat(dbAssigns.stream().filter(a -> a.getSeatId().equals(fx.seatA1().getId())).count()).isEqualTo(1);

            // 3. 清空临时覆盖 -> 恢复使用平台排座（has_custom_seat_map=false）
            liveTrackerService.clearSeatMap(session.getId());
            Map<String, Object> restoredState = liveTrackerService.getSessionState(session.getId());
            assertThat(restoredState.get("dataset_has_oj_data")).isEqualTo(false);
            assertThat(restoredState.get("has_custom_seat_map")).isEqualTo(false);
            LiveTrackerDataset restoredDs = (LiveTrackerDataset) restoredState.get("dataset");
            LiveTrackerDataset.TeamItem restoredOfficial = restoredDs.teams().stream()
                    .filter(t -> "team_official".equals(t.id())).findFirst().orElseThrow();
            assertThat(restoredOfficial.roomName()).isEqualTo(fx.roomA().getName());
            assertThat(restoredOfficial.seatNo()).isEqualTo(1);
        } finally {
            fakeDj404.stop(0);
        }
    }
}

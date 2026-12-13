package com.contesthelper.service;

import com.contesthelper.config.AppProperties;
import com.contesthelper.controller.ContestsController;
import com.contesthelper.exception.GlobalExceptionHandler;
import com.contesthelper.model.Contest;
import com.contesthelper.model.ContestAccount;
import com.contesthelper.model.OjConfig;
import com.contesthelper.model.Registration;
import com.contesthelper.model.RegistrationForm;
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
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 统一分组默认评奖（单一真源）、历史非覆盖滚榜快照自愈、红线保护与配置联动独立自动化测试。
 */
@SpringBootTest
@ActiveProfiles("test")
class GroupedMedalDefaultPolicyTest {

    @Autowired private ContestsController contestsController;
    @Autowired private ContestRepository contestRepo;
    @Autowired private RegistrationFormRepository formRepo;
    @Autowired private RegistrationRepository regRepo;
    @Autowired private ContestAccountRepository accountRepo;
    @Autowired private OjConfigRepository ojConfigRepo;
    @Autowired private ContestScoreboardStoreService storeService;
    @Autowired private ScoreboardCacheService cacheService;
    @Autowired private PlatformRollcallService springRollcallService;
    @Autowired private AppProperties appProperties;
    @Autowired private ObjectMapper objectMapper;

    @MockitoSpyBean private OjScoreboardFactory ojScoreboardFactory;

    private MockMvc mockMvc;
    private final List<Long> createdContestIds = new ArrayList<>();
    private final List<Long> createdFormIds = new ArrayList<>();
    private final List<Long> createdOjIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        reset(ojScoreboardFactory);
        this.mockMvc = MockMvcBuilders.standaloneSetup(contestsController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                .build();
    }

    @AfterEach
    void tearDown() {
        for (Long cid : createdContestIds) {
            try {
                accountRepo.deleteByContestId(cid);
            } catch (Exception ignored) {
            }
            try {
                contestRepo.deleteById(cid);
            } catch (Exception ignored) {
            }
            cleanupContestDir(cid);
            try {
                springRollcallService.cleanupMemoryForContest(cid);
            } catch (Exception ignored) {
            }
        }
        createdContestIds.clear();
        for (Long fid : createdFormIds) {
            try {
                for (Registration r : regRepo.findByFormIdOrderByIdAsc(fid)) {
                    regRepo.deleteById(r.getId());
                }
            } catch (Exception ignored) {
            }
            try {
                formRepo.deleteById(fid);
            } catch (Exception ignored) {
            }
        }
        createdFormIds.clear();
        for (Long oid : createdOjIds) {
            try {
                ojConfigRepo.deleteById(oid);
            } catch (Exception ignored) {
            }
        }
        createdOjIds.clear();
    }

    private void cleanupContestDir(Long contestId) {
        Path dir = appProperties.dataDirPath().resolve(String.valueOf(contestId));
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    // ==================== 1. MedalPolicy 单一真源与边界不变量 ====================

    private static List<Map<String, Object>> buildTwoGroupPlusStarredRows() {
        // 关键对照数据集：
        // - 特邀打星 2 队（6 题，打星不占名次也不占分母）
        // - 云霄折桂 5 队（5~3 题，正式 rank 1..5）
        // - 镜月启航 5 队（2~1 题，正式 rank 6..10）
        // 若误退化为全场混排（10 队）：金1(y1) 银2(y2,y3) 铜3(y4,y5,j1) -> 镜月启航 0 金 0 银！
        // 若正确按分组独立评奖（每组 5 队 10/20/30 向上取整）：
        //   云霄折桂：金1(y1) 银1(y2) 铜2(y3,y4) 无(y5)
        //   镜月启航：金1(j1) 银1(j2) 铜2(j3,j4) 无(j5)
        //   特邀打星：全 null
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(row("s1", 0, 6, "特邀打星", true));
        rows.add(row("s2", 0, 6, "特邀打星", true));
        for (int i = 1; i <= 5; i++) {
            rows.add(row("y" + i, i, 6 - i, "云霄折桂", false));
        }
        for (int i = 1; i <= 5; i++) {
            rows.add(row("j" + i, 5 + i, i <= 3 ? 2 : 1, "镜月启航", false));
        }
        return rows;
    }

    private static Map<String, Object> row(String teamId, int rank, int solved, String group, boolean starred) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("team_id", teamId);
        r.put("rank", starred ? null : rank);
        r.put("num_solved", solved);
        r.put("total_time", Math.max(10, rank * 20));
        r.put("group", group);
        r.put("starred", starred);
        return r;
    }

    private static Map<String, Object> medalMap(List<Map<String, Object>> rows) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            out.put(String.valueOf(r.get("team_id")), r.get("medal"));
        }
        return out;
    }

    @Test
    @DisplayName("MedalPolicy：多正式组默认按组独立 10/20/30 向上取整；单组/无组默认全局；显式全局与全 0 严格尊重；空 groups 归一化")
    @SuppressWarnings("unchecked")
    void medalPolicyDefaultConfigAndExplicitOverrides() {
        List<Map<String, Object>> rows = buildTwoGroupPlusStarredRows();

        // 1. 提取正式组：忽略 starred 与空白，保序去重
        assertThat(MedalPolicy.extractOfficialGroupsFromRows(rows))
                .containsExactly("云霄折桂", "镜月启航");

        // 2. null 或空 Map + >=2 正式组 -> 默认分组评奖（不含打星组）
        Map<String, Object> effFromNull = MedalPolicy.resolveEffectiveConfig(null, List.of("云霄折桂", "镜月启航"));
        Map<String, Object> effFromEmpty = MedalPolicy.resolveEffectiveConfig(Map.of(), List.of("云霄折桂", "镜月启航"));
        assertThat(effFromNull).isEqualTo(effFromEmpty);
        assertThat(effFromNull.get("mode")).isEqualTo("percent");
        Map<String, Object> groups = (Map<String, Object>) effFromNull.get("groups");
        assertThat(groups).containsOnlyKeys("云霄折桂", "镜月启航");
        assertThat((Map<String, Object>) groups.get("镜月启航"))
                .containsEntry("gold", 10)
                .containsEntry("gold_max", 0)
                .containsEntry("silver", 20)
                .containsEntry("silver_max", 0)
                .containsEntry("bronze", 30)
                .containsEntry("bronze_max", 0);

        // MedalPolicy.calculate(rows, null) 自动按分组独立向上取整发牌
        Map<String, Object> groupedMedals = medalMap(MedalPolicy.calculate(rows, null));
        assertThat(groupedMedals.get("s1")).isNull();
        assertThat(groupedMedals.get("s2")).isNull();
        // 云霄折桂 5 队 -> ceil(0.5)=1 金, ceil(1.0)=1 银, ceil(1.5)=2 铜
        assertThat(groupedMedals.get("y1")).isEqualTo("gold");
        assertThat(groupedMedals.get("y2")).isEqualTo("silver");
        assertThat(groupedMedals.get("y3")).isEqualTo("bronze");
        assertThat(groupedMedals.get("y4")).isEqualTo("bronze");
        assertThat(groupedMedals.get("y5")).isNull();
        // 镜月启航 5 队 -> 独立评奖，j1 必须得金奖！
        assertThat(groupedMedals.get("j1")).isEqualTo("gold");
        assertThat(groupedMedals.get("j2")).isEqualTo("silver");
        assertThat(groupedMedals.get("j3")).isEqualTo("bronze");
        assertThat(groupedMedals.get("j4")).isEqualTo("bronze");
        assertThat(groupedMedals.get("j5")).isNull();

        // 3. 无分组、或仅 1 个非打星正式组（含 1 正式组 + 1 打星组）-> 保持全局 10/20/30（无 groups 键）
        assertThat(MedalPolicy.defaultConfig(null)).doesNotContainKey("groups");
        assertThat(MedalPolicy.defaultConfig(List.of())).doesNotContainKey("groups");
        assertThat(MedalPolicy.defaultConfig(List.of("镜月启航"))).doesNotContainKey("groups");
        List<Map<String, Object>> singleOfficialPlusStar = List.of(
                row("s1", 0, 5, "特邀打星", true),
                row("j1", 1, 4, "镜月启航", false),
                row("j2", 2, 3, "镜月启航", false)
        );
        assertThat(MedalPolicy.extractOfficialGroupsFromRows(singleOfficialPlusStar))
                .containsExactly("镜月启航");
        assertThat(MedalPolicy.resolveEffectiveConfig(null,
                MedalPolicy.extractOfficialGroupsFromRows(singleOfficialPlusStar)))
                .doesNotContainKey("groups");

        // 4. 显式配置了全局混排（非空 medalConfig 且无 groups）-> 绝不自动改成按组评奖
        Map<String, Object> explicitGlobal = Map.of("mode", "percent", "gold", 10, "silver", 20, "bronze", 30);
        Map<String, Object> resolvedGlobal = MedalPolicy.resolveEffectiveConfig(
                explicitGlobal, List.of("云霄折桂", "镜月启航"));
        assertThat(resolvedGlobal).doesNotContainKey("groups");
        Map<String, Object> globalMedals = medalMap(MedalPolicy.calculate(rows, explicitGlobal));
        // 10 正式队混排：金1(y1) 银2(y2,y3) 铜3(y4,y5,j1)，j1 只能拿铜不是金
        assertThat(globalMedals.get("y1")).isEqualTo("gold");
        assertThat(globalMedals.get("y2")).isEqualTo("silver");
        assertThat(globalMedals.get("y3")).isEqualTo("silver");
        assertThat(globalMedals.get("y4")).isEqualTo("bronze");
        assertThat(globalMedals.get("y5")).isEqualTo("bronze");
        assertThat(globalMedals.get("j1")).isEqualTo("bronze");
        assertThat(globalMedals.get("j2")).isNull();

        // 5. 显式全 0 配额（percent 0/0/0 与 count 0/0/0）-> 严禁回退默认 10/20/30
        for (String mode : List.of("percent", "count")) {
            Map<String, Object> zeroCfg = Map.of("mode", mode, "gold", 0, "silver", 0, "bronze", 0);
            Map<String, Object> zeroMedals = medalMap(MedalPolicy.calculate(rows, zeroCfg));
            assertThat(zeroMedals.values()).containsOnly((Object) null);
        }

        // 6. 空 groups: {} 归一化为无 groups（全局）；configsEqual 忽略装箱差异与空 groups
        Map<String, Object> withEmptyGroups = new LinkedHashMap<>();
        withEmptyGroups.put("mode", "percent");
        withEmptyGroups.put("gold", 10L);
        withEmptyGroups.put("silver", 20L);
        withEmptyGroups.put("bronze", 30L);
        withEmptyGroups.put("groups", new LinkedHashMap<>());
        Map<String, Object> normalized = MedalPolicy.normalizeConfig(withEmptyGroups);
        assertThat(normalized).isNotNull().doesNotContainKey("groups");
        assertThat(MedalPolicy.configsEqual(explicitGlobal, withEmptyGroups)).isTrue();
        assertThat(MedalPolicy.configsEqual(effFromNull, explicitGlobal)).isFalse();
        // 空 groups: {} 算奖等价于全局混排
        assertThat(medalMap(MedalPolicy.calculate(rows, withEmptyGroups))).isEqualTo(globalMedals);
    }

    // ==================== 2. ScoreboardService.attachGroupsAndMedals ====================

    @Test
    @DisplayName("ScoreboardService.attachGroupsAndMedals：多正式组默认分组评奖（剔除打星组），单组保持全局，显式配置严格尊重")
    @SuppressWarnings("unchecked")
    void scoreboardServiceAttachGroupsAndMedalsRespectsGroupedDefaultAndExplicitConfigs() {
        ContestRepository cRepo = mock(ContestRepository.class);
        OjConfigRepository ojRepo = mock(OjConfigRepository.class);
        ContestAccountRepository caRepo = mock(ContestAccountRepository.class);
        RegistrationRepository rRepo = mock(RegistrationRepository.class);
        RegistrationFormRepository fRepo = mock(RegistrationFormRepository.class);
        GroupRoomMappingRepository gmRepo = mock(GroupRoomMappingRepository.class);
        SeatAssignmentRepository saRepo = mock(SeatAssignmentRepository.class);
        SeatRepository sRepo = mock(SeatRepository.class);
        OjScoreboardFactory factory = mock(OjScoreboardFactory.class);

        ScoreboardService svc = new ScoreboardService(
                cRepo, ojRepo, caRepo, rRepo, fRepo, gmRepo, saRepo, sRepo, factory);

        RegistrationForm form = new RegistrationForm();
        form.setId(20L);
        form.setSourceGroups(new LinkedHashMap<>(Map.of(
                "src_y", "云霄折桂",
                "src_j", "镜月启航",
                "src_s", "特邀打星"
        )));
        form.setStarredGroups(new ArrayList<>(List.of("特邀打星")));

        List<ContestAccount> accounts = new ArrayList<>();
        List<Registration> regs = new ArrayList<>();
        long regId = 1000L;
        for (String[] pair : List.of(
                new String[]{"s1", "src_s"}, new String[]{"s2", "src_s"},
                new String[]{"y1", "src_y"}, new String[]{"y2", "src_y"}, new String[]{"y3", "src_y"},
                new String[]{"y4", "src_y"}, new String[]{"y5", "src_y"},
                new String[]{"j1", "src_j"}, new String[]{"j2", "src_j"}, new String[]{"j3", "src_j"},
                new String[]{"j4", "src_j"}, new String[]{"j5", "src_j"})) {
            long id = regId++;
            ContestAccount acc = new ContestAccount();
            acc.setAccountType("contest");
            acc.setUsername(pair[0]);
            acc.setRegistrationId(id);
            accounts.add(acc);

            Registration r = new Registration();
            r.setId(id);
            r.setSource(pair[1]);
            regs.add(r);
        }

        when(gmRepo.findByContestId(1L)).thenReturn(List.of());
        when(fRepo.findById(20L)).thenReturn(Optional.of(form));
        when(caRepo.findByContestId(1L)).thenReturn(accounts);
        when(rRepo.findAllById(any())).thenReturn(regs);

        // A. medalConfig == null + 2 正式组 + 1 打星组 -> 默认分组评奖
        Contest contest = new Contest();
        contest.setId(1L);
        contest.setFormId(20L);
        contest.setMedalConfig(null);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("rows", rawScoreboardRowsWithoutGroup());
        svc.attachGroupsAndMedals(contest, data, null);

        Map<String, Object> effectiveCfg = (Map<String, Object>) data.get("medal_config");
        assertThat(effectiveCfg).containsKey("groups");
        Map<String, Object> cfgGroups = (Map<String, Object>) effectiveCfg.get("groups");
        assertThat(cfgGroups).containsOnlyKeys("云霄折桂", "镜月启航");

        Map<String, Object> outMedals = medalMap((List<Map<String, Object>>) data.get("rows"));
        assertThat(outMedals.get("s1")).isNull();
        assertThat(outMedals.get("y1")).isEqualTo("gold");
        assertThat(outMedals.get("j1")).isEqualTo("gold");
        // 打星队 rank 置 null，正式队从 1 连续排到 10
        List<Map<String, Object>> outRows = (List<Map<String, Object>>) data.get("rows");
        assertThat(outRows.get(0).get("starred")).isEqualTo(true);
        assertThat(outRows.get(0).get("rank")).isNull();
        assertThat(outRows.get(2).get("rank")).isEqualTo(1);

        // B. 显式全局混排 -> 绝不改成按组评奖
        contest.setMedalConfig(Map.of("mode", "percent", "gold", 10, "silver", 20, "bronze", 30));
        Map<String, Object> dataGlobal = new LinkedHashMap<>();
        dataGlobal.put("rows", rawScoreboardRowsWithoutGroup());
        svc.attachGroupsAndMedals(contest, dataGlobal, null);
        assertThat((Map<String, Object>) dataGlobal.get("medal_config")).doesNotContainKey("groups");
        assertThat(medalMap((List<Map<String, Object>>) dataGlobal.get("rows")).get("j1")).isEqualTo("bronze");

        // C. 仅 1 正式组 + 1 打星组且 medalConfig == null -> 保持全局（无 groups）
        form.setSourceGroups(new LinkedHashMap<>(Map.of("src_y", "云霄折桂", "src_s", "特邀打星")));
        contest.setMedalConfig(null);
        List<Map<String, Object>> singleGroupRows = new ArrayList<>();
        singleGroupRows.add(rawRowWithoutGroup("s1", 1, 6, 100));
        singleGroupRows.add(rawRowWithoutGroup("y1", 2, 5, 120));
        singleGroupRows.add(rawRowWithoutGroup("y2", 3, 4, 150));
        Map<String, Object> dataSingle = new LinkedHashMap<>();
        dataSingle.put("rows", singleGroupRows);
        svc.attachGroupsAndMedals(contest, dataSingle, null);
        assertThat((Map<String, Object>) dataSingle.get("medal_config")).doesNotContainKey("groups");
    }

    private static List<Map<String, Object>> rawScoreboardRowsWithoutGroup() {
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(rawRowWithoutGroup("s1", 1, 6, 100));
        rows.add(rawRowWithoutGroup("s2", 2, 6, 110));
        for (int i = 1; i <= 5; i++) {
            rows.add(rawRowWithoutGroup("y" + i, 2 + i, 6 - i, 100 + i * 10));
        }
        for (int i = 1; i <= 5; i++) {
            rows.add(rawRowWithoutGroup("j" + i, 7 + i, i <= 3 ? 2 : 1, 200 + i * 10));
        }
        return rows;
    }

    private static Map<String, Object> rawRowWithoutGroup(String teamId, int rank, int solved, int penalty) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("rank", rank);
        r.put("team_id", teamId);
        r.put("team_name", "Team-" + teamId);
        r.put("organization", "东华大学");
        r.put("num_solved", solved);
        r.put("total_time", penalty);
        r.put("problems", List.of());
        return r;
    }

    // ==================== 3. RollcallSnapshotBuilder ====================

    @Test
    @DisplayName("RollcallSnapshotBuilder：多正式组（含打星组）未配 medalConfig 默认分组评奖，显式全局保持全局")
    @SuppressWarnings("unchecked")
    void rollcallSnapshotBuilderUsesGroupedDefaultWhenUnconfigured() {
        RollcallDataAssembler assembler = new RollcallDataAssembler(new ObjectMapper());
        ScoreboardService sb = new ScoreboardService(null, null, null, null, null, null, null, null, null);
        String ndjson = buildTwoGroupPlusStarredNdjson("2026 新生赛");

        // 1. medalConfig == null -> 自动按 2 正式组独立发牌（不含打星组）
        Contest c = new Contest();
        c.setName("2026 新生赛");
        c.setMedalConfig(null);

        var res = RollcallSnapshotBuilder.assemble(assembler, sb, ndjson, c);
        Map<String, Object> meta = (Map<String, Object>) res.data().get("meta");
        Map<String, Object> medalCfg = (Map<String, Object>) meta.get("medalConfig");
        assertThat((Map<String, Object>) medalCfg.get("groups")).containsOnlyKeys("云霄折桂", "镜月启航");

        Map<String, Object> medalsByTeam = (Map<String, Object>) meta.get("medalsByTeam");
        assertThat(medalsByTeam.get("s1")).isNull();
        assertThat(medalsByTeam.get("y1")).isEqualTo("gold");
        assertThat(medalsByTeam.get("j1")).isEqualTo("gold");
        Map<String, Object> medalCounts = (Map<String, Object>) meta.get("medals");
        // 每组 5 队：1 金 1 银 2 铜 -> 两组总计 2 金 2 银 4 铜
        assertThat(medalCounts).containsEntry("gold", 2).containsEntry("silver", 2).containsEntry("bronze", 4);

        // 2. 显式全局混排 -> 10 正式队混排：1 金 2 银 3 铜
        c.setMedalConfig(Map.of("mode", "percent", "gold", 10, "silver", 20, "bronze", 30));
        var resGlobal = RollcallSnapshotBuilder.assemble(assembler, sb, ndjson, c);
        Map<String, Object> metaGlobal = (Map<String, Object>) resGlobal.data().get("meta");
        assertThat((Map<String, Object>) metaGlobal.get("medalConfig")).doesNotContainKey("groups");
        assertThat((Map<String, Object>) metaGlobal.get("medals"))
                .containsEntry("gold", 1).containsEntry("silver", 2).containsEntry("bronze", 3);
        assertThat(((Map<String, Object>) metaGlobal.get("medalsByTeam")).get("j1")).isEqualTo("bronze");
    }

    // ==================== 4. PlatformRollcallService 同步、自愈、防抖与红线 ====================

    private static final class IsolatedRollcallEnv {
        final Path root;
        final ObjectMapper snakeMapper;
        final ContestRepository contestRepo;
        final OjConfigRepository ojRepo;
        final ScoreboardService scoreboardService;
        final DomjudgeClient domjudgeClient;
        final ContestArchiveService archiveService;
        final OjDirectRollcallService directService;
        final PlatformRollcallService service;
        final OjConfig oj;

        IsolatedRollcallEnv(Path tempDir) {
            this.root = tempDir;
            AppProperties props = new AppProperties();
            props.setDataDir(tempDir.toString());

            this.snakeMapper = new ObjectMapper();
            this.snakeMapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

            this.contestRepo = mock(ContestRepository.class);
            this.ojRepo = mock(OjConfigRepository.class);
            this.scoreboardService = mock(ScoreboardService.class);
            this.domjudgeClient = mock(DomjudgeClient.class);
            this.archiveService = mock(ContestArchiveService.class);

            ObjectMapper plainMapper = new ObjectMapper();
            RollcallSlotService slotService = new RollcallSlotService(props, plainMapper);
            this.directService = new OjDirectRollcallService(
                    ojRepo, domjudgeClient, new RollcallDataAssembler(plainMapper), slotService, plainMapper);
            this.service = new PlatformRollcallService(
                    contestRepo, ojRepo, scoreboardService, directService, archiveService, props, snakeMapper);

            this.oj = OjConfig.builder()
                    .id(10L)
                    .name("校内 DOMjudge")
                    .baseUrl("http://127.0.0.1:18080/domjudge")
                    .username("admin")
                    .password("secret")
                    .ojType("domjudge")
                    .isActive(true)
                    .build();
            when(ojRepo.findById(10L)).thenReturn(Optional.of(oj));
            when(ojRepo.findAll()).thenReturn(List.of(oj));
        }

        Path resolverDir(Long contestId) {
            return root.resolve(String.valueOf(contestId)).resolve("resolver");
        }
    }

    private static Contest newUnconfiguredContest(Long id, String name, String status) {
        Contest c = new Contest();
        c.setId(id);
        c.setName(name);
        c.setPrefix("G" + id);
        c.setStatus(status);
        c.setFormId(1L);
        c.setOjConfigId(10L);
        c.setOjContestId("dj" + id);
        c.setFreezeDuration("1:00:00");
        c.setMedalConfig(null);
        return c;
    }

    private static DomjudgeContestSnapshotFetcher.DomjudgeContestRawSnapshot buildTwoGroupRawSnapshot(
            String ojCid, String contestName, boolean includeExtraZeroTeamOfficialGroup) {
        Map<String, Object> contestMeta = Map.of(
                "id", ojCid,
                "name", contestName,
                "formal_name", contestName,
                "start_time", "2026-12-10T09:00:00+08:00",
                "duration", "5:00:00.000",
                "scoreboard_freeze_duration", "1:00:00.000",
                "penalty_time", 20
        );
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("started", "2026-12-10T09:00:00+08:00");
        state.put("frozen", "2026-12-10T13:00:00+08:00");
        state.put("ended", "2026-12-10T14:00:00+08:00");
        state.put("finalized", null);

        List<Map<String, Object>> jtypes = List.of(
                Map.of("id", "AC", "solved", true, "penalty", false),
                Map.of("id", "WA", "solved", false, "penalty", true)
        );
        List<Map<String, Object>> groups = new ArrayList<>();
        groups.add(Map.of("id", "g-yunxiao", "name", "云霄折桂", "sortorder", 0, "hidden", false));
        groups.add(Map.of("id", "g-jingyue", "name", "镜月启航", "sortorder", 0, "hidden", false));
        groups.add(Map.of("id", "g-star", "name", "特邀打星", "sortorder", 1, "hidden", false));
        if (includeExtraZeroTeamOfficialGroup) {
            groups.add(Map.of("id", "g-empty", "name", "空正式组", "sortorder", 0, "hidden", false));
        }
        groups.add(Map.of("id", "g-jury", "name", "Jury", "sortorder", 99, "hidden", true));

        List<Map<String, Object>> problems = List.of(
                Map.of("id", "p1", "label", "A", "name", "P1", "ordinal", 1),
                Map.of("id", "p2", "label", "B", "name", "P2", "ordinal", 2),
                Map.of("id", "p3", "label", "C", "name", "P3", "ordinal", 3),
                Map.of("id", "p4", "label", "D", "name", "P4", "ordinal", 4),
                Map.of("id", "p5", "label", "E", "name", "P5", "ordinal", 5),
                Map.of("id", "p6", "label", "F", "name", "P6", "ordinal", 6)
        );

        List<Map<String, Object>> teams = new ArrayList<>();
        List<Map<String, Object>> subs = new ArrayList<>();
        List<Map<String, Object>> juds = new ArrayList<>();

        teams.add(Map.of("id", "s1", "name", "特邀强队", "group_ids", List.of("g-star")));
        for (int p = 1; p <= 6; p++) {
            addAc(subs, juds, "s1", "p" + p, "0:" + String.format("%02d", 10 + p) + ":00.000");
        }
        for (int i = 1; i <= 5; i++) {
            String tid = "y" + i;
            teams.add(Map.of("id", tid, "name", "云霄队" + i, "group_ids", List.of("g-yunxiao")));
            int solved = 6 - i; // 5..1
            for (int p = 1; p <= solved; p++) {
                addAc(subs, juds, tid, "p" + p, "0:" + String.format("%02d", 20 + i * 2 + p) + ":00.000");
            }
        }
        for (int i = 1; i <= 5; i++) {
            String tid = "j" + i;
            teams.add(Map.of("id", tid, "name", "镜月队" + i, "group_ids", List.of("g-jingyue")));
            int solved = i <= 3 ? 2 : 1;
            for (int p = 1; p <= solved; p++) {
                addAc(subs, juds, tid, "p" + p, "1:" + String.format("%02d", 10 + i * 3 + p) + ":00.000");
            }
        }
        teams.add(Map.of("id", "t_jury", "name", "裁判队", "group_ids", List.of("g-jury")));

        return new DomjudgeContestSnapshotFetcher.DomjudgeContestRawSnapshot(
                "http://127.0.0.1:18080/domjudge",
                ojCid,
                Instant.now(),
                contestMeta,
                state,
                jtypes,
                List.of(),
                groups,
                problems,
                teams,
                subs,
                juds
        );
    }

    private static void addAc(List<Map<String, Object>> subs, List<Map<String, Object>> juds,
                              String tid, String pid, String time) {
        String sid = "sub_" + tid + "_" + pid;
        subs.add(Map.of("id", sid, "team_id", tid, "problem_id", pid, "contest_time", time));
        juds.add(Map.of("id", "j_" + sid, "submission_id", sid, "judgement_type_id", "AC", "valid", true));
    }

    private static String buildTwoGroupPlusStarredNdjson(String title) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"type\":\"contest\",\"id\":\"c1\",\"data\":{\"id\":\"c1\",\"name\":\"")
                .append(title)
                .append("\",\"duration\":\"5:00:00.000\",\"scoreboard_freeze_duration\":\"1:00:00.000\",\"penalty_time\":20}}\n");
        sb.append("{\"type\":\"state\",\"data\":{\"started\":\"2026-12-10T09:00:00+08:00\",\"frozen\":\"2026-12-10T13:00:00+08:00\",\"ended\":\"2026-12-10T14:00:00+08:00\",\"finalized\":\"2026-12-10T14:10:00+08:00\"}}\n");
        sb.append("{\"type\":\"judgement-types\",\"id\":\"AC\",\"data\":{\"id\":\"AC\",\"solved\":true,\"penalty\":false}}\n");
        sb.append("{\"type\":\"groups\",\"id\":\"g-yunxiao\",\"data\":{\"id\":\"g-yunxiao\",\"name\":\"云霄折桂\",\"sortorder\":0,\"hidden\":false}}\n");
        sb.append("{\"type\":\"groups\",\"id\":\"g-jingyue\",\"data\":{\"id\":\"g-jingyue\",\"name\":\"镜月启航\",\"sortorder\":0,\"hidden\":false}}\n");
        sb.append("{\"type\":\"groups\",\"id\":\"g-star\",\"data\":{\"id\":\"g-star\",\"name\":\"特邀打星\",\"sortorder\":1,\"hidden\":false,\"starred\":true}}\n");
        for (int p = 1; p <= 6; p++) {
            char label = (char) ('A' + p - 1);
            sb.append("{\"type\":\"problems\",\"id\":\"p").append(p)
                    .append("\",\"data\":{\"id\":\"p").append(p)
                    .append("\",\"label\":\"").append(label)
                    .append("\",\"name\":\"P").append(p).append("\",\"ordinal\":").append(p).append("}}\n");
        }
        sb.append("{\"type\":\"teams\",\"id\":\"s1\",\"data\":{\"id\":\"s1\",\"name\":\"特邀强队\",\"group_ids\":[\"g-star\"],\"starred\":true}}\n");
        for (int p = 1; p <= 6; p++) {
            sb.append("{\"type\":\"submissions\",\"id\":\"s_s1_").append(p)
                    .append("\",\"data\":{\"id\":\"s_s1_").append(p)
                    .append("\",\"team_id\":\"s1\",\"problem_id\":\"p").append(p)
                    .append("\",\"contest_time\":\"0:").append(String.format("%02d", 10 + p)).append(":00.000\"}}\n");
            sb.append("{\"type\":\"judgements\",\"id\":\"j_s1_").append(p)
                    .append("\",\"data\":{\"id\":\"j_s1_").append(p)
                    .append("\",\"submission_id\":\"s_s1_").append(p).append("\",\"judgement_type_id\":\"AC\"}}\n");
        }
        for (int i = 1; i <= 5; i++) {
            String tid = "y" + i;
            sb.append("{\"type\":\"teams\",\"id\":\"").append(tid)
                    .append("\",\"data\":{\"id\":\"").append(tid)
                    .append("\",\"name\":\"云霄队").append(i).append("\",\"group_ids\":[\"g-yunxiao\"]}}\n");
            for (int p = 1; p <= 6 - i; p++) {
                String sid = "s_" + tid + "_" + p;
                sb.append("{\"type\":\"submissions\",\"id\":\"").append(sid)
                        .append("\",\"data\":{\"id\":\"").append(sid)
                        .append("\",\"team_id\":\"").append(tid).append("\",\"problem_id\":\"p").append(p)
                        .append("\",\"contest_time\":\"0:").append(String.format("%02d", 20 + i * 2 + p)).append(":00.000\"}}\n");
                sb.append("{\"type\":\"judgements\",\"id\":\"j_").append(sid)
                        .append("\",\"data\":{\"id\":\"j_").append(sid)
                        .append("\",\"submission_id\":\"").append(sid).append("\",\"judgement_type_id\":\"AC\"}}\n");
            }
        }
        for (int i = 1; i <= 5; i++) {
            String tid = "j" + i;
            sb.append("{\"type\":\"teams\",\"id\":\"").append(tid)
                    .append("\",\"data\":{\"id\":\"").append(tid)
                    .append("\",\"name\":\"镜月队").append(i).append("\",\"group_ids\":[\"g-jingyue\"]}}\n");
            int solved = i <= 3 ? 2 : 1;
            for (int p = 1; p <= solved; p++) {
                String sid = "s_" + tid + "_" + p;
                sb.append("{\"type\":\"submissions\",\"id\":\"").append(sid)
                        .append("\",\"data\":{\"id\":\"").append(sid)
                        .append("\",\"team_id\":\"").append(tid).append("\",\"problem_id\":\"p").append(p)
                        .append("\",\"contest_time\":\"1:").append(String.format("%02d", 10 + i * 3 + p)).append(":00.000\"}}\n");
                sb.append("{\"type\":\"judgements\",\"id\":\"j_").append(sid)
                        .append("\",\"data\":{\"id\":\"j_").append(sid)
                        .append("\",\"submission_id\":\"").append(sid).append("\",\"judgement_type_id\":\"AC\"}}\n");
            }
        }
        return sb.toString();
    }

    @Test
    @DisplayName("PlatformRollcallService：多正式组同步默认分组并隔离打星/0人空组/隐藏组；单正式组+0人空组不误判多轨")
    @SuppressWarnings("unchecked")
    void platformRollcallDefaultsToGroupedAndExcludesEmptyStarredHiddenGroups(@TempDir Path tmp) {
        IsolatedRollcallEnv env = new IsolatedRollcallEnv(tmp);

        // 场景 A：2 个有队正式组 + 1 打星组 + 1 个 0 人空正式组 + 1 隐藏 Jury 组
        Contest multi = newUnconfiguredContest(301L, "2026 双轨新生赛", "running");
        when(env.contestRepo.findById(301L)).thenReturn(Optional.of(multi));
        when(env.scoreboardService.buildTeamGroupMapping(any(), anyList()))
                .thenReturn(new ScoreboardService.TeamGroupMapping(List.of(), Map.of()));
        when(env.scoreboardService.getStarredGroups(any())).thenReturn(Set.of("特邀打星"));

        var snapMulti = buildTwoGroupRawSnapshot("dj301", "2026 双轨新生赛", true);
        boolean written = env.service.ingestExternalRawSnapshot(301L, snapMulti, "live_tracker");
        assertThat(written).isTrue();

        PlatformRollcallService.PlatformRollcallContent content = env.service.getContestRollcall(301L);
        Map<String, Object> dataMeta = (Map<String, Object>) content.data().get("meta");
        Map<String, Object> medalCfg = (Map<String, Object>) dataMeta.get("medalConfig");
        assertThat((Map<String, Object>) medalCfg.get("groups")).containsOnlyKeys("云霄折桂", "镜月启航");

        Map<String, Object> summaryMedal = (Map<String, Object>) content.meta().defaultRuleSummary().get("medal_config");
        assertThat((Map<String, Object>) summaryMedal.get("groups")).containsOnlyKeys("云霄折桂", "镜月启航");

        Map<String, Object> medalsByTeam = (Map<String, Object>) dataMeta.get("medalsByTeam");
        assertThat(medalsByTeam.get("s1")).isNull();
        assertThat(medalsByTeam.get("y1")).isEqualTo("gold");
        assertThat(medalsByTeam.get("j1")).isEqualTo("gold");

        // 场景 B：1 个有队正式组 + 1 个 0 人空正式组 -> 不能误判为多轨赛（无 groups）
        Contest singlePlusEmpty = newUnconfiguredContest(302L, "2026 单轨含空组赛", "running");
        when(env.contestRepo.findById(302L)).thenReturn(Optional.of(singlePlusEmpty));
        var snapSingle = new DomjudgeContestSnapshotFetcher.DomjudgeContestRawSnapshot(
                "http://127.0.0.1:18080/domjudge", "dj302", Instant.now(),
                Map.of("id", "dj302", "name", "单轨赛", "duration", "5:00:00.000",
                        "scoreboard_freeze_duration", "1:00:00.000", "penalty_time", 20),
                Map.of("started", "2026-12-10T09:00:00+08:00"),
                List.of(Map.of("id", "AC", "solved", true, "penalty", false)),
                List.of(),
                List.of(
                        Map.of("id", "g-only", "name", "正式组", "sortorder", 0, "hidden", false),
                        Map.of("id", "g-zero", "name", "零人空组", "sortorder", 0, "hidden", false),
                        Map.of("id", "g-star", "name", "特邀打星", "sortorder", 1, "hidden", false)
                ),
                List.of(Map.of("id", "p1", "label", "A", "name", "A", "ordinal", 1)),
                List.of(
                        Map.of("id", "t1", "name", "正式队1", "group_ids", List.of("g-only")),
                        Map.of("id", "t2", "name", "打星队1", "group_ids", List.of("g-star"))
                ),
                List.of(Map.of("id", "sub1", "team_id", "t1", "problem_id", "p1", "contest_time", "0:15:00.000")),
                List.of(Map.of("id", "j1", "submission_id", "sub1", "judgement_type_id", "AC", "valid", true))
        );
        assertThat(env.service.ingestExternalRawSnapshot(302L, snapSingle, "live_tracker")).isTrue();
        PlatformRollcallService.PlatformRollcallContent cSingle = env.service.getContestRollcall(302L);
        Map<String, Object> singleMedalCfg = (Map<String, Object>) ((Map<String, Object>) cSingle.data().get("meta")).get("medalConfig");
        assertThat(singleMedalCfg).doesNotContainKey("groups");
    }

    @Test
    @DisplayName("PlatformRollcallService：老快照（含 rawFeed 与缺失 rawFeed）纯离线自愈为分组评奖并递增 revision，再读幂等")
    @SuppressWarnings("unchecked")
    void legacyNonOverrideSnapshotAutoHealsOnReadAndRemainsIdempotent(@TempDir Path tmp) throws Exception {
        IsolatedRollcallEnv env = new IsolatedRollcallEnv(tmp);
        Contest c = newUnconfiguredContest(310L, "2026 老快照自愈赛", "finished");
        when(env.contestRepo.findById(310L)).thenReturn(Optional.of(c));
        when(env.scoreboardService.getStarredGroups(any())).thenReturn(Set.of("特邀打星"));

        String rawNdjson = buildTwoGroupPlusStarredNdjson("2026 老快照自愈赛");
        // 用旧版错误全局 10/20/30 配置构建一份「脏老快照」落盘
        Map<String, Object> legacyGlobalMedal = Map.of("mode", "percent", "gold", 10, "silver", 20, "bronze", 30);
        RollcallDataAssembler.AssembleResult legacyAssembled = env.directService.assembleWithRules(
                rawNdjson, "2026 老快照自愈赛",
                new OjDirectRollcallService.DirectRuleConfig(60, List.of(), legacyGlobalMedal), 0);
        // 确认脏快照里确实是错误全场混排（j1 拿铜而非金）
        Map<String, Object> legacyMedalsByTeam = (Map<String, Object>)
                ((Map<String, Object>) legacyAssembled.data().get("meta")).get("medalsByTeam");
        assertThat(legacyMedalsByTeam.get("j1")).isEqualTo("bronze");

        Map<String, Object> legacySummary = new LinkedHashMap<>();
        legacySummary.put("freeze_minutes", 60);
        legacySummary.put("medal_config", legacyGlobalMedal);
        legacySummary.put("groups", List.of(
                Map.of("id", "g-yunxiao", "name", "云霄折桂", "role", "official", "starred", false, "hidden", false, "team_count", 5),
                Map.of("id", "g-jingyue", "name", "镜月启航", "role", "official", "starred", false, "hidden", false, "team_count", 5),
                Map.of("id", "g-star", "name", "特邀打星", "role", "starred", "starred", true, "hidden", false, "team_count", 1)
        ));

        PlatformRollcallService.PlatformRollcallMeta legacyMeta = new PlatformRollcallService.PlatformRollcallMeta(
                310L, "2026 老快照自愈赛", "finished", true, 10L, "校内 DOMjudge", "dj310",
                true, "oj_sync", "2026-12-10T14:20:00+08:00",
                11, 6, 0, 0, true, 60, 60, false, 30, null,
                "2026-12-10T14:20:00+08:00", "2026-12-10T14:20:00+08:00", true, null,
                3L, true, false, null, legacySummary
        );

        Path dir = env.resolverDir(310L);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(PlatformRollcallService.RAW_FEED_FILE), rawNdjson, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve(PlatformRollcallService.SNAPSHOT_FILE),
                env.snakeMapper.writeValueAsString(new PlatformRollcallService.PlatformRollcallContent(legacyMeta, legacyAssembled.data())),
                StandardCharsets.UTF_8);

        // 第一次读取：纯离线自愈，revision 3 -> 4，奖牌修正为按组发牌（j1 得金）
        PlatformRollcallService.PlatformRollcallContent healed1 = env.service.getContestRollcall(310L);
        assertThat(healed1.meta().dataRevision()).isEqualTo(4L);
        assertThat(healed1.meta().hasRuleOverride()).isFalse();
        Map<String, Object> healedMeta = (Map<String, Object>) healed1.data().get("meta");
        Map<String, Object> healedMedalCfg = (Map<String, Object>) healedMeta.get("medalConfig");
        assertThat((Map<String, Object>) healedMedalCfg.get("groups")).containsOnlyKeys("云霄折桂", "镜月启航");
        Map<String, Object> healedMedals = (Map<String, Object>) healedMeta.get("medalsByTeam");
        assertThat(healedMedals.get("y1")).isEqualTo("gold");
        assertThat(healedMedals.get("j1")).isEqualTo("gold");
        assertThat(healedMedals.get("s1")).isNull();

        // 第二次读取：幂等，revision 保持 4，不再重复递增
        PlatformRollcallService.PlatformRollcallContent healed2 = env.service.getContestRollcall(310L);
        assertThat(healed2.meta().dataRevision()).isEqualTo(4L);
        assertThat(((Map<String, Object>) healed2.data().get("meta")).get("medalsByTeam")).isEqualTo(healedMedals);

        // 极端兜底场景：老快照缺失 rollcall-raw-feed.ndjson，仍纯内存按终榜自愈并幂等
        Contest cNoRaw = newUnconfiguredContest(311L, "2026 无RawFeed老快照赛", "finished");
        when(env.contestRepo.findById(311L)).thenReturn(Optional.of(cNoRaw));
        Path dirNoRaw = env.resolverDir(311L);
        Files.createDirectories(dirNoRaw);
        PlatformRollcallService.PlatformRollcallMeta noRawMeta = new PlatformRollcallService.PlatformRollcallMeta(
                311L, "2026 无RawFeed老快照赛", "finished", true, 10L, "校内 DOMjudge", "dj311",
                true, "oj_sync", "2026-12-10T14:20:00+08:00",
                11, 6, 0, 0, true, 60, 60, false, 30, null,
                "2026-12-10T14:20:00+08:00", "2026-12-10T14:20:00+08:00", true, null,
                5L, false, false, null, legacySummary
        );
        Files.writeString(dirNoRaw.resolve(PlatformRollcallService.SNAPSHOT_FILE),
                env.snakeMapper.writeValueAsString(new PlatformRollcallService.PlatformRollcallContent(noRawMeta, legacyAssembled.data())),
                StandardCharsets.UTF_8);

        PlatformRollcallService.PlatformRollcallContent noRawHealed1 = env.service.getContestRollcall(311L);
        assertThat(noRawHealed1.meta().dataRevision()).isEqualTo(6L);
        assertThat(((Map<String, Object>) ((Map<String, Object>) noRawHealed1.data().get("meta")).get("medalsByTeam")).get("j1"))
                .isEqualTo("gold");
        PlatformRollcallService.PlatformRollcallContent noRawHealed2 = env.service.getContestRollcall(311L);
        assertThat(noRawHealed2.meta().dataRevision()).isEqualTo(6L);

        // 全程 0 次调用 OJ
        verifyNoInteractions(env.domjudgeClient);
    }

    @Test
    @DisplayName("PlatformRollcallService 红线保护：has_rule_override==true 与 archived/archiving 绝不被覆盖")
    @SuppressWarnings("unchecked")
    void ruleOverrideAndArchivedStatesAreStrictlyProtected(@TempDir Path tmp) throws Exception {
        IsolatedRollcallEnv env = new IsolatedRollcallEnv(tmp);
        Contest c = newUnconfiguredContest(320L, "2026 临时调参保护赛", "running");
        when(env.contestRepo.findById(320L)).thenReturn(Optional.of(c));
        when(env.scoreboardService.buildTeamGroupMapping(any(), anyList()))
                .thenReturn(new ScoreboardService.TeamGroupMapping(List.of(), Map.of()));
        when(env.scoreboardService.getStarredGroups(any())).thenReturn(Set.of("特邀打星"));

        var snap = buildTwoGroupRawSnapshot("dj320", "2026 临时调参保护赛", false);
        assertThat(env.service.ingestExternalRawSnapshot(320L, snap, "live_tracker")).isTrue(); // rev=1

        // 管理员在滚榜页手工临时调参：自定义标题 + 全局 count 1/0/0（has_rule_override=true）
        Map<String, Object> overrideMedal = Map.of("mode", "count", "gold", 1, "silver", 0, "bronze", 0);
        Map<String, Object> overrideRes = env.service.updateRuleOverride(
                320L, true, "现场临时展演标题", 30, List.of(), true, overrideMedal);
        PlatformRollcallService.PlatformRollcallMeta overriddenMeta =
                (PlatformRollcallService.PlatformRollcallMeta) overrideRes.get("meta");
        assertThat(overriddenMeta.hasRuleOverride()).isTrue();
        assertThat(overriddenMeta.dataRevision()).isEqualTo(2L);

        // 1. 即使比赛配置变动，getContestRollcall 绝不触发自愈、不覆盖用户调参
        c.setMedalConfig(Map.of("mode", "count", "gold", 3, "silver", 3, "bronze", 3));
        PlatformRollcallService.PlatformRollcallContent readAfterChange = env.service.getContestRollcall(320L);
        assertThat(readAfterChange.meta().dataRevision()).isEqualTo(2L);
        assertThat(readAfterChange.meta().hasRuleOverride()).isTrue();
        assertThat(readAfterChange.meta().ruleOverride().get("title")).isEqualTo("现场临时展演标题");
        Map<String, Object> readMedals = (Map<String, Object>)
                ((Map<String, Object>) readAfterChange.data().get("meta")).get("medalsByTeam");
        assertThat(readMedals.get("y1")).isEqualTo("gold");
        assertThat(readMedals.get("j1")).isNull();

        // 2. refreshDefaultRollcallAfterConfigChange 对 has_rule_override==true 必须返回 false 且不改快照
        assertThat(env.service.refreshDefaultRollcallAfterConfigChange(c)).isFalse();
        assertThat(env.service.getContestRollcall(320L).meta().dataRevision()).isEqualTo(2L);

        // 3. ingestExternalRawSnapshot（即使 rawFeed 发生实质变化）必须完整保留 rule_override
        var snapWithNewSub = buildTwoGroupRawSnapshot("dj320", "2026 临时调参保护赛", true); // 多了一个组导致 rawFeed SHA 变化
        assertThat(env.service.ingestExternalRawSnapshot(320L, snapWithNewSub, "live_tracker")).isTrue(); // rev=3
        PlatformRollcallService.PlatformRollcallContent afterIngest = env.service.getContestRollcall(320L);
        assertThat(afterIngest.meta().dataRevision()).isEqualTo(3L);
        assertThat(afterIngest.meta().hasRuleOverride()).isTrue();
        assertThat(afterIngest.meta().ruleOverride().get("title")).isEqualTo("现场临时展演标题");
        assertThat(afterIngest.meta().freezeMinutes()).isEqualTo(30);
        Map<String, Object> afterIngestMedals = (Map<String, Object>)
                ((Map<String, Object>) afterIngest.data().get("meta")).get("medalsByTeam");
        assertThat(afterIngestMedals.get("y1")).isEqualTo("gold");
        assertThat(afterIngestMedals.get("j1")).isNull();

        // 4. archived / archiving 比赛：绝不触碰归档文件，refresh 与 ingest 均直接返回 false
        for (String st : List.of("archived", "archiving")) {
            long cid = "archived".equals(st) ? 321L : 322L;
            Contest arch = newUnconfiguredContest(cid, "归档保护-" + st, st);
            when(env.contestRepo.findById(cid)).thenReturn(Optional.of(arch));

            Path archivePath = tmp.resolve(cid + "/archive/final.json");
            Files.createDirectories(archivePath.getParent());
            String sentinel = "{\"version\":1,\"saved_at\":\"2026-12-10T15:00:00+08:00\",\"rollcall\":{\"schema\":\"rollboard/1\",\"meta\":{\"title\":\"immutable\"},\"teams\":[],\"problems\":[],\"frozen\":{},\"submissions\":[]}}";
            Files.writeString(archivePath, sentinel, StandardCharsets.UTF_8);

            assertThat(env.service.refreshDefaultRollcallAfterConfigChange(arch)).isFalse();
            assertThat(env.service.ingestExternalRawSnapshot(cid, snap, "live_tracker")).isFalse();
            assertThat(Files.readString(archivePath, StandardCharsets.UTF_8)).isEqualTo(sentinel);
            assertThat(env.resolverDir(cid).resolve(PlatformRollcallService.SNAPSHOT_FILE)).doesNotExist();
        }
    }

    @Test
    @DisplayName("PlatformRollcallService.ingestExternalRawSnapshot：未漂移同 SHA 防抖跳过，默认奖牌漂移时同 SHA 必须重写")
    @SuppressWarnings("unchecked")
    void ingestExternalRawSnapshotRewritesOnDefaultPolicyDriftEvenWithIdenticalRawFeedSha(@TempDir Path tmp) {
        IsolatedRollcallEnv env = new IsolatedRollcallEnv(tmp);
        Contest c = newUnconfiguredContest(330L, "2026 同SHA漂移测试赛", "running");
        when(env.contestRepo.findById(330L)).thenReturn(Optional.of(c));
        when(env.scoreboardService.buildTeamGroupMapping(any(), anyList()))
                .thenReturn(new ScoreboardService.TeamGroupMapping(List.of(), Map.of()));
        when(env.scoreboardService.getStarredGroups(any())).thenReturn(Set.of("特邀打星"));

        var snap = buildTwoGroupRawSnapshot("dj330", "2026 同SHA漂移测试赛", false);

        // 1. 首次写入 -> rev=1，默认分组评奖（j1 金）
        assertThat(env.service.ingestExternalRawSnapshot(330L, snap, "live_tracker")).isTrue();
        PlatformRollcallService.PlatformRollcallContent v1 = env.service.getContestRollcall(330L);
        assertThat(v1.meta().dataRevision()).isEqualTo(1L);
        assertThat(((Map<String, Object>) ((Map<String, Object>) v1.data().get("meta")).get("medalsByTeam")).get("j1"))
                .isEqualTo("gold");

        // 2. 相同 snapshot 再写一次且无配置漂移 -> 防抖跳过返回 false，rev 保持 1
        assertThat(env.service.ingestExternalRawSnapshot(330L, snap, "live_tracker")).isFalse();
        assertThat(env.service.getContestRollcall(330L).meta().dataRevision()).isEqualTo(1L);

        // 3. 管理员把比赛 medalConfig 改为显式全局混排 -> 即使 snapshot（rawFeed SHA-256）完全不变，也必须重写！
        c.setMedalConfig(Map.of("mode", "percent", "gold", 10, "silver", 20, "bronze", 30));
        assertThat(env.service.ingestExternalRawSnapshot(330L, snap, "live_tracker")).isTrue();
        PlatformRollcallService.PlatformRollcallContent v2 = env.service.getContestRollcall(330L);
        assertThat(v2.meta().dataRevision()).isEqualTo(2L);
        Map<String, Object> v2Meta = (Map<String, Object>) v2.data().get("meta");
        assertThat((Map<String, Object>) v2Meta.get("medalConfig")).doesNotContainKey("groups");
        assertThat(((Map<String, Object>) v2Meta.get("medalsByTeam")).get("j1")).isEqualTo("bronze");

        // 4. 再次传入相同 snapshot -> 稳态恢复防抖返回 false，rev 保持 2
        assertThat(env.service.ingestExternalRawSnapshot(330L, snap, "live_tracker")).isFalse();
        assertThat(env.service.getContestRollcall(330L).meta().dataRevision()).isEqualTo(2L);
    }

    // ==================== 5. ResolverService live 模式统一分组默认评奖 ====================

    @Test
    @DisplayName("ResolverService：live 模式多正式组默认按组生成 awards（排除打星组），显式全局保持全场混排")
    @SuppressWarnings("unchecked")
    void resolverServiceUsesUnifiedGroupedDefaultPolicyWhenBuildingAwards(@TempDir Path tmp) throws Exception {
        AppProperties props = new AppProperties();
        props.setDataDir(tmp.toString());

        ContestRepository cRepo = mock(ContestRepository.class);
        ScoreboardService sb = new ScoreboardService(
                mock(ContestRepository.class), mock(OjConfigRepository.class),
                mock(ContestAccountRepository.class), mock(RegistrationRepository.class),
                mock(RegistrationFormRepository.class), mock(GroupRoomMappingRepository.class),
                mock(SeatAssignmentRepository.class), mock(SeatRepository.class),
                mock(OjScoreboardFactory.class));
        ScoreboardService sbSpy = org.mockito.Mockito.spy(sb);
        ScoreboardCacheService cacheSvc = mock(ScoreboardCacheService.class);
        EventFeedService feedSvc = mock(EventFeedService.class);

        ResolverService resolver = new ResolverService(props, cRepo, sbSpy, cacheSvc, feedSvc);

        Contest c = newUnconfiguredContest(401L, "Resolver 分组赛", "finished");
        when(cRepo.findById(401L)).thenReturn(Optional.of(c));

        Map<String, OjScoreboardBase.ScoreboardTeam> teams = new LinkedHashMap<>();
        List<OjScoreboardBase.ScoreboardRow> rows = new ArrayList<>();
        Map<String, String> teamGroupMap = new LinkedHashMap<>();

        teams.put("s1", new OjScoreboardBase.ScoreboardTeam("s1", "特邀队", "s1", "外校"));
        rows.add(new OjScoreboardBase.ScoreboardRow(1, "s1", 6, 100, List.of()));
        teamGroupMap.put("s1", "特邀打星");
        for (int i = 1; i <= 5; i++) {
            String tid = "y" + i;
            teams.put(tid, new OjScoreboardBase.ScoreboardTeam(tid, "云霄" + i, tid, "本校"));
            rows.add(new OjScoreboardBase.ScoreboardRow(1 + i, tid, 6 - i, 120 + i * 10, List.of()));
            teamGroupMap.put(tid, "云霄折桂");
        }
        for (int i = 1; i <= 5; i++) {
            String tid = "j" + i;
            teams.put(tid, new OjScoreboardBase.ScoreboardTeam(tid, "镜月" + i, tid, "本校"));
            rows.add(new OjScoreboardBase.ScoreboardRow(6 + i, tid, i <= 3 ? 2 : 1, 220 + i * 10, List.of()));
            teamGroupMap.put(tid, "镜月启航");
        }
        var raw = new OjScoreboardBase.RawScoreboardData(
                rows, teams,
                List.of(new OjScoreboardBase.ScoreboardProblem("p1", "A", "A", "#ff0000")),
                new OjScoreboardBase.ScoreboardState("2026-12-10T09:00:00+08:00", null, "2026-12-10T14:00:00+08:00", null, null),
                "5:00:00");

        doReturn(raw).when(sbSpy).fetchScoreboardFromOj(401L, false);
        doReturn(new ScoreboardService.TeamGroupMapping(List.of("云霄折桂", "镜月启航", "特邀打星"), teamGroupMap))
                .when(sbSpy).buildTeamGroupMapping(eq(c), anyList());
        doReturn(Set.of("特邀打星")).when(sbSpy).getStarredGroups(c);

        // 让 writeEventFeed 抛特定 sentinel 异常以便我们在不启动真实外部 Resolver 进程的前提下断言传入的 awards
        ArgumentCaptor<List<Map<String, Object>>> awardsCaptor = ArgumentCaptor.forClass(List.class);
        when(feedSvc.writeEventFeed(eq(401L), anyBoolean(), any(), any(), awardsCaptor.capture(), any(), eq(raw)))
                .thenThrow(new RuntimeException("STOP_AFTER_AWARDS_CAPTURE"));

        // 1. medalConfig == null -> 按 2 正式组独立发牌，y1 与 j1 都在各自组的金奖名单中，打星队不在任何奖中
        resolver.startResolverForContest(401L, Map.of(), false, "live");
        List<Map<String, Object>> groupedAwards = awardsCaptor.getValue();
        List<String> goldTeamIds = groupedAwards.stream()
                .filter(a -> String.valueOf(a.get("id")).contains("gold"))
                .flatMap(a -> ((List<String>) a.get("team_ids")).stream())
                .toList();
        assertThat(goldTeamIds).containsExactlyInAnyOrder("y1", "j1");
        List<String> allAwarded = groupedAwards.stream()
                .flatMap(a -> ((List<String>) a.get("team_ids")).stream())
                .toList();
        assertThat(allAwarded).doesNotContain("s1");

        // 2. 显式全局混排 -> 全场仅 1 金（y1），j1 仅获铜奖
        c.setMedalConfig(Map.of("mode", "percent", "gold", 10, "silver", 20, "bronze", 30));
        resolver.startResolverForContest(401L, Map.of(), false, "live");
        List<Map<String, Object>> globalAwards = awardsCaptor.getValue();
        List<String> globalGoldTeamIds = globalAwards.stream()
                .filter(a -> String.valueOf(a.get("id")).contains("gold"))
                .flatMap(a -> ((List<String>) a.get("team_ids")).stream())
                .toList();
        assertThat(globalGoldTeamIds).containsExactly("y1");
    }

    // ==================== 6. Controller 端到端集成测试 ====================

    private Long createMultiGroupForm(String prefix) {
        RegistrationForm f = new RegistrationForm();
        f.setName(prefix + "-" + System.nanoTime());
        f.setFields(new ArrayList<>());
        f.setSourceGroups(new LinkedHashMap<>(Map.of(
                "src_y", "云霄折桂",
                "src_j", "镜月启航",
                "src_s", "特邀打星"
        )));
        f.setStarredGroups(new ArrayList<>(List.of("特邀打星")));
        f.setCreatedAt(LocalDateTime.now());
        f.setUpdatedAt(LocalDateTime.now());
        Long id = formRepo.save(f).getId();
        createdFormIds.add(id);
        return id;
    }

    private Long createOjConfig() {
        OjConfig cfg = OjConfig.builder()
                .name("oj-" + System.nanoTime())
                .baseUrl("http://127.0.0.1:1/mock-oj")
                .username("admin")
                .password("secret")
                .ojType("domjudge")
                .isActive(true)
                .createdAt(LocalDateTime.now())
                .updatedAt(LocalDateTime.now())
                .build();
        Long id = ojConfigRepo.save(cfg).getId();
        createdOjIds.add(id);
        return id;
    }

    private Contest createMultiGroupContest(String status, Long formId, Long ojId, String ojContestId) {
        Contest c = new Contest();
        c.setName("MultiGroup-" + status + "-" + System.nanoTime());
        c.setPrefix("MG" + (Math.abs(System.nanoTime()) % 100000));
        c.setStatus(status);
        c.setFormId(formId);
        c.setOjConfigId(ojId);
        c.setOjContestId(ojContestId);
        c.setFreezeDuration("1:00:00");
        c.setPasswordLength(10);
        c.setPenaltyTime(20);
        c.setIsPublic(true);
        c.setMedalConfig(null);
        c.setExportFields(new ArrayList<>());
        c.setCreatedAt(LocalDateTime.now());
        c.setUpdatedAt(LocalDateTime.now());
        Contest saved = contestRepo.save(c);
        createdContestIds.add(saved.getId());

        // 为 s1, y1..y5, j1..j5 建好真实 Registration + ContestAccount 映射
        List<String[]> roster = List.of(
                new String[]{"s1", "src_s"},
                new String[]{"y1", "src_y"}, new String[]{"y2", "src_y"}, new String[]{"y3", "src_y"},
                new String[]{"y4", "src_y"}, new String[]{"y5", "src_y"},
                new String[]{"j1", "src_j"}, new String[]{"j2", "src_j"}, new String[]{"j3", "src_j"},
                new String[]{"j4", "src_j"}, new String[]{"j5", "src_j"}
        );
        for (String[] pair : roster) {
            Registration reg = new Registration();
            reg.setFormId(formId);
            reg.setSource(pair[1]);
            reg.setData(new LinkedHashMap<>(Map.of("team_name", "Team-" + pair[0])));
            reg.setCreatedAt(LocalDateTime.now());
            reg.setUpdatedAt(LocalDateTime.now());
            reg = regRepo.save(reg);

            ContestAccount acc = new ContestAccount();
            acc.setContestId(saved.getId());
            acc.setRegistrationId(reg.getId());
            acc.setUsername(pair[0]);
            acc.setPassword("pass123456");
            acc.setAccountType("contest");
            acc.setCreatedAt(LocalDateTime.now());
            accountRepo.save(acc);
        }
        return saved;
    }

    private Map<String, Object> buildLegacyStoredScoreboard() {
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(storedRow("s1", 1, 6, 100, "特邀打星", true, null));
        for (int i = 1; i <= 5; i++) {
            String oldMedal = i == 1 ? "gold" : (i <= 3 ? "silver" : "bronze");
            rows.add(storedRow("y" + i, i, 6 - i, 100 + i * 10, "云霄折桂", false, oldMedal));
        }
        for (int i = 1; i <= 5; i++) {
            String oldMedal = i == 1 ? "bronze" : null;
            rows.add(storedRow("j" + i, 5 + i, i <= 3 ? 2 : 1, 200 + i * 10, "镜月启航", false, oldMedal));
        }
        Map<String, Object> sb = new LinkedHashMap<>();
        sb.put("rows", rows);
        sb.put("problems", List.of(Map.of("id", "p1", "label", "A", "name", "A")));
        sb.put("contest_time", "5:00:00");
        sb.put("state", Map.of("ended", "2026-12-10T14:00:00+08:00"));
        sb.put("medal_config", Map.of("mode", "percent", "gold", 10, "silver", 20, "bronze", 30));
        return sb;
    }

    private Map<String, Object> storedRow(String tid, int rank, int solved, int penalty,
                                          String group, boolean starred, String medal) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("rank", starred ? null : rank);
        r.put("team_id", tid);
        r.put("team_name", "Team-" + tid);
        r.put("organization", "东华大学");
        r.put("num_solved", solved);
        r.put("total_time", penalty);
        r.put("group", group);
        r.put("starred", starred);
        r.put("medal", medal);
        r.put("has_submitted", true);
        r.put("submission_count", solved);
        r.put("problems", List.of(Map.of(
                "problem_id", "p1", "num_judged", Math.max(1, solved),
                "num_pending", 0, "solved", solved > 0, "time", 15, "first_to_solve", false)));
        r.put("registration_data", Map.of());
        return r;
    }

    @Test
    @DisplayName("PUT /api/contests/{id}/medal-config：联动离线刷新 latest.json 与非覆盖滚榜快照；保护 rule_override 与归档；空 groups 归一化与全 0 生效")
    @SuppressWarnings("unchecked")
    void putMedalConfigRefreshesLatestAndNonOverrideRollcallAndProtectsOverrideAndArchived() throws Exception {
        Long formId = createMultiGroupForm("put-medal");
        Long ojId = createOjConfig();
        Contest c = createMultiGroupContest("finished", formId, ojId, "dj-put-1");

        // 预先落盘一份旧的 latest.json + 一份非覆盖的滚榜快照（rev=1）
        storeService.saveLatest(c.getId(), buildLegacyStoredScoreboard(), "oj_live", Set.of("y1", "j1"));
        var snap = buildTwoGroupRawSnapshot("dj-put-1", c.getName(), false);
        assertThat(springRollcallService.ingestExternalRawSnapshot(c.getId(), snap, "live_tracker")).isTrue();
        assertThat(springRollcallService.getContestRollcall(c.getId()).meta().dataRevision()).isEqualTo(1L);

        // 1. 保存显式空 groups: {}（应归一化移除 groups，按全局混排）
        String emptyGroupsBody = """
                {"mode":"percent","gold":10,"silver":20,"bronze":30,"groups":{}}
                """;
        MvcResult r1 = mockMvc.perform(put("/api/contests/{id}/medal-config", c.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(emptyGroupsBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.medal_config.groups").doesNotExist())
                .andReturn();
        Map<String, Object> body1 = objectMapper.readValue(r1.getResponse().getContentAsString(), new TypeReference<>() {});
        assertThat((Map<String, Object>) body1.get("medal_config")).doesNotContainKey("groups");

        // 联动刷新 latest.json 与非覆盖滚榜快照（rev 1 -> 2，j1 为全局铜牌）
        var latestAfter1 = storeService.loadLatest(c.getId()).orElseThrow();
        assertThat((Map<String, Object>) latestAfter1.scoreboard().get("medal_config")).doesNotContainKey("groups");
        assertThat(medalMap((List<Map<String, Object>>) latestAfter1.scoreboard().get("rows")).get("j1"))
                .isEqualTo("bronze");

        var rcAfter1 = springRollcallService.getContestRollcall(c.getId());
        assertThat(rcAfter1.meta().dataRevision()).isEqualTo(2L);
        assertThat(((Map<String, Object>) ((Map<String, Object>) rcAfter1.data().get("meta")).get("medalsByTeam")).get("j1"))
                .isEqualTo("bronze");

        // 2. 保存显式分组配置（镜月启航 2 金，云霄折桂 1 金）
        String groupedBody = """
                {
                  "mode": "count",
                  "gold": 1,
                  "silver": 0,
                  "bronze": 0,
                  "groups": {
                    "云霄折桂": {"gold": 1, "gold_max": 0, "silver": 0, "silver_max": 0, "bronze": 0, "bronze_max": 0},
                    "镜月启航": {"gold": 2, "gold_max": 0, "silver": 0, "silver_max": 0, "bronze": 0, "bronze_max": 0}
                  }
                }
                """;
        mockMvc.perform(put("/api/contests/{id}/medal-config", c.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(groupedBody))
                .andExpect(status().isOk());

        var latestAfter2 = storeService.loadLatest(c.getId()).orElseThrow();
        Map<String, Object> latestMedals2 = medalMap((List<Map<String, Object>>) latestAfter2.scoreboard().get("rows"));
        assertThat(latestMedals2.get("y1")).isEqualTo("gold");
        assertThat(latestMedals2.get("y2")).isNull();
        assertThat(latestMedals2.get("j1")).isEqualTo("gold");
        assertThat(latestMedals2.get("j2")).isEqualTo("gold");
        assertThat(latestMedals2.get("j3")).isNull();

        var rcAfter2 = springRollcallService.getContestRollcall(c.getId());
        assertThat(rcAfter2.meta().dataRevision()).isEqualTo(3L);
        Map<String, Object> rcMedals2 = (Map<String, Object>)
                ((Map<String, Object>) rcAfter2.data().get("meta")).get("medalsByTeam");
        assertThat(rcMedals2.get("j1")).isEqualTo("gold");
        assertThat(rcMedals2.get("j2")).isEqualTo("gold");
        assertThat(rcMedals2.get("y2")).isNull();

        // 3. 保存全 0 配额（0/0/0）-> 全部队伍无牌，不回退默认
        String zeroBody = """
                {"mode":"count","gold":0,"silver":0,"bronze":0}
                """;
        mockMvc.perform(put("/api/contests/{id}/medal-config", c.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(zeroBody))
                .andExpect(status().isOk());
        var latestAfter3 = storeService.loadLatest(c.getId()).orElseThrow();
        assertThat(medalMap((List<Map<String, Object>>) latestAfter3.scoreboard().get("rows")).values())
                .containsOnly((Object) null);
        var rcAfter3 = springRollcallService.getContestRollcall(c.getId());
        assertThat(rcAfter3.meta().dataRevision()).isEqualTo(4L);
        assertThat(((Map<String, Object>) ((Map<String, Object>) rcAfter3.data().get("meta")).get("medalsByTeam")).values())
                .containsOnly((Object) null);

        // 4. 若滚榜快照存在 rule_override=true -> PUT /medal-config 绝不覆盖滚榜快照
        springRollcallService.updateRuleOverride(
                c.getId(), true, "大屏临时配置", 30, List.of(), true,
                Map.of("mode", "count", "gold", 1, "silver", 0, "bronze", 0)); // rev=5
        mockMvc.perform(put("/api/contests/{id}/medal-config", c.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(groupedBody))
                .andExpect(status().isOk());
        var rcProtected = springRollcallService.getContestRollcall(c.getId());
        assertThat(rcProtected.meta().dataRevision()).isEqualTo(5L);
        assertThat(rcProtected.meta().hasRuleOverride()).isTrue();
        assertThat(rcProtected.meta().ruleOverride().get("title")).isEqualTo("大屏临时配置");

        // 5. archived / archiving 比赛禁止修改 medal-config（409）
        Contest archived = createMultiGroupContest("archived", createMultiGroupForm("put-arch"), ojId, "dj-put-arch");
        Contest archiving = createMultiGroupContest("archiving", createMultiGroupForm("put-arching"), ojId, "dj-put-arching");
        for (Contest ro : List.of(archived, archiving)) {
            mockMvc.perform(put("/api/contests/{id}/medal-config", ro.getId())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(groupedBody))
                    .andExpect(status().isConflict());
        }

        // 全程 0 次调 OJ
        verify(ojScoreboardFactory, never()).getScoreboardAdapter(any());
    }

    @Test
    @DisplayName("GET /api/contests/{id}/scoreboard/latest：finished 本地读取与 running 降级分支均离线重算正确奖牌")
    @SuppressWarnings("unchecked")
    void getLatestScoreboardOfflineRecalculatesMedalsInFinishedAndFallbackBranches() throws Exception {
        Long ojId = createOjConfig();

        // 场景 A：finished + refresh=false，磁盘 latest.json 存旧全局奖牌，比赛未配 medalConfig（多正式组应自动分组）
        Contest finished = createMultiGroupContest("finished", createMultiGroupForm("lat-fin"), ojId, "dj-lat-fin");
        storeService.saveLatest(finished.getId(), buildLegacyStoredScoreboard(), "auto_refresh", Set.of("y1", "j1"));

        MvcResult finRes = mockMvc.perform(get("/api/contests/{id}/scoreboard/latest", finished.getId())
                        .param("refresh", "false"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.from_cache").value(true))
                .andExpect(jsonPath("$.stale_fallback").value(false))
                .andReturn();
        Map<String, Object> finBody = objectMapper.readValue(finRes.getResponse().getContentAsString(), new TypeReference<>() {});
        Map<String, Object> finSb = (Map<String, Object>) finBody.get("scoreboard");
        assertThat((Map<String, Object>) ((Map<String, Object>) finSb.get("medal_config")).get("groups"))
                .containsOnlyKeys("云霄折桂", "镜月启航");
        Map<String, Object> finMedals = medalMap((List<Map<String, Object>>) finSb.get("rows"));
        assertThat(finMedals.get("y1")).isEqualTo("gold");
        assertThat(finMedals.get("j1")).isEqualTo("gold");
        assertThat(finMedals.get("s1")).isNull();
        verify(ojScoreboardFactory, never()).getScoreboardAdapter(any());

        // 场景 B：running + OJ 不可达触发 stale_fallback 读旧 latest.json，同样必须离线重算最新奖牌
        Contest running = createMultiGroupContest("running", createMultiGroupForm("lat-run"), ojId, "dj-lat-run");
        storeService.saveLatest(running.getId(), buildLegacyStoredScoreboard(), "oj_live", Set.of("y1", "j1"));

        OjScoreboardBase.OjScoreboardAdapter adapter = mock(OjScoreboardBase.OjScoreboardAdapter.class);
        doReturn(adapter).when(ojScoreboardFactory).getScoreboardAdapter("domjudge");
        doThrow(new RuntimeException("OJ 503 Unavailable"))
                .when(adapter).fetchScoreboard(anyString(), anyString(), anyString(), anyString(), anyBoolean());

        MvcResult fbRes = mockMvc.perform(get("/api/contests/{id}/scoreboard/latest", running.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.from_cache").value(true))
                .andExpect(jsonPath("$.stale_fallback").value(true))
                .andReturn();
        Map<String, Object> fbBody = objectMapper.readValue(fbRes.getResponse().getContentAsString(), new TypeReference<>() {});
        Map<String, Object> fbSb = (Map<String, Object>) fbBody.get("scoreboard");
        assertThat((Map<String, Object>) ((Map<String, Object>) fbSb.get("medal_config")).get("groups"))
                .containsOnlyKeys("云霄折桂", "镜月启航");
        Map<String, Object> fbMedals = medalMap((List<Map<String, Object>>) fbSb.get("rows"));
        assertThat(fbMedals.get("y1")).isEqualTo("gold");
        assertThat(fbMedals.get("j1")).isEqualTo("gold");
        assertThat(fbMedals.get("s1")).isNull();
    }

    @Test
    @DisplayName("POST /api/contests/{id}/mock-generate：多正式组默认按组评奖（不含打星组），显式全局保持全局")
    @SuppressWarnings("unchecked")
    void mockGenerateUsesGroupedDefaultAndRespectsExplicitGlobal() throws Exception {
        Long ojId = createOjConfig();
        Contest c = createMultiGroupContest("preparing", createMultiGroupForm("mock-grp"), ojId, "dj-mock-1");

        Map<String, OjScoreboardBase.ScoreboardTeam> teams = new LinkedHashMap<>();
        teams.put("s1", new OjScoreboardBase.ScoreboardTeam("s1", "特邀队", "s1", "外校"));
        for (int i = 1; i <= 5; i++) {
            teams.put("y" + i, new OjScoreboardBase.ScoreboardTeam("y" + i, "云霄" + i, "y" + i, "本校"));
            teams.put("j" + i, new OjScoreboardBase.ScoreboardTeam("j" + i, "镜月" + i, "j" + i, "本校"));
        }
        var raw = new OjScoreboardBase.RawScoreboardData(
                List.of(), teams,
                List.of(
                        new OjScoreboardBase.ScoreboardProblem("p1", "A", "A", "#ff0000"),
                        new OjScoreboardBase.ScoreboardProblem("p2", "B", "B", "#00ff00")
                ),
                new OjScoreboardBase.ScoreboardState("2026-12-10T09:00:00+08:00", null, null, null, null),
                "5:00:00");

        OjScoreboardBase.OjScoreboardAdapter adapter = mock(OjScoreboardBase.OjScoreboardAdapter.class);
        doReturn(adapter).when(ojScoreboardFactory).getScoreboardAdapter("domjudge");
        when(adapter.fetchScoreboard(anyString(), anyString(), anyString(), eq("dj-mock-1"), eq(false)))
                .thenReturn(raw);

        // 1. medalConfig == null -> 返回分组 medal_config 且不含打星组
        MvcResult m1 = mockMvc.perform(post("/api/contests/{id}/mock-generate", c.getId()))
                .andExpect(status().isOk())
                .andReturn();
        Map<String, Object> body1 = objectMapper.readValue(m1.getResponse().getContentAsString(), new TypeReference<>() {});
        Map<String, Object> mc1 = (Map<String, Object>) body1.get("medal_config");
        assertThat((Map<String, Object>) mc1.get("groups")).containsOnlyKeys("云霄折桂", "镜月启航");
        // 打星队永不获奖且 rank=null
        List<Map<String, Object>> rows1 = (List<Map<String, Object>>) body1.get("rows");
        Map<String, Object> s1Row = rows1.stream().filter(r -> "s1".equals(r.get("team_id"))).findFirst().orElseThrow();
        assertThat(s1Row.get("starred")).isEqualTo(true);
        assertThat(s1Row.get("rank")).isNull();
        assertThat(s1Row.get("medal")).isNull();

        // 2. 显式配置全局混排 -> mock-generate 不自动加 groups
        c.setMedalConfig(Map.of("mode", "percent", "gold", 10, "silver", 20, "bronze", 30));
        contestRepo.saveAndFlush(c);
        MvcResult m2 = mockMvc.perform(post("/api/contests/{id}/mock-generate", c.getId()))
                .andExpect(status().isOk())
                .andReturn();
        Map<String, Object> body2 = objectMapper.readValue(m2.getResponse().getContentAsString(), new TypeReference<>() {});
        Map<String, Object> mc2 = (Map<String, Object>) body2.get("medal_config");
        assertThat(mc2).doesNotContainKey("groups");
    }

    // ==================== 7. Code Review 修复专项回归测试 ====================

    @Test
    @DisplayName("MedalPolicy：仅含空 groups 的 Map 归一化返回 null，configsEqual 保留浮点精度不把 10.5 与 10 误判相等")
    void medalPolicyNormalizeEmptyGroupsOnlyReturnsNullAndConfigsEqualDistinguishesFloats() {
        assertThat(MedalPolicy.normalizeConfig(Map.of("groups", Map.of()))).isNull();
        assertThat(MedalPolicy.normalizeConfig(new LinkedHashMap<>(Map.of("groups", Map.of("   ", Map.of()))))).isNull();
        // 仅含空 groups 应被视为未配置，从而触发多正式组默认分组
        Map<String, Object> resolved = MedalPolicy.resolveEffectiveConfig(
                Map.of("groups", Map.of()), List.of("云霄折桂", "镜月启航"));
        assertThat(resolved).containsKey("groups");

        // 浮点与整数：10.5 != 10，但 10 == 10L == 10.0
        Map<String, Object> intCfg = Map.of("mode", "percent", "gold", 10, "silver", 20, "bronze", 30);
        Map<String, Object> longCfg = Map.of("mode", "percent", "gold", 10L, "silver", 20L, "bronze", 30L);
        Map<String, Object> doubleExactCfg = Map.of("mode", "percent", "gold", 10.0, "silver", 20.0, "bronze", 30.0);
        Map<String, Object> floatHalfCfg = Map.of("mode", "percent", "gold", 10.5, "silver", 20, "bronze", 30);
        assertThat(MedalPolicy.configsEqual(intCfg, longCfg)).isTrue();
        assertThat(MedalPolicy.configsEqual(intCfg, doubleExactCfg)).isTrue();
        assertThat(MedalPolicy.configsEqual(intCfg, floatHalfCfg)).isFalse();
    }

    @Test
    @DisplayName("PUT /api/contests/{id}/medal-config：原地刷新 latest.json，scoreboard/meta.json 的 fetched_at 与尝试状态原封不动")
    @SuppressWarnings("unchecked")
    void putMedalConfigPreservesScoreboardMetaFields() throws Exception {
        Long ojId = createOjConfig();
        Contest c = createMultiGroupContest("running", createMultiGroupForm("meta-keep"), ojId, "dj-meta-keep");

        // 先写入 latest.json 与带历史失败诊断的 meta.json
        storeService.saveLatest(c.getId(), buildLegacyStoredScoreboard(), "auto_refresh", Set.of("y1", "j1"));
        storeService.recordAttemptFailure(c.getId(), "模拟上游 OJ 502 超时");

        Path metaPath = appProperties.dataDirPath()
                .resolve(String.valueOf(c.getId())).resolve("scoreboard").resolve("meta.json");
        Map<String, Object> metaBefore = objectMapper.readValue(
                Files.readString(metaPath, StandardCharsets.UTF_8), new TypeReference<>() {});
        assertThat(metaBefore.get("fetched_at")).isNotNull();
        assertThat(metaBefore.get("last_attempt_at")).isNotNull();
        assertThat(metaBefore.get("last_attempt_ok")).isEqualTo(false);
        assertThat(metaBefore.get("last_error")).isEqualTo("模拟上游 OJ 502 超时");

        String groupedBody = """
                {
                  "mode": "count",
                  "gold": 1,
                  "silver": 0,
                  "bronze": 0,
                  "groups": {
                    "云霄折桂": {"gold": 1, "gold_max": 0, "silver": 0, "silver_max": 0, "bronze": 0, "bronze_max": 0},
                    "镜月启航": {"gold": 2, "gold_max": 0, "silver": 0, "silver_max": 0, "bronze": 0, "bronze_max": 0}
                  }
                }
                """;
        mockMvc.perform(put("/api/contests/{id}/medal-config", c.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(groupedBody))
                .andExpect(status().isOk());

        // 1. latest.json 奖牌已原地更新为新配置
        var latestAfter = storeService.loadLatest(c.getId()).orElseThrow();
        Map<String, Object> afterMedals = medalMap((List<Map<String, Object>>) latestAfter.scoreboard().get("rows"));
        assertThat(afterMedals.get("y1")).isEqualTo("gold");
        assertThat(afterMedals.get("j1")).isEqualTo("gold");
        assertThat(afterMedals.get("j2")).isEqualTo("gold");
        assertThat(afterMedals.get("j3")).isNull();

        // 2. meta.json 的 fetched_at / last_attempt_at / last_attempt_ok / last_error 原封不动
        Map<String, Object> metaAfter = objectMapper.readValue(
                Files.readString(metaPath, StandardCharsets.UTF_8), new TypeReference<>() {});
        assertThat(metaAfter.get("fetched_at")).isEqualTo(metaBefore.get("fetched_at"));
        assertThat(metaAfter.get("last_attempt_at")).isEqualTo(metaBefore.get("last_attempt_at"));
        assertThat(metaAfter.get("last_attempt_ok")).isEqualTo(metaBefore.get("last_attempt_ok"));
        assertThat(metaAfter.get("last_error")).isEqualTo(metaBefore.get("last_error"));
    }

    @Test
    @DisplayName("PlatformRollcallService：老快照 freeze_minutes=null 无 NPE；DOMjudge 原生 g-star 保留打星；首尾空白标题与缺 rawFeed 组数不一致老快照严格幂等")
    @SuppressWarnings("unchecked")
    void platformRollcallHandlesNullFreezeNativeStarredTrimmedTitleAndMismatchedMissingRawFeedIdempotently(@TempDir Path tmp) throws Exception {
        IsolatedRollcallEnv env = new IsolatedRollcallEnv(tmp);
        // 标题带首尾空白，且平台 starredGroups 为空（测试 DOMjudge 原生 g-star 不被误覆写为 official）
        Contest c = newUnconfiguredContest(340L, "  2026 边缘边界自愈赛  ", "finished");
        when(env.contestRepo.findById(340L)).thenReturn(Optional.of(c));
        when(env.scoreboardService.getStarredGroups(any())).thenReturn(Set.of());

        String rawNdjson = buildTwoGroupPlusStarredNdjson("2026 边缘边界自愈赛");
        Map<String, Object> legacyGlobalMedal = Map.of("mode", "percent", "gold", 10, "silver", 20, "bronze", 30);
        RollcallDataAssembler.AssembleResult legacyAssembled = env.directService.assembleWithRules(
                rawNdjson, "2026 边缘边界自愈赛",
                new OjDirectRollcallService.DirectRuleConfig(60, List.of(), legacyGlobalMedal), 0);

        // 构造极端边界老快照：
        // 1) freezeMinutes == null（防拆箱 NPE）
        // 2) defaultRuleSummary.groups 含 DOMjudge 原生 g-star (role=starred) 与一个终榜里不存在的冗余组 ghost-group（造成与无 rawFeed 终榜组数不一致）
        // 3) 故意不写 rollcall-raw-feed.ndjson
        Map<String, Object> trickySummary = new LinkedHashMap<>();
        trickySummary.put("freeze_minutes", 60);
        trickySummary.put("medal_config", legacyGlobalMedal);
        trickySummary.put("groups", List.of(
                Map.of("id", "g-yunxiao", "name", "云霄折桂", "role", "official", "starred", false, "hidden", false, "team_count", 5),
                Map.of("id", "g-jingyue", "name", "镜月启航", "role", "official", "starred", false, "hidden", false, "team_count", 5),
                Map.of("id", "g-star", "name", "特邀打星", "role", "starred", "starred", true, "hidden", false, "team_count", 1),
                Map.of("id", "g-ghost", "name", "已移除旧组", "role", "official", "starred", false, "hidden", false, "team_count", 3)
        ));

        PlatformRollcallService.PlatformRollcallMeta nullFreezeMeta = new PlatformRollcallService.PlatformRollcallMeta(
                340L, "  2026 边缘边界自愈赛  ", "finished", true, 10L, "校内 DOMjudge", "dj340",
                true, "oj_sync", "2026-12-10T14:20:00+08:00",
                11, 6, 0, 0, true, null, 60, false, 30, null,
                "2026-12-10T14:20:00+08:00", "2026-12-10T14:20:00+08:00", true, null,
                7L, false, false, null, trickySummary
        );

        Path dir = env.resolverDir(340L);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(PlatformRollcallService.SNAPSHOT_FILE),
                env.snakeMapper.writeValueAsString(new PlatformRollcallService.PlatformRollcallContent(nullFreezeMeta, legacyAssembled.data())),
                StandardCharsets.UTF_8);

        // 第 1 次读取：无 NPE，收敛自愈（revision 7 -> 8），DOMjudge 原生 g-star 保持 starred，标题已 trim，奖牌按 2 正式组重算
        PlatformRollcallService.PlatformRollcallContent r1 = env.service.getContestRollcall(340L);
        assertThat(r1.meta().dataRevision()).isEqualTo(8L);
        assertThat(r1.meta().freezeMinutes()).isEqualTo(60);
        Map<String, Object> r1DataMeta = (Map<String, Object>) r1.data().get("meta");
        assertThat(r1DataMeta.get("title")).isEqualTo("2026 边缘边界自愈赛");
        Map<String, Object> r1Medals = (Map<String, Object>) r1DataMeta.get("medalsByTeam");
        assertThat(r1Medals.get("s1")).isNull();
        assertThat(r1Medals.get("y1")).isEqualTo("gold");
        assertThat(r1Medals.get("j1")).isEqualTo("gold");

        // 校验 defaultRuleSummary 中 DOMjudge 原生 g-star 仍为 starred（未被 g- 前缀误判为平台组 official）
        List<Map<String, Object>> summaryGroups = (List<Map<String, Object>>) r1.meta().defaultRuleSummary().get("groups");
        Map<String, Object> gStar = summaryGroups.stream()
                .filter(g -> "g-star".equals(g.get("id"))).findFirst().orElseThrow();
        assertThat(gStar.get("role")).isEqualTo("starred");
        assertThat(gStar.get("starred")).isEqualTo(true);

        // 第 2、3 次连续读取：data_revision 严格保持 8（终极幂等护栏生效，绝不死循环递增）
        PlatformRollcallService.PlatformRollcallContent r2 = env.service.getContestRollcall(340L);
        PlatformRollcallService.PlatformRollcallContent r3 = env.service.getContestRollcall(340L);
        assertThat(r2.meta().dataRevision()).isEqualTo(8L);
        assertThat(r3.meta().dataRevision()).isEqualTo(8L);
        verifyNoInteractions(env.domjudgeClient);
    }

    @Test
    @DisplayName("GET /scoreboard/cache 与 POST /scoreboard/restore-last-good：修改 medal-config 后离线重算最新奖牌")
    @SuppressWarnings("unchecked")
    void scoreboardCacheAndRestoreLastGoodRecalculateMedalsOfflineAfterUpdate() throws Exception {
        Long ojId = createOjConfig();
        Contest c = createMultiGroupContest("finished", createMultiGroupForm("cache-recalc"), ojId, "dj-cache-1");

        // 落盘一份旧全局奖牌的 draft 并晋升为 last-good
        cacheService.saveDraft(c.getId(), buildLegacyStoredScoreboard(), "{}\n", List.of());
        cacheService.promoteDraftToLastGood(c.getId());

        // 通过 PUT /medal-config 更新为显式分组配额（镜月启航 2 金，云霄折桂 1 金）
        String groupedBody = """
                {
                  "mode": "count",
                  "gold": 1,
                  "silver": 0,
                  "bronze": 0,
                  "groups": {
                    "云霄折桂": {"gold": 1, "gold_max": 0, "silver": 0, "silver_max": 0, "bronze": 0, "bronze_max": 0},
                    "镜月启航": {"gold": 2, "gold_max": 0, "silver": 0, "silver_max": 0, "bronze": 0, "bronze_max": 0}
                  }
                }
                """;
        mockMvc.perform(put("/api/contests/{id}/medal-config", c.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(groupedBody))
                .andExpect(status().isOk());

        // 1. GET /scoreboard/cache 返回离线重算后的最新奖牌
        MvcResult cacheRes = mockMvc.perform(get("/api/contests/{id}/scoreboard/cache", c.getId()))
                .andExpect(status().isOk())
                .andReturn();
        Map<String, Object> cacheBody = objectMapper.readValue(cacheRes.getResponse().getContentAsString(), new TypeReference<>() {});
        Map<String, Object> cacheSb = (Map<String, Object>) cacheBody.get("scoreboard");
        Map<String, Object> cacheMedals = medalMap((List<Map<String, Object>>) cacheSb.get("rows"));
        assertThat(cacheMedals.get("y1")).isEqualTo("gold");
        assertThat(cacheMedals.get("y2")).isNull();
        assertThat(cacheMedals.get("j1")).isEqualTo("gold");
        assertThat(cacheMedals.get("j2")).isEqualTo("gold");
        assertThat(cacheMedals.get("j3")).isNull();
        assertThat(cacheMedals.get("s1")).isNull();

        // 2. POST /scoreboard/restore-last-good 同样返回离线重算后的最新奖牌
        MvcResult restoreRes = mockMvc.perform(post("/api/contests/{id}/scoreboard/restore-last-good", c.getId()))
                .andExpect(status().isOk())
                .andReturn();
        Map<String, Object> restoreBody = objectMapper.readValue(restoreRes.getResponse().getContentAsString(), new TypeReference<>() {});
        Map<String, Object> restoreSb = (Map<String, Object>) restoreBody.get("scoreboard");
        Map<String, Object> restoreMedals = medalMap((List<Map<String, Object>>) restoreSb.get("rows"));
        assertThat(restoreMedals.get("y1")).isEqualTo("gold");
        assertThat(restoreMedals.get("y2")).isNull();
        assertThat(restoreMedals.get("j1")).isEqualTo("gold");
        assertThat(restoreMedals.get("j2")).isEqualTo("gold");
        assertThat(restoreMedals.get("j3")).isNull();
        assertThat(restoreMedals.get("s1")).isNull();

        verify(ojScoreboardFactory, never()).getScoreboardAdapter(any());
    }

    @Test
    @DisplayName("POST /api/contests/{id}/scoreboard/export：校验非法 medal_config 返回 400，显式全局配置导出全局混排奖牌")
    void exportScoreboardRejectsInvalidMedalConfigAndHonorsExplicitGlobal() throws Exception {
        Long ojId = createOjConfig();
        Contest c = createMultiGroupContest("finished", createMultiGroupForm("exp-global"), ojId, "dj-exp-1");

        // 1. 非法 medal_config（百分比之和超 100%、负数、非法 mode）均返回 400
        for (String badJson : List.of(
                "{\"medal_config\":{\"mode\":\"percent\",\"gold\":60,\"silver\":50,\"bronze\":10}}",
                "{\"medal_config\":{\"mode\":\"count\",\"gold\":-1,\"silver\":0,\"bronze\":0}}",
                "{\"medal_config\":{\"mode\":\"bogus\",\"gold\":10,\"silver\":20,\"bronze\":30}}")) {
            mockMvc.perform(post("/api/contests/{id}/scoreboard/export", c.getId())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(badJson))
                    .andExpect(status().isBadRequest());
        }
        verify(ojScoreboardFactory, never()).getScoreboardAdapter(any());

        // 2. 显式全局混排配置导出 Excel：验证按全场混排计算（j1 得铜奖而非按组金奖）
        Map<String, OjScoreboardBase.ScoreboardTeam> teams = new LinkedHashMap<>();
        List<OjScoreboardBase.ScoreboardRow> rows = new ArrayList<>();
        teams.put("s1", new OjScoreboardBase.ScoreboardTeam("s1", "特邀强队", "s1", "外校"));
        rows.add(new OjScoreboardBase.ScoreboardRow(1, "s1", 6, 100, List.of()));
        for (int i = 1; i <= 5; i++) {
            String tid = "y" + i;
            teams.put(tid, new OjScoreboardBase.ScoreboardTeam(tid, "云霄队" + i, tid, "本校"));
            rows.add(new OjScoreboardBase.ScoreboardRow(1 + i, tid, 6 - i, 120 + i * 10, List.of()));
        }
        for (int i = 1; i <= 5; i++) {
            String tid = "j" + i;
            teams.put(tid, new OjScoreboardBase.ScoreboardTeam(tid, "镜月队" + i, tid, "本校"));
            rows.add(new OjScoreboardBase.ScoreboardRow(6 + i, tid, i <= 3 ? 2 : 1, 220 + i * 10, List.of()));
        }
        var raw = new OjScoreboardBase.RawScoreboardData(
                rows, teams,
                List.of(new OjScoreboardBase.ScoreboardProblem("p1", "A", "A", "#ff0000")),
                new OjScoreboardBase.ScoreboardState("2026-12-10T09:00:00+08:00", null, "2026-12-10T14:00:00+08:00", null, null),
                "5:00:00");

        OjScoreboardBase.OjScoreboardAdapter adapter = mock(OjScoreboardBase.OjScoreboardAdapter.class);
        doReturn(adapter).when(ojScoreboardFactory).getScoreboardAdapter("domjudge");
        when(adapter.fetchScoreboard(anyString(), anyString(), anyString(), eq("dj-exp-1"), eq(false)))
                .thenReturn(raw);

        String explicitGlobalBody = """
                {"medal_config":{"mode":"percent","gold":10,"silver":20,"bronze":30}}
                """;
        MvcResult res = mockMvc.perform(post("/api/contests/{id}/scoreboard/export", c.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(explicitGlobalBody))
                .andExpect(status().isOk())
                .andReturn();

        byte[] xlsxBytes = res.getResponse().getContentAsByteArray();
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(xlsxBytes))) {
            var sheet = wb.getSheetAt(0);
            Map<String, String> medalByTeamName = new LinkedHashMap<>();
            for (int r = 1; r <= sheet.getLastRowNum(); r++) {
                var excelRow = sheet.getRow(r);
                if (excelRow == null) continue;
                String teamName = excelRow.getCell(1).getStringCellValue();
                String awardText = excelRow.getCell(5).getStringCellValue();
                medalByTeamName.put(teamName, awardText);
            }
            assertThat(medalByTeamName.get("特邀强队")).isEqualTo("打星");
            assertThat(medalByTeamName.get("云霄队1")).isEqualTo("金奖");
            assertThat(medalByTeamName.get("云霄队2")).isEqualTo("银奖");
            assertThat(medalByTeamName.get("云霄队3")).isEqualTo("银奖");
            assertThat(medalByTeamName.get("云霄队4")).isEqualTo("铜奖");
            assertThat(medalByTeamName.get("云霄队5")).isEqualTo("铜奖");
            assertThat(medalByTeamName.get("镜月队1")).isEqualTo("铜奖");
            assertThat(medalByTeamName.get("镜月队2")).isEmpty();
        }
    }
}

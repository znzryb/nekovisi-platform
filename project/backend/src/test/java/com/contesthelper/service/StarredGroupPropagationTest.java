package com.contesthelper.service;

import com.contesthelper.controller.RegistrationController;
import com.contesthelper.dto.FormResponse;
import com.contesthelper.exception.ApiException;
import com.contesthelper.model.Contest;
import com.contesthelper.model.ContestAccount;
import com.contesthelper.model.Registration;
import com.contesthelper.model.RegistrationForm;
import com.contesthelper.repository.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 报名表组别打星全链路回归测试：
 * 1. MedalPolicy 跳过 starred 队伍（既不占名额也不占分母）
 * 2. ScoreboardService 依据报名表 starred_groups 标星、重算正式名次、导出 Excel 写 * 与「打星」
 * 3. RollcallDataAssembler + RollcallSnapshotBuilder 从 groups/teams 事件派生 starred 并排除评奖
 * 4. RegistrationController.setGroupStarred 持久化打星组、校验组别存在并随删除来源清理残留
 */
class StarredGroupPropagationTest {

    @Test
    @DisplayName("MedalPolicy：打星队不拿奖且不计入百分比基数（全局与分组模式均生效）")
    void medalPolicyExcludesStarredFromQuotasAndDenominator() {
        List<Map<String, Object>> rows = List.of(
                new LinkedHashMap<>(Map.of("team_id", "S1", "rank", 1, "num_solved", 5, "group", "打星组", "starred", true)),
                new LinkedHashMap<>(Map.of("team_id", "O1", "rank", 2, "num_solved", 4, "group", "正式组", "starred", false)),
                new LinkedHashMap<>(Map.of("team_id", "O2", "rank", 3, "num_solved", 3, "group", "正式组", "starred", false))
        );

        // 全局按数量：1 金 1 银，S1 虽然排第 1 但打星，金奖必须给 O1、银奖给 O2
        Map<String, Object> countCfg = Map.of("mode", "count", "gold", 1, "silver", 1, "bronze", 0);
        List<Map<String, Object>> out = MedalPolicy.calculate(rows, countCfg);
        assertNull(out.get(0).get("medal"), "打星队不得奖");
        assertEquals("gold", out.get(1).get("medal"), "正式第一名应得金奖");
        assertEquals("silver", out.get(2).get("medal"), "正式第二名应得银奖");

        // 分组模式：即便 groups 里误配了打星组配额，打星队也不应获奖
        Map<String, Object> groupCfg = Map.of(
                "mode", "count",
                "gold", 1, "silver", 0, "bronze", 0,
                "groups", Map.of(
                        "打星组", Map.of("gold", 1, "silver", 0, "bronze", 0),
                        "正式组", Map.of("gold", 1, "silver", 0, "bronze", 0)
                ));
        List<Map<String, Object>> groupedOut = MedalPolicy.calculate(rows, groupCfg);
        assertNull(groupedOut.get(0).get("medal"));
        assertEquals("gold", groupedOut.get(1).get("medal"));
        assertNull(groupedOut.get(2).get("medal"));
    }

    @Test
    @DisplayName("ScoreboardService：打星组队伍 rank=null、正式队连续重排、Excel 写 * 与打星")
    @SuppressWarnings("unchecked")
    void scoreboardAttachGroupsAndExcelExportMarkStarred() throws Exception {
        ContestRepository contests = mock(ContestRepository.class);
        OjConfigRepository ojConfigs = mock(OjConfigRepository.class);
        ContestAccountRepository accounts = mock(ContestAccountRepository.class);
        RegistrationRepository regs = mock(RegistrationRepository.class);
        RegistrationFormRepository forms = mock(RegistrationFormRepository.class);
        GroupRoomMappingRepository mappings = mock(GroupRoomMappingRepository.class);
        SeatAssignmentRepository saRepo = mock(SeatAssignmentRepository.class);
        SeatRepository seatRepo = mock(SeatRepository.class);
        OjScoreboardFactory factory = mock(OjScoreboardFactory.class);

        ScoreboardService svc = new ScoreboardService(
                contests, ojConfigs, accounts, regs, forms, mappings, saRepo, seatRepo, factory);

        Contest contest = new Contest();
        contest.setId(1L);
        contest.setFormId(10L);
        contest.setMedalConfig(Map.of("mode", "count", "gold", 1, "silver", 0, "bronze", 0));

        RegistrationForm form = new RegistrationForm();
        form.setId(10L);
        form.setSourceGroups(new LinkedHashMap<>(Map.of("src_star", "打星组", "src_main", "正式组")));
        form.setStarredGroups(new ArrayList<>(List.of("打星组")));

        ContestAccount aStar = new ContestAccount();
        aStar.setAccountType("contest");
        aStar.setUsername("t_star");
        aStar.setRegistrationId(101L);

        ContestAccount aMain = new ContestAccount();
        aMain.setAccountType("contest");
        aMain.setUsername("t_main");
        aMain.setRegistrationId(102L);

        Registration rStar = new Registration();
        rStar.setId(101L);
        rStar.setSource("src_star");
        Registration rMain = new Registration();
        rMain.setId(102L);
        rMain.setSource("src_main");

        when(mappings.findByContestId(1L)).thenReturn(List.of());
        when(forms.findById(10L)).thenReturn(Optional.of(form));
        when(accounts.findByContestId(1L)).thenReturn(List.of(aStar, aMain));
        when(regs.findAllById(any())).thenReturn(List.of(rStar, rMain));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("rows", List.of(
                new LinkedHashMap<>(Map.of(
                        "rank", 1, "team_id", "t_star", "team_name", "强力打星队",
                        "organization", "外校", "num_solved", 6, "total_time", 300, "problems", List.of())),
                new LinkedHashMap<>(Map.of(
                        "rank", 2, "team_id", "t_main", "team_name", "校内一队",
                        "organization", "本校", "num_solved", 5, "total_time", 400, "problems", List.of()))
        ));

        svc.attachGroupsAndMedals(contest, data, null);
        List<Map<String, Object>> outRows = (List<Map<String, Object>>) data.get("rows");

        assertEquals(true, outRows.get(0).get("starred"));
        assertNull(outRows.get(0).get("rank"), "打星队不占正式名次");
        assertNull(outRows.get(0).get("medal"), "打星队不发奖牌");

        assertEquals(false, outRows.get(1).get("starred"));
        assertEquals(1, outRows.get(1).get("rank"), "正式队应顺延为正式第 1 名");
        assertEquals("gold", outRows.get(1).get("medal"), "正式第 1 名获得金奖");

        byte[] xlsx = svc.exportScoreboardExcel(outRows, List.of(), "测试赛");
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(xlsx))) {
            var sheet = wb.getSheetAt(0);
            assertEquals("*", sheet.getRow(1).getCell(0).getStringCellValue());
            assertEquals("打星", sheet.getRow(1).getCell(5).getStringCellValue());
            assertEquals(1.0, sheet.getRow(2).getCell(0).getNumericCellValue());
            assertEquals("金奖", sheet.getRow(2).getCell(5).getStringCellValue());
        }
    }

    @Test
    @DisplayName("RollcallDataAssembler & SnapshotBuilder：从 group.starred 派生 team.starred 并排除评奖")
    @SuppressWarnings("unchecked")
    void rollcallAssemblerDerivesStarredFromGroupEvent() {
        RollcallDataAssembler assembler = new RollcallDataAssembler(new ObjectMapper());
        String ndjson = String.join("\n",
                "{\"type\":\"contest\",\"id\":null,\"op\":\"create\",\"data\":{\"id\":\"c1\",\"name\":\"Demo\",\"duration\":\"5:00:00\",\"penalty_time\":20}}",
                "{\"type\":\"state\",\"id\":null,\"op\":\"create\",\"data\":{\"started\":\"2026-10-04T10:00:00+08:00\",\"frozen\":null,\"ended\":\"2026-10-04T15:00:00+08:00\",\"finalized\":\"2026-10-04T15:00:00+08:00\"}}",
                "{\"type\":\"judgement-types\",\"id\":\"AC\",\"op\":\"create\",\"data\":{\"id\":\"AC\",\"correct\":true,\"penalty\":false}}",
                "{\"type\":\"groups\",\"id\":\"g-star\",\"op\":\"create\",\"data\":{\"id\":\"g-star\",\"name\":\"打星组\",\"starred\":true}}",
                "{\"type\":\"groups\",\"id\":\"g-main\",\"op\":\"create\",\"data\":{\"id\":\"g-main\",\"name\":\"正式组\"}}",
                "{\"type\":\"problems\",\"id\":\"A\",\"op\":\"create\",\"data\":{\"id\":\"A\",\"label\":\"A\",\"ordinal\":1}}",
                "{\"type\":\"teams\",\"id\":\"T_STAR\",\"op\":\"create\",\"data\":{\"id\":\"T_STAR\",\"name\":\"外校打星\",\"group_ids\":[\"g-star\"]}}",
                "{\"type\":\"teams\",\"id\":\"T_MAIN\",\"op\":\"create\",\"data\":{\"id\":\"T_MAIN\",\"name\":\"校内正式\",\"group_ids\":[\"g-main\"]}}",
                "{\"type\":\"submissions\",\"id\":\"s1\",\"op\":\"create\",\"data\":{\"id\":\"s1\",\"team_id\":\"T_STAR\",\"problem_id\":\"A\",\"contest_time\":\"0:10:00\"}}",
                "{\"type\":\"judgements\",\"id\":\"j1\",\"op\":\"create\",\"data\":{\"id\":\"j1\",\"submission_id\":\"s1\",\"judgement_type_id\":\"AC\"}}",
                "{\"type\":\"submissions\",\"id\":\"s2\",\"op\":\"create\",\"data\":{\"id\":\"s2\",\"team_id\":\"T_MAIN\",\"problem_id\":\"A\",\"contest_time\":\"0:20:00\"}}",
                "{\"type\":\"judgements\",\"id\":\"j2\",\"op\":\"create\",\"data\":{\"id\":\"j2\",\"submission_id\":\"s2\",\"judgement_type_id\":\"AC\"}}"
        );

        Contest contest = new Contest();
        contest.setName("Demo");
        contest.setMedalConfig(Map.of("mode", "count", "gold", 1, "silver", 0, "bronze", 0));

        ScoreboardService sb = new ScoreboardService(null, null, null, null, null, null, null, null, null);
        var res = RollcallSnapshotBuilder.assemble(assembler, sb, ndjson, contest);

        List<Map<String, Object>> teams = (List<Map<String, Object>>) res.data().get("teams");
        Map<String, Object> starTeam = teams.stream().filter(t -> "T_STAR".equals(t.get("id"))).findFirst().orElseThrow();
        Map<String, Object> mainTeam = teams.stream().filter(t -> "T_MAIN".equals(t.get("id"))).findFirst().orElseThrow();
        assertEquals(true, starTeam.get("starred"), "由 group.starred 派生的队伍 starred 必须为 true");
        assertEquals(false, mainTeam.get("starred"));

        Map<String, Object> meta = (Map<String, Object>) res.data().get("meta");
        Map<String, Object> medalsByTeam = (Map<String, Object>) meta.get("medalsByTeam");
        assertNull(medalsByTeam.get("T_STAR"), "打星队不占奖牌");
        assertEquals("gold", medalsByTeam.get("T_MAIN"), "正式队顺延拿金奖");
    }

    @Test
    @DisplayName("RegistrationController：设置组别打星并拒绝不存在的组别")
    void registrationControllerSetsAndValidatesStarredGroup() {
        RegistrationFormRepository forms = mock(RegistrationFormRepository.class);
        RegistrationRepository records = mock(RegistrationRepository.class);
        FieldTemplateRepository templates = mock(FieldTemplateRepository.class);
        ContestRepository contests = mock(ContestRepository.class);
        SeatAssignmentRepository sa = mock(SeatAssignmentRepository.class);
        ContestAccountRepository ca = mock(ContestAccountRepository.class);
        GroupRoomMappingRepository gm = mock(GroupRoomMappingRepository.class);
        RegistrationFormGuard guard = mock(RegistrationFormGuard.class);
        PushTaskService pushTasks = mock(PushTaskService.class);

        RegistrationController ctrl = new RegistrationController(
                forms, records, templates, contests, sa, ca, gm, guard, pushTasks);

        RegistrationForm form = new RegistrationForm();
        form.setId(5L);
        form.setName("校赛报名表");
        form.setSourceGroups(new LinkedHashMap<>(Map.of("外校导入", "打星组", "校内导入", "正式组")));
        form.setStarredGroups(new ArrayList<>());

        when(guard.requireWritable(5L)).thenReturn(form);
        when(forms.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(forms.findFrozenFlag(5L)).thenReturn(false);
        when(records.countByFormId(5L)).thenReturn(10L);
        when(records.findDistinctNonEmptySourceByFormId(5L)).thenReturn(List.of("外校导入", "校内导入"));
        when(records.countBySource(5L)).thenReturn(Map.of("外校导入", 4, "校内导入", 6));

        FormResponse r1 = ctrl.setGroupStarred(5L, Map.of("group", "打星组", "starred", true));
        assertEquals(List.of("打星组"), r1.getStarredGroups());

        FormResponse r2 = ctrl.setGroupStarred(5L, Map.of("group", "打星组", "starred", false));
        assertTrue(r2.getStarredGroups().isEmpty());

        assertThrows(ApiException.class, () -> ctrl.setGroupStarred(5L, Map.of("group", "不存在的组", "starred", true)));
    }

    @Test
    @DisplayName("OjScoreboardDomjudge：合并多个非隐藏 sortorder（正式组=0 与打星组=1）榜单行")
    void domjudgeAdapterMergesMultipleSortorders() throws Exception {
        DomjudgeClient client = mock(DomjudgeClient.class);
        OjScoreboardDomjudge adapter = new OjScoreboardDomjudge(client);

        String base = "http://dj.local";
        when(client.getJson(base, "u", "p", "http://dj.local/api/v4/contests/c1/scoreboard?public=false", 30))
                .thenReturn(Map.of(
                        "contest_time", "1:00:00",
                        "state", Map.of(),
                        "rows", List.of(Map.of(
                                "rank", 1, "team_id", "T_MAIN",
                                "score", Map.of("num_solved", 2, "total_time", 120),
                                "problems", List.of()))));
        when(client.getJson(base, "u", "p", "http://dj.local/api/v4/contests/c1/scoreboard?public=false&sortorder=1", 30))
                .thenReturn(Map.of(
                        "contest_time", "1:00:00",
                        "state", Map.of(),
                        "rows", List.of(Map.of(
                                "rank", 1, "team_id", "T_STAR",
                                "score", Map.of("num_solved", 3, "total_time", 90),
                                "problems", List.of()))));
        when(client.getJson(base, "u", "p", "http://dj.local/api/v4/contests/c1/teams", 30))
                .thenReturn(List.of(
                        Map.of("id", "T_MAIN", "name", "正式队", "group_ids", List.of("g-main")),
                        Map.of("id", "T_STAR", "name", "打星队", "group_ids", List.of("g-star"))));
        when(client.getJson(base, "u", "p", "http://dj.local/api/v4/contests/c1/problems", 30))
                .thenReturn(List.of(Map.of("id", "p1", "label", "A", "name", "Prob A", "ordinal", 1)));
        when(client.getJson(base, "u", "p", "http://dj.local/api/v4/organizations", 30))
                .thenReturn(List.of());
        when(client.getJson(base, "u", "p", "http://dj.local/api/v4/contests/c1/groups", 30))
                .thenReturn(List.of(
                        Map.of("id", "g-main", "categoryid", 10, "name", "正式组", "sortorder", 0, "hidden", false),
                        Map.of("id", "g-star", "categoryid", 11, "name", "打星组", "sortorder", 1, "hidden", false),
                        Map.of("id", "g-sys", "categoryid", 1, "name", "System", "sortorder", 9, "hidden", true)));

        var raw = adapter.fetchScoreboard(base, "u", "p", "c1", false);
        assertEquals(2, raw.rows().size(), "应合并 sortorder=0 与 sortorder=1 两组队伍");
        assertEquals("T_STAR", raw.rows().get(0).teamId(), "合并后按解题数/罚时排序，3 题打星队在 2 题正式队之前");
        assertEquals("T_MAIN", raw.rows().get(1).teamId());
    }

    private static Map<String, Object> djScoreboardRow(int rank, String teamId, int numSolved, int totalTime) {
        return Map.of(
                "rank", rank,
                "team_id", teamId,
                "score", Map.of("num_solved", numSolved, "total_time", totalTime),
                "problems", List.of());
    }

    private static Map<String, Object> djScoreboard(String contestTime, List<Map<String, Object>> rows) {
        return Map.of(
                "contest_time", contestTime,
                "state", Map.of(),
                "rows", rows);
    }

    private static void stubCommonDomjudgeMetadata(DomjudgeClient client, String base, String contestId,
                                                   List<Map<String, Object>> teams,
                                                   List<Map<String, Object>> groups) throws Exception {
        when(client.getJson(base, "u", "p", base + "/api/v4/contests/" + contestId + "/teams", 30))
                .thenReturn(teams);
        when(client.getJson(base, "u", "p", base + "/api/v4/contests/" + contestId + "/problems", 30))
                .thenReturn(List.of(Map.of("id", "p1", "label", "A", "name", "Prob A", "ordinal", 1)));
        when(client.getJson(base, "u", "p", base + "/api/v4/organizations", 30))
                .thenReturn(List.of());
        when(client.getJson(base, "u", "p", base + "/api/v4/contests/" + contestId + "/groups", 30))
                .thenReturn(groups);
    }

    @Test
    @DisplayName("OjScoreboardDomjudge：仅含单个非零 sortorder=1 可见组（默认榜单为空）自动补拉并返回全部队伍")
    void domjudgeAdapterFetchesSingleNonZeroSortorderWhenDefaultEmpty() throws Exception {
        DomjudgeClient client = mock(DomjudgeClient.class);
        OjScoreboardDomjudge adapter = new OjScoreboardDomjudge(client);
        String base = "http://dj.local";

        when(client.getJson(base, "u", "p", base + "/api/v4/contests/c1/scoreboard?public=false", 30))
                .thenReturn(djScoreboard("0:30:00", List.of()));
        when(client.getJson(base, "u", "p", base + "/api/v4/contests/c1/scoreboard?public=false&sortorder=1", 30))
                .thenReturn(djScoreboard("0:30:00", List.of(
                        djScoreboardRow(2, "BOT_2", 1, 40),
                        djScoreboardRow(1, "BOT_1", 3, 95))));
        stubCommonDomjudgeMetadata(client, base, "c1",
                List.of(
                        Map.of("id", "BOT_1", "name", "机器人一号", "group_ids", List.of("g-bot")),
                        Map.of("id", "BOT_2", "name", "机器人二号", "group_ids", List.of("12"))),
                List.of(
                        Map.of("id", "g-bot", "categoryid", 12, "name", "测试机器人组", "sortorder", 1, "hidden", false)));

        var raw = adapter.fetchScoreboard(base, "u", "p", "c1", false);
        assertEquals(2, raw.rows().size(), "仅含单个非零 sortorder=1 可见组时也必须补拉并返回全部队伍");
        assertEquals("BOT_1", raw.rows().get(0).teamId());
        assertEquals(3, raw.rows().get(0).numSolved());
        assertEquals("BOT_2", raw.rows().get(1).teamId());
        assertEquals(1, raw.rows().get(1).numSolved());

        verify(client).getJson(base, "u", "p", base + "/api/v4/contests/c1/scoreboard?public=false&sortorder=1", 30);
        verify(client, never()).getJson(eq(base), eq("u"), eq("p"), contains("sortorder=0"), anyInt());
    }

    @Test
    @DisplayName("OjScoreboardDomjudge：含多个非零 sortorder={1,2} 且无 0 时全部拉取、去重并按解题数/罚时/名次排序")
    void domjudgeAdapterMergesMultipleNonZeroSortordersWithDedupAndSorting() throws Exception {
        DomjudgeClient client = mock(DomjudgeClient.class);
        OjScoreboardDomjudge adapter = new OjScoreboardDomjudge(client);
        String base = "http://dj.local";

        when(client.getJson(base, "u", "p", base + "/api/v4/contests/c1/scoreboard?public=true", 30))
                .thenReturn(djScoreboard("2:00:00", List.of()));
        when(client.getJson(base, "u", "p", base + "/api/v4/contests/c1/scoreboard?public=true&sortorder=1", 30))
                .thenReturn(djScoreboard("2:00:00", List.of(
                        djScoreboardRow(1, "T1A", 4, 200),
                        djScoreboardRow(2, "T1B", 3, 150),
                        djScoreboardRow(3, "T_DUP", 3, 120))));
        when(client.getJson(base, "u", "p", base + "/api/v4/contests/c1/scoreboard?public=true&sortorder=2", 30))
                .thenReturn(djScoreboard("2:00:00", List.of(
                        djScoreboardRow(1, "T2A", 4, 180),
                        djScoreboardRow(1, "T2B", 3, 150),
                        djScoreboardRow(2, "T_DUP", 99, 1))));
        stubCommonDomjudgeMetadata(client, base, "c1",
                List.of(
                        Map.of("id", "T1A", "name", "组1甲", "group_ids", List.of("g-1")),
                        Map.of("id", "T1B", "name", "组1乙", "group_ids", List.of("g-1")),
                        Map.of("id", "T_DUP", "name", "跨组队", "group_ids", List.of("g-1", "g-2")),
                        Map.of("id", "T2A", "name", "组2甲", "group_ids", List.of("g-2")),
                        Map.of("id", "T2B", "name", "组2乙", "group_ids", List.of("g-2"))),
                List.of(
                        Map.of("id", "g-1", "categoryid", 21, "name", "非零组1", "sortorder", 1, "hidden", false),
                        Map.of("id", "g-2", "categoryid", 22, "name", "非零组2", "sortorder", 2, "hidden", false)));

        var raw = adapter.fetchScoreboard(base, "u", "p", "c1", true);
        assertEquals(5, raw.rows().size(), "应合并 sortorder=1 与 sortorder=2 且对跨组重复队伍去重");
        assertEquals(List.of("T2A", "T1A", "T_DUP", "T2B", "T1B"),
                raw.rows().stream().map(OjScoreboardBase.ScoreboardRow::teamId).toList(),
                "合并后应严格按 numSolved DESC -> totalTime ASC -> rank ASC 排序");

        var dupRow = raw.rows().stream().filter(r -> "T_DUP".equals(r.teamId())).findFirst().orElseThrow();
        assertEquals(3, dupRow.numSolved(), "去重应保留最先拉取到的 sortorder=1 记录，不被后续重复行覆盖");
        assertEquals(120, dupRow.totalTime());

        verify(client).getJson(base, "u", "p", base + "/api/v4/contests/c1/scoreboard?public=true&sortorder=1", 30);
        verify(client).getJson(base, "u", "p", base + "/api/v4/contests/c1/scoreboard?public=true&sortorder=2", 30);
        verify(client, never()).getJson(eq(base), eq("u"), eq("p"), contains("sortorder=0"), anyInt());
    }

    @Test
    @DisplayName("OjScoreboardDomjudge：仅含 sortorder=0 可见组时不发起 &sortorder=0 或未使用/隐藏队伍组的多余请求")
    void domjudgeAdapterSkipsExtraRequestsWhenOnlySortorderZeroVisible() throws Exception {
        DomjudgeClient client = mock(DomjudgeClient.class);
        OjScoreboardDomjudge adapter = new OjScoreboardDomjudge(client);
        String base = "http://dj.local";

        when(client.getJson(base, "u", "p", base + "/api/v4/contests/c1/scoreboard?public=true", 30))
                .thenReturn(djScoreboard("1:15:00", List.of(
                        djScoreboardRow(1, "T_MAIN", 5, 300))));
        stubCommonDomjudgeMetadata(client, base, "c1",
                List.of(
                        Map.of("id", "T_MAIN", "name", "正式队", "hidden", false, "group_ids", List.of("g-main")),
                        Map.of("id", "T_HID", "name", "隐藏测试队", "hidden", true, "group_ids", List.of("g-hidden-team-only"))),
                List.of(
                        Map.of("id", "g-main", "categoryid", 3, "name", "正式组", "sortorder", 0, "hidden", false),
                        Map.of("id", "g-hidden-team-only", "categoryid", 4, "name", "仅隐藏队使用", "sortorder", 2, "hidden", false),
                        Map.of("id", "g-unused", "categoryid", 5, "name", "空组", "sortorder", 3, "hidden", false)));

        var raw = adapter.fetchScoreboard(base, "u", "p", "c1", true);
        assertEquals(1, raw.rows().size());
        assertEquals("T_MAIN", raw.rows().get(0).teamId());

        verify(client, never()).getJson(any(), any(), any(), contains("sortorder="), anyInt());
    }

    @Test
    @DisplayName("OjScoreboardDomjudge：含 sortorder=0、sortorder=1 与 hidden=true（jury sortorder=100）时合并 0 与 1 并忽略隐藏组")
    void domjudgeAdapterMergesZeroAndOneWhileIgnoringHiddenJuryGroup() throws Exception {
        DomjudgeClient client = mock(DomjudgeClient.class);
        OjScoreboardDomjudge adapter = new OjScoreboardDomjudge(client);
        String base = "http://dj.local";

        when(client.getJson(base, "u", "p", base + "/api/v4/contests/c1/scoreboard?public=false", 30))
                .thenReturn(djScoreboard("1:45:00", List.of(
                        djScoreboardRow(1, "T_MAIN", 2, 100))));
        when(client.getJson(base, "u", "p", base + "/api/v4/contests/c1/scoreboard?public=false&sortorder=1", 30))
                .thenReturn(djScoreboard("1:45:00", List.of(
                        djScoreboardRow(1, "T_STAR", 4, 180),
                        djScoreboardRow(2, "T_MAIN", 9, 10))));
        stubCommonDomjudgeMetadata(client, base, "c1",
                List.of(
                        Map.of("id", "T_MAIN", "name", "正式队", "hidden", false, "group_ids", List.of("g-main")),
                        Map.of("id", "T_STAR", "name", "打星队", "hidden", false, "group_ids", List.of("g-star")),
                        Map.of("id", "T_JURY", "name", "评测裁判队", "hidden", false, "group_ids", List.of("g-jury"))),
                List.of(
                        Map.of("id", "g-main", "categoryid", 3, "name", "Participants", "sortorder", 0, "hidden", false),
                        Map.of("id", "g-star", "categoryid", 4, "name", "Observers", "sortorder", 1, "hidden", false),
                        Map.of("id", "g-jury", "categoryid", 2, "name", "jury", "sortorder", 100, "hidden", true)));

        var raw = adapter.fetchScoreboard(base, "u", "p", "c1", false);
        assertEquals(2, raw.rows().size(), "应合并 sortorder=0 与 sortorder=1，同时忽略 hidden=true 的 jury 组");
        assertEquals(List.of("T_STAR", "T_MAIN"),
                raw.rows().stream().map(OjScoreboardBase.ScoreboardRow::teamId).toList());
        assertEquals(2, raw.rows().get(1).numSolved(), "默认榜单中已存在的队伍不应被后续 sortorder 重复行覆盖");

        verify(client).getJson(base, "u", "p", base + "/api/v4/contests/c1/scoreboard?public=false&sortorder=1", 30);
        verify(client, never()).getJson(any(), any(), any(), contains("sortorder=0"), anyInt());
        verify(client, never()).getJson(any(), any(), any(), contains("sortorder=100"), anyInt());
    }

    @Test
    @DisplayName("OjScoreboardDomjudge：补拉某 sortorder 抛异常时优雅降级不中断，并继续合并其余 sortorder")
    void domjudgeAdapterDegradesGracefullyWhenExtraSortorderThrows() throws Exception {
        DomjudgeClient client = mock(DomjudgeClient.class);
        OjScoreboardDomjudge adapter = new OjScoreboardDomjudge(client);
        String base = "http://dj.local";

        when(client.getJson(base, "u", "p", base + "/api/v4/contests/c1/scoreboard?public=false", 30))
                .thenReturn(djScoreboard("2:10:00", List.of(
                        djScoreboardRow(1, "T_MAIN", 2, 110))));
        when(client.getJson(base, "u", "p", base + "/api/v4/contests/c1/scoreboard?public=false&sortorder=1", 30))
                .thenThrow(new IOException("simulated timeout on sortorder=1"));
        when(client.getJson(base, "u", "p", base + "/api/v4/contests/c1/scoreboard?public=false&sortorder=2", 30))
                .thenReturn(djScoreboard("2:10:00", List.of(
                        djScoreboardRow(1, "T_OK", 5, 240))));
        stubCommonDomjudgeMetadata(client, base, "c1",
                List.of(
                        Map.of("id", "T_MAIN", "name", "正式队", "group_ids", List.of("g-0")),
                        Map.of("id", "T_FAIL", "name", "失败组队", "group_ids", List.of("g-1")),
                        Map.of("id", "T_OK", "name", "成功组队", "group_ids", List.of("g-2"))),
                List.of(
                        Map.of("id", "g-0", "categoryid", 30, "name", "正式组", "sortorder", 0, "hidden", false),
                        Map.of("id", "g-1", "categoryid", 31, "name", "异常组", "sortorder", 1, "hidden", false),
                        Map.of("id", "g-2", "categoryid", 32, "name", "正常组", "sortorder", 2, "hidden", false)));

        var raw = adapter.fetchScoreboard(base, "u", "p", "c1", false);
        assertEquals(2, raw.rows().size(), "sortorder=1 异常时不应中断，应保留默认行并继续合并 sortorder=2");
        assertEquals(List.of("T_OK", "T_MAIN"),
                raw.rows().stream().map(OjScoreboardBase.ScoreboardRow::teamId).toList());

        verify(client).getJson(base, "u", "p", base + "/api/v4/contests/c1/scoreboard?public=false&sortorder=1", 30);
        verify(client).getJson(base, "u", "p", base + "/api/v4/contests/c1/scoreboard?public=false&sortorder=2", 30);
    }

    @Test
    @DisplayName("OjScoreboardDomjudge：读取 /groups 抛异常时优雅降级回退默认榜单")
    void domjudgeAdapterDegradesGracefullyWhenGroupsEndpointThrows() throws Exception {
        DomjudgeClient client = mock(DomjudgeClient.class);
        OjScoreboardDomjudge adapter = new OjScoreboardDomjudge(client);
        String base = "http://dj.local";

        when(client.getJson(base, "u", "p", base + "/api/v4/contests/c1/scoreboard?public=false", 30))
                .thenReturn(djScoreboard("2:20:00", List.of(
                        djScoreboardRow(1, "T_MAIN", 3, 150))));
        when(client.getJson(base, "u", "p", base + "/api/v4/contests/c1/teams", 30))
                .thenReturn(List.of(Map.of("id", "T_MAIN", "name", "正式队", "group_ids", List.of("g-0"))));
        when(client.getJson(base, "u", "p", base + "/api/v4/contests/c1/problems", 30))
                .thenReturn(List.of(Map.of("id", "p1", "label", "A", "name", "Prob A", "ordinal", 1)));
        when(client.getJson(base, "u", "p", base + "/api/v4/organizations", 30))
                .thenReturn(List.of());
        when(client.getJson(base, "u", "p", base + "/api/v4/contests/c1/groups", 30))
                .thenThrow(new DomjudgeClient.HttpStatusException(500, "groups endpoint unavailable"));

        var raw = adapter.fetchScoreboard(base, "u", "p", "c1", false);
        assertEquals(1, raw.rows().size(), "/groups 异常时应优雅降级返回默认榜单");
        assertEquals("T_MAIN", raw.rows().get(0).teamId());
        verify(client, never()).getJson(any(), any(), any(), contains("sortorder="), anyInt());
    }
}

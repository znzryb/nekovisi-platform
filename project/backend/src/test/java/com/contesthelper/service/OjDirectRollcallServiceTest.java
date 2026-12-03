package com.contesthelper.service;

import com.contesthelper.config.AppProperties;
import com.contesthelper.model.OjConfig;
import com.contesthelper.repository.OjConfigRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OjDirectRollcallServiceTest {

    @TempDir
    Path tempDir;

    private RollcallSlotService newSlotService() {
        AppProperties props = new AppProperties();
        props.setDataDir(tempDir.toString());
        return new RollcallSlotService(props, new ObjectMapper());
    }

    private OjDirectRollcallService newDirectService(OjConfigRepository ojRepo,
                                                     DomjudgeClient client,
                                                     RollcallSlotService slotService) {
        ObjectMapper mapper = new ObjectMapper();
        return new OjDirectRollcallService(ojRepo, client, new RollcallDataAssembler(mapper), slotService, mapper);
    }

    private static final String SAMPLE_RAW_NDJSON = """
            {"type":"contest","id":"c9","data":{"id":"c9","name":"2026萌新测试赛","duration":"4:00:00.000","penalty_time":20}}
            {"type":"state","data":{"started":"2026-12-03T12:00:00+08:00","frozen":null,"ended":"2026-12-03T16:00:00+08:00"}}
            {"type":"judgement-types","id":"AC","data":{"id":"AC","penalty":false}}
            {"type":"judgement-types","id":"WA","data":{"id":"WA","penalty":true}}
            {"type":"groups","id":"g-in","data":{"id":"g-in","name":"本校-新生组","sortorder":0,"hidden":false}}
            {"type":"groups","id":"g-out","data":{"id":"g-out","name":"外校-新生组","sortorder":0,"hidden":false}}
            {"type":"groups","id":"g-hs","data":{"id":"g-hs","name":"中学组","sortorder":0,"hidden":false}}
            {"type":"groups","id":"g-jury","data":{"id":"g-jury","name":"Jury","sortorder":100,"hidden":true}}
            {"type":"problems","id":"p1","data":{"id":"p1","label":"A","name":"Alpha","ordinal":1}}
            {"type":"teams","id":"t1","data":{"id":"t1","name":"东华一队","group_ids":["g-in"]}}
            {"type":"teams","id":"t2","data":{"id":"t2","name":"华师一队","group_ids":["g-out"]}}
            {"type":"teams","id":"t3","data":{"id":"t3","name":"松江七中","group_ids":["g-hs"]}}
            {"type":"teams","id":"t4","data":{"id":"t4","name":"裁判测题","group_ids":["g-jury"]}}
            {"type":"submissions","id":"s1","data":{"id":"s1","team_id":"t1","problem_id":"p1","contest_time":"0:30:00.000"}}
            {"type":"judgements","id":"j1","data":{"id":"j1","submission_id":"s1","judgement_type_id":"AC"}}
            {"type":"submissions","id":"s2","data":{"id":"s2","team_id":"t2","problem_id":"p1","contest_time":"3:20:00.000"}}
            {"type":"judgements","id":"j2","data":{"id":"j2","submission_id":"s2","judgement_type_id":"AC"}}
            {"type":"submissions","id":"s3","data":{"id":"s3","team_id":"t3","problem_id":"p1","contest_time":"3:30:00.000"}}
            {"type":"judgements","id":"j3","data":{"id":"j3","submission_id":"s3","judgement_type_id":"AC"}}
            {"type":"submissions","id":"s4","data":{"id":"s4","team_id":"t4","problem_id":"p1","contest_time":"3:40:00.000"}}
            {"type":"judgements","id":"j4","data":{"id":"j4","submission_id":"s4","judgement_type_id":"AC"}}
            """;

    @Test
    @SuppressWarnings("unchecked")
    void defaultsToLastOneHourFreezeAndAppliesMultiGroupMergeStarredExclude() {
        RollcallSlotService slots = newSlotService();
        OjDirectRollcallService service = newDirectService(mock(OjConfigRepository.class), mock(DomjudgeClient.class), slots);

        var rules = new OjDirectRollcallService.DirectRuleConfig(
                null, // 未显式指定封榜时长且原比赛无封榜 -> 默认最后 60 分钟（3:00:00 起封榜）
                List.of(
                        new OjDirectRollcallService.GroupRule("g-in", "本校-新生组", "official", "大学组"),
                        new OjDirectRollcallService.GroupRule("g-out", "外校-新生组", "official", "大学组"),
                        new OjDirectRollcallService.GroupRule("g-hs", "中学组", "starred", ""),
                        new OjDirectRollcallService.GroupRule("g-jury", "Jury", "exclude", "")
                ),
                Map.of(
                        "mode", "count",
                        "groups", Map.of(
                                "大学组", Map.of("gold", 1, "gold_max", 0, "silver", 1, "silver_max", 0, "bronze", 0, "bronze_max", 0)
                        )
                )
        );

        RollcallDataAssembler.AssembleResult res = service.assembleWithRules(SAMPLE_RAW_NDJSON, "自定义标题", rules, 2);

        assertTrue(res.freezeEnabled(), "未设封榜的 4h 比赛应默认按最后 1 小时封榜");
        // s1 在 0:30（封榜前），s2(3:20) 和 s3(3:30) 在封榜后，s4(t4=Jury) 已被排除 -> 待揭晓提交应为 2 条
        assertEquals(2, res.pendingCount());

        Map<String, Object> data = res.data();
        List<Map<String, Object>> teams = (List<Map<String, Object>>) data.get("teams");
        assertEquals(3, teams.size(), "Jury 队 t4 应被完全排除");
        assertTrue(teams.stream().noneMatch(t -> "t4".equals(t.get("id"))));

        Map<String, Object> t1 = teams.stream().filter(t -> "t1".equals(t.get("id"))).findFirst().orElseThrow();
        Map<String, Object> t2 = teams.stream().filter(t -> "t2".equals(t.get("id"))).findFirst().orElseThrow();
        Map<String, Object> t3 = teams.stream().filter(t -> "t3".equals(t.get("id"))).findFirst().orElseThrow();
        assertEquals("大学组", t1.get("group"));
        assertEquals("大学组", t2.get("group"));
        assertEquals("中学组", t3.get("group"));
        assertEquals(Boolean.FALSE, t1.get("starred"));
        assertEquals(Boolean.TRUE, t3.get("starred"));

        Map<String, Object> meta = (Map<String, Object>) data.get("meta");
        assertEquals(60, meta.get("freezeMinutes"));
        assertEquals(2, meta.get("pendingJudgements"));
        Map<String, Object> medalsByTeam = (Map<String, Object>) meta.get("medalsByTeam");
        assertEquals("gold", medalsByTeam.get("t1"));
        assertEquals("silver", medalsByTeam.get("t2"));
        assertNull(medalsByTeam.get("t3"), "打星队不拿奖牌");
    }

    @Test
    void silentAutoRefreshFailurePreservesSnapshotAndKeepsEnabled() throws Exception {
        RollcallSlotService slots = newSlotService();
        OjConfigRepository ojRepo = mock(OjConfigRepository.class);
        DomjudgeClient djClient = mock(DomjudgeClient.class);

        OjConfig oj = new OjConfig();
        oj.setId(1L);
        oj.setName("校内 DOMjudge");
        oj.setBaseUrl("http://10.199.227.101/domjudge");
        oj.setUsername("admin");
        oj.setPassword("secret");
        when(ojRepo.findById(1L)).thenReturn(Optional.of(oj));

        OjDirectRollcallService service = newDirectService(ojRepo, djClient, slots);

        // 先写入一份离线快照到槽位 6，并开启自动更新
        var initialRes = service.assembleWithRules(SAMPLE_RAW_NDJSON, "金马赛", null, 0);
        RollcallSlotService.SlotMeta initMeta = new RollcallSlotService.SlotMeta(
                6, true, null, "金马赛", RollcallSlotService.nowIso(),
                3, 1, initialRes.pendingCount(), initialRes.freezeEnabled(),
                "oj_direct", 1L, "校内 DOMjudge", "2026JinMa",
                60, 0, true, 30,
                RollcallSlotService.nowIso(), RollcallSlotService.nowIso(), true, null,
                1L, true, Map.of("freeze_minutes", 60));
        RollcallSlotService.SlotMeta saved = slots.writeRichSlot(6, initMeta, initialRes.data(), SAMPLE_RAW_NDJSON, true);
        long revBefore = saved.effectiveRevision();
        String successBefore = saved.lastSuccessAt();

        // 模拟断网失败
        when(djClient.getJson(anyString(), anyString(), anyString(), anyString(), anyInt()))
                .thenThrow(new IOException("Connection refused"));

        // 自动更新调用不抛异常
        Map<String, Object> autoOut = assertDoesNotThrow(() -> service.refreshSlotFromOj(6, true));
        assertEquals(Boolean.FALSE, autoOut.get("ok"));

        // 验证：快照完好、自动更新依然开启、dataRevision 与 lastSuccessAt 均未变
        RollcallSlotService.SlotContent after = slots.readSlot(6);
        assertTrue(after.meta().isAutoRefreshOn(), "自动更新失败绝不能关闭开关");
        assertEquals(Boolean.FALSE, after.meta().lastAttemptOk());
        assertNotNull(after.meta().lastError());
        assertEquals(revBefore, after.meta().effectiveRevision());
        assertEquals(successBefore, after.meta().lastSuccessAt());
        assertEquals("rollboard/1", after.data().get("schema"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void offlineRuleReapplyWorksWithoutOjNetworkAndSupports8SlotsAndJsonImport() {
        RollcallSlotService slots = newSlotService();
        OjDirectRollcallService service = newDirectService(mock(OjConfigRepository.class), mock(DomjudgeClient.class), slots);

        // 8 个槽位全部可列出
        assertEquals(8, slots.listSlots().size());

        // 写入槽位 7 带 raw feed
        var init = service.assembleWithRules(SAMPLE_RAW_NDJSON, "离线重算测试", null, 0);
        RollcallSlotService.SlotMeta meta = new RollcallSlotService.SlotMeta(
                7, true, null, "离线重算测试", RollcallSlotService.nowIso(),
                3, 1, init.pendingCount(), init.freezeEnabled(),
                "oj_direct", 1L, "OJ", "c9", 60, 0, false, 30,
                RollcallSlotService.nowIso(), RollcallSlotService.nowIso(), true, null,
                1L, true, Map.of("freeze_minutes", 60));
        slots.writeRichSlot(7, meta, init.data(), SAMPLE_RAW_NDJSON, true);

        // 完全不连 OJ，把封榜改为 0 分钟且排除外校组，验证离线重算立刻生效
        var newRules = new OjDirectRollcallService.DirectRuleConfig(
                0,
                List.of(
                        new OjDirectRollcallService.GroupRule("g-in", "本校-新生组", "official", ""),
                        new OjDirectRollcallService.GroupRule("g-out", "外校-新生组", "exclude", ""),
                        new OjDirectRollcallService.GroupRule("g-hs", "中学组", "exclude", ""),
                        new OjDirectRollcallService.GroupRule("g-jury", "Jury", "exclude", "")
                ),
                null
        );
        Map<String, Object> out = service.reapplyRulesOffline(7, "只滚本校", newRules);
        assertEquals(Boolean.TRUE, out.get("offline"));
        assertEquals(Boolean.FALSE, out.get("freeze_enabled"));

        RollcallSlotService.SlotContent reloaded = slots.readSlot(7);
        assertEquals("只滚本校", reloaded.meta().contestName());
        assertEquals(1, ((List<?>) reloaded.data().get("teams")).size());

        // 导入 JSON 到槽位 8
        RollcallSlotService.SlotMeta imported = slots.importJsonSlot(8, "外部导入", reloaded.data(), false);
        assertEquals(8, imported.slot());
        assertEquals("json_import", imported.sourceType());
        assertEquals("外部导入", imported.contestName());
        assertEquals(1, imported.teamCount());
    }
}

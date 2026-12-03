package com.contesthelper.controller;

import com.contesthelper.exception.ApiException;
import com.contesthelper.service.OjDirectRollcallService;
import com.contesthelper.service.RollcallSlotService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 直连 DOMjudge 已有比赛滚榜 + 槽位离线规则重算 + 自动更新配置 + .rboard.json 导入/导出。
 */
@RestController
@RequestMapping("/api/rollcall")
public class RollcallDirectController {

    private final OjDirectRollcallService directService;
    private final RollcallSlotService slotService;
    private final ObjectMapper mapper;

    public RollcallDirectController(OjDirectRollcallService directService,
                                    RollcallSlotService slotService,
                                    ObjectMapper mapper) {
        this.directService = directService;
        this.slotService = slotService;
        this.mapper = mapper;
    }

    /** 探查指定 OJ 实例上的某场 DOMjudge 比赛（时长、封榜默认值、真实分组及人数）。 */
    @GetMapping("/oj/{ojConfigId}/contests/{ojContestId}/inspect")
    public Map<String, Object> inspectOjContest(@PathVariable Long ojConfigId,
                                                @PathVariable String ojContestId) {
        return directService.inspectOjContest(ojConfigId, ojContestId);
    }

    /** 直接拉取 DOMjudge 比赛到指定槽位（1..8），并持久化规则与自动更新配置。 */
    @PostMapping("/oj/pull")
    public Map<String, Object> pullOjContest(@RequestBody Map<String, Object> body) {
        if (body == null) throw ApiException.badRequest("请求体不能为空");
        Long ojConfigId = toLong(body.get("oj_config_id"));
        String ojContestId = str(body.get("oj_contest_id"));
        int slot = toInt(body.get("slot"), 1);
        boolean overwrite = boolVal(body.get("overwrite"));
        String title = str(body.get("title"));
        boolean autoRefresh = boolVal(body.get("auto_refresh_enabled"));
        Integer intervalSec = body.get("auto_refresh_interval_sec") != null
                ? toInt(body.get("auto_refresh_interval_sec"), RollcallSlotService.DEFAULT_REFRESH_INTERVAL_SEC)
                : RollcallSlotService.DEFAULT_REFRESH_INTERVAL_SEC;

        OjDirectRollcallService.DirectRuleConfig rules = parseRuleConfig(body);
        return directService.pullToSlot(
                ojConfigId, ojContestId, slot, overwrite, title, rules, autoRefresh, intervalSec);
    }

    /** 手动立即从已绑定的 DOMjudge 比赛刷新槽位（保留分组/奖牌/封榜规则）。 */
    @PostMapping("/slots/{slot}/refresh")
    public Map<String, Object> refreshSlot(@PathVariable int slot) {
        return directService.refreshSlotFromOj(slot, false);
    }

    /** 修改槽位的封榜时长、多分组角色/合并规则与奖牌配置，基于本地原始 feed 100% 离线重算。 */
    @PutMapping("/slots/{slot}/rules")
    public Map<String, Object> updateSlotRules(@PathVariable int slot,
                                               @RequestBody Map<String, Object> body) {
        if (body == null) throw ApiException.badRequest("请求体不能为空");
        String title = str(body.get("title"));
        OjDirectRollcallService.DirectRuleConfig rules = parseRuleConfig(body);
        return directService.reapplyRulesOffline(slot, title, rules);
    }

    /** 开关槽位后台自动更新并设置轮询周期（秒）。 */
    @PutMapping("/slots/{slot}/auto-refresh")
    public RollcallSlotService.SlotMeta updateAutoRefresh(@PathVariable int slot,
                                                          @RequestBody Map<String, Object> body) {
        if (body == null) throw ApiException.badRequest("请求体不能为空");
        boolean enabled = boolVal(body.get("enabled"));
        Integer intervalSec = body.get("interval_sec") != null ? toInt(body.get("interval_sec"), 30) : null;
        return slotService.updateAutoRefresh(slot, enabled, intervalSec);
    }

    /** 从本地导入 .rboard.json 到指定槽位（1..8）。 */
    @PostMapping("/slots/{slot}/import-json")
    @SuppressWarnings("unchecked")
    public Map<String, Object> importSlotJson(@PathVariable int slot,
                                              @RequestParam(defaultValue = "false") boolean overwrite,
                                              @RequestBody Map<String, Object> body) {
        if (body == null) throw ApiException.badRequest("导入内容不能为空");
        String title = str(body.get("title"));
        Map<String, Object> data;
        if (body.get("data") instanceof Map<?, ?> inner) {
            data = (Map<String, Object>) inner;
        } else {
            data = body;
        }
        RollcallSlotService.SlotMeta saved = slotService.importJsonSlot(slot, title, data, overwrite);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("slot", saved);
        return out;
    }

    /** 导出指定槽位的离线 .rboard.json 文件（可直接拷贝到备用电脑导入）。 */
    @GetMapping("/slots/{slot}/export-json")
    public ResponseEntity<byte[]> exportSlotJson(@PathVariable int slot) {
        RollcallSlotService.SlotContent content = slotService.readSlot(slot);
        try {
            byte[] bytes = mapper.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(content.data())
                    .getBytes(StandardCharsets.UTF_8);
            String safeName = sanitizeFilename(content.meta().contestName(), "slot-" + slot);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setContentDisposition(ContentDisposition.attachment()
                    .filename(safeName + ".rboard.json", StandardCharsets.UTF_8)
                    .build());
            return ResponseEntity.ok().headers(headers).body(bytes);
        } catch (Exception e) {
            throw new RuntimeException("导出槽位 " + slot + " JSON 失败", e);
        }
    }

    // ==================== 解析辅助 ====================

    @SuppressWarnings("unchecked")
    private OjDirectRollcallService.DirectRuleConfig parseRuleConfig(Map<String, Object> body) {
        Integer freezeMinutes = body.get("freeze_minutes") != null ? toInt(body.get("freeze_minutes"), 60) : null;
        List<OjDirectRollcallService.GroupRule> groupRules = new ArrayList<>();
        if (body.get("group_rules") instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    String id = str(m.get("id"));
                    String name = str(m.get("name"));
                    String role = str(m.get("role"));
                    String mergeInto = str(m.get("merge_into"));
                    if (mergeInto == null) mergeInto = str(m.get("mergeInto"));
                    if (id != null || name != null) {
                        groupRules.add(new OjDirectRollcallService.GroupRule(
                                id != null ? id : name,
                                name != null ? name : id,
                                role,
                                mergeInto));
                    }
                }
            }
        }
        Map<String, Object> medalConfig = body.get("medal_config") instanceof Map<?, ?> m && !m.isEmpty()
                ? (Map<String, Object>) m : null;
        return new OjDirectRollcallService.DirectRuleConfig(freezeMinutes, groupRules, medalConfig);
    }

    private static String sanitizeFilename(String raw, String fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        String cleaned = raw.trim().replaceAll("[\\\\/:*?\"<>|\\s]+", "-");
        return cleaned.isBlank() ? fallback : cleaned;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static Long toLong(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.longValue();
        try { return Long.parseLong(String.valueOf(o)); } catch (Exception e) { return null; }
    }

    private static int toInt(Object o, int def) {
        if (o == null) return def;
        if (o instanceof Number n) return n.intValue();
        try { return Integer.parseInt(String.valueOf(o)); } catch (Exception e) { return def; }
    }

    private static boolean boolVal(Object o) {
        if (o instanceof Boolean b) return b;
        return "true".equalsIgnoreCase(String.valueOf(o));
    }
}

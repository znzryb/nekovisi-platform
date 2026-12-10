package com.contesthelper.controller;

import com.contesthelper.exception.ApiException;
import com.contesthelper.service.OjDirectRollcallService;
import com.contesthelper.service.PlatformRollcallService;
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
 * 平台比赛滚榜离线快照、现场临时调参、静默自动更新与离线导出接口。
 *
 * <p>全部受 {@link com.contesthelper.config.AdminOnlyFilter} 保护。
 */
@RestController
@RequestMapping("/api/rollcall/contests")
public class PlatformRollcallController {

    private final PlatformRollcallService platformRollcallService;
    private final ObjectMapper mapper;

    public PlatformRollcallController(PlatformRollcallService platformRollcallService,
                                      ObjectMapper mapper) {
        this.platformRollcallService = platformRollcallService;
        this.mapper = mapper;
    }

    /** 列出所有平台比赛的滚榜快照元数据（按比赛 ID 倒序，纯本地读，0 OJ 请求）。 */
    @GetMapping
    public List<PlatformRollcallService.PlatformRollcallMeta> listContests() {
        return platformRollcallService.listContests();
    }

    /** 读取单场平台比赛的滚榜快照（纯本地读，0 OJ 请求；无任何可用快照/归档/缓存返回 404）。 */
    @GetMapping("/{contestId}")
    public Map<String, Object> getContestRollcall(@PathVariable Long contestId) {
        PlatformRollcallService.PlatformRollcallContent content =
                platformRollcallService.getContestRollcall(contestId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("meta", content.meta());
        out.put("data", content.data());
        return out;
    }

    /** 手动立即从 OJ 同步该平台比赛的滚榜快照（归档态 0 OJ 直接返回归档数据）。 */
    @PostMapping("/{contestId}/sync")
    public Map<String, Object> syncContest(@PathVariable Long contestId,
                                           @RequestBody(required = false) Map<String, Object> body) {
        return platformRollcallService.syncContest(contestId, false);
    }

    /** 开关平台比赛滚榜后台自动更新并设置轮询间隔（归档态或未绑定 OJ 抛 400）。 */
    @PutMapping("/{contestId}/auto-refresh")
    public Map<String, Object> updateAutoRefresh(@PathVariable Long contestId,
                                                 @RequestBody Map<String, Object> body) {
        if (body == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        boolean enabled = boolVal(body.get("enabled"));
        Integer intervalSec = body.get("interval_sec") != null
                ? toInt(body.get("interval_sec"), PlatformRollcallService.DEFAULT_REFRESH_INTERVAL_SEC)
                : null;
        PlatformRollcallService.PlatformRollcallMeta meta =
                platformRollcallService.updateAutoRefresh(contestId, enabled, intervalSec);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("meta", meta);
        return out;
    }

    /** 现场临时覆盖封榜时长/分组治理/奖牌配置，100% 离线重算，绝不修改 DB 中 Contest 表。 */
    @PutMapping("/{contestId}/rules")
    @SuppressWarnings("unchecked")
    public Map<String, Object> updateRuleOverride(@PathVariable Long contestId,
                                                  @RequestBody Map<String, Object> body) {
        if (body == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        boolean hasTitleKey = body.containsKey("title");
        String title = str(body.get("title"));
        Integer freezeMinutes = body.get("freeze_minutes") != null
                ? toInt(body.get("freeze_minutes"), 0) : null;
        List<OjDirectRollcallService.GroupRule> groupRules = parseGroupRules(body.get("group_rules"));
        boolean hasMedalConfig = body.containsKey("medal_config");
        Map<String, Object> medalConfig = body.get("medal_config") instanceof Map<?, ?> m && !m.isEmpty()
                ? (Map<String, Object>) m : null;
        return platformRollcallService.updateRuleOverride(
                contestId, hasTitleKey, title, freezeMinutes, groupRules, hasMedalConfig, medalConfig);
    }

    /** 清除现场临时规则覆盖，恢复平台比赛当前默认配置并纯离线重算。 */
    @DeleteMapping("/{contestId}/rules")
    public Map<String, Object> clearRuleOverride(@PathVariable Long contestId) {
        return platformRollcallService.clearRuleOverride(contestId);
    }

    /** 导出平台比赛滚榜离线 .rboard.json 附件（可直接拷贝至备用机导入）。 */
    @GetMapping("/{contestId}/export-json")
    public ResponseEntity<byte[]> exportJson(@PathVariable Long contestId) {
        PlatformRollcallService.PlatformRollcallContent content =
                platformRollcallService.getContestRollcall(contestId);
        try {
            byte[] bytes = mapper.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(content.data())
                    .getBytes(StandardCharsets.UTF_8);
            String title = content.meta() != null ? content.meta().contestName() : null;
            if (content.meta() != null && content.meta().ruleOverride() != null) {
                Object overrideTitle = content.meta().ruleOverride().get("title");
                if (overrideTitle != null && !String.valueOf(overrideTitle).isBlank()) {
                    title = String.valueOf(overrideTitle);
                }
            }
            String safeName = sanitizeFilename(title, "contest-" + contestId);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setContentDisposition(ContentDisposition.attachment()
                    .filename(safeName + ".rboard.json", StandardCharsets.UTF_8)
                    .build());
            return ResponseEntity.ok().headers(headers).body(bytes);
        } catch (Exception e) {
            throw new RuntimeException("导出比赛 #" + contestId + " 滚榜 JSON 失败", e);
        }
    }

    // ==================== 解析辅助 ====================

    private List<OjDirectRollcallService.GroupRule> parseGroupRules(Object raw) {
        List<OjDirectRollcallService.GroupRule> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    String id = str(m.get("id"));
                    String name = str(m.get("name"));
                    String role = str(m.get("role"));
                    String mergeInto = str(m.get("merge_into"));
                    if (mergeInto == null) {
                        mergeInto = str(m.get("mergeInto"));
                    }
                    if (id != null || name != null) {
                        out.add(new OjDirectRollcallService.GroupRule(
                                id != null ? id : name,
                                name != null ? name : id,
                                role,
                                mergeInto));
                    }
                }
            }
        }
        return out;
    }

    private static String sanitizeFilename(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String cleaned = raw.trim().replaceAll("[\\p{Cntrl}\\\\/:*?\"<>|\\s]+", "-");
        if (cleaned.length() > 120) {
            cleaned = cleaned.substring(0, 120);
        }
        return cleaned.isBlank() ? fallback : cleaned;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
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
        } catch (Exception e) {
            return def;
        }
    }

    private static boolean boolVal(Object o) {
        if (o instanceof Boolean b) {
            return b;
        }
        return "true".equalsIgnoreCase(String.valueOf(o));
    }
}

package com.contesthelper.service;

import com.contesthelper.exception.ApiException;
import com.contesthelper.model.OjConfig;
import com.contesthelper.repository.OjConfigRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 直连 DOMjudge 已有比赛滚榜服务：
 * <ul>
 *   <li>无需先建本地报名表与比赛，直接探查/拉取 DOMjudge 任意已有比赛写入离线槽位（1..8）</li>
 *   <li>未设封榜时长时默认按比赛最后 60 分钟封榜，同时支持界面手动修改并随槽位持久化</li>
 *   <li>复杂多分组治理：每个 DOMjudge 原组支持独立设角色（official/starred/exclude）、
 *       可选合并至同一算奖组、逐组独立算奖或全局统一算奖，支持断网本地离线重算</li>
 *   <li>自动更新与手动更新均宽容跳过未判完（pending）提交；自动更新失败完全静默，
 *       绝不覆盖已有成功快照、绝不关停自动更新开关</li>
 * </ul>
 */
@Service
public class OjDirectRollcallService {

    private static final Logger log = LoggerFactory.getLogger(OjDirectRollcallService.class);

    public static final int DEFAULT_FALLBACK_FREEZE_MINUTES = 60;
    private static final int TIMEOUT_SECONDS = 30;
    private static final DateTimeFormatter ISO_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx");
    private static final ZoneOffset CN_OFFSET = ZoneOffset.ofHours(8);
    private static final Pattern RELTIME_PATTERN = Pattern.compile("^(-)?(\\d+):(\\d{2}):(\\d{2})(?:\\.(\\d+))?$");

    private final OjConfigRepository ojConfigs;
    private final DomjudgeClient client;
    private final DomjudgeContestSnapshotFetcher snapshotFetcher;
    private final RollcallDataAssembler assembler;
    private final RollcallSlotService slotService;
    private final ObjectMapper mapper;

    public OjDirectRollcallService(OjConfigRepository ojConfigs,
                                   DomjudgeClient client,
                                   RollcallDataAssembler assembler,
                                   RollcallSlotService slotService,
                                   ObjectMapper mapper) {
        this(ojConfigs, client, new DomjudgeContestSnapshotFetcher(client), assembler, slotService, mapper);
    }

    @Autowired
    public OjDirectRollcallService(OjConfigRepository ojConfigs,
                                   DomjudgeClient client,
                                   DomjudgeContestSnapshotFetcher snapshotFetcher,
                                   RollcallDataAssembler assembler,
                                   RollcallSlotService slotService,
                                   ObjectMapper mapper) {
        this.ojConfigs = ojConfigs;
        this.client = client;
        this.snapshotFetcher = snapshotFetcher != null ? snapshotFetcher : new DomjudgeContestSnapshotFetcher(client);
        this.assembler = assembler;
        this.slotService = slotService;
        this.mapper = mapper;
    }

    // ==================== 公共数据结构 ====================

    /** 单个 DOMjudge 原组别的治理规则。 */
    public record GroupRule(String id, String name, String role, String mergeInto) {
        public String normalizedRole() {
            if (role == null) return "official";
            return switch (role.trim().toLowerCase(Locale.ROOT)) {
                case "starred", "star" -> "starred";
                case "exclude", "excluded", "hidden" -> "exclude";
                default -> "official";
            };
        }

        public String normalizedMergeInto() {
            return mergeInto == null ? "" : mergeInto.trim();
        }
    }

    /** 槽位持久化并可离线重算的规则集。 */
    public record DirectRuleConfig(
            Integer freezeMinutes,
            List<GroupRule> groupRules,
            Map<String, Object> medalConfig
    ) {
    }

    /** 探查 OJ 比赛返回的组别摘要。 */
    public record RawGroupInfo(
            String id,
            String name,
            int sortorder,
            boolean hidden,
            int teamCount,
            String defaultRole
    ) {
    }

    // ==================== 1. 探查 OJ 比赛 ====================

    public Map<String, Object> inspectOjContest(Long ojConfigId, String ojContestId) {
        OjConfig oj = requireOj(ojConfigId);
        String cid = requireNonBlank(ojContestId, "oj_contest_id 不能为空");
        String baseUrl = oj.getBaseUrl();
        String user = oj.getUsername();
        String pass = oj.getPassword();

        try {
            Map<String, Object> contest = asMap(client.getJson(baseUrl, user, pass,
                    apiUrl(baseUrl, "/contests/" + enc(cid)), TIMEOUT_SECONDS));
            List<Map<String, Object>> teams = asMapList(client.getJson(baseUrl, user, pass,
                    apiUrl(baseUrl, "/contests/" + enc(cid) + "/teams"), TIMEOUT_SECONDS));
            List<Map<String, Object>> groups = safeList(baseUrl, user, pass,
                    "/contests/" + enc(cid) + "/groups", TIMEOUT_SECONDS);
            List<Map<String, Object>> problems = safeList(baseUrl, user, pass,
                    "/contests/" + enc(cid) + "/problems", TIMEOUT_SECONDS);
            Map<String, Object> scoreboard = safeMap(baseUrl, user, pass,
                    "/contests/" + enc(cid) + "/scoreboard?public=false", TIMEOUT_SECONDS);

            Map<String, Object> state = asMap(scoreboard.get("state"));
            if (state.isEmpty()) {
                state = safeMap(baseUrl, user, pass, "/contests/" + enc(cid) + "/state", TIMEOUT_SECONDS);
            }
            long durationSec = resolveDurationSec(contest, state);
            long ojFreezeSec = resolveOjFreezeDurationSec(contest, state, durationSec);
            boolean freezeFromOj = ojFreezeSec > 0;
            int defaultFreezeMin = freezeFromOj
                    ? (int) Math.max(1L, Math.round(ojFreezeSec / 60.0))
                    : DEFAULT_FALLBACK_FREEZE_MINUTES;

            List<RawGroupInfo> groupInfos = summarizeRawGroups(groups, teams);
            List<Map<String, Object>> groupsOut = new ArrayList<>();
            for (RawGroupInfo g : groupInfos) {
                Map<String, Object> gm = new LinkedHashMap<>();
                gm.put("id", g.id());
                gm.put("name", g.name());
                gm.put("sortorder", g.sortorder());
                gm.put("hidden", g.hidden());
                gm.put("team_count", g.teamCount());
                gm.put("default_role", g.defaultRole());
                groupsOut.add(gm);
            }

            String contestName = firstNonBlank(str(contest.get("name")), str(contest.get("formal_name")), cid);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("oj_config_id", oj.getId());
            out.put("oj_config_name", oj.getName());
            out.put("oj_contest_id", cid);
            out.put("contest_name", contestName);
            out.put("shortname", firstNonBlank(str(contest.get("shortname")), cid));
            out.put("start_time", str(contest.get("start_time")));
            out.put("end_time", str(contest.get("end_time")));
            out.put("duration_sec", durationSec);
            out.put("oj_freeze_duration_sec", ojFreezeSec);
            out.put("freeze_from_oj", freezeFromOj);
            out.put("default_freeze_minutes", defaultFreezeMin);
            out.put("penalty_time", contest.get("penalty_time") != null ? toInt(contest.get("penalty_time"), 20) : 20);
            out.put("problem_count", problems.size());
            out.put("team_count", teams.size());
            out.put("groups", groupsOut);
            out.put("state", state);
            return out;
        } catch (ApiException e) {
            throw e;
        } catch (DomjudgeClient.HttpStatusException e) {
            throw new ApiException(502, "DOMjudge 返回 HTTP " + e.statusCode + "，请检查比赛 ID 或权限");
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw ApiException.badGateway(e, log);
        }
    }

    // ==================== 2. 直接拉取并写入槽位 ====================

    public Map<String, Object> pullToSlot(Long ojConfigId,
                                          String ojContestId,
                                          int slot,
                                          boolean overwrite,
                                          String customTitle,
                                          DirectRuleConfig rules,
                                          boolean autoRefreshEnabled,
                                          Integer autoRefreshIntervalSec) {
        slotService.validateSlot(slot);
        SlotPrecheck(slot, overwrite);
        OjConfig oj = requireOj(ojConfigId);
        String cid = requireNonBlank(ojContestId, "oj_contest_id 不能为空");

        FetchedRawFeed fetched = fetchRawFeedFromDomjudge(oj, cid);
        List<GroupRule> mergedRules = mergeGroupRulesWithDiscovered(
                rules == null ? List.of() : rules.groupRules(), fetched.rawGroups());
        int effectiveFreezeMin = resolveEffectiveFreezeMinutes(
                rules == null ? null : rules.freezeMinutes(), fetched.ojFreezeDurationSec());
        Map<String, Object> medalConfig = rules == null ? null : rules.medalConfig();

        DirectRuleConfig effectiveRules = new DirectRuleConfig(effectiveFreezeMin, mergedRules, medalConfig);
        String title = customTitle != null && !customTitle.isBlank() ? customTitle.trim() : fetched.contestName();
        RollcallDataAssembler.AssembleResult assembled = assembleWithRules(
                fetched.ndjson(), title, effectiveRules, fetched.pendingJudgements());

        Map<String, Object> binding = buildBindingMap(
                effectiveFreezeMin, fetched.durationSec(), fetched.ojFreezeDurationSec(),
                fetched.rawGroups(), mergedRules, medalConfig, title);

        String now = RollcallSlotService.nowIso();
        RollcallSlotService.SlotMeta meta = new RollcallSlotService.SlotMeta(
                slot, true, null, title, now,
                0, 0, assembled.pendingCount(), assembled.freezeEnabled(),
                "oj_direct", oj.getId(), oj.getName(), cid,
                effectiveFreezeMin, fetched.pendingJudgements(),
                autoRefreshEnabled, slotService.clampIntervalSec(autoRefreshIntervalSec),
                now, now, Boolean.TRUE, null, 0L, true, binding);

        RollcallSlotService.SlotMeta saved = slotService.writeRichSlot(
                slot, meta, assembled.data(), fetched.ndjson(), overwrite);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("slot", saved);
        out.put("warnings", assembled.warnings());
        out.put("freeze_enabled", assembled.freezeEnabled());
        out.put("pending_count", assembled.pendingCount());
        out.put("pending_judgements", fetched.pendingJudgements());
        return out;
    }

    // ==================== 3. 离线重算规则（不连 OJ） ====================

    public Map<String, Object> reapplyRulesOffline(int slot, String customTitle, DirectRuleConfig newRules) {
        slotService.validateSlot(slot);
        RollcallSlotService.SlotContent current = slotService.readSlot(slot);
        RollcallSlotService.SlotMeta cur = current.meta();
        String rawNdjson = slotService.readRawFeed(slot)
                .orElseThrow(() -> ApiException.badRequest("槽位 " + slot + " 没有缓存原始赛果数据，请先重新从 DOMjudge 拉取一次"));

        Map<String, Object> oldBinding = cur.ojBinding() != null ? cur.ojBinding() : Map.of();
        List<RawGroupInfo> rawGroups = extractRawGroupsFromBinding(oldBinding);
        long durationSec = toLong(oldBinding.get("contest_duration_sec"), 18000L);
        long ojFreezeSec = toLong(oldBinding.get("oj_freeze_duration_sec"), 0L);

        List<GroupRule> effectiveGroupRules = newRules != null && newRules.groupRules() != null && !newRules.groupRules().isEmpty()
                ? mergeGroupRulesWithDiscovered(newRules.groupRules(), rawGroups)
                : extractGroupRulesFromBinding(oldBinding);
        int effectiveFreezeMin = newRules != null && newRules.freezeMinutes() != null
                ? Math.max(0, newRules.freezeMinutes())
                : (cur.freezeMinutes() != null ? cur.freezeMinutes() : resolveEffectiveFreezeMinutes(null, ojFreezeSec));
        Map<String, Object> medalConfig = newRules != null ? newRules.medalConfig() : asMapOrNull(oldBinding.get("medal_config"));
        String title = customTitle != null && !customTitle.isBlank() ? customTitle.trim() : cur.contestName();

        DirectRuleConfig effective = new DirectRuleConfig(effectiveFreezeMin, effectiveGroupRules, medalConfig);
        RollcallDataAssembler.AssembleResult assembled = assembleWithRules(
                rawNdjson, title, effective, cur.pendingJudgements() == null ? 0 : cur.pendingJudgements());

        Map<String, Object> binding = buildBindingMap(
                effectiveFreezeMin, durationSec, ojFreezeSec,
                rawGroups, effectiveGroupRules, medalConfig, title);

        String now = RollcallSlotService.nowIso();
        RollcallSlotService.SlotMeta updatedMeta = new RollcallSlotService.SlotMeta(
                slot, true, cur.contestId(), title, now,
                0, 0, assembled.pendingCount(), assembled.freezeEnabled(),
                cur.sourceType(), cur.ojConfigId(), cur.ojConfigName(), cur.ojContestId(),
                effectiveFreezeMin, cur.pendingJudgements(),
                cur.autoRefreshEnabled(), cur.effectiveIntervalSec(),
                cur.lastSuccessAt(), cur.lastAttemptAt(), cur.lastAttemptOk(), cur.lastError(),
                cur.effectiveRevision(), true, binding);

        RollcallSlotService.SlotMeta saved = slotService.writeRichSlot(
                slot, updatedMeta, assembled.data(), null, true);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("slot", saved);
        out.put("warnings", assembled.warnings());
        out.put("freeze_enabled", assembled.freezeEnabled());
        out.put("pending_count", assembled.pendingCount());
        out.put("offline", true);
        return out;
    }

    // ==================== 4. 手动 / 自动静默刷新 ====================

    /**
     * 刷新已绑定 DOMjudge 比赛的槽位，保留用户配置好的封榜、多分组与奖牌规则。
     *
     * @param isAuto true=后台定时静默刷新（失败不抛错、不覆盖旧快照、不关闭开关）
     */
    public Map<String, Object> refreshSlotFromOj(int slot, boolean isAuto) {
        slotService.validateSlot(slot);
        RollcallSlotService.SlotContent current;
        try {
            current = slotService.readSlot(slot);
        } catch (Exception e) {
            if (isAuto) return Map.of("ok", false);
            throw e;
        }
        RollcallSlotService.SlotMeta cur = current.meta();
        if (cur.ojConfigId() == null || cur.ojContestId() == null || cur.ojContestId().isBlank()) {
            if (isAuto) return Map.of("ok", false);
            throw ApiException.badRequest("槽位 " + slot + " 未绑定 DOMjudge 比赛，无法直接刷新");
        }

        try {
            OjConfig oj = requireOj(cur.ojConfigId());
            FetchedRawFeed fetched = fetchRawFeedFromDomjudge(oj, cur.ojContestId());

            Map<String, Object> oldBinding = cur.ojBinding() != null ? cur.ojBinding() : Map.of();
            List<GroupRule> existingRules = extractGroupRulesFromBinding(oldBinding);
            List<GroupRule> mergedRules = mergeGroupRulesWithDiscovered(existingRules, fetched.rawGroups());
            int effectiveFreezeMin = cur.freezeMinutes() != null
                    ? cur.freezeMinutes()
                    : resolveEffectiveFreezeMinutes(null, fetched.ojFreezeDurationSec());
            Map<String, Object> medalConfig = asMapOrNull(oldBinding.get("medal_config"));
            String title = cur.contestName() != null && !cur.contestName().isBlank()
                    ? cur.contestName() : fetched.contestName();

            DirectRuleConfig rules = new DirectRuleConfig(effectiveFreezeMin, mergedRules, medalConfig);
            RollcallDataAssembler.AssembleResult assembled = assembleWithRules(
                    fetched.ndjson(), title, rules, fetched.pendingJudgements());

            Map<String, Object> binding = buildBindingMap(
                    effectiveFreezeMin, fetched.durationSec(), fetched.ojFreezeDurationSec(),
                    fetched.rawGroups(), mergedRules, medalConfig, title);

            String now = RollcallSlotService.nowIso();
            RollcallSlotService.SlotMeta updatedMeta = new RollcallSlotService.SlotMeta(
                    slot, true, cur.contestId(), title, now,
                    0, 0, assembled.pendingCount(), assembled.freezeEnabled(),
                    "oj_direct", oj.getId(), oj.getName(), cur.ojContestId(),
                    effectiveFreezeMin, fetched.pendingJudgements(),
                    cur.autoRefreshEnabled(), cur.effectiveIntervalSec(),
                    now, now, Boolean.TRUE, null,
                    cur.effectiveRevision(), true, binding);

            RollcallSlotService.SlotMeta saved = slotService.writeRichSlot(
                    slot, updatedMeta, assembled.data(), fetched.ndjson(), true);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("slot", saved);
            out.put("warnings", assembled.warnings());
            out.put("freeze_enabled", assembled.freezeEnabled());
            out.put("pending_count", assembled.pendingCount());
            out.put("pending_judgements", fetched.pendingJudgements());
            return out;
        } catch (Exception e) {
            String shortErr = shortErrorMessage(e);
            // 无论手动还是自动失败，都绝不覆盖已有成功快照、绝不关掉自动更新
            slotService.recordSyncFailure(slot, shortErr);
            if (isAuto) {
                log.debug("槽位 {} 静默自动更新失败（保留原离线快照且保持开启）: {}", slot, shortErr);
                return Map.of("ok", false, "error", shortErr);
            }
            if (e instanceof ApiException ae) throw ae;
            throw new ApiException(502, "刷新槽位 " + slot + " 失败（已保留原有离线快照）：" + shortErr);
        }
    }

    // ==================== 5. 纯函数：按规则组装 rollboard/1 ====================

    /**
     * 基于原始 NDJSON + 封榜/多分组/奖牌规则生成最终 rollboard/1 快照（100% 离线纯函数）。
     */
    @SuppressWarnings("unchecked")
    public RollcallDataAssembler.AssembleResult assembleWithRules(String rawNdjson,
                                                                  String contestTitle,
                                                                  DirectRuleConfig rules,
                                                                  int pendingJudgements) {
        if (rawNdjson == null || rawNdjson.isBlank()) {
            throw ApiException.badRequest("原始赛果 feed 为空");
        }
        List<Map<String, Object>> events = parseNdjson(rawNdjson);

        // 1. 建立原组别索引（id -> 原组别元数据）
        Map<String, Map<String, Object>> rawGroupMap = new LinkedHashMap<>();
        Map<String, Object> contestData = null;
        Map<String, Object> stateData = null;
        for (Map<String, Object> ev : events) {
            String type = str(ev.get("type"));
            String id = str(ev.get("id"));
            Map<String, Object> d = ev.get("data") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            if ("groups".equals(type) && id != null) {
                rawGroupMap.put(id, d);
            } else if ("contest".equals(type)) {
                contestData = d;
            } else if ("state".equals(type)) {
                stateData = d;
            }
        }
        if (contestData == null) {
            throw ApiException.badRequest("原始 feed 缺少 contest 事件");
        }

        // 2. 规则索引（按 id 与按 name 双查）
        Map<String, GroupRule> ruleById = new LinkedHashMap<>();
        Map<String, GroupRule> ruleByName = new LinkedHashMap<>();
        if (rules != null && rules.groupRules() != null) {
            for (GroupRule gr : rules.groupRules()) {
                if (gr == null) continue;
                if (gr.id() != null && !gr.id().isBlank()) ruleById.put(gr.id(), gr);
                if (gr.name() != null && !gr.name().isBlank()) ruleByName.put(gr.name(), gr);
            }
        }

        // 计算每个原始 group_id 的有效角色与最终显示/算奖组名
        Map<String, String> groupRoleById = new LinkedHashMap<>();
        Map<String, String> effectiveGroupNameById = new LinkedHashMap<>();
        Set<String> explicitRuleGroupIds = new LinkedHashSet<>();
        for (Map.Entry<String, Map<String, Object>> entry : rawGroupMap.entrySet()) {
            String gid = entry.getKey();
            Map<String, Object> gd = entry.getValue();
            String gname = firstNonBlank(str(gd.get("name")), gid);
            boolean hidden = boolVal(gd.get("hidden"));
            int sortorder = toInt(gd.get("sortorder"), 0);
            boolean groupStarred = boolVal(gd.get("starred"));

            GroupRule matched = ruleById.getOrDefault(gid, ruleByName.get(gname));
            if (matched != null) {
                explicitRuleGroupIds.add(gid);
            }
            String role = matched != null
                    ? matched.normalizedRole()
                    : (groupStarred && !hidden ? "starred" : defaultRoleFor(hidden, sortorder));
            String effName = (matched != null && !matched.normalizedMergeInto().isBlank())
                    ? matched.normalizedMergeInto() : gname;
            groupRoleById.put(gid, role);
            effectiveGroupNameById.put(gid, effName);
        }

        // 3. 计算封榜窗口（支持手动覆盖 + 未设封榜默认最后 60 分钟）
        long durationSec = resolveDurationSec(contestData, stateData);
        long ojFreezeSec = resolveOjFreezeDurationSec(contestData, stateData, durationSec);
        int freezeMin = resolveEffectiveFreezeMinutes(rules == null ? null : rules.freezeMinutes(), ojFreezeSec);
        long freezeSec = Math.max(0L, freezeMin * 60L);

        OffsetDateTime startedOdt = parseIsoOrDefault(
                firstNonBlank(stateData == null ? null : str(stateData.get("started")), str(contestData.get("start_time"))));
        OffsetDateTime endedOdt = startedOdt.plusSeconds(durationSec);
        String frozenIso = null;
        if (freezeSec > 0 && durationSec > 0) {
            long frozenAtSec = Math.max(0L, durationSec - freezeSec);
            if (frozenAtSec < durationSec) {
                frozenIso = startedOdt.plusSeconds(frozenAtSec).format(ISO_SECONDS);
            }
        }

        // 4. 生成过滤与映射后的新 NDJSON 事件流
        Set<String> keptTeamIds = new LinkedHashSet<>();
        Set<String> keptSubIds = new LinkedHashSet<>();
        Map<String, Boolean> emittedEffectiveGroups = new LinkedHashMap<>(); // effectiveGroupName -> starred
        List<Map<String, Object>> filteredEvents = new ArrayList<>();

        // 先筛选队伍，记录需要保留的队伍和最终有效分组
        List<Map<String, Object>> keptTeamEvents = new ArrayList<>();
        for (Map<String, Object> ev : events) {
            if (!"teams".equals(str(ev.get("type")))) continue;
            String tid = str(ev.get("id"));
            if (tid == null) continue;
            Map<String, Object> td = new LinkedHashMap<>(asMap(ev.get("data")));
            List<String> gids = asStringList(td.get("group_ids"));

            String chosenGid = null;
            String chosenRole = null;
            if (!gids.isEmpty()) {
                // 优先选第一个非 exclude 的组（有规则按规则，没规则按默认）
                for (String gid : gids) {
                    String role = groupRoleById.getOrDefault(gid, "official");
                    if (!"exclude".equals(role)) {
                        chosenGid = gid;
                        chosenRole = role;
                        break;
                    }
                }
                if (chosenGid == null) {
                    // 该队所有所属组均被排除 → 跳过此队
                    continue;
                }
            } else {
                // 无组别队伍默认保留为正式队
                chosenRole = "official";
            }

            boolean explicitGroupRule = chosenGid != null && explicitRuleGroupIds.contains(chosenGid);
            boolean isStarred = explicitGroupRule
                    ? "starred".equals(chosenRole)
                    : ("starred".equals(chosenRole) || boolVal(td.get("starred")));
            String effGroupName = chosenGid != null ? effectiveGroupNameById.getOrDefault(chosenGid, chosenGid) : "";
            td.put("starred", isStarred);
            td.put("hidden", false);
            if (!effGroupName.isBlank()) {
                td.put("group_ids", List.of(effGroupName));
                // 只要合并组内仍有正式队，该组就不整体标 starred；纯打星组标 starred=true
                emittedEffectiveGroups.merge(effGroupName, isStarred, (oldStar, curStar) -> oldStar && curStar);
            } else {
                td.put("group_ids", List.of());
            }

            keptTeamIds.add(tid);
            Map<String, Object> newEv = new LinkedHashMap<>(ev);
            newEv.put("data", td);
            keptTeamEvents.add(newEv);
        }

        // 重建事件流
        boolean stateWritten = false;
        for (Map<String, Object> ev : events) {
            String type = str(ev.get("type"));
            if ("contest".equals(type)) {
                Map<String, Object> cd = new LinkedHashMap<>(asMap(ev.get("data")));
                if (contestTitle != null && !contestTitle.isBlank()) {
                    cd.put("name", contestTitle);
                    cd.put("formal_name", contestTitle);
                }
                cd.put("duration", formatReltime(durationSec));
                if (freezeSec > 0) {
                    cd.put("scoreboard_freeze_duration", formatReltime(freezeSec));
                } else {
                    cd.remove("scoreboard_freeze_duration");
                }
                Map<String, Object> newEv = new LinkedHashMap<>(ev);
                newEv.put("data", cd);
                filteredEvents.add(newEv);
            } else if ("state".equals(type)) {
                filteredEvents.add(buildStateEvent(startedOdt, frozenIso, endedOdt));
                stateWritten = true;
            } else if ("groups".equals(type) || "teams".equals(type)) {
                // 统一在后面插入映射后的 groups 与 teams
            } else if ("submissions".equals(type)) {
                Map<String, Object> sd = asMap(ev.get("data"));
                String tid = str(sd.get("team_id"));
                if (tid != null && keptTeamIds.contains(tid)) {
                    String sid = str(ev.get("id"));
                    if (sid != null) keptSubIds.add(sid);
                    filteredEvents.add(ev);
                }
            } else if ("judgements".equals(type)) {
                Map<String, Object> jd = asMap(ev.get("data"));
                String sid = str(jd.get("submission_id"));
                if (sid != null && keptSubIds.contains(sid)) {
                    filteredEvents.add(ev);
                }
            } else {
                filteredEvents.add(ev);
            }
        }
        if (!stateWritten) {
            filteredEvents.add(buildStateEvent(startedOdt, frozenIso, endedOdt));
        }

        // 插入规范化后的 groups 与 teams（放在 submissions 前不影响 RollcallDataAssembler 的全量扫描）
        for (Map.Entry<String, Boolean> ge : emittedEffectiveGroups.entrySet()) {
            Map<String, Object> gd = new LinkedHashMap<>();
            gd.put("id", ge.getKey());
            gd.put("name", ge.getKey());
            gd.put("starred", ge.getValue());
            Map<String, Object> gev = new LinkedHashMap<>();
            gev.put("type", "groups");
            gev.put("id", ge.getKey());
            gev.put("data", gd);
            filteredEvents.add(gev);
        }
        filteredEvents.addAll(keptTeamEvents);

        String filteredNdjson = serializeNdjson(filteredEvents);
        String effectiveTitle = firstNonBlank(contestTitle, str(contestData.get("name")), "DOMjudge 滚榜");

        RollcallDataAssembler.AssembleResult result = assembler.assemble(filteredNdjson, effectiveTitle);
        Map<String, Object> data = result.data();

        // 5. 计算最终奖牌（支持逐组独立算奖 / 合并组算奖 / 全局统一算奖）
        List<RollcallDataAssembler.TeamFinalScore> ranking = RollcallDataAssembler.computeFinalRanking(data);
        List<Map<String, Object>> medalRows = new ArrayList<>(ranking.size());
        Set<String> activeGroupNames = new LinkedHashSet<>();
        int officialRank = 0;
        for (var score : ranking) {
            String grp = score.group() == null ? "" : score.group();
            if (!grp.isBlank()) activeGroupNames.add(grp);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("team_id", score.teamId());
            row.put("rank", score.starred() ? 0 : ++officialRank);
            row.put("num_solved", score.solved());
            row.put("group", grp);
            row.put("starred", score.starred());
            medalRows.add(row);
        }

        Map<String, Object> rawMedalConfig = rules == null ? null : rules.medalConfig();
        Map<String, Object> medalConfig = MedalPolicy.normalizeConfig(rawMedalConfig);
        Map<String, Object> medalsByTeam = new LinkedHashMap<>();
        int goldCount = 0, silverCount = 0, bronzeCount = 0;
        if (medalConfig != null && !medalConfig.isEmpty()) {
            for (var row : MedalPolicy.calculate(medalRows, medalConfig)) {
                String tid = String.valueOf(row.get("team_id"));
                Object medal = row.get("medal");
                medalsByTeam.put(tid, medal);
                if ("gold".equals(medal)) goldCount++;
                else if ("silver".equals(medal)) silverCount++;
                else if ("bronze".equals(medal)) bronzeCount++;
            }
        }

        Map<String, Object> meta = data.get("meta") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : new LinkedHashMap<>();
        meta.put("medals", new LinkedHashMap<>(Map.of(
                "gold", goldCount,
                "silver", silverCount,
                "bronze", bronzeCount)));
        meta.put("medalsByTeam", medalsByTeam);
        meta.put("groups", new ArrayList<>(activeGroupNames));
        meta.put("awardPolicyVersion", 2);
        meta.put("freezeMinutes", freezeMin);
        meta.put("pendingJudgements", pendingJudgements);
        if (medalConfig != null && !medalConfig.isEmpty()) {
            meta.put("medalConfig", medalConfig);
        } else {
            meta.remove("medalConfig");
        }
        data.put("meta", meta);
        return result;
    }

    // ==================== 内部拉取 DOMjudge 原始数据 ====================

    public record FetchedRawFeed(
            String ndjson,
            String contestName,
            long durationSec,
            long ojFreezeDurationSec,
            int pendingJudgements,
            List<RawGroupInfo> rawGroups,
            Map<String, Object> ojState
    ) {
    }

    public record FetchedSnapshotAndFeed(
            DomjudgeContestSnapshotFetcher.DomjudgeContestRawSnapshot snapshot,
            FetchedRawFeed feed
    ) {
    }

    /**
     * 将统一拉取层返回的未过滤 9 类 DOMjudge 原始快照纯内存转换为滚榜用 {@link FetchedRawFeed}（0 网络开销）。
     */
    public FetchedRawFeed buildFetchedRawFeedFromSnapshot(
            DomjudgeContestSnapshotFetcher.DomjudgeContestRawSnapshot snapshot) {
        if (snapshot == null) {
            throw new IllegalArgumentException("DomjudgeContestRawSnapshot 不能为空");
        }
        String cid = snapshot.ojContestId() == null ? "" : snapshot.ojContestId();
        Map<String, Object> contest = snapshot.contest();
        Map<String, Object> state = snapshot.state();
        List<Map<String, Object>> problems = new ArrayList<>(snapshot.problems());
        List<Map<String, Object>> teams = snapshot.teams();
        List<Map<String, Object>> groups = snapshot.groups();
        List<Map<String, Object>> orgs = snapshot.organizations();
        List<Map<String, Object>> judgementTypes = snapshot.judgementTypes();
        List<Map<String, Object>> submissions = snapshot.submissions();
        List<Map<String, Object>> judgements = snapshot.judgements();

        long durationSec = resolveDurationSec(contest, state);
        long ojFreezeSec = resolveOjFreezeDurationSec(contest, state, durationSec);
        String contestName = firstNonBlank(str(contest.get("name")), str(contest.get("formal_name")), cid);
        List<RawGroupInfo> rawGroups = summarizeRawGroups(groups, teams);

        // submission_id -> 最新有效 judgement
        Map<String, Map<String, Object>> latestValidJudgement = new HashMap<>();
        for (Map<String, Object> j : judgements) {
            if (Boolean.FALSE.equals(j.get("valid")) || "false".equalsIgnoreCase(String.valueOf(j.get("valid")))) {
                continue;
            }
            String sid = str(j.get("submission_id"));
            if (sid == null) continue;
            Map<String, Object> prev = latestValidJudgement.get(sid);
            if (prev == null || isNewerJudgement(j, prev)) {
                latestValidJudgement.put(sid, j);
            }
        }

        List<Map<String, Object>> events = new ArrayList<>();
        // contest
        Map<String, Object> contestEvData = new LinkedHashMap<>();
        contestEvData.put("id", cid);
        contestEvData.put("name", contestName);
        contestEvData.put("formal_name", firstNonBlank(str(contest.get("formal_name")), contestName));
        contestEvData.put("start_time", str(contest.get("start_time")));
        contestEvData.put("end_time", str(contest.get("end_time")));
        contestEvData.put("duration", formatReltime(durationSec));
        if (ojFreezeSec > 0) {
            contestEvData.put("scoreboard_freeze_duration", formatReltime(ojFreezeSec));
        }
        contestEvData.put("penalty_time", contest.get("penalty_time") != null ? toInt(contest.get("penalty_time"), 20) : 20);
        events.add(eventObj("contest", cid, contestEvData));

        // state
        events.add(eventObj("state", null, state));

        // judgement-types
        if (!judgementTypes.isEmpty()) {
            for (Map<String, Object> jt : judgementTypes) {
                String jid = str(jt.get("id"));
                if (jid != null) {
                    events.add(eventObj("judgement-types", jid, jt));
                }
            }
        } else {
            for (Map<String, Object> def : DomjudgeContestSnapshotFetcher.DEFAULT_JUDGEMENT_TYPES) {
                String jid = str(def.get("id"));
                if (jid != null) {
                    events.add(eventObj("judgement-types", jid, def));
                }
            }
        }

        // organizations
        for (Map<String, Object> o : orgs) {
            String oid = str(o.get("id"));
            if (oid != null) {
                events.add(eventObj("organizations", oid, o));
            }
        }

        // groups
        Map<String, Map<String, Object>> groupById = new LinkedHashMap<>();
        for (Map<String, Object> g : groups) {
            String gid = firstNonBlank(str(g.get("id")), str(g.get("categoryid")));
            if (gid == null) continue;
            groupById.put(gid, g);
            events.add(eventObj("groups", gid, g));
        }
        // 补齐 team.group_ids 里可能引用但 groups 列表没返回的 group
        for (RawGroupInfo rg : rawGroups) {
            if (!groupById.containsKey(rg.id())) {
                events.add(eventObj("groups", rg.id(), Map.of(
                        "id", rg.id(), "name", rg.name(),
                        "sortorder", rg.sortorder(), "hidden", rg.hidden())));
            }
        }

        // problems
        problems.sort(Comparator.comparingInt(p -> toInt(p.get("ordinal"), 0)));
        int ord = 1;
        for (Map<String, Object> p : problems) {
            String pid = str(p.get("id"));
            if (pid == null) continue;
            Map<String, Object> pd = new LinkedHashMap<>(p);
            if (pd.get("ordinal") == null) pd.put("ordinal", ord);
            ord++;
            events.add(eventObj("problems", pid, pd));
        }

        // teams
        for (Map<String, Object> t : teams) {
            String tid = str(t.get("id"));
            if (tid != null) {
                events.add(eventObj("teams", tid, t));
            }
        }

        // submissions + judgements（宽容跳过 pending/未判完，同时过滤赛前与赛后迟交）
        int pendingJudgements = 0;
        for (Map<String, Object> sub : submissions) {
            String sid = str(sub.get("id"));
            if (sid == null) continue;
            long relSec = parseReltimeSeconds(str(sub.get("contest_time")));
            if (relSec < 0 || (durationSec > 0 && relSec > durationSec)) {
                continue;
            }
            Map<String, Object> j = latestValidJudgement.get(sid);
            String verdict = j == null ? null : str(j.get("judgement_type_id"));
            if (verdict == null || verdict.isBlank()) {
                pendingJudgements++;
                continue;
            }
            events.add(eventObj("submissions", sid, sub));
            String jid = firstNonBlank(str(j.get("id")), "j-" + sid);
            events.add(eventObj("judgements", jid, j));
        }

        return new FetchedRawFeed(serializeNdjson(events), contestName, durationSec, ojFreezeSec, pendingJudgements, rawGroups, state);
    }

    /** 拉取未过滤原始快照并同步构建滚榜 {@link FetchedRawFeed}（供滚榜写盘并反向回写榜单）。 */
    public FetchedSnapshotAndFeed fetchRawSnapshotAndFeed(OjConfig oj, String ojContestId) {
        try {
            DomjudgeContestSnapshotFetcher.DomjudgeContestRawSnapshot snapshot =
                    snapshotFetcher.fetch(oj, ojContestId, true);
            FetchedRawFeed feed = buildFetchedRawFeedFromSnapshot(snapshot);
            return new FetchedSnapshotAndFeed(snapshot, feed);
        } catch (ApiException e) {
            throw e;
        } catch (DomjudgeClient.HttpStatusException e) {
            throw new ApiException(502, "DOMjudge 返回 HTTP " + e.statusCode);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw ApiException.badGateway(e, log);
        }
    }

    FetchedRawFeed fetchRawFeedFromDomjudge(OjConfig oj, String cid) {
        return fetchRawSnapshotAndFeed(oj, cid).feed();
    }

    // ==================== 辅助方法 ====================

    private void SlotPrecheck(int slot, boolean overwrite) {
        RollcallSlotService.SlotMeta existing = slotService.readMeta(slot);
        if (existing.occupied() && !overwrite) {
            throw new ApiException(409, "槽位 " + slot + " 已被「" + existing.contestName()
                    + "」占用。如需覆盖请确认覆盖操作。");
        }
    }

    private OjConfig requireOj(Long ojConfigId) {
        if (ojConfigId == null) throw ApiException.badRequest("oj_config_id 不能为空");
        return ojConfigs.findById(ojConfigId)
                .orElseThrow(() -> ApiException.notFound("OJ 配置 #" + ojConfigId + " 不存在"));
    }

    private static String requireNonBlank(String v, String msg) {
        if (v == null || v.isBlank()) throw ApiException.badRequest(msg);
        return v.trim();
    }

    private String apiUrl(String baseUrl, String path) {
        return OjScoreboardDomjudge.normalizeBaseUrl(baseUrl) + "/api/v4" + path;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private List<Map<String, Object>> safeList(String baseUrl, String user, String pass, String path, int timeout) {
        try {
            return asMapList(client.getJson(baseUrl, user, pass, apiUrl(baseUrl, path), timeout));
        } catch (Exception e) {
            log.debug("拉取 {} 失败（回退空列表）: {}", path, e.getMessage());
            return List.of();
        }
    }

    private Map<String, Object> safeMap(String baseUrl, String user, String pass, String path, int timeout) {
        try {
            return asMap(client.getJson(baseUrl, user, pass, apiUrl(baseUrl, path), timeout));
        } catch (Exception e) {
            log.debug("拉取 {} 失败（回退空对象）: {}", path, e.getMessage());
            return Map.of();
        }
    }

    static List<RawGroupInfo> summarizeRawGroups(List<Map<String, Object>> groups, List<Map<String, Object>> teams) {
        Map<String, Integer> countByGid = new LinkedHashMap<>();
        for (Map<String, Object> t : teams) {
            for (String gid : asStringList(t.get("group_ids"))) {
                countByGid.merge(gid, 1, Integer::sum);
            }
        }
        Map<String, Map<String, Object>> metaById = new LinkedHashMap<>();
        for (Map<String, Object> g : groups) {
            String gid = firstNonBlank(str(g.get("id")), str(g.get("categoryid")));
            if (gid != null) metaById.put(gid, g);
        }

        List<RawGroupInfo> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        // 先放本场比赛实际有队伍的组（按人数降序、sortorder 升序）
        List<String> used = new ArrayList<>(countByGid.keySet());
        used.sort((a, b) -> {
            Map<String, Object> ma = metaById.getOrDefault(a, Map.of());
            Map<String, Object> mb = metaById.getOrDefault(b, Map.of());
            int ha = boolVal(ma.get("hidden")) ? 1 : 0;
            int hb = boolVal(mb.get("hidden")) ? 1 : 0;
            if (ha != hb) return Integer.compare(ha, hb);
            int sa = toInt(ma.get("sortorder"), 0);
            int sb = toInt(mb.get("sortorder"), 0);
            if (sa != sb) return Integer.compare(sa, sb);
            return Integer.compare(countByGid.getOrDefault(b, 0), countByGid.getOrDefault(a, 0));
        });
        for (String gid : used) {
            seen.add(gid);
            Map<String, Object> m = metaById.getOrDefault(gid, Map.of());
            String name = firstNonBlank(str(m.get("name")), gid);
            int so = toInt(m.get("sortorder"), 0);
            boolean hidden = boolVal(m.get("hidden"));
            out.add(new RawGroupInfo(gid, name, so, hidden, countByGid.getOrDefault(gid, 0), defaultRoleFor(hidden, so)));
        }
        // 再附带剩余非隐藏但当前 0 队的组，方便开赛前预配规则
        for (Map.Entry<String, Map<String, Object>> e : metaById.entrySet()) {
            if (seen.contains(e.getKey())) continue;
            Map<String, Object> m = e.getValue();
            boolean hidden = boolVal(m.get("hidden"));
            if (hidden) continue;
            String name = firstNonBlank(str(m.get("name")), e.getKey());
            int so = toInt(m.get("sortorder"), 0);
            out.add(new RawGroupInfo(e.getKey(), name, so, false, 0, defaultRoleFor(false, so)));
        }
        return out;
    }

    static String defaultRoleFor(boolean hidden, int sortorder) {
        if (hidden) return "exclude";
        if (sortorder > 0) return "starred";
        return "official";
    }

    static List<GroupRule> mergeGroupRulesWithDiscovered(List<GroupRule> configured, List<RawGroupInfo> discovered) {
        Map<String, GroupRule> byId = new LinkedHashMap<>();
        Map<String, GroupRule> byName = new LinkedHashMap<>();
        if (configured != null) {
            for (GroupRule r : configured) {
                if (r == null) continue;
                if (r.id() != null && !r.id().isBlank()) byId.put(r.id(), r);
                if (r.name() != null && !r.name().isBlank()) byName.put(r.name(), r);
            }
        }
        List<GroupRule> out = new ArrayList<>();
        Set<String> seenIds = new LinkedHashSet<>();
        for (RawGroupInfo g : discovered) {
            seenIds.add(g.id());
            GroupRule match = byId.getOrDefault(g.id(), byName.get(g.name()));
            if (match != null) {
                out.add(new GroupRule(g.id(), g.name(), match.normalizedRole(), match.normalizedMergeInto()));
            } else {
                out.add(new GroupRule(g.id(), g.name(), g.defaultRole(), ""));
            }
        }
        if (configured != null) {
            for (GroupRule r : configured) {
                if (r != null && r.id() != null && !seenIds.contains(r.id())) {
                    out.add(new GroupRule(r.id(), firstNonBlank(r.name(), r.id()), r.normalizedRole(), r.normalizedMergeInto()));
                }
            }
        }
        return out;
    }

    static int resolveEffectiveFreezeMinutes(Integer configuredFreezeMinutes, long ojFreezeDurationSec) {
        if (configuredFreezeMinutes != null) {
            return Math.max(0, configuredFreezeMinutes);
        }
        if (ojFreezeDurationSec > 0) {
            return (int) Math.max(1L, Math.round(ojFreezeDurationSec / 60.0));
        }
        return DEFAULT_FALLBACK_FREEZE_MINUTES;
    }

    static long resolveDurationSec(Map<String, Object> contest, Map<String, Object> state) {
        long d = parseReltimeSeconds(contest == null ? null : str(contest.get("duration")));
        if (d > 0) return d;
        String startIso = firstNonBlank(state == null ? null : str(state.get("started")),
                contest == null ? null : str(contest.get("start_time")));
        String endIso = firstNonBlank(state == null ? null : str(state.get("ended")),
                contest == null ? null : str(contest.get("end_time")));
        long s = parseIsoMs(startIso);
        long e = parseIsoMs(endIso);
        if (s > 0 && e > s) return (e - s) / 1000L;
        return 18000L;
    }

    static long resolveOjFreezeDurationSec(Map<String, Object> contest, Map<String, Object> state, long durationSec) {
        long f = parseReltimeSeconds(contest == null ? null : str(contest.get("scoreboard_freeze_duration")));
        if (f > 0) return f;
        if (state != null) {
            long s = parseIsoMs(str(state.get("started")));
            long fr = parseIsoMs(str(state.get("frozen")));
            long en = parseIsoMs(str(state.get("ended")));
            if (s > 0 && fr > s) {
                long endMs = en > fr ? en : (s + durationSec * 1000L);
                if (endMs > fr) {
                    return (endMs - fr) / 1000L;
                }
            }
        }
        return 0L;
    }

    private Map<String, Object> buildBindingMap(int freezeMin, long durationSec, long ojFreezeSec,
                                                List<RawGroupInfo> rawGroups, List<GroupRule> rules,
                                                Map<String, Object> medalConfig, String title) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", title);
        m.put("freeze_minutes", freezeMin);
        m.put("contest_duration_sec", durationSec);
        m.put("oj_freeze_duration_sec", ojFreezeSec);
        List<Map<String, Object>> rgList = new ArrayList<>();
        for (RawGroupInfo g : rawGroups) {
            Map<String, Object> gm = new LinkedHashMap<>();
            gm.put("id", g.id());
            gm.put("name", g.name());
            gm.put("sortorder", g.sortorder());
            gm.put("hidden", g.hidden());
            gm.put("team_count", g.teamCount());
            gm.put("default_role", g.defaultRole());
            rgList.add(gm);
        }
        m.put("raw_groups", rgList);
        List<Map<String, Object>> ruleList = new ArrayList<>();
        for (GroupRule r : rules) {
            Map<String, Object> rm = new LinkedHashMap<>();
            rm.put("id", r.id());
            rm.put("name", r.name());
            rm.put("role", r.normalizedRole());
            rm.put("merge_into", r.normalizedMergeInto());
            ruleList.add(rm);
        }
        m.put("group_rules", ruleList);
        if (medalConfig != null && !medalConfig.isEmpty()) {
            m.put("medal_config", medalConfig);
        }
        return m;
    }

    @SuppressWarnings("unchecked")
    private List<RawGroupInfo> extractRawGroupsFromBinding(Map<String, Object> binding) {
        List<RawGroupInfo> out = new ArrayList<>();
        if (binding.get("raw_groups") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    String id = str(m.get("id"));
                    if (id == null) continue;
                    String name = firstNonBlank(str(m.get("name")), id);
                    int so = toInt(m.get("sortorder"), 0);
                    boolean hidden = boolVal(m.get("hidden"));
                    int tc = toInt(m.get("team_count"), 0);
                    String dr = firstNonBlank(str(m.get("default_role")), defaultRoleFor(hidden, so));
                    out.add(new RawGroupInfo(id, name, so, hidden, tc, dr));
                }
            }
        }
        return out;
    }

    private List<GroupRule> extractGroupRulesFromBinding(Map<String, Object> binding) {
        List<GroupRule> out = new ArrayList<>();
        if (binding.get("group_rules") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    String id = str(m.get("id"));
                    String name = str(m.get("name"));
                    String role = str(m.get("role"));
                    String mergeInto = firstNonBlank(str(m.get("merge_into")), str(m.get("mergeInto")), "");
                    if (id != null || name != null) {
                        out.add(new GroupRule(firstNonBlank(id, name), firstNonBlank(name, id), role, mergeInto));
                    }
                }
            }
        }
        return out;
    }

    List<Map<String, Object>> parseNdjson(String ndjson) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String line : ndjson.split("\n")) {
            String s = line.strip();
            if (s.isEmpty()) continue;
            try {
                out.add(mapper.readValue(s, new TypeReference<>() { }));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    String serializeNdjson(List<Map<String, Object>> events) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> ev : events) {
            try {
                sb.append(mapper.writeValueAsString(ev)).append('\n');
            } catch (Exception ignored) {
            }
        }
        return sb.toString();
    }

    static Map<String, Object> eventObj(String type, String id, Map<String, Object> data) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("type", type);
        if (id != null) ev.put("id", id);
        ev.put("data", data == null ? Map.of() : data);
        return ev;
    }

    private static Map<String, Object> buildStateEvent(OffsetDateTime started, String frozenIso, OffsetDateTime ended) {
        Map<String, Object> st = new LinkedHashMap<>();
        st.put("started", started.format(ISO_SECONDS));
        st.put("frozen", frozenIso);
        st.put("ended", ended.format(ISO_SECONDS));
        st.put("thawed", null);
        st.put("finalized", ended.format(ISO_SECONDS));
        return eventObj("state", null, st);
    }

    private static boolean isNewerJudgement(Map<String, Object> candidate, Map<String, Object> current) {
        String ct = str(candidate.get("start_time"));
        String pt = str(current.get("start_time"));
        if (ct != null && pt != null && !ct.equals(pt)) {
            return ct.compareTo(pt) > 0;
        }
        String cid = firstNonBlank(str(candidate.get("id")), "");
        String pid = firstNonBlank(str(current.get("id")), "");
        try {
            return Long.parseLong(cid) > Long.parseLong(pid);
        } catch (NumberFormatException ignored) {
            return cid.compareTo(pid) > 0;
        }
    }

    private static long parseReltimeSeconds(String s) {
        if (s == null || s.isBlank()) return 0L;
        Matcher m = RELTIME_PATTERN.matcher(s.strip());
        if (!m.matches()) return 0L;
        long h = Long.parseLong(m.group(2));
        long min = Long.parseLong(m.group(3));
        long sec = Long.parseLong(m.group(4));
        long total = h * 3600L + min * 60L + sec;
        return m.group(1) != null ? -total : total;
    }

    private static String formatReltime(long sec) {
        long s = Math.max(0L, sec);
        long h = s / 3600L;
        long m = (s % 3600L) / 60L;
        long r = s % 60L;
        return String.format("%d:%02d:%02d.000", h, m, r);
    }

    private static long parseIsoMs(String iso) {
        if (iso == null || iso.isBlank()) return -1L;
        try {
            return OffsetDateTime.parse(iso.strip()).toInstant().toEpochMilli();
        } catch (Exception e) {
            return -1L;
        }
    }

    private static OffsetDateTime parseIsoOrDefault(String iso) {
        if (iso != null && !iso.isBlank()) {
            try {
                return OffsetDateTime.parse(iso.strip());
            } catch (Exception ignored) {
            }
        }
        return OffsetDateTime.of(2026, 1, 1, 9, 0, 0, 0, CN_OFFSET);
    }

    static String shortErrorMessage(Exception e) {
        if (e instanceof ApiException ae && ae.getMessage() != null) return ae.getMessage();
        if (e instanceof DomjudgeClient.HttpStatusException he) return "DOMjudge HTTP " + he.statusCode;
        return e.getClass().getSimpleName();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        if (obj instanceof Map<?, ?> m) return (Map<String, Object>) m;
        return Map.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMapOrNull(Object obj) {
        if (obj instanceof Map<?, ?> m && !m.isEmpty()) return (Map<String, Object>) m;
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asMapList(Object obj) {
        if (!(obj instanceof List<?> list)) return new ArrayList<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> m) out.add((Map<String, Object>) m);
        }
        return out;
    }

    private static List<String> asStringList(Object obj) {
        if (!(obj instanceof List<?> list)) return List.of();
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (item != null && !String.valueOf(item).isBlank()) out.add(String.valueOf(item));
        }
        return out;
    }

    private static String str(Object obj) {
        return obj == null ? null : String.valueOf(obj);
    }

    private static String firstNonBlank(String... vals) {
        for (String v : vals) {
            if (v != null && !v.isBlank()) return v;
        }
        return "";
    }

    private static boolean boolVal(Object obj) {
        if (obj instanceof Boolean b) return b;
        return "true".equalsIgnoreCase(String.valueOf(obj));
    }

    private static int toInt(Object obj, int def) {
        if (obj instanceof Number n) return n.intValue();
        try { return obj == null ? def : Integer.parseInt(String.valueOf(obj)); }
        catch (Exception e) { return def; }
    }

    private static long toLong(Object obj, long def) {
        if (obj instanceof Number n) return n.longValue();
        try { return obj == null ? def : Long.parseLong(String.valueOf(obj)); }
        catch (Exception e) { return def; }
    }
}

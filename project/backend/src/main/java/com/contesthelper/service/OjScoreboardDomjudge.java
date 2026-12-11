package com.contesthelper.service;

import com.contesthelper.exception.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DOMjudge 榜单适配器 — 实现 CCS Contest API 的 scoreboard 拉取。
 * 通过 DomjudgeClient 发起 HTTP 调用。
 * 对应 Python services/oj_scoreboard_domjudge.py 的 DomjudgeScoreboardAdapter。
 */
@Component
public class OjScoreboardDomjudge implements OjScoreboardBase.OjScoreboardAdapter {

    private static final Logger log = LoggerFactory.getLogger(OjScoreboardDomjudge.class);

    private static final int TIMEOUT_SECONDS = 30;
    /** 提交与判题列表在大规模比赛结束附近数据量较大，适当放宽超时避免高负载 502。 */
    private static final int HEAVY_TIMEOUT_SECONDS = 90;

    private final DomjudgeClient client;

    public OjScoreboardDomjudge(DomjudgeClient client) {
        this.client = client;
    }

    /**
     * 规范化 base_url，确保返回不含 /api/v4 后缀的根 URL — 对应 _normalize_base_url。
     *
     * 无论输入是:
     *   - https://host
     *   - https://host/api
     *   - https://host/api/v4
     *   - https://host/api/v4/
     * 都返回 https://host（不带尾部斜杠），方便后续拼接 /api/v4/...。
     */
    static String normalizeBaseUrl(String baseUrl) {
        String url = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        if (url.endsWith("/api/v4")) {
            url = url.substring(0, url.length() - "/api/v4".length());
        } else if (url.endsWith("/api")) {
            url = url.substring(0, url.length() - "/api".length());
        }
        return url;
    }

    /** 拼接完整 API URL。path 应以 / 开头，如 /contests/{id}/scoreboard — 对应 _api_url */
    private String apiUrl(String baseUrl, String path) {
        String root = normalizeBaseUrl(baseUrl);
        return root + "/api/v4" + path;
    }

    @Override
    public OjScoreboardBase.RawScoreboardData fetchScoreboard(String baseUrl, String username, String password,
                                                              String contestId, boolean publicBoard) {
        try {
            // scoreboard
            Map<String, Object> scoreboard = asMap(client.getJson(baseUrl, username, password,
                    apiUrl(baseUrl, "/contests/" + contestId + "/scoreboard?public=" + publicBoard),
                    TIMEOUT_SECONDS));

            // teams
            List<Map<String, Object>> rawTeams = asMapList(client.getJson(baseUrl, username, password,
                    apiUrl(baseUrl, "/contests/" + contestId + "/teams"), TIMEOUT_SECONDS));

            // problems
            List<Map<String, Object>> rawProblems = asMapList(client.getJson(baseUrl, username, password,
                    apiUrl(baseUrl, "/contests/" + contestId + "/problems"), TIMEOUT_SECONDS));

            // organizations
            List<Map<String, Object>> rawOrgs = asMapList(client.getJson(baseUrl, username, password,
                    apiUrl(baseUrl, "/organizations"), TIMEOUT_SECONDS));
            Map<String, Map<String, Object>> orgs = new HashMap<>();
            for (Map<String, Object> o : rawOrgs) {
                orgs.put(String.valueOf(o.get("id")), o);
            }

            // 转换为统一格式
            Map<String, OjScoreboardBase.ScoreboardTeam> teams = new LinkedHashMap<>();
            for (Map<String, Object> t : rawTeams) {
                String tid = String.valueOf(t.get("id"));
                Object orgId = t.get("organization_id");
                String orgName = "";
                if (orgId != null) {
                    Map<String, Object> org = orgs.get(String.valueOf(orgId));
                    orgName = org != null ? strOrEmpty(org.get("name")) : "";
                }
                List<String> gids = new ArrayList<>();
                for (Object g : asList(t.get("group_ids"))) {
                    if (g != null && !String.valueOf(g).isBlank()) {
                        gids.add(String.valueOf(g));
                    }
                }
                teams.put(tid, new OjScoreboardBase.ScoreboardTeam(
                        tid,
                        strOrEmpty(t.get("name")),
                        strOrEmpty(t.get("display_name")),
                        orgName,
                        boolVal(t.get("hidden")),
                        gids));
            }

            // problems 按 ordinal 排序
            rawProblems.sort(Comparator.comparingInt(p -> toInt(p.get("ordinal"), 0)));
            List<OjScoreboardBase.ScoreboardProblem> problemList = new ArrayList<>();
            for (Map<String, Object> p : rawProblems) {
                String pid = String.valueOf(p.get("id"));
                String rgb = strOrNull(p.get("rgb"));
                if (rgb == null || rgb.isBlank()) {
                    rgb = strOrNull(p.get("color"));
                }
                problemList.add(new OjScoreboardBase.ScoreboardProblem(
                        pid,
                        p.get("label") != null ? String.valueOf(p.get("label")) : pid,
                        strOrEmpty(p.get("name")),
                        rgb));
            }

            // scoreboard rows（先拉默认最低 sortorder，再补充拉取其他非隐藏 sortorder 如打星组 sortorder=1）
            List<OjScoreboardBase.ScoreboardRow> rows = new ArrayList<>();
            java.util.Set<String> seenTeamIds = new java.util.HashSet<>();
            appendScoreboardRows(scoreboard, rows, seenTeamIds);

            // DOMjudge CCS API 不传 sortorder 时默认只返回 sortorder=0 的榜单行；
            // 当比赛存在非 0 sortorder 的非隐藏组（无论是否同时存在 sortorder=0，如打星组或仅含测试机器人组 sortorder=1），
            // 需按对应 sortorder 补充拉取并合并去重，避免队伍在榜单中消失。
            try {
                List<Map<String, Object>> rawGroups = asMapList(client.getJson(baseUrl, username, password,
                        apiUrl(baseUrl, "/contests/" + contestId + "/groups"), TIMEOUT_SECONDS));
                java.util.Set<String> usedGroupIds = new java.util.HashSet<>();
                for (OjScoreboardBase.ScoreboardTeam t : teams.values()) {
                    if (!t.hidden() && t.groupIds() != null) {
                        usedGroupIds.addAll(t.groupIds());
                    }
                }
                java.util.TreeSet<Integer> sortorders = new java.util.TreeSet<>();
                for (Map<String, Object> g : rawGroups) {
                    if (boolVal(g.get("hidden"))) continue;
                    String gid = strOrEmpty(g.get("id"));
                    String catId = strOrEmpty(g.get("categoryid"));
                    if (!usedGroupIds.contains(gid) && !usedGroupIds.contains(catId)) continue;
                    if (g.get("sortorder") != null) {
                        sortorders.add(toInt(g.get("sortorder"), 0));
                    }
                }
                boolean mergedExtra = false;
                for (Integer so : sortorders) {
                    // 默认 /scoreboard?public=... 已等价于 sortorder=0，跳过 0 避免重复请求
                    if (so == 0) continue;
                    try {
                        Map<String, Object> extraSb = asMap(client.getJson(baseUrl, username, password,
                                apiUrl(baseUrl, "/contests/" + contestId + "/scoreboard?public=" + publicBoard + "&sortorder=" + so),
                                TIMEOUT_SECONDS));
                        if (appendScoreboardRows(extraSb, rows, seenTeamIds) > 0) {
                            mergedExtra = true;
                        }
                    } catch (Exception extraEx) {
                        log.debug("拉取额外 sortorder={} 榜单失败，已忽略: {}", so, extraEx.getMessage());
                    }
                }
                if (mergedExtra) {
                    rows.sort(Comparator.comparingInt(OjScoreboardBase.ScoreboardRow::numSolved).reversed()
                            .thenComparingInt(OjScoreboardBase.ScoreboardRow::totalTime)
                            .thenComparingInt(OjScoreboardBase.ScoreboardRow::rank));
                }
            } catch (Exception groupEx) {
                log.debug("读取 DOMjudge groups 以合并多 sortorder 榜单失败，回退默认榜单: {}", groupEx.getMessage());
            }

            Map<String, Object> stateRaw = asMap(scoreboard.get("state"));
            OjScoreboardBase.ScoreboardState state = new OjScoreboardBase.ScoreboardState(
                    strOrNull(stateRaw.get("started")),
                    strOrNull(stateRaw.get("frozen")),
                    strOrNull(stateRaw.get("ended")),
                    strOrNull(stateRaw.get("thawed")),
                    strOrNull(stateRaw.get("finalized")));

            return new OjScoreboardBase.RawScoreboardData(
                    rows, teams, problemList, state, strOrEmpty(scoreboard.get("contest_time")));
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            // 不回显 e.getMessage()：IOException 消息形如
            // "Connection refused: /10.0.0.12:8080"，经 GlobalExceptionHandler
            // 原样返回给客户端等于泄露内网地址与主机名。完整信息只进日志。
            throw ApiException.badGateway(e, log);
        }
    }

    @Override
    public List<OjScoreboardBase.SubmissionRun> fetchSubmissions(String baseUrl, String username, String password,
                                                                 String contestId) {
        try {
            // 先拉 submissions 再拉 judgements：避免两次请求间隔内新产生或刚判完的提交在 judgements 中缺失而误判为 pending。
            List<Map<String, Object>> submissions = asMapList(client.getJson(baseUrl, username, password,
                    apiUrl(baseUrl, "/contests/" + contestId + "/submissions"), HEAVY_TIMEOUT_SECONDS));
            List<Map<String, Object>> judgements = asMapList(client.getJson(baseUrl, username, password,
                    apiUrl(baseUrl, "/contests/" + contestId + "/judgements"), HEAVY_TIMEOUT_SECONDS));

            // submission_id → 最新有效 judgement（跳过 DOMjudge 重判失效的 valid=false 记录）
            Map<String, Map<String, Object>> judgementMap = new HashMap<>();
            for (Map<String, Object> j : judgements) {
                if (Boolean.FALSE.equals(j.get("valid")) || "false".equalsIgnoreCase(String.valueOf(j.get("valid")))) {
                    continue;
                }
                Object sid = j.get("submission_id");
                if (sid == null) {
                    continue;
                }
                String key = String.valueOf(sid);
                Map<String, Object> prev = judgementMap.get(key);
                if (prev == null || isNewerJudgement(j, prev)) {
                    judgementMap.put(key, j);
                }
            }

            List<OjScoreboardBase.SubmissionRun> runs = new ArrayList<>();
            for (Map<String, Object> sub : submissions) {
                String sid = String.valueOf(sub.get("id"));
                Map<String, Object> j = judgementMap.get(sid);
                String verdict;
                String jid;
                String status;
                if (j != null) {
                    verdict = strOrNull(j.get("judgement_type_id"));
                    jid = strOrNull(j.get("id"));
                    if ("AC".equals(verdict)) {
                        status = "correct";
                    } else if (verdict != null && !verdict.isEmpty()) {
                        status = "incorrect";
                    } else {
                        status = "pending";
                    }
                } else {
                    verdict = null;
                    jid = null;
                    status = "pending";
                }

                runs.add(new OjScoreboardBase.SubmissionRun(
                        String.valueOf(sub.get("team_id")),
                        String.valueOf(sub.get("problem_id")),
                        strOrEmpty(sub.get("contest_time")),
                        status,
                        sid,
                        verdict,
                        jid));
            }
            return runs;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            // 同 fetchScoreboard：异常消息属于内网细节，只进日志。
            throw ApiException.badGateway(e, log);
        }
    }

    @Override
    public List<Map<String, Object>> fetchOrganizations(String baseUrl, String username, String password,
                                                        String contestId) {
        try {
            List<Map<String, Object>> raw = asMapList(client.getJson(baseUrl, username, password,
                    apiUrl(baseUrl, "/organizations"), TIMEOUT_SECONDS));
            // 对应 Python: {"id": o["id"], "name": o.get("name", ""), **o}
            List<Map<String, Object>> result = new ArrayList<>();
            for (Map<String, Object> o : raw) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", o.get("id"));
                m.put("name", strOrEmpty(o.get("name")));
                m.putAll(o);
                result.add(m);
            }
            return result;
        } catch (Exception e) {
            return List.of();
        }
    }

    @Override
    public List<Map<String, Object>> fetchJudgementTypes(String baseUrl, String username, String password,
                                                         String contestId) {
        try {
            List<Map<String, Object>> raw = asMapList(client.getJson(baseUrl, username, password,
                    apiUrl(baseUrl, "/contests/" + contestId + "/judgement-types"), TIMEOUT_SECONDS));
            List<Map<String, Object>> result = new ArrayList<>();
            for (Map<String, Object> jt : raw) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", String.valueOf(jt.get("id")));
                m.put("name", strOrEmpty(jt.get("name")));
                m.put("solved", boolVal(jt.get("solved")));
                m.put("penalty", boolVal(jt.get("penalty")));
                result.add(m);
            }
            return result;
        } catch (Exception e) {
            // 回退到基类默认集合
            return OjScoreboardBase.DEFAULT_JUDGEMENT_TYPES;
        }
    }

    @Override
    public Map<String, Object> fetchState(String baseUrl, String username, String password, String contestId) {
        try {
            return asMap(client.getJson(baseUrl, username, password,
                    apiUrl(baseUrl, "/contests/" + contestId + "/state"), TIMEOUT_SECONDS));
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== JSON 取值辅助 ====================

    private static int appendScoreboardRows(Map<String, Object> scoreboard,
                                            List<OjScoreboardBase.ScoreboardRow> rows,
                                            java.util.Set<String> seenTeamIds) {
        int added = 0;
        for (Object rowObj : asList(scoreboard.get("rows"))) {
            Map<String, Object> row = asMap(rowObj);
            String teamId = String.valueOf(row.get("team_id"));
            if (!seenTeamIds.add(teamId)) continue;
            List<OjScoreboardBase.ProblemResult> probResults = new ArrayList<>();
            for (Object prObj : asList(row.get("problems"))) {
                Map<String, Object> pr = asMap(prObj);
                probResults.add(new OjScoreboardBase.ProblemResult(
                        strOrEmpty(pr.get("problem_id")),
                        toInt(pr.get("num_judged"), 0),
                        toInt(pr.get("num_pending"), 0),
                        boolVal(pr.get("solved")),
                        toInt(pr.get("time"), 0),
                        boolVal(pr.get("first_to_solve"))));
            }
            Map<String, Object> score = asMap(row.get("score"));
            rows.add(new OjScoreboardBase.ScoreboardRow(
                    toInt(row.get("rank"), 0),
                    teamId,
                    toInt(score.get("num_solved"), 0),
                    toInt(score.get("total_time"), 0),
                    probResults));
            added++;
        }
        return added;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    private static List<?> asList(Object o) {
        return o instanceof List<?> l ? l : List.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asMapList(Object o) {
        if (o instanceof List<?> l) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object item : l) {
                if (item instanceof Map<?, ?> m) {
                    out.add((Map<String, Object>) m);
                }
            }
            return out;
        }
        return List.of();
    }

    private static String strOrEmpty(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String strOrNull(Object o) {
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

    private static boolean isNewerJudgement(Map<String, Object> candidate, Map<String, Object> existing) {
        String candEnd = strOrEmpty(candidate.get("end_time"));
        String prevEnd = strOrEmpty(existing.get("end_time"));
        if (!candEnd.isEmpty() && !prevEnd.isEmpty()) {
            int cmp = candEnd.compareTo(prevEnd);
            if (cmp != 0) return cmp > 0;
        } else if (!candEnd.isEmpty()) {
            return true;
        } else if (!prevEnd.isEmpty()) {
            return false;
        }
        return toInt(candidate.get("id"), 0) >= toInt(existing.get("id"), 0);
    }
}

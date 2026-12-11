package com.contesthelper.service;

import com.contesthelper.model.OjConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * 统一的 DOMjudge CCS v4 比赛原始全量快照拉取层。
 *
 * <p>一次拉取返回未过滤的 9 类原始数据（{@code contest / state / judgementTypes / organizations /
 * groups / problems / teams / submissions / judgements}），供实时追踪（LiveTracker）、
 * 平台比赛滚榜（PlatformRollcall）与比赛最新榜单（Scoreboard）三方共用、零重复上游请求：
 * <ul>
 *   <li>严格按先 {@code submissions} 后 {@code judgements} 顺序（均 90s 超时）拉取，避免边界瞬间漏判</li>
 *   <li>内置按 {@code baseUrl + "|" + ojContestId} 维度的 in-flight singleflight 合并并发拉取</li>
 *   <li>内置极短 TTL（2000ms）缓存，{@code bypassCache=true} 时跳过 TTL 缓存但仍保护 in-flight</li>
 *   <li>严禁缓存失败结果；{@link InterruptedException} 正确恢复线程中断位并向上传递</li>
 * </ul>
 */
@Service
public class DomjudgeContestSnapshotFetcher {

    private static final Logger log = LoggerFactory.getLogger(DomjudgeContestSnapshotFetcher.class);

    public static final int TIMEOUT_SECONDS = 30;
    public static final int HEAVY_TIMEOUT_SECONDS = 90;
    public static final long DEFAULT_CACHE_TTL_MS = 2000L;

    /** 当 DOMjudge 未返回 judgement-types 时由消费者使用的 10 种标准判定类型。 */
    public static final List<Map<String, Object>> DEFAULT_JUDGEMENT_TYPES = List.of(
            Map.of("id", "AC", "name", "Accepted", "solved", true, "penalty", false),
            Map.of("id", "WA", "name", "Wrong Answer", "solved", false, "penalty", true),
            Map.of("id", "TLE", "name", "Time Limit Exceeded", "solved", false, "penalty", true),
            Map.of("id", "MLE", "name", "Memory Limit Exceeded", "solved", false, "penalty", true),
            Map.of("id", "RTE", "name", "Run Time Error", "solved", false, "penalty", true),
            Map.of("id", "OLE", "name", "Output Limit Exceeded", "solved", false, "penalty", true),
            Map.of("id", "NO", "name", "No Output", "solved", false, "penalty", true),
            Map.of("id", "CE", "name", "Compile Error", "solved", false, "penalty", false),
            Map.of("id", "PE", "name", "Presentation Error", "solved", false, "penalty", false),
            Map.of("id", "SE", "name", "System Error", "solved", false, "penalty", false)
    );

    /**
     * 统一的判定类型语义策略（不可变），供 LiveTracker / PlatformRollcall / Scoreboard 三方 100% 共用，
     * 消除各处硬编码与缺键误判。
     */
    public static final class VerdictPolicy {
        private final Map<String, Boolean> solvedByVerdict;
        private final Map<String, Boolean> penaltyByVerdict;

        private VerdictPolicy(Map<String, Boolean> solvedByVerdict, Map<String, Boolean> penaltyByVerdict) {
            this.solvedByVerdict = Collections.unmodifiableMap(solvedByVerdict);
            this.penaltyByVerdict = Collections.unmodifiableMap(penaltyByVerdict);
        }

        /** 判断指定 verdict 是否代表通过（AC / solved=true）；空串/pending 一律返回 false。 */
        public boolean isSolved(String verdict) {
            String v = normalizeVerdict(verdict);
            if (v.isEmpty()) {
                return false;
            }
            return solvedByVerdict.getOrDefault(v, "AC".equals(v));
        }

        /** 判断指定 verdict 是否计入罚时；空串/pending 与已通过判定一律返回 false。 */
        public boolean isPenalty(String verdict) {
            String v = normalizeVerdict(verdict);
            if (v.isEmpty() || isSolved(v)) {
                return false;
            }
            return penaltyByVerdict.getOrDefault(v, !"CE".equals(v) && !"PE".equals(v) && !"SE".equals(v));
        }

        private static String normalizeVerdict(String verdict) {
            return verdict == null ? "" : verdict.trim().toUpperCase(Locale.ROOT);
        }
    }

    /**
     * 根据 DOMjudge {@code judgement-types} 列表构造不可变 {@link VerdictPolicy}。
     * <ul>
     *   <li>列表为空时自动回退至 {@link #DEFAULT_JUDGEMENT_TYPES}</li>
     *   <li>单条记录缺 {@code solved} 键时按 {@code "AC".equals(id)} 默认</li>
     *   <li>单条记录缺 {@code penalty} 键时按 {@code !solved && !CE && !PE && !SE && !NO} 默认</li>
     * </ul>
     */
    public static VerdictPolicy resolveVerdictPolicy(List<Map<String, Object>> judgementTypes) {
        List<Map<String, Object>> source = (judgementTypes == null || judgementTypes.isEmpty())
                ? DEFAULT_JUDGEMENT_TYPES
                : judgementTypes;
        Map<String, Boolean> solvedMap = new HashMap<>();
        Map<String, Boolean> penaltyMap = new HashMap<>();
        for (Map<String, Object> jt : source) {
            if (jt == null) {
                continue;
            }
            Object rawId = jt.get("id");
            String id = rawId == null ? "" : String.valueOf(rawId).trim().toUpperCase(Locale.ROOT);
            if (id.isEmpty()) {
                continue;
            }
            boolean solved = parseBoolOrDefault(jt.get("solved"), "AC".equals(id));
            boolean defaultPenalty = !solved
                    && !"CE".equals(id)
                    && !"PE".equals(id)
                    && !"SE".equals(id)
                    && !"NO".equals(id);
            boolean penalty = !solved && parseBoolOrDefault(jt.get("penalty"), defaultPenalty);
            solvedMap.put(id, solved);
            penaltyMap.put(id, penalty);
        }
        return new VerdictPolicy(solvedMap, penaltyMap);
    }

    private static boolean parseBoolOrDefault(Object raw, boolean defaultVal) {
        if (raw == null) {
            return defaultVal;
        }
        if (raw instanceof Boolean b) {
            return b;
        }
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) {
            return defaultVal;
        }
        if ("true".equalsIgnoreCase(s) || "1".equals(s)) {
            return true;
        }
        if ("false".equalsIgnoreCase(s) || "0".equals(s)) {
            return false;
        }
        return defaultVal;
    }

    /** DOMjudge 单场比赛未过滤原始全量不可变快照。 */
    public record DomjudgeContestRawSnapshot(
            String baseUrl,
            String ojContestId,
            Instant fetchedAt,
            Map<String, Object> contest,
            Map<String, Object> state,
            List<Map<String, Object>> judgementTypes,
            List<Map<String, Object>> organizations,
            List<Map<String, Object>> groups,
            List<Map<String, Object>> problems,
            List<Map<String, Object>> teams,
            List<Map<String, Object>> submissions,
            List<Map<String, Object>> judgements
    ) {
        public DomjudgeContestRawSnapshot {
            contest = unmodifiableMapAllowNullValues(contest);
            state = unmodifiableMapAllowNullValues(state);
            judgementTypes = unmodifiableMapList(judgementTypes);
            organizations = unmodifiableMapList(organizations);
            groups = unmodifiableMapList(groups);
            problems = unmodifiableMapList(problems);
            teams = unmodifiableMapList(teams);
            submissions = unmodifiableMapList(submissions);
            judgements = unmodifiableMapList(judgements);
        }
    }

    private record CachedSnapshot(DomjudgeContestRawSnapshot snapshot, long expiresAtNanos) {
    }

    private final DomjudgeClient client;
    private final long cacheTtlNanos;
    private final ConcurrentHashMap<String, CachedSnapshot> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<DomjudgeContestRawSnapshot>> inFlight = new ConcurrentHashMap<>();

    @Autowired
    public DomjudgeContestSnapshotFetcher(DomjudgeClient client) {
        this(client, DEFAULT_CACHE_TTL_MS);
    }

    DomjudgeContestSnapshotFetcher(DomjudgeClient client, long cacheTtlMs) {
        this.client = client;
        this.cacheTtlNanos = TimeUnit.MILLISECONDS.toNanos(Math.max(0L, cacheTtlMs));
    }

    /** 按 {@link OjConfig} 拉取 DOMjudge 原始全量快照。 */
    public DomjudgeContestRawSnapshot fetch(OjConfig oj, String ojContestId, boolean bypassCache)
            throws IOException, InterruptedException {
        if (oj == null) {
            throw new IllegalArgumentException("OjConfig 不能为空");
        }
        return fetch(oj.getBaseUrl(), oj.getUsername(), oj.getPassword(), ojContestId, bypassCache);
    }

    /**
     * 拉取 DOMjudge 单场比赛原始全量快照。
     *
     * @param baseUrl     DOMjudge 基地址
     * @param username    管理员用户名
     * @param password    管理员密码
     * @param ojContestId DOMjudge 比赛 ID
     * @param bypassCache true=跳过 2000ms 短 TTL 缓存（但仍合并并发 in-flight 请求）
     */
    public DomjudgeContestRawSnapshot fetch(String baseUrl,
                                            String username,
                                            String password,
                                            String ojContestId,
                                            boolean bypassCache)
            throws IOException, InterruptedException {
        String normBase = OjScoreboardDomjudge.normalizeBaseUrl(baseUrl);
        String cid = ojContestId == null ? "" : ojContestId.trim();
        if (normBase.isEmpty() || cid.isEmpty()) {
            throw new IllegalArgumentException("baseUrl 和 ojContestId 不能为空");
        }
        String key = normBase + "|" + cid;

        if (!bypassCache) {
            CachedSnapshot cached = cache.get(key);
            if (cached != null && cached.expiresAtNanos() - System.nanoTime() > 0L) {
                return cached.snapshot();
            }
        }

        CompletableFuture<DomjudgeContestRawSnapshot> myFuture = new CompletableFuture<>();
        CompletableFuture<DomjudgeContestRawSnapshot> existing = inFlight.putIfAbsent(key, myFuture);
        if (existing != null) {
            return awaitInFlight(existing);
        }

        try {
            if (!bypassCache) {
                CachedSnapshot cached = cache.get(key);
                if (cached != null && cached.expiresAtNanos() - System.nanoTime() > 0L) {
                    myFuture.complete(cached.snapshot());
                    return cached.snapshot();
                }
            }
            DomjudgeContestRawSnapshot snapshot = fetchFromUpstream(normBase, username, password, cid);
            if (cacheTtlNanos > 0L) {
                cache.put(key, new CachedSnapshot(snapshot, System.nanoTime() + cacheTtlNanos));
            }
            myFuture.complete(snapshot);
            return snapshot;
        } catch (Throwable t) {
            // 严禁缓存失败结果
            cache.remove(key);
            myFuture.completeExceptionally(t);
            if (t instanceof InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw ie;
            }
            if (t instanceof IOException ioe) {
                throw ioe;
            }
            if (t instanceof RuntimeException re) {
                throw re;
            }
            if (t instanceof Error err) {
                throw err;
            }
            throw new IOException("DOMjudge 原始快照拉取失败: " + t.getMessage(), t);
        } finally {
            inFlight.remove(key, myFuture);
        }
    }

    /** 清空短 TTL 缓存（供单元测试调用）。 */
    void clearCache() {
        cache.clear();
    }

    private DomjudgeContestRawSnapshot awaitInFlight(CompletableFuture<DomjudgeContestRawSnapshot> future)
            throws IOException, InterruptedException {
        try {
            return future.get();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw ie;
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof InterruptedException ie) {
                // leader 线程被中断不代表 waiter 线程自身被中断，严禁污染 waiter 中断位
                throw new IOException("上游快照拉取被中断", ie);
            }
            if (cause instanceof IOException ioe) {
                throw ioe;
            }
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new IOException("DOMjudge 原始快照拉取失败: " + (cause == null ? "unknown" : cause.getMessage()), cause);
        }
    }

    private DomjudgeContestRawSnapshot fetchFromUpstream(String normBase,
                                                         String username,
                                                         String password,
                                                         String cid)
            throws IOException, InterruptedException {
        String encCid = URLEncoder.encode(cid, StandardCharsets.UTF_8);

        // 1. 比赛元信息（必需）
        Map<String, Object> contest = asMap(client.getJson(normBase, username, password,
                apiUrl(normBase, "/contests/" + encCid), TIMEOUT_SECONDS));

        // 2. 比赛状态：优先轻量 /state，空时回退 /scoreboard?public=false 的 state 字段
        Map<String, Object> state = safeMap(normBase, username, password,
                "/contests/" + encCid + "/state", TIMEOUT_SECONDS);
        if (state.isEmpty()) {
            Map<String, Object> scoreboard = safeMap(normBase, username, password,
                    "/contests/" + encCid + "/scoreboard?public=false", TIMEOUT_SECONDS);
            state = asMap(scoreboard.get("state"));
        }

        // 3. 题目、队伍、分组（必需）
        List<Map<String, Object>> problems = asMapList(client.getJson(normBase, username, password,
                apiUrl(normBase, "/contests/" + encCid + "/problems"), TIMEOUT_SECONDS));
        List<Map<String, Object>> teams = asMapList(client.getJson(normBase, username, password,
                apiUrl(normBase, "/contests/" + encCid + "/teams"), TIMEOUT_SECONDS));
        List<Map<String, Object>> groups = asMapList(client.getJson(normBase, username, password,
                apiUrl(normBase, "/contests/" + encCid + "/groups"), TIMEOUT_SECONDS));

        // 4. 组织与判定类型（可选元数据，部分环境/测试可能未提供）
        List<Map<String, Object>> organizations = safeList(normBase, username, password,
                "/organizations", TIMEOUT_SECONDS);
        List<Map<String, Object>> judgementTypes = safeList(normBase, username, password,
                "/contests/" + encCid + "/judgement-types", TIMEOUT_SECONDS);

        // 5. 全量提交与评测记录：严格先 submissions 后 judgements（90s 超时，未过滤原始全量）
        List<Map<String, Object>> submissions = asMapList(client.getJson(normBase, username, password,
                apiUrl(normBase, "/contests/" + encCid + "/submissions"), HEAVY_TIMEOUT_SECONDS));
        List<Map<String, Object>> judgements = asMapList(client.getJson(normBase, username, password,
                apiUrl(normBase, "/contests/" + encCid + "/judgements"), HEAVY_TIMEOUT_SECONDS));

        return new DomjudgeContestRawSnapshot(
                normBase,
                cid,
                Instant.now(),
                contest,
                state,
                judgementTypes,
                organizations,
                groups,
                problems,
                teams,
                submissions,
                judgements
        );
    }

    private String apiUrl(String normBase, String path) {
        return normBase + "/api/v4" + path;
    }

    private List<Map<String, Object>> safeList(String normBase, String user, String pass, String path, int timeout)
            throws InterruptedException {
        try {
            return asMapList(client.getJson(normBase, user, pass, apiUrl(normBase, path), timeout));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw ie;
        } catch (Exception e) {
            log.debug("拉取 {} 失败（回退空列表）: {}", path, e.getMessage());
            return List.of();
        }
    }

    private Map<String, Object> safeMap(String normBase, String user, String pass, String path, int timeout)
            throws InterruptedException {
        try {
            return asMap(client.getJson(normBase, user, pass, apiUrl(normBase, path), timeout));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw ie;
        } catch (Exception e) {
            log.debug("拉取 {} 失败（回退空对象）: {}", path, e.getMessage());
            return Map.of();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        if (obj instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        return Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asMapList(Object obj) {
        if (!(obj instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof Map<?, ?> m) {
                out.add((Map<String, Object>) m);
            }
        }
        return out;
    }

    private static Map<String, Object> unmodifiableMapAllowNullValues(Map<String, Object> src) {
        if (src == null || src.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(src));
    }

    private static List<Map<String, Object>> unmodifiableMapList(List<Map<String, Object>> src) {
        if (src == null || src.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> copy = new ArrayList<>(src.size());
        for (Map<String, Object> item : src) {
            if (item != null) {
                copy.add(unmodifiableMapAllowNullValues(item));
            }
        }
        return Collections.unmodifiableList(copy);
    }
}

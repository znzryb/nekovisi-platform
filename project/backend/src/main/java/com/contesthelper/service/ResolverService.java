package com.contesthelper.service;

import com.contesthelper.config.AppProperties;
import com.contesthelper.exception.ApiException;
import com.contesthelper.model.Contest;
import com.contesthelper.repository.ContestRepository;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ICPC Resolver 进程管理 — 启动/停止/状态查询。
 *
 * 接收 contest_id，生成 event feed 文件，传文件路径启动 Resolver（java -jar 外部进程）。
 * Java 版使用 ProcessBuilder 启动子进程，日志监控用 Files.readAllLines 轮询。
 * 对应 Python services/resolver.py。
 */
@Service
public class ResolverService {

    private static final Logger log = LoggerFactory.getLogger(ResolverService.class);

    /** java -version 输出中的版本号正则 — 对应 _get_java_major_version 中的 re.search */
    private static final Pattern VERSION_PATTERN = Pattern.compile("version \"(\\d+)(?:\\.(\\d+))?");

    /** Resolver 启动失败的错误标记 — 对应 _detect_resolver_start_failure 中的 error_markers */
    private static final List<String> ERROR_MARKERS = List.of(
            "Could not load complete contest",
            "Contest is not valid");

    /** ring buffer 容量 — 对应 collections.deque(maxlen=50) */
    private static final int BUFFER_MAX = 50;

    private final AppProperties props;
    private final ContestRepository contestRepository;
    private final ScoreboardService scoreboardService;
    private final ScoreboardCacheService scoreboardCacheService;
    private final EventFeedService eventFeedService;

    // ---- 进程状态（模块级全局变量对应） ----
    private final Object lock = new Object();
    private volatile Process process;                    // 对应 _process
    private ResolverStatus status = new ResolverStatus(); // 对应 _status
    private final ArrayDeque<String> stdoutBuffer = new ArrayDeque<>(); // 对应 _stdout_buffer
    private final ArrayDeque<String> stderrBuffer = new ArrayDeque<>(); // 对应 _stderr_buffer

    public ResolverService(AppProperties props, ContestRepository contestRepository,
                           ScoreboardService scoreboardService,
                           ScoreboardCacheService scoreboardCacheService,
                           EventFeedService eventFeedService) {
        this.props = props;
        this.contestRepository = contestRepository;
        this.scoreboardService = scoreboardService;
        this.scoreboardCacheService = scoreboardCacheService;
        this.eventFeedService = eventFeedService;
    }

    // ==================== 数据结构 ====================

    /** Resolver 状态 — 对应 ResolverStatus dataclass */
    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class ResolverStatus {
        private boolean running = false;
        private boolean ready = false;
        private Long pid;
        private Long contestId;
        private String eventFeedPath;
        private boolean testMode = false;
        private List<String> warnings = new ArrayList<>();
        private String error;
        private List<String> stdoutTail = new ArrayList<>();
        private List<String> stderrTail = new ArrayList<>();
    }

    /** _find_java 的返回载体 — 对应 Python 元组 (java_path, warnings) */
    private record FindJavaResult(String javaPath, List<String> warnings) {
    }

    // ==================== Resolver 安装目录 ====================

    /**
     * 获取 Resolver 安装目录 — 对应 _get_resolver_dir。
     * 优先检查 tools/resolver（开发模式），其次 data/tools/resolver，最后打包模式（data 同级 tools/resolver）。
     */
    private Path getResolverDir() throws FileNotFoundException {
        for (Path p : resolverDirCandidates()) {
            if (Files.isDirectory(p)) {
                return p;
            }
        }
        throw new FileNotFoundException("ICPC Resolver 未找到，请确认 tools/resolver 目录存在");
    }

    /** Resolver 目录的全部候选路径（getResolverDir 的可测试版本） */
    private List<Path> resolverDirCandidates() {
        List<Path> candidates = new ArrayList<>();
        // 开发模式：相对工作目录
        candidates.add(Paths.get("tools", "resolver").toAbsolutePath());
        candidates.add(Paths.get("backend", "tools", "resolver").toAbsolutePath());
        // 数据目录下的工具目录（Docker 部署：./data bind mount 到 /app/data）
        candidates.add(props.toolsDir().resolve("resolver"));
        // 打包模式：data 目录同级的 tools/resolver
        candidates.add(props.dataDirPath().getParent().resolve("tools").resolve("resolver"));
        return candidates;
    }

    /**
     * Resolver 是否已安装 — 供 UI 决定「外部 Resolver」按钮是否置灰。
     * 未安装时不应让用户点了才报错。
     */
    public boolean isInstalled() {
        try {
            getResolverDir();
            return true;
        } catch (FileNotFoundException e) {
            return false;
        }
    }

    /**
     * 检测 Resolver 能否在当前环境真正启动，返回阻塞原因（可启动时返回空串）。
     *
     * <p><b>2026-10-04 实测</b>：Resolver 是 Java/SWT 桌面程序，在无头环境（服务器、容器）
     * 有三个必须处理的阻塞点，缺一个都表现为「启动了但没有任何窗口」：
     * <ol>
     *   <li><b>无 X 显示</b>：{@code DISPLAY} 为空且无 X server 时抛
     *       {@code HeadlessException}。需要外部 Xvfb（{@code xvfb-run}）或真实显示器。</li>
     *   <li><b>google.com 探测卡死</b>：{@code NetworkUtil.getLocalAddress()} 会 connect
     *       {@code google.com:80} 反查出口 IP 且<b>不设超时</b>；网络不可达时启动会挂约 2 分钟。
     *       解法：环境变量 {@code ICPC_TOOLS_IP} 直接指定出口 IP 绕过探测。</li>
     *   <li><b>缺少 GUI 共享库</b>：缺 {@code libGLU.so.1} / {@code libgtk-4.so.1} / {@code libjawt.so}
     *       （后者需完整 JDK，headless JDK 不含）时 SWT 静默回退 headless 模式。
     *       解法：安装对应运行时库，或干脆用浏览器方案（本地滚榜引擎）。</li>
     * </ol>
     * 这些都是<b>环境问题而非代码问题</b>，本项目自研的浏览器端滚榜引擎不受任何影响。
     */
    public List<String> diagnoseEnvironment() {
        List<String> blockers = new ArrayList<>();
        if (!isInstalled()) {
            blockers.add("ICPC Resolver 未安装（tools/resolver 目录不存在）");
            return blockers;
        }
        String display = System.getenv("DISPLAY");
        if (display == null || display.isBlank()) {
            blockers.add("无 X 显示环境（DISPLAY 未设置）：Resolver 是 GUI 程序，"
                    + "需要 xvfb-run 虚拟显示或真实显示器；也可改用本项目自研的浏览器滚榜");
        }
        if (System.getenv("ICPC_TOOLS_IP") == null || System.getenv("ICPC_TOOLS_IP").isBlank()) {
            blockers.add("未设置 ICPC_TOOLS_IP：Resolver 启动时会 connect google.com 反查出口 IP，"
                    + "网络不可达时会卡住约 2 分钟（该探测无超时）");
        }
        return blockers;
    }

    // ==================== Java 查找 ====================

    /**
     * 查找 Java 可执行文件并验证版本 — 对应 _find_java。
     * 查找顺序：PATH → JAVA_HOME → 常见 Windows 目录。版本 < 17 报错。
     */
    private FindJavaResult findJava() throws FileNotFoundException {
        List<String> warnings = new ArrayList<>();
        List<String> candidates = new ArrayList<>();

        // 1. PATH
        String javaInPath = findOnPath("java");
        if (javaInPath != null) {
            candidates.add(javaInPath);
        }

        // 2. JAVA_HOME
        String javaHome = System.getenv("JAVA_HOME");
        if (javaHome != null && !javaHome.isBlank()) {
            String javaName = isWindows() ? "java.exe" : "java";
            Path javaHomeBin = Paths.get(javaHome, "bin", javaName);
            if (Files.isRegularFile(javaHomeBin) && !candidates.contains(javaHomeBin.toString())) {
                candidates.add(javaHomeBin.toString());
            }
        }

        // 3. 常见 Windows 目录
        if (isWindows()) {
            List<String> searchDirs = List.of(
                    "C:\\Program Files\\Java",
                    "C:\\Program Files\\Eclipse Adoptium",
                    "C:\\Program Files\\Microsoft");
            for (String baseDir : searchDirs) {
                File base = new File(baseDir);
                if (!base.isDirectory()) {
                    continue;
                }
                File[] dirs = base.listFiles();
                if (dirs == null) {
                    continue;
                }
                for (File d : dirs) {
                    String candidate = new File(d, "bin/java.exe").getPath();
                    if (Files.isRegularFile(Paths.get(candidate)) && !candidates.contains(candidate)) {
                        candidates.add(candidate);
                    }
                }
            }
        }

        if (candidates.isEmpty()) {
            throw new FileNotFoundException("未找到 Java，请安装 Java 17+ 并确保 java 在 PATH 中");
        }

        // 逐个检查版本
        for (String javaPath : candidates) {
            Integer version = getJavaMajorVersion(javaPath);
            if (version == null) {
                warnings.add("无法解析 " + javaPath + " 的版本号，跳过");
                continue;
            }
            if (version < 17) {
                throw new FileNotFoundException(
                        "检测到 Java " + version + "（" + javaPath + "），但 ICPC Resolver 需要 Java 17+");
            }
            return new FindJavaResult(javaPath, warnings);
        }

        // 所有候选都无法解析版本，尝试用第一个
        warnings.add("无法确认 Java 版本，将尝试使用第一个候选路径");
        return new FindJavaResult(candidates.get(0), warnings);
    }

    /** 在 PATH 中查找可执行文件（对应 shutil.which） */
    private static String findOnPath(String name) {
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null) {
            return null;
        }
        List<String> names = new ArrayList<>();
        names.add(name);
        if (isWindows()) {
            names.add(name + ".exe");
        }
        for (String dir : pathEnv.split(Pattern.quote(File.pathSeparator))) {
            if (dir.isBlank()) {
                continue;
            }
            for (String n : names) {
                Path p = Paths.get(dir, n);
                if (Files.isRegularFile(p) && Files.isExecutable(p)) {
                    return p.toString();
                }
            }
        }
        return null;
    }

    /**
     * 执行 java -version 并解析主版本号 — 对应 _get_java_major_version。
     *
     * @return 主版本号（如 8, 11, 17, 21），解析失败返回 null
     */
    private static Integer getJavaMajorVersion(String javaPath) {
        try {
            Process p = new ProcessBuilder(javaPath, "-version").redirectErrorStream(true).start();
            // java -version 输出到 stderr，redirectErrorStream 合并后读取
            String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            Matcher m = VERSION_PATTERN.matcher(output);
            if (!m.find()) {
                return null;
            }
            int major = Integer.parseInt(m.group(1));
            // Java 8 及以前使用 1.x 命名
            if (major == 1 && m.group(2) != null) {
                major = Integer.parseInt(m.group(2));
            }
            return major;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 持续读取 stream 并写入 ring buffer（在独立线程中运行）— 对应 _stream_reader。
     * 注意：与 Python 一致，当前启动时 stdout/stderr 均重定向到 DISCARD，此函数保留用于结构对称。
     */
    private static void streamReader(BufferedReader reader, ArrayDeque<String> buffer) {
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                addTail(buffer, line);
            }
        } catch (IOException e) {
            // stream 已关闭
        } finally {
            try {
                reader.close();
            } catch (IOException ignored) {
                // 忽略
            }
        }
    }

    // ==================== 日志文件辅助 ====================

    /** 返回最新 Resolver 日志文件 — 对应 _latest_resolver_log */
    private static Path latestResolverLog(Path resolverDir) {
        Path logDir = resolverDir.resolve("logs");
        if (!Files.isDirectory(logDir)) {
            return null;
        }
        List<Path> logs = listLogFiles(logDir, "resolver_*.log");
        return logs.isEmpty() ? null : logs.get(0);
    }

    /** 返回 Resolver logs 目录下的普通文件 — 对应 _resolver_log_files */
    private static List<Path> resolverLogFiles(Path resolverDir) {
        Path logDir = resolverDir.resolve("logs");
        if (!Files.isDirectory(logDir)) {
            return List.of();
        }
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(logDir)) {
            for (Path p : ds) {
                if (Files.isRegularFile(p)) {
                    files.add(p);
                }
            }
        } catch (IOException e) {
            return List.of();
        }
        return files;
    }

    /** 按 glob 列出日志文件并按 mtime 降序排列（对应 sorted(..., key=st_mtime, reverse=True)） */
    private static List<Path> listLogFiles(Path logDir, String glob) {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(logDir, glob)) {
            for (Path p : ds) {
                files.add(p);
            }
        } catch (IOException e) {
            return files;
        }
        files.sort(Comparator.comparingLong(ResolverService::lastModified).reversed());
        return files;
    }

    private static long lastModified(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return Long.MIN_VALUE;
        }
    }

    /** 记录启动前已存在的 Resolver 日志文件 — 对应 _snapshot_resolver_logs */
    private static Set<Path> snapshotResolverLogs(Path resolverDir) {
        Set<Path> logs = new HashSet<>();
        for (Path path : resolverLogFiles(resolverDir)) {
            logs.add(resolvePath(path));
        }
        return logs;
    }

    /** 解析为真实路径（对应 Python Path.resolve()） */
    private static Path resolvePath(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException e) {
            return p.toAbsolutePath().normalize();
        }
    }

    /**
     * 扫描本次启动新建/修改的日志，并检测 Resolver 是否快速退出 — 对应 _detect_resolver_start_failure。
     *
     * @param startedAfterMillis 启动时刻（毫秒）；在此之前且已存在的日志视为旧日志
     * @return 失败原因，未失败返回 null
     */
    private static String detectResolverStartFailure(Path resolverDir, Process proc,
                                                     Set<Path> existingLogs,
                                                     long startedAfterMillis, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        Set<Path> normalizedExisting = new HashSet<>();
        for (Path path : existingLogs) {
            normalizedExisting.add(resolvePath(path));
        }

        while (System.currentTimeMillis() < deadline) {
            for (Path logFile : resolverLogFiles(resolverDir)) {
                Path resolved;
                long mtime;
                try {
                    resolved = logFile.toRealPath();
                    mtime = Files.getLastModifiedTime(logFile).toMillis();
                } catch (IOException e) {
                    continue;
                }
                if (normalizedExisting.contains(resolved) && mtime < startedAfterMillis) {
                    continue;
                }
                String content;
                try {
                    content = Files.readString(logFile, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    continue;
                }
                for (String marker : ERROR_MARKERS) {
                    if (content.contains(marker)) {
                        return "Resolver 加载 event feed 失败：" + marker;
                    }
                }
            }

            if (!proc.isAlive()) {
                return "Resolver 进程启动后立即退出";
            }
            sleep(200);
        }

        if (!proc.isAlive()) {
            return "Resolver 进程启动后立即退出";
        }
        return null;
    }

    // ==================== 核心：启动 ====================

    /**
     * 启动 ICPC Resolver — 对应 start_resolver_for_contest。
     *
     * 流程：
     * 1. 按 source 准备 event feed：live 调用 writeEventFeed() 生成，draft/last_good 使用缓存，mock 使用已有文件；
     *    兼容旧调用时仅当 source="live" 且 skip_feed=True 才转为 mock，显式 source 优先。
     * 2. 查找 Java
     * 3. 启动 Resolver 子进程，传入 event feed 文件绝对路径
     *
     * @param contestId 本地比赛 ID
     * @param options   {"speed": 1.0, "test": false, "display": null,
     *                  "single_step": false, "light": false, "info": false}
     * @param skipFeed  兼容旧调用；仅在 source="live" 时等价于 mock，显式 source 会覆盖该含义
     * @param source    event feed 来源；live 生成新 feed，draft/last_good 使用缓存，mock 使用已有临时文件
     * @return {"ok": true, "pid": long, "test_mode": bool, "warnings": [...], "event_feed_path": "..."}
     *         或 {"ok": false, "error": "..."}
     */
    public Map<String, Object> startResolverForContest(Long contestId, Map<String, Object> options,
                                                       boolean skipFeed, String source) {
        Map<String, Object> opts = options == null ? Map.of() : options;
        boolean testMode = truthy(opts.get("test"));

        synchronized (lock) {
            if (status.isRunning() && process != null && process.isAlive()) {
                return errorResult("Resolver 已在运行中");
            }
        }

        List<String> warnings = new ArrayList<>();
        if (skipFeed && "live".equals(source)) {
            // 兼容旧调用：skip_feed=True 等价于 mock 来源。
            source = "mock";
        }

        // 1. 生成 event feed（或按 source 使用已有/缓存文件）
        String eventFeedPath;
        EventFeedService.EventFeedBuildResult feedResult = null;
        if ("mock".equals(source)) {
            // Mock 模式：使用 mock_generate 写入的临时 event feed 文件，不晋升 last-good。
            Path feedPath = props.dataDirPath().resolve(String.valueOf(contestId))
                    .resolve("resolver").resolve("event-feed.ndjson");
            if (!Files.isRegularFile(feedPath)) {
                return errorResult("event feed 文件不存在，请先生成 Mock 数据");
            }
            eventFeedPath = feedPath.toAbsolutePath().normalize().toString();
            System.out.println("[Resolver] 使用已有 Mock event feed: " + eventFeedPath);
        } else if ("draft".equals(source) || "last_good".equals(source)) {
            Path feedPath;
            try {
                feedPath = scoreboardCacheService.prepareEventFeedForResolver(contestId, source);
            } catch (ApiException e) {
                return errorResult(e.getMessage());
            }
            eventFeedPath = feedPath.toAbsolutePath().normalize().toString();
            feedResult = EventFeedService.EventFeedBuildResult.builder()
                    .path(feedPath).finalizedSnapshot(true).build();
            System.out.println("[Resolver] 使用 " + source + " 缓存 event feed: " + eventFeedPath);
        } else {
            // live：生成新 event feed
            try {
                System.out.println("[Resolver] 开始生成 event feed，contest_id=" + contestId
                        + ", test_mode=" + testMode);

                // 查询 contest 对象
                Contest contest = contestRepository.findById(contestId)
                        .orElseThrow(() -> new IllegalArgumentException("比赛不存在"));

                // 拉取 scoreboard（一次，后续传给 writeEventFeed 避免重复拉取）
                OjScoreboardBase.RawScoreboardData raw =
                        scoreboardService.fetchScoreboardFromOj(contestId, false);

                // 计算分组和 awards
                ScoreboardService.TeamGroupMapping tgm = scoreboardService.buildTeamGroupMapping(
                        contest, new ArrayList<>(raw.teams().keySet()));
                List<String> groupNames = tgm.groupNames();
                Map<String, String> teamGroupMap = tgm.teamGroupMap();
                Set<String> starredGroups = scoreboardService.getStarredGroups(contest);
                List<String> fallbackOfficialGroups = groupNames.stream()
                        .filter(g -> g != null && !g.isBlank() && !starredGroups.contains(g.trim()))
                        .map(String::trim)
                        .distinct()
                        .toList();

                List<Map<String, Object>> groupsForFeed;
                Map<String, String> teamGroupsForFeed;
                List<Map<String, Object>> awardsForFeed;

                if (!groupNames.isEmpty() && anyValue(teamGroupMap)) {
                    // 有有效分组
                    List<Map<String, Object>> rowsForMedals = new ArrayList<>();
                    for (OjScoreboardBase.ScoreboardRow r : raw.rows()) {
                        String grp = teamGroupMap.get(r.teamId());
                        boolean isStarred = grp != null && starredGroups.contains(grp);
                        rowsForMedals.add(resultMap(
                                "rank", r.rank(),
                                "num_solved", r.numSolved(),
                                "team_id", r.teamId(),
                                "group", grp,
                                "starred", isStarred));
                    }
                    List<String> officialGroupNames = MedalPolicy.extractOfficialGroupsFromRows(rowsForMedals);
                    if (officialGroupNames.isEmpty()) {
                        officialGroupNames = fallbackOfficialGroups;
                    }
                    Map<String, Object> medalConfig = MedalPolicy.resolveEffectiveConfig(
                            contest.getMedalConfig(), officialGroupNames);
                    List<Map<String, Object>> rowsWithMedal =
                            scoreboardService.calculateMedals(rowsForMedals, medalConfig);

                    // 生成 groups/team_groups/awards
                    groupsForFeed = new ArrayList<>();
                    Map<String, String> nameToGid = new LinkedHashMap<>();
                    for (int i = 0; i < groupNames.size(); i++) {
                        String gName = groupNames.get(i);
                        String gid = "group-g" + (i + 1);
                        Map<String, Object> gf = resultMap("id", gid, "name", gName);
                        if (starredGroups.contains(gName)) {
                            gf.put("starred", true);
                        }
                        groupsForFeed.add(gf);
                        nameToGid.put(gName, gid);
                    }
                    teamGroupsForFeed = new LinkedHashMap<>();
                    for (Map.Entry<String, String> e : teamGroupMap.entrySet()) {
                        if (e.getValue() != null && !e.getValue().isBlank()) {
                            teamGroupsForFeed.put(e.getKey(), nameToGid.get(e.getValue()));
                        }
                    }
                    awardsForFeed = scoreboardService.buildGroupedAwards(rowsWithMedal, groupNames);
                } else {
                    // 无分组，全局 awards
                    List<Map<String, Object>> rowsForMedals = new ArrayList<>();
                    for (OjScoreboardBase.ScoreboardRow r : raw.rows()) {
                        rowsForMedals.add(resultMap(
                                "rank", r.rank(),
                                "num_solved", r.numSolved(),
                                "team_id", r.teamId()));
                    }
                    Map<String, Object> globalMedalConfig = MedalPolicy.resolveEffectiveConfig(
                            contest.getMedalConfig(), List.of());
                    List<Map<String, Object>> rowsWithMedal =
                            scoreboardService.calculateMedals(rowsForMedals, globalMedalConfig);
                    groupsForFeed = null;
                    teamGroupsForFeed = null;
                    awardsForFeed = scoreboardService.buildGroupedAwards(rowsWithMedal, null);
                }

                feedResult = eventFeedService.writeEventFeed(
                        contestId, testMode, groupsForFeed, teamGroupsForFeed, awardsForFeed, null, raw);
            } catch (Exception e) {
                System.out.println("[Resolver] 生成 event feed 失败: " + e.getMessage());
                return errorResult("生成 event feed 失败: " + e.getMessage());
            }

            if (feedResult.getWarnings() != null && !feedResult.getWarnings().isEmpty()) {
                warnings.addAll(feedResult.getWarnings());
            }

            eventFeedPath = feedResult.getPath() != null
                    ? feedResult.getPath().toAbsolutePath().normalize().toString() : null;
            if (eventFeedPath == null) {
                System.out.println("[Resolver] event feed 文件路径为空");
                return errorResult("event feed 文件生成失败（路径为空）");
            }

            System.out.println("[Resolver] event feed 已生成: " + eventFeedPath);
        }

        // 2. 查找 Java
        String java;
        try {
            FindJavaResult fj = findJava();
            java = fj.javaPath();
            warnings.addAll(fj.warnings());
            System.out.println("[Resolver] Java 路径: " + java);
        } catch (FileNotFoundException e) {
            System.out.println("[Resolver] Java 查找失败: " + e.getMessage());
            return errorResult(e.getMessage());
        }

        // 3. 查找 Resolver
        Path resolverDir;
        try {
            resolverDir = getResolverDir();
            System.out.println("[Resolver] Resolver 目录: " + resolverDir);
        } catch (FileNotFoundException e) {
            System.out.println("[Resolver] Resolver 目录未找到: " + e.getMessage());
            return errorResult(e.getMessage());
        }

        // 4. 构建命令
        String libPath = resolverDir.resolve("lib").resolve("*").toString();
        List<String> cmd = new ArrayList<>(List.of(
                java,
                "-Xmx4096m",
                "-Dfile.encoding=UTF-8",
                "-Dsun.jnu.encoding=UTF-8",
                "-Dswt.font.name=Microsoft YaHei",
                "-cp", libPath,
                "org.icpc.tools.resolver.Resolver",
                eventFeedPath));

        // --test 只在 event feed 未 finalized 时添加（Resolver 不允许 finalized + --test 同时使用）
        //
        // 2026-10-04 A 修复后：启用冻结期时 EventFeedService 会把 finalized 置为 null
        // （finalized_snapshot=false，finalized_source="frozen_awaiting_resolve"），
        // 因此冻结场景下 test 标志可以正常透传，不再被这里吞掉。
        boolean actualTestMode;
        if (feedResult == null) {
            actualTestMode = false;
        } else {
            actualTestMode = testMode && !feedResult.isFinalizedSnapshot();
            if (testMode && feedResult.isFinalizedSnapshot()) {
                warnings.add("数据已 finalized，忽略 test 模式（Resolver 不允许 finalized + --test 同时使用）");
                log.info("[Resolver] 数据已 finalized，忽略 --test 标志");
            }
        }

        if (actualTestMode) {
            cmd.add("--test");
        }
        Object speed = opts.get("speed");
        if (truthy(speed)) {
            cmd.add("--speed");
            cmd.add(String.valueOf(speed));
        }
        Object display = opts.get("display");
        if (truthy(display)) {
            cmd.add("--display");
            cmd.add(String.valueOf(display));
        }
        if (truthy(opts.get("single_step"))) {
            cmd.add("--singleStep");
        }
        if (truthy(opts.get("light"))) {
            cmd.add("--light");
        }
        if (truthy(opts.get("info"))) {
            cmd.add("--info");
        }

        System.out.println("[Resolver] 启动命令: " + String.join(" ", cmd));

        // 5. 启动子进程
        // 注意：Resolver 是 Java SWT GUI 应用，不能捕获 stdout/stderr，否则窗口无法正常显示。
        // Resolver 自己会写日志到 tools/resolver/logs/ 目录。
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(resolverDir.toFile());
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);

            // ICPC_FONT：必须是字体<b>族名</b>（java 字体名），不是文件路径。
            // 传路径不生效 → 中文渲染成方框（2026-10-04 实测）。
            String font = resolveFont();
            if (font != null) {
                pb.environment().put("ICPC_FONT", font);
                System.out.println("[Resolver] 使用字体族: " + font);
            } else {
                System.out.println("[Resolver] 未找到可用中文字体，中文队名可能显示为方框");
            }

            // ICPC_TOOLS_IP：绕过 NetworkUtil.getLocalAddress() 对 google.com:80 的
            // 无超时 connect 探测。该探测在受限网络下会让启动挂起约 2 分钟。
            // 取值：外部已设 > 本机首个非回环 IPv4。
            if (isBlankEnv("ICPC_TOOLS_IP")) {
                String localIp = detectLocalIpv4();
                if (localIp != null) {
                    pb.environment().put("ICPC_TOOLS_IP", localIp);
                    System.out.println("[Resolver] 设置 ICPC_TOOLS_IP=" + localIp
                            + "（避免 google.com 探测超时）");
                }
            }

            Set<Path> existingResolverLogs = snapshotResolverLogs(resolverDir);
            long resolverStartedAt = System.currentTimeMillis();
            Process proc = pb.start();
            process = proc;

            // 重置 ring buffer（stdout/stderr 已重定向到 DISCARD，保留结构以便从日志文件读取）
            clearBuffers();

            synchronized (lock) {
                status = ResolverStatus.builder()
                        .running(true)
                        .ready(false)
                        .pid(proc.pid())
                        .contestId(contestId)
                        .eventFeedPath(eventFeedPath)
                        .testMode(testMode)
                        .warnings(new ArrayList<>(warnings))
                        .error(null)
                        .build();
            }

            // 后台线程监控日志，检测窗口就绪
            startDaemon(() -> watchReady(resolverDir), "resolver-watch-ready");
            // 后台线程监控进程退出
            startDaemon(() -> monitor(proc, resolverDir), "resolver-monitor");

            System.out.println("[Resolver] 进程已启动，PID=" + proc.pid());

            if ("draft".equals(source)) {
                String loadError = detectResolverStartFailure(
                        resolverDir, proc, existingResolverLogs, resolverStartedAt - 500, 5000);
                if (loadError != null) {
                    System.out.println("[Resolver] draft event feed 加载失败，不晋升 last-good: " + loadError);
                    warnings.add(loadError);
                    synchronized (lock) {
                        status.setWarnings(new ArrayList<>(warnings));
                        status.setError(loadError);
                    }
                    terminateProcess(proc);
                    synchronized (lock) {
                        status.setRunning(false);
                    }
                    Map<String, Object> fail = resultMap("ok", false, "error", loadError);
                    fail.put("warnings", warnings);
                    return fail;
                }
                try {
                    scoreboardCacheService.promoteDraftToLastGood(contestId);
                    System.out.println("[Resolver] draft 已晋升为 last-good");
                } catch (ApiException e) {
                    warnings.add("draft 晋升 last-good 失败：" + e.getMessage());
                    synchronized (lock) {
                        status.setWarnings(new ArrayList<>(warnings));
                    }
                }
            }

            return resultMap("ok", true, "pid", proc.pid(), "test_mode", testMode,
                    "warnings", warnings, "event_feed_path", eventFeedPath);
        } catch (Exception e) {
            System.out.println("[Resolver] 启动子进程异常: " + e.getMessage());
            log.error("[Resolver] 启动子进程异常", e);
            synchronized (lock) {
                status.setRunning(false);
                status.setError(e.getMessage());
            }
            return errorResult(e.getMessage());
        }
    }

    // ==================== 核心：状态与停止 ====================

    /** 获取 Resolver 当前状态（扩展字段）— 对应 get_resolver_status */
    public Map<String, Object> getResolverStatus() {
        synchronized (lock) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("running", status.isRunning());
            m.put("ready", status.isReady());
            m.put("pid", status.getPid());
            m.put("contest_id", status.getContestId());
            m.put("event_feed_path", status.getEventFeedPath());
            m.put("test_mode", status.isTestMode());
            m.put("warnings", new ArrayList<>(status.getWarnings()));
            m.put("error", status.getError());
            m.put("stdout_tail", new ArrayList<>(stdoutBuffer));
            m.put("stderr_tail", new ArrayList<>(stderrBuffer));
            return m;
        }
    }

    /** 停止 Resolver 进程 — 对应 stop_resolver */
    public Map<String, Object> stopResolver() {
        Process proc;
        synchronized (lock) {
            if (!status.isRunning() || process == null) {
                return resultMap("ok", true, "message", "Resolver 未在运行");
            }
            proc = process;
        }

        try {
            proc.destroy();
            try {
                if (!proc.waitFor(5, TimeUnit.SECONDS)) {
                    proc.destroyForcibly();
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                proc.destroyForcibly();
            }

            synchronized (lock) {
                status.setRunning(false);
                status.setPid(null);
                status.setError(null);
            }
            return resultMap("ok", true);
        } catch (Exception e) {
            return errorResult(e.getMessage());
        }
    }

    // ==================== 后台线程 ====================

    /** 后台线程监控日志，检测窗口就绪 — 对应 _watch_ready（最多等 30 秒） */
    private void watchReady(Path resolverDir) {
        Instant deadline = Instant.now().plusSeconds(30);
        while (Instant.now().isBefore(deadline)) {
            synchronized (lock) {
                if (!status.isRunning() || status.isReady()) {
                    return;
                }
            }
            try {
                Path logDir = resolverDir.resolve("logs");
                if (Files.isDirectory(logDir)) {
                    List<Path> logs = listLogFiles(logDir, "resolver_*.log");
                    if (!logs.isEmpty()) {
                        String content = Files.readString(logs.get(0), StandardCharsets.UTF_8);
                        if (content.contains("Applying display config")) {
                            synchronized (lock) {
                                status.setReady(true);
                            }
                            System.out.println("[Resolver] 窗口已就绪");
                            return;
                        }
                    }
                }
            } catch (Exception ignored) {
                // 日志尚未生成等情况，忽略继续轮询
            }
            sleep(500);
        }
    }

    /** 后台线程监控进程退出 — 对应 _monitor */
    private void monitor(Process proc, Path resolverDir) {
        try {
            int exitCode = proc.waitFor();
            sleep(500);
            synchronized (lock) {
                status.setRunning(false);
                if (exitCode != 0) {
                    status.setError("Resolver 退出，代码 " + exitCode);
                    log.warn("[Resolver] 进程退出，returncode={}", exitCode);
                    // 尝试读取最新日志文件获取错误信息
                    try {
                        Path latest = latestResolverLog(resolverDir);
                        if (latest != null) {
                            List<String> lines = Files.readAllLines(latest, StandardCharsets.UTF_8);
                            List<String> errorLines = new ArrayList<>();
                            int from = Math.max(0, lines.size() - 20);
                            for (int i = from; i < lines.size(); i++) {
                                String l = lines.get(i);
                                if (l.contains(" E ") || l.contains("Error") || l.contains("Exception")) {
                                    errorLines.add(l);
                                }
                            }
                            if (!errorLines.isEmpty()) {
                                List<String> tail = errorLines.subList(
                                        Math.max(0, errorLines.size() - 10), errorLines.size());
                                extendTail(stderrBuffer, tail);
                                log.warn("[Resolver] 日志错误: {}",
                                        tail.subList(Math.max(0, tail.size() - 5), tail.size()));
                            }
                        }
                    } catch (Exception ignored) {
                        // 日志读取失败可忽略
                    }
                } else {
                    log.info("[Resolver] 进程正常退出");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ==================== 私有辅助 ====================

    /** 环境变量是否未设置或空白 */
    private static boolean isBlankEnv(String name) {
        String v = System.getenv(name);
        return v == null || v.isBlank();
    }

    /**
     * 探测本机首个非回环 IPv4 地址，供 ICPC_TOOLS_IP 使用。
     * 只查网卡枚举（不发任何网络请求），因此瞬时返回、不会引入任何延迟。
     * 找不到返回 null（此时 Resolver 会走它自己的 google.com 探测）。
     */
    private static String detectLocalIpv4() {
        try {
            Enumeration<java.net.NetworkInterface> nics = java.net.NetworkInterface.getNetworkInterfaces();
            if (nics == null) {
                return null;
            }
            while (nics.hasMoreElements()) {
                java.net.NetworkInterface nic = nics.nextElement();
                if (!nic.isUp() || nic.isLoopback()) {
                    continue;
                }
                Enumeration<java.net.InetAddress> addrs = nic.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    java.net.InetAddress addr = addrs.nextElement();
                    if (addr instanceof java.net.Inet4Address && !addr.isLoopbackAddress()
                            && !addr.isAnyLocalAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
            // 探测失败不阻断启动，Resolver 会自行尝试
        }
        return null;
    }

    /**
     * 解析 ICPC_FONT 的取值 — 供 UI/配置页展示"当前会用哪个字体渲染"。
     *
     * <p><b>取值优先级</b>：外部已设 {@code ICPC_FONT} → 本机可用的中文字体族名 → null。
     * 不再自动探测字体<b>文件</b>：ICPC_FONT 要的是字体族名（java 字体名），
     * 传文件路径不会生效，中文会渲染成方框（2026-10-04 实测）。
     */
    public String resolveFont() {
        String fromEnv = System.getenv("ICPC_FONT");
        if (fromEnv != null && !fromEnv.isBlank()) {
            return fromEnv;
        }
        for (String family : CJK_FONT_FAMILIES) {
            if (isFontFamilyAvailable(family)) {
                return family;
            }
        }
        return null;
    }

    /**
     * 探测字体族是否在本机可用。
     * 用 AWT GraphicsEnvironment 查询（不依赖 fontconfig 命令，容器内同样有效）；
     * headless 环境下该查询仍可工作，只是不涉及绘图。
     */
    private static boolean isFontFamilyAvailable(String family) {
        try {
            // 注意：返回的是 String[]，不是 List —— 不能用 .contains()
            for (String name : java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .getAvailableFontFamilyNames()) {
                if (family.equalsIgnoreCase(name)) {
                    return true;
                }
            }
            return false;
        } catch (Throwable t) {
            // headless 或 AWT 不可用时无法探测，交由上层"不设 ICPC_FONT"处理
            return false;
        }
    }

    /**
     * 本机常见中文字体族名候选（按优先级）。
     * 覆盖 Windows / Linux(Desktop) / macOS 三类部署。
     */
    private static final List<String> CJK_FONT_FAMILIES = List.of(
            "Microsoft YaHei",        // Windows 默认
            "Noto Sans CJK SC",       // Ubuntu/Debian 桌面版
            "Source Han Sans SC",     // Adobe / 部分发行版
            "WenQuanYi Micro Hei",    // 老 Linux
            "PingFang SC",            // macOS
            "SimHei",                 // Windows 备选
            "SimSun");                // Windows 备选

    /** 终止进程（destroy → 等 3 秒 → destroyForcibly）— 对应 Python terminate/kill 流程 */
    private static void terminateProcess(Process proc) {
        try {
            if (proc.isAlive()) {
                proc.destroy();
                try {
                    if (!proc.waitFor(3, TimeUnit.SECONDS)) {
                        proc.destroyForcibly();
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    proc.destroyForcibly();
                }
            }
        } catch (Exception ignored) {
            // 终止失败可忽略
        }
    }

    /** 启动守护线程 — 对应 threading.Thread(daemon=True).start() */
    private static void startDaemon(Runnable task, String name) {
        Thread t = new Thread(task, name);
        t.setDaemon(true);
        t.start();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- ring buffer 操作 ----

    private void clearBuffers() {
        synchronized (lock) {
            stdoutBuffer.clear();
            stderrBuffer.clear();
        }
    }

    private static void addTail(ArrayDeque<String> buffer, String line) {
        synchronized (buffer) {
            if (buffer.size() >= BUFFER_MAX) {
                buffer.pollFirst();
            }
            buffer.addLast(line);
        }
    }

    private void extendTail(ArrayDeque<String> buffer, List<String> lines) {
        synchronized (lock) {
            for (String l : lines) {
                if (buffer.size() >= BUFFER_MAX) {
                    buffer.pollFirst();
                }
                buffer.addLast(l);
            }
        }
    }

    // ---- 取值辅助 ----

    /** Python 真值语义（None/空串/0/空集合为假） */
    private static boolean truthy(Object o) {
        if (o == null) {
            return false;
        }
        if (o instanceof Boolean b) {
            return b;
        }
        if (o instanceof Number n) {
            return n.doubleValue() != 0;
        }
        if (o instanceof String s) {
            return !s.isBlank();
        }
        if (o instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        if (o instanceof java.util.Collection<?> c) {
            return !c.isEmpty();
        }
        return true;
    }

    /** 是否存在任一有效分组值 — 对应 Python any(team_group_map.values()) */
    private static boolean anyValue(Map<String, String> map) {
        for (String v : map.values()) {
            if (v != null && !v.isBlank()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /** 按插入顺序构建 Map（允许 null 值） */
    private static Map<String, Object> resultMap(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    /** 失败结果：{"ok": false, "error": "..."} */
    private static Map<String, Object> errorResult(String error) {
        return resultMap("ok", false, "error", error);
    }
}

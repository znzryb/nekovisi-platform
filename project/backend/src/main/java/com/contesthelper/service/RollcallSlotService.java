package com.contesthelper.service;

import com.contesthelper.config.AppProperties;
import com.contesthelper.exception.ApiException;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 滚榜快照槽位服务 —— 8 个全局共享的离线缓存槽位。
 *
 * <p>每个槽位对应磁盘目录 {@code data/rollcall-slots/slot-{1..8}/}：
 * <ul>
 *   <li>{@code snapshot.json} — 原子写入的 {@code SlotContent(meta, data)}，单文件保证元数据与数据一致</li>
 *   <li>{@code raw-feed.ndjson} — 可选的原始 event feed 缓存，支持完全离线修改分组/奖牌/封榜并重算</li>
 * </ul>
 *
 * <p>自动更新失败时仅调用 {@link #recordSyncFailure(int, String)} 更新状态字段，
 * 绝不覆盖已有离线快照、绝不关闭 {@code autoRefreshEnabled}。
 */
@Service
public class RollcallSlotService {

    /** 槽位总数（1..8） */
    public static final int SLOT_COUNT = 8;

    public static final int MIN_REFRESH_INTERVAL_SEC = 15;
    public static final int MAX_REFRESH_INTERVAL_SEC = 3600;
    public static final int DEFAULT_REFRESH_INTERVAL_SEC = 30;

    private static final String DATA_FILE = "data.json";
    private static final String META_FILE = "meta.json";
    private static final String SNAPSHOT_FILE = "snapshot.json";
    private static final String RAW_FEED_FILE = "raw-feed.ndjson";
    private static final DateTimeFormatter TS = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private final AppProperties props;
    private final ObjectMapper mapper;

    public RollcallSlotService(AppProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
    }

    /**
     * 槽位元数据（JSON 全局使用 snake_case）。
     * 旧版快照缺少扩展字段时 Jackson 自动回落为 null，完全向后兼容。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SlotMeta(
            int slot,
            boolean occupied,
            Long contestId,
            String contestName,
            String savedAt,
            int teamCount,
            int problemCount,
            int pendingCount,
            boolean freezeEnabled,
            String sourceType,
            Long ojConfigId,
            String ojConfigName,
            String ojContestId,
            Integer freezeMinutes,
            Integer pendingJudgements,
            Boolean autoRefreshEnabled,
            Integer autoRefreshIntervalSec,
            String lastSuccessAt,
            String lastAttemptAt,
            Boolean lastAttemptOk,
            String lastError,
            Long dataRevision,
            Boolean hasRawFeed,
            Map<String, Object> ojBinding
    ) {
        /** 兼容旧版 9 参数构造（测试与历史调用方） */
        public SlotMeta(int slot, boolean occupied, Long contestId, String contestName,
                        String savedAt, int teamCount, int problemCount,
                        int pendingCount, boolean freezeEnabled) {
            this(slot, occupied, contestId, contestName, savedAt, teamCount, problemCount,
                    pendingCount, freezeEnabled,
                    occupied ? "contest" : null,
                    null, null, null, null, 0,
                    false, DEFAULT_REFRESH_INTERVAL_SEC,
                    savedAt, null, null, null,
                    occupied ? 1L : 0L, false, null);
        }

        public static SlotMeta empty(int slot) {
            return new SlotMeta(slot, false, null, null, null, 0, 0, 0, false,
                    null, null, null, null, null, 0,
                    false, DEFAULT_REFRESH_INTERVAL_SEC,
                    null, null, null, null, 0L, false, null);
        }

        public boolean isAutoRefreshOn() {
            return occupied && Boolean.TRUE.equals(autoRefreshEnabled)
                    && ojConfigId != null && ojContestId != null && !ojContestId.isBlank();
        }

        public int effectiveIntervalSec() {
            int raw = autoRefreshIntervalSec == null ? DEFAULT_REFRESH_INTERVAL_SEC : autoRefreshIntervalSec;
            return Math.max(MIN_REFRESH_INTERVAL_SEC, Math.min(MAX_REFRESH_INTERVAL_SEC, raw));
        }

        public long effectiveRevision() {
            return dataRevision == null ? (occupied ? 1L : 0L) : dataRevision;
        }
    }

    /** 读一个槽位的完整数据（含 meta）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SlotContent(SlotMeta meta, Map<String, Object> data) {
    }

    public static String nowIso() {
        return OffsetDateTime.now(ZoneOffset.ofHours(8))
                .truncatedTo(ChronoUnit.SECONDS).format(TS);
    }

    private Path slotDir(int slot) {
        return props.dataDirPath().resolve("rollcall-slots").resolve("slot-" + slot);
    }

    private Path dataPath(int slot) {
        return slotDir(slot).resolve(DATA_FILE);
    }

    private Path snapshotPath(int slot) {
        return slotDir(slot).resolve(SNAPSHOT_FILE);
    }

    private Path metaPath(int slot) {
        return slotDir(slot).resolve(META_FILE);
    }

    private Path rawFeedPath(int slot) {
        return slotDir(slot).resolve(RAW_FEED_FILE);
    }

    public void validateSlot(int slot) {
        if (slot < 1 || slot > SLOT_COUNT) {
            throw ApiException.badRequest("槽位编号必须在 1.." + SLOT_COUNT + " 之间，收到 " + slot);
        }
    }

    public int clampIntervalSec(Integer intervalSec) {
        if (intervalSec == null) {
            return DEFAULT_REFRESH_INTERVAL_SEC;
        }
        return Math.max(MIN_REFRESH_INTERVAL_SEC, Math.min(MAX_REFRESH_INTERVAL_SEC, intervalSec));
    }

    // ==================== 读 ====================

    /** 列出全部 8 个槽位（含未占用的空槽）。 */
    public synchronized List<SlotMeta> listSlots() {
        List<SlotMeta> out = new ArrayList<>(SLOT_COUNT);
        for (int i = 1; i <= SLOT_COUNT; i++) {
            out.add(readMeta(i));
        }
        return out;
    }

    public synchronized SlotMeta readMeta(int slot) {
        validateSlot(slot);
        if (Files.exists(snapshotPath(slot))) {
            try {
                return readSlot(slot).meta();
            } catch (Exception e) {
                return SlotMeta.empty(slot);
            }
        }
        Path p = metaPath(slot);
        if (!Files.exists(p)) {
            return SlotMeta.empty(slot);
        }
        try {
            return mapper.readValue(Files.readString(p, StandardCharsets.UTF_8), SlotMeta.class);
        } catch (Exception e) {
            return SlotMeta.empty(slot);
        }
    }

    /** 读取原子快照，兼容旧版 data.json/meta.json 槽位。 */
    public synchronized SlotContent readSlot(int slot) {
        validateSlot(slot);
        Path snapshot = snapshotPath(slot);
        if (Files.exists(snapshot)) {
            try {
                SlotContent content = mapper.readValue(Files.readString(snapshot, StandardCharsets.UTF_8), SlotContent.class);
                if (content.meta() == null || !content.meta().occupied() || content.meta().slot() != slot || content.data() == null) {
                    throw new IOException("槽位元数据与内容不一致");
                }
                return content;
            } catch (IOException e) {
                throw new IllegalStateException("槽位 " + slot + " 损坏，请重新生成", e);
            }
        }
        Path dp = dataPath(slot);
        if (!Files.exists(dp)) {
            throw ApiException.notFound("槽位 " + slot + " 是空的");
        }
        try {
            Map<String, Object> data = mapper.readValue(
                    Files.readString(dp, StandardCharsets.UTF_8), new TypeReference<>() { });
            return new SlotContent(readMeta(slot), data);
        } catch (IOException e) {
            throw new RuntimeException("读取槽位 " + slot + " 失败: " + dp, e);
        }
    }

    /** 读取缓存的原始 event feed（用于离线重算分组/奖牌/封榜）。 */
    public synchronized Optional<String> readRawFeed(int slot) {
        validateSlot(slot);
        Path p = rawFeedPath(slot);
        if (!Files.exists(p)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readString(p, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    // ==================== 写 ====================

    /** 兼容既有本地比赛存入槽位调用。 */
    public synchronized SlotMeta writeSlot(int slot, Long contestId, String contestName,
                                         Map<String, Object> data, boolean overwrite,
                                         boolean freezeEnabled, int pendingCount) {
        validateSlot(slot);
        SlotMeta existing = readMeta(slot);
        if (existing.occupied() && !overwrite) {
            throw new ApiException(409, "槽位 " + slot + " 已被「" + existing.contestName()
                    + "」占用。如需覆盖请传 overwrite=true（会丢失原快照）。");
        }

        int[] counts = extractTeamProblemCounts(data);
        String now = nowIso();
        long nextRev = existing.effectiveRevision() + 1L;
        SlotMeta meta = new SlotMeta(
                slot, true, contestId, contestName, now,
                counts[0], counts[1], pendingCount, freezeEnabled,
                "contest", null, null, null, null, 0,
                false, DEFAULT_REFRESH_INTERVAL_SEC,
                now, now, true, null, nextRev, false, null);

        persistSlot(slot, meta, data, null, true);
        return meta;
    }

    /** 写入带完整元数据的槽位（供 OJ 直连拉取、离线重算、自动更新使用）。 */
    public synchronized SlotMeta writeRichSlot(int slot, SlotMeta meta, Map<String, Object> data,
                                             String rawFeedNdjson, boolean overwrite) {
        validateSlot(slot);
        SlotMeta existing = readMeta(slot);
        if (existing.occupied() && !overwrite) {
            throw new ApiException(409, "槽位 " + slot + " 已被「" + existing.contestName()
                    + "」占用。如需覆盖请传 overwrite=true（会丢失原快照）。");
        }
        int[] counts = extractTeamProblemCounts(data);
        boolean hasRaw = rawFeedNdjson != null && !rawFeedNdjson.isBlank();
        long nextRev = existing.effectiveRevision() + 1L;
        SlotMeta normalized = new SlotMeta(
                slot, true, meta.contestId(), meta.contestName(),
                meta.savedAt() != null ? meta.savedAt() : nowIso(),
                counts[0], counts[1], meta.pendingCount(), meta.freezeEnabled(),
                meta.sourceType() != null ? meta.sourceType() : "oj_direct",
                meta.ojConfigId(), meta.ojConfigName(), meta.ojContestId(),
                meta.freezeMinutes(),
                meta.pendingJudgements() == null ? 0 : meta.pendingJudgements(),
                Boolean.TRUE.equals(meta.autoRefreshEnabled()),
                clampIntervalSec(meta.autoRefreshIntervalSec()),
                meta.lastSuccessAt() != null ? meta.lastSuccessAt() : nowIso(),
                meta.lastAttemptAt() != null ? meta.lastAttemptAt() : nowIso(),
                meta.lastAttemptOk() == null ? Boolean.TRUE : meta.lastAttemptOk(),
                meta.lastError(),
                nextRev,
                hasRaw || Boolean.TRUE.equals(meta.hasRawFeed()),
                meta.ojBinding()
        );
        persistSlot(slot, normalized, data, rawFeedNdjson, false);
        return normalized;
    }

    /** 从本地上传的 .rboard.json 导入槽位。 */
    public synchronized SlotMeta importJsonSlot(int slot, String titleOverride,
                                                Map<String, Object> data, boolean overwrite) {
        validateSlot(slot);
        if (data == null || data.isEmpty()) {
            throw ApiException.badRequest("导入的 JSON 内容为空");
        }
        boolean isV1 = "rollboard/1".equals(String.valueOf(data.get("schema")));
        boolean isLegacy = data.get("contest") instanceof Map<?, ?> && data.get("teams") instanceof List<?>;
        if (!isV1 && !isLegacy) {
            throw ApiException.badRequest("不支持的滚榜 JSON 格式（需为 rollboard/1 或兼容 Resolver 快照）");
        }
        if (!(data.get("teams") instanceof List<?>)) {
            throw ApiException.badRequest("导入的滚榜 JSON 缺少 teams 列表");
        }

        String contestName = titleOverride != null && !titleOverride.isBlank() ? titleOverride.trim() : null;
        boolean freezeEnabled = false;
        Integer freezeMinutes = null;
        if (contestName == null && data.get("meta") instanceof Map<?, ?> m) {
            Object t = m.get("title");
            if (t != null && !String.valueOf(t).isBlank()) {
                contestName = String.valueOf(t).trim();
            }
            if (m.get("freezeEnabled") instanceof Boolean b) {
                freezeEnabled = b;
            } else if (m.get("freezeSec") instanceof Number n && n.longValue() > 0) {
                freezeEnabled = true;
            }
            if (m.get("freezeMinutes") instanceof Number n) {
                freezeMinutes = n.intValue();
            }
        }
        if (contestName == null && data.get("contest") instanceof Map<?, ?> c && c.get("name") != null) {
            contestName = String.valueOf(c.get("name")).trim();
        }
        if (contestName == null || contestName.isBlank()) {
            contestName = "离线导入快照";
        }
        int pendingCount = 0;
        if (data.get("submissions") instanceof List<?> l) {
            pendingCount = l.size();
            if (pendingCount > 0) freezeEnabled = true;
        } else if (data.get("pending") instanceof List<?> l) {
            pendingCount = l.size();
            if (pendingCount > 0) freezeEnabled = true;
        }

        String now = nowIso();
        SlotMeta meta = new SlotMeta(
                slot, true, null, contestName, now,
                0, 0, pendingCount, freezeEnabled,
                "json_import", null, null, null, freezeMinutes, 0,
                false, DEFAULT_REFRESH_INTERVAL_SEC,
                now, now, true, null, 0L, false, null);
        // 清掉旧 raw-feed，防止残留旧比赛原始 feed
        SlotMeta saved = writeRichSlot(slot, meta, data, null, overwrite);
        try {
            Files.deleteIfExists(rawFeedPath(slot));
        } catch (IOException ignored) {
        }
        return saved;
    }

    /** 仅更新自动更新开关与轮询周期，不动快照数据和修订号。 */
    public synchronized SlotMeta updateAutoRefresh(int slot, boolean enabled, Integer intervalSec) {
        validateSlot(slot);
        SlotContent content = readSlot(slot);
        SlotMeta cur = content.meta();
        if (enabled && (cur.ojConfigId() == null || cur.ojContestId() == null || cur.ojContestId().isBlank())) {
            throw ApiException.badRequest("该槽位未绑定 DOMjudge 比赛，无法开启自动更新");
        }
        SlotMeta updated = new SlotMeta(
                cur.slot(), cur.occupied(), cur.contestId(), cur.contestName(), cur.savedAt(),
                cur.teamCount(), cur.problemCount(), cur.pendingCount(), cur.freezeEnabled(),
                cur.sourceType(), cur.ojConfigId(), cur.ojConfigName(), cur.ojContestId(),
                cur.freezeMinutes(), cur.pendingJudgements(),
                enabled,
                intervalSec != null ? clampIntervalSec(intervalSec) : cur.effectiveIntervalSec(),
                cur.lastSuccessAt(), cur.lastAttemptAt(), cur.lastAttemptOk(), cur.lastError(),
                cur.effectiveRevision(), cur.hasRawFeed(), cur.ojBinding());
        persistSlot(slot, updated, content.data(), null, false);
        return updated;
    }

    /**
     * 静默记录一次自动更新失败：
     * - 绝不覆盖已有 data
     * - 绝不关闭 autoRefreshEnabled
     * - 绝不修改 lastSuccessAt 和 dataRevision
     */
    public synchronized SlotMeta recordSyncFailure(int slot, String errorMessage) {
        validateSlot(slot);
        if (!Files.exists(snapshotPath(slot))) {
            return SlotMeta.empty(slot);
        }
        SlotContent content = readSlot(slot);
        SlotMeta cur = content.meta();
        String msg = errorMessage == null ? "拉取失败" : errorMessage.strip();
        if (msg.length() > 300) {
            msg = msg.substring(0, 300) + "...";
        }
        SlotMeta updated = new SlotMeta(
                cur.slot(), cur.occupied(), cur.contestId(), cur.contestName(), cur.savedAt(),
                cur.teamCount(), cur.problemCount(), cur.pendingCount(), cur.freezeEnabled(),
                cur.sourceType(), cur.ojConfigId(), cur.ojConfigName(), cur.ojContestId(),
                cur.freezeMinutes(), cur.pendingJudgements(),
                cur.autoRefreshEnabled(), cur.effectiveIntervalSec(),
                cur.lastSuccessAt(), nowIso(), Boolean.FALSE, msg,
                cur.effectiveRevision(), cur.hasRawFeed(), cur.ojBinding());
        persistSlot(slot, updated, content.data(), null, false);
        return updated;
    }

    /** 清空一个槽位。 */
    public synchronized void clearSlot(int slot) {
        validateSlot(slot);
        Path dir = slotDir(slot);
        try {
            if (Files.isDirectory(dir)) {
                try (var s = Files.list(dir)) {
                    s.forEach(f -> {
                        try {
                            Files.deleteIfExists(f);
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    });
                }
            }
        } catch (IOException e) {
            throw new RuntimeException("清空槽位 " + slot + " 失败", e);
        }
    }

    // ==================== 内部工具 ====================

    private int[] extractTeamProblemCounts(Map<String, Object> data) {
        int teamCount = 0;
        int problemCount = 0;
        if (data != null) {
            if (data.get("teams") instanceof List<?> l) {
                teamCount = l.size();
            }
            if (data.get("problems") instanceof List<?> l) {
                problemCount = l.size();
            }
        }
        return new int[]{teamCount, problemCount};
    }

    private void persistSlot(int slot, SlotMeta meta, Map<String, Object> data,
                             String rawFeedNdjson, boolean removeOldRawFeed) {
        Path dir = slotDir(slot);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new RuntimeException("创建槽位目录失败: " + dir, e);
        }
        try {
            if (rawFeedNdjson != null && !rawFeedNdjson.isBlank()) {
                atomicWrite(rawFeedPath(slot), rawFeedNdjson);
            } else if (removeOldRawFeed) {
                try {
                    Files.deleteIfExists(rawFeedPath(slot));
                } catch (IOException ignored) {
                }
            }
            // 单文件原子写入：保证崩溃不会产生新数据配旧元数据
            String snapshotJson = mapper.writeValueAsString(new SlotContent(meta, data));
            atomicWrite(snapshotPath(slot), snapshotJson);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new RuntimeException("序列化槽位数据失败", e);
        }
    }

    private void atomicWrite(Path target, String content) {
        Path tmp;
        try {
            tmp = Files.createTempFile(target.getParent(), "slot-", ".tmp");
        } catch (IOException e) {
            throw new IllegalStateException("无法创建槽位临时文件", e);
        }
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new RuntimeException("写入失败: " + target, e);
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
        }
    }
}

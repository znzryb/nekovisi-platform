package com.contesthelper.model;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Entity
@Table(name = "live_tracker_sessions")
public class LiveTrackerSession {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "title", length = 200, nullable = false)
    private String title;

    /** contest | oj_direct | rollcall_slot */
    @Column(name = "source_type", length = 30, nullable = false)
    private String sourceType;

    @Column(name = "contest_id")
    private Long contestId;

    @Column(name = "oj_config_id")
    private Long ojConfigId;

    @Column(name = "oj_contest_id", length = 100)
    private String ojContestId;

    @Column(name = "rollcall_slot")
    private Integer rollcallSlot;

    /** live | replay */
    @Column(name = "mode", length = 20, nullable = false)
    @Builder.Default
    private String mode = "live";

    @Column(name = "auto_refresh_enabled", nullable = false)
    @Builder.Default
    private Boolean autoRefreshEnabled = false;

    @Column(name = "auto_refresh_interval_sec", nullable = false)
    @Builder.Default
    private Integer autoRefreshIntervalSec = 10;

    /** all | new_only */
    @Column(name = "catchup_mode", length = 20, nullable = false)
    @Builder.Default
    private String catchupMode = "all";

    @Column(name = "baseline_time_sec")
    private Integer baselineTimeSec;

    @Column(name = "rules_config", nullable = false)
    @JdbcTypeCode(SqlTypes.JSON)
    @Builder.Default
    private List<Map<String, Object>> rulesConfig = new ArrayList<>();

    @Column(name = "bot_config", nullable = false)
    @JdbcTypeCode(SqlTypes.JSON)
    @Builder.Default
    private Map<String, Object> botConfig = new LinkedHashMap<>();

    @Column(name = "last_sync_at")
    private LocalDateTime lastSyncAt;

    @Column(name = "last_attempt_at")
    private LocalDateTime lastAttemptAt;

    @Column(name = "last_attempt_ok")
    private Boolean lastAttemptOk;

    @Column(name = "last_error", length = 1000)
    private String lastError;

    @Column(name = "data_revision", nullable = false)
    @Builder.Default
    private Long dataRevision = 0L;

    @Column(name = "contest_duration_sec", nullable = false)
    @Builder.Default
    private Integer contestDurationSec = 14400;

    @Column(name = "penalty_time", nullable = false)
    @Builder.Default
    private Integer penaltyTime = 20;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}

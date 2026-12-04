package com.contesthelper.model;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Entity
@Table(name = "live_tracker_tasks", uniqueConstraints = {
        @UniqueConstraint(name = "uq_live_tracker_tasks_session_dedupe", columnNames = {"session_id", "dedupe_key"}),
        @UniqueConstraint(name = "uq_live_tracker_tasks_session_seq", columnNames = {"session_id", "seq_no"})
})
public class LiveTrackerTask {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false)
    private Long sessionId;

    @Column(name = "seq_no", nullable = false)
    private Integer seqNo;

    @Column(name = "dedupe_key", length = 255, nullable = false)
    private String dedupeKey;

    @Column(name = "rule_id", length = 80, nullable = false)
    private String ruleId;

    /** first_blood | milestone | problem_balloon */
    @Column(name = "rule_type", length = 30, nullable = false)
    private String ruleType;

    @Column(name = "title", length = 200, nullable = false)
    private String title;

    @Column(name = "item_label", length = 120, nullable = false)
    private String itemLabel;

    @Column(name = "problem_id", length = 100)
    private String problemId;

    @Column(name = "problem_label", length = 32)
    private String problemLabel;

    @Column(name = "problem_color", length = 32)
    private String problemColor;

    @Column(name = "milestone_count")
    private Integer milestoneCount;

    @Column(name = "team_id", length = 100, nullable = false)
    private String teamId;

    @Column(name = "team_name", length = 200, nullable = false)
    private String teamName;

    @Column(name = "team_org", length = 200)
    private String teamOrg;

    @Column(name = "team_group", length = 120)
    private String teamGroup;

    @Column(name = "team_starred", nullable = false)
    @Builder.Default
    private Boolean teamStarred = false;

    @Column(name = "room_id")
    private Long roomId;

    @Column(name = "room_name", length = 120)
    private String roomName;

    @Column(name = "seat_id")
    private Long seatId;

    @Column(name = "seat_no")
    private Integer seatNo;

    @Column(name = "seat_x")
    private Integer seatX;

    @Column(name = "seat_y")
    private Integer seatY;

    @Column(name = "location_text", length = 200)
    private String locationText;

    @Column(name = "submission_id", length = 100)
    private String submissionId;

    @Column(name = "trigger_time_sec", nullable = false)
    @Builder.Default
    private Integer triggerTimeSec = 0;

    /** pending | claimed | delivered | cancelled */
    @Column(name = "status", length = 20, nullable = false)
    @Builder.Default
    private String status = "pending";

    @Column(name = "claimed_by", length = 120)
    private String claimedBy;

    @Column(name = "claimed_by_qq", length = 64)
    private String claimedByQq;

    @Column(name = "claimed_at")
    private LocalDateTime claimedAt;

    @Column(name = "delivered_by", length = 120)
    private String deliveredBy;

    @Column(name = "delivered_at")
    private LocalDateTime deliveredAt;

    @Column(name = "rejudge_anomaly", nullable = false)
    @Builder.Default
    private Boolean rejudgeAnomaly = false;

    @Column(name = "anomaly_reason", length = 500)
    private String anomalyReason;

    @Column(name = "cancel_reason", length = 500)
    private String cancelReason;

    @Column(name = "notified", nullable = false)
    @Builder.Default
    private Boolean notified = false;

    @Column(name = "notified_at")
    private LocalDateTime notifiedAt;

    @Column(name = "bot_message_id", length = 100)
    private String botMessageId;

    @Column(name = "bot_group_id", length = 64)
    private String botGroupId;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}

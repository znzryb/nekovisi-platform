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
@Table(name = "live_tracker_push_logs")
public class LiveTrackerPushLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false)
    private Long sessionId;

    @Column(name = "task_id")
    private Long taskId;

    @Column(name = "task_seq_no")
    private Integer taskSeqNo;

    /** onebot | webhook | simulated */
    @Column(name = "channel", length = 30, nullable = false)
    private String channel;

    /** new_task | rejudge_cancel | reply_ack | test */
    @Column(name = "event_type", length = 30, nullable = false)
    private String eventType;

    @Column(name = "target", length = 200)
    private String target;

    @Column(name = "message", columnDefinition = "TEXT", nullable = false)
    private String message;

    /** sent | simulated | failed */
    @Column(name = "status", length = 20, nullable = false)
    private String status;

    @Column(name = "error_message", length = 1000)
    private String errorMessage;

    @Column(name = "remote_message_id", length = 100)
    private String remoteMessageId;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}

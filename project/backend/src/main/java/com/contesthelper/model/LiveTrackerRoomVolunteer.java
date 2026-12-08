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
@Table(name = "live_tracker_room_volunteers", uniqueConstraints = {
        @UniqueConstraint(name = "uq_live_tracker_room_vol", columnNames = {"session_id", "room_key", "volunteer_qq"})
})
public class LiveTrackerRoomVolunteer {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false)
    private Long sessionId;

    @Column(name = "room_key", length = 120, nullable = false)
    private String roomKey;

    @Column(name = "volunteer_qq", length = 64, nullable = false)
    private String volunteerQq;

    @Column(name = "volunteer_name", length = 120, nullable = false)
    private String volunteerName;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}

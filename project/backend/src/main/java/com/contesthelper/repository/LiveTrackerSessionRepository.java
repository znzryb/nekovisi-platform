package com.contesthelper.repository;

import com.contesthelper.model.LiveTrackerSession;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface LiveTrackerSessionRepository extends JpaRepository<LiveTrackerSession, Long> {
    List<LiveTrackerSession> findAllByOrderByUpdatedAtDesc();
    List<LiveTrackerSession> findByMode(String mode);
    List<LiveTrackerSession> findByModeAndAutoRefreshEnabledTrue(String mode);
    Optional<LiveTrackerSession> findFirstByContestIdOrderByUpdatedAtDesc(Long contestId);
}

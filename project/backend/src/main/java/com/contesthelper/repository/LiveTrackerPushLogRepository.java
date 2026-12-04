package com.contesthelper.repository;

import com.contesthelper.model.LiveTrackerPushLog;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface LiveTrackerPushLogRepository extends JpaRepository<LiveTrackerPushLog, Long> {
    List<LiveTrackerPushLog> findTop200BySessionIdOrderByCreatedAtDescIdDesc(Long sessionId);
    void deleteBySessionId(Long sessionId);
}

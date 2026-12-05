package com.contesthelper.repository;

import com.contesthelper.model.LiveTrackerTask;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface LiveTrackerTaskRepository extends JpaRepository<LiveTrackerTask, Long> {
    List<LiveTrackerTask> findBySessionIdOrderBySeqNoDesc(Long sessionId);
    List<LiveTrackerTask> findBySessionIdOrderBySeqNoAsc(Long sessionId);
    Optional<LiveTrackerTask> findBySessionIdAndSeqNo(Long sessionId, Integer seqNo);
    Optional<LiveTrackerTask> findBySessionIdAndDedupeKey(Long sessionId, String dedupeKey);
    Optional<LiveTrackerTask> findFirstByBotMessageIdOrderByIdDesc(String botMessageId);
    List<LiveTrackerTask> findBySessionIdAndBotMessageId(Long sessionId, String botMessageId);
    List<LiveTrackerTask> findBySessionIdAndStatusOrderBySeqNoAsc(Long sessionId, String status);
    void deleteBySessionId(Long sessionId);

    @Query("SELECT COALESCE(MAX(t.seqNo), 0) FROM LiveTrackerTask t WHERE t.sessionId = :sessionId")
    int findMaxSeqNoBySessionId(@Param("sessionId") Long sessionId);
}

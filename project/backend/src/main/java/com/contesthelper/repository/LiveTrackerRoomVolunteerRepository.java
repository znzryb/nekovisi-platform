package com.contesthelper.repository;

import com.contesthelper.model.LiveTrackerRoomVolunteer;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

public interface LiveTrackerRoomVolunteerRepository extends JpaRepository<LiveTrackerRoomVolunteer, Long> {
    List<LiveTrackerRoomVolunteer> findBySessionIdOrderByRoomKeyAscUpdatedAtAsc(Long sessionId);

    List<LiveTrackerRoomVolunteer> findBySessionIdAndVolunteerQq(Long sessionId, String volunteerQq);

    Optional<LiveTrackerRoomVolunteer> findBySessionIdAndRoomKeyAndVolunteerQq(Long sessionId, String roomKey, String volunteerQq);

    @Transactional
    void deleteBySessionId(Long sessionId);

    @Transactional
    void deleteBySessionIdAndVolunteerQq(Long sessionId, String volunteerQq);

    @Transactional
    void deleteBySessionIdAndVolunteerQqAndRoomKey(Long sessionId, String volunteerQq, String roomKey);
}

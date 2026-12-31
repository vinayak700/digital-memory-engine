package com.memory.context.engine.domain.reminder.repository;

import com.memory.context.engine.domain.reminder.entity.Reminder;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface ReminderRepository extends JpaRepository<Reminder, Long> {
    List<Reminder> findByUserIdAndStatusOrderByDueAtAsc(String userId, String status);

    List<Reminder> findByUserIdOrderByDueAtAsc(String userId);

    @Modifying
    @Query("UPDATE Reminder r SET r.status = 'DONE', r.completedAt = :completedAt WHERE r.id = :id AND r.userId = :userId AND r.status = 'PENDING'")
    int markDoneIfPending(@Param("id") Long id, @Param("userId") String userId, @Param("completedAt") java.time.Instant completedAt);

    @Modifying
    @Query("DELETE FROM Reminder r WHERE r.userId = :userId")
    void deleteByUserId(@Param("userId") String userId);
}

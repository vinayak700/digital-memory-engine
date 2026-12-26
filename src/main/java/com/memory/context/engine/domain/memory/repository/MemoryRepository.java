package com.memory.context.engine.domain.memory.repository;

import com.memory.context.engine.domain.memory.entity.Memory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.List;

public interface MemoryRepository extends JpaRepository<Memory, Long> {

    Page<Memory> findByUserIdAndArchivedFalse(
            String userId,
            Pageable pageable);

    Page<Memory> findByUserIdAndSegmentIdAndArchivedFalse(
            String userId,
            Long segmentId,
            Pageable pageable);

    List<Memory> findByUserIdAndArchivedFalseAndIdGreaterThanOrderByIdAsc(
            String userId,
            Long lastId,
            Pageable pageable);

    List<Memory> findByUserIdAndSegmentIdAndArchivedFalseAndIdGreaterThanOrderByIdAsc(
            String userId,
            Long segmentId,
            Long lastId,
            Pageable pageable);

    List<Memory> findByUserIdAndArchivedFalseOrderByImportanceScoreDescCreatedAtDesc(
            String userId,
            Pageable pageable);

    List<Memory> findByUserIdAndSegmentIdAndArchivedFalseOrderByImportanceScoreDescCreatedAtDesc(
            String userId,
            Long segmentId,
            Pageable pageable);

    long countByUserIdAndArchivedFalse(String userId);

    long countByUserIdAndSegmentIdAndArchivedFalse(String userId, Long segmentId);

    @Query("SELECT DISTINCT m.userId FROM Memory m WHERE m.archived = false")
    List<String> findDistinctActiveUserIds();

    List<Memory> findByUserIdAndArchivedFalseOrderByActivationScoreDescCreatedAtDesc(
            String userId,
            Pageable pageable);

    List<Memory> findByUserIdAndArchivedFalseOrderBySurpriseScoreDescCreatedAtDesc(
            String userId,
            Pageable pageable);

    List<Memory> findByUserIdAndArchivedFalseOrderByCreatedAtDesc(
            String userId,
            Pageable pageable);

    List<Memory> findAllByUserId(String userId);

    @Modifying
    @Query("UPDATE Memory m SET m.segmentId = NULL WHERE m.userId = :userId AND m.segmentId = :segmentId")
    void clearSegmentAssignment(@Param("userId") String userId, @Param("segmentId") Long segmentId);

    @Modifying
    @Query("DELETE FROM Memory m WHERE m.userId = :userId")
    void deleteByUserId(@Param("userId") String userId);
}

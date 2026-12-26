package com.memory.context.engine.domain.brain.repository;

import com.memory.context.engine.domain.brain.entity.MemorySegment;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;

import java.util.List;
import java.util.Optional;

public interface MemorySegmentRepository extends JpaRepository<MemorySegment, Long> {
    List<MemorySegment> findByUserIdOrderByIsDefaultDescCreatedAtAsc(String userId);

    Optional<MemorySegment> findByIdAndUserId(Long id, String userId);

    Optional<MemorySegment> findByUserIdAndSlug(String userId, String slug);

    @Modifying
    void deleteByUserId(String userId);
}

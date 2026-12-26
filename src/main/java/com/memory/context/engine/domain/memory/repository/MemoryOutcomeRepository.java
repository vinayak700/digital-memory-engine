package com.memory.context.engine.domain.memory.repository;

import com.memory.context.engine.domain.memory.entity.MemoryOutcome;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

public interface MemoryOutcomeRepository extends JpaRepository<MemoryOutcome, Long> {
    List<MemoryOutcome> findByMemoryId(Long memoryId);

    @Query("SELECT o FROM MemoryOutcome o JOIN FETCH o.memory WHERE o.memory.id IN :memoryIds")
    List<MemoryOutcome> findByMemoryIdIn(@Param("memoryIds") Collection<Long> memoryIds);
}

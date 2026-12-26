package com.memory.context.engine.domain.brain.repository;

import com.memory.context.engine.domain.brain.entity.BrainConsolidationState;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;

import java.util.Optional;

public interface BrainConsolidationStateRepository extends JpaRepository<BrainConsolidationState, Long> {
    Optional<BrainConsolidationState> findByUserIdAndScopeKey(String userId, String scopeKey);

    @Modifying
    void deleteByUserId(String userId);
}

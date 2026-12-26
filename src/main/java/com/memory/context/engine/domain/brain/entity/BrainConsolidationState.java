package com.memory.context.engine.domain.brain.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

@Entity
@Table(name = "brain_consolidation_state")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class BrainConsolidationState {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private String userId;

    @Column(name = "scope_key", nullable = false, length = 64)
    @Builder.Default
    private String scopeKey = "GLOBAL";

    @Column(name = "last_source_memory_id", nullable = false)
    @Builder.Default
    private long lastSourceMemoryId = 0L;

    @Column(name = "last_consolidated_at")
    private Instant lastConsolidatedAt;

    @Column(name = "total_consolidations", nullable = false)
    @Builder.Default
    private int totalConsolidations = 0;

    @Column(name = "last_delta_ops", nullable = false)
    @Builder.Default
    private int lastDeltaOps = 0;

    @Column(nullable = false, length = 24)
    @Builder.Default
    private String status = "IDLE";

    @Column(name = "last_error", columnDefinition = "TEXT")
    private String lastError;
}

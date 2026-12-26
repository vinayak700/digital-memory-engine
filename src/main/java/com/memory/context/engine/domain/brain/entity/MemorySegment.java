package com.memory.context.engine.domain.brain.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

@Entity
@Table(name = "memory_segments")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MemorySegment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private String userId;

    @Column(nullable = false, length = 80)
    private String name;

    @Column(nullable = false, length = 80)
    private String slug;

    @Column(nullable = false, length = 32)
    @Builder.Default
    private String icon = "layers";

    @Column(nullable = false, length = 24)
    @Builder.Default
    private String color = "#6366f1";

    @Column(name = "outcome_lens", nullable = false, length = 160)
    @Builder.Default
    private String outcomeLens = "Usefulness & real-world impact";

    @Column(name = "decay_days", nullable = false)
    @Builder.Default
    private int decayDays = 90;

    @Column(name = "privacy_level", nullable = false, length = 24)
    @Builder.Default
    private String privacyLevel = "PRIVATE"; // PRIVATE | INTERNAL | PUBLISHABLE

    @Column(name = "is_default", nullable = false)
    @Builder.Default
    private boolean isDefault = false;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @PrePersist
    protected void onCreate() {
        Instant now = Instant.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = Instant.now();
    }
}

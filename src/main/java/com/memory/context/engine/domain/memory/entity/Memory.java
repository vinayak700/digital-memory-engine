package com.memory.context.engine.domain.memory.entity;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.Map;
import java.util.Set;

@Entity
@Table(name = "memories", indexes = {
        @Index(name = "idx_memory_user", columnList = "user_id"),
        @Index(name = "idx_memory_created", columnList = "created_at")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@EqualsAndHashCode(onlyExplicitlyIncluded = true)
@ToString(exclude = "topics")
public class Memory {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @EqualsAndHashCode.Include
    private Long id;

    @Column(name = "user_id", nullable = false)
    private String userId;

    @Column(nullable = false)
    private String title;

    @Column(columnDefinition = "TEXT", nullable = false)
    private String content;

    @Column(name = "context_json", columnDefinition = "jsonb")
    @JdbcTypeCode(SqlTypes.JSON)
    private Map<String, Object> context;

    @Column(nullable = false)
    private int importanceScore;

    @ManyToMany(fetch = FetchType.LAZY)
    @JoinTable(name = "memory_topics", joinColumns = @JoinColumn(name = "memory_id"), inverseJoinColumns = @JoinColumn(name = "topic_id"))
    @Builder.Default
    private Set<com.memory.context.engine.domain.topic.entity.Topic> topics = new java.util.HashSet<>();

    @Column(nullable = false)
    @Builder.Default
    private boolean archived = false;

    @Column(name = "segment_id")
    private Long segmentId;

    @Column(name = "valid_from")
    private Instant validFrom;

    @Column(name = "valid_until")
    private Instant validUntil;

    @Column(name = "recall_count", nullable = false)
    @Builder.Default
    private int recallCount = 0;

    @Column(name = "last_recalled_at")
    private Instant lastRecalledAt;

    @Column(name = "stability_days", nullable = false)
    @Builder.Default
    private double stabilityDays = 7.0;

    @Column(name = "difficulty", nullable = false)
    @Builder.Default
    private double difficulty = 0.5;

    @Column(name = "surprise_score", nullable = false)
    @Builder.Default
    private double surpriseScore = 0.5;

    @Column(name = "activation_score", nullable = false)
    @Builder.Default
    private double activationScore = 0.5;

    @Column(name = "salience_type", nullable = false, length = 20)
    @Builder.Default
    private String salienceType = "ROUTINE";

    @Column(name = "salience_weight", nullable = false)
    @Builder.Default
    private double salienceWeight = 1.0;

    @Column(name = "search_tokens", columnDefinition = "text[]")
    @JdbcTypeCode(SqlTypes.ARRAY)
    private String[] searchTokens;

    @Column(name = "adaptive_weight", nullable = false)
    @Builder.Default
    private double adaptiveWeight = 1.0;

    @Column(name = "created_at", updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at")
    private Instant updatedAt;

    @Version
    @Column(nullable = false)
    @Builder.Default
    private Long version = 0L;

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

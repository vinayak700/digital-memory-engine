package com.memory.context.engine.domain.brain.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

@Entity
@Table(name = "personal_brain_models")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PersonalBrainModel {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private String userId;

    @Column(name = "segment_id")
    private Long segmentId;

    @Column(name = "scope_key", nullable = false, length = 64)
    @Builder.Default
    private String scopeKey = "GLOBAL";

    @Column(nullable = false)
    private int version;

    @Column(name = "ciphertext", nullable = false, columnDefinition = "BYTEA")
    private byte[] ciphertext;

    @Column(name = "iv", nullable = false, columnDefinition = "BYTEA")
    private byte[] iv;

    @Column(name = "hkdf_salt", nullable = false, columnDefinition = "BYTEA")
    private byte[] hkdfSalt;

    @Column(name = "key_version", nullable = false)
    @Builder.Default
    private int keyVersion = 1;

    @Column(name = "is_current", nullable = false)
    @Builder.Default
    private boolean current = true;

    @Column(name = "delta_summary", columnDefinition = "TEXT")
    private String deltaSummary;

    @Column(name = "source_memory_count", nullable = false)
    @Builder.Default
    private int sourceMemoryCount = 0;

    @Column(name = "last_source_memory_id")
    private Long lastSourceMemoryId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @PrePersist
    protected void onCreate() {
        if (this.createdAt == null) {
            this.createdAt = Instant.now();
        }
    }
}

package com.memory.context.engine.domain.brain.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

@Entity
@Table(name = "user_encryption_keys")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserEncryptionKey {

    @Id
    @Column(name = "user_id", nullable = false)
    private String userId;

    @Column(name = "wrapped_dek", nullable = false, columnDefinition = "BYTEA")
    private byte[] wrappedDek;

    @Column(name = "wrap_iv", nullable = false, columnDefinition = "BYTEA")
    private byte[] wrapIv;

    @Column(name = "key_version", nullable = false)
    @Builder.Default
    private int keyVersion = 1;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @PrePersist
    protected void onCreate() {
        if (this.createdAt == null) {
            this.createdAt = Instant.now();
        }
    }
}

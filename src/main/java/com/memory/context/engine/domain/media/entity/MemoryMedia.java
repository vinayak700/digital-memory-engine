package com.memory.context.engine.domain.media.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

@Entity
@Table(name = "memory_media")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MemoryMedia {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "memory_id", nullable = false)
    private Long memoryId;

    @Column(name = "user_id", nullable = false)
    private String userId;

    @Column(name = "file_name", nullable = false, length = 255)
    private String fileName;

    @Column(name = "mime_type", nullable = false, length = 150)
    private String mimeType;

    @Column(name = "media_type", nullable = false, length = 24)
    private String mediaType; // image | audio | video | text | file

    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;

    @Column(name = "duration_sec")
    private Integer durationSec;

    @Column(name = "width")
    private Integer width;

    @Column(name = "height")
    private Integer height;

    @Basic(fetch = FetchType.LAZY)
    @Column(name = "data", columnDefinition = "BYTEA")
    private byte[] data;

    @Column(name = "storage_provider", nullable = false, length = 16)
    @Builder.Default
    private String storageProvider = "POSTGRES";

    @Column(name = "object_key", length = 512)
    private String objectKey;

    @Column(name = "etag", length = 128)
    private String etag;

    @Column(name = "ai_extracted_text", columnDefinition = "TEXT")
    private String aiExtractedText;

    @Column(name = "ai_summary", columnDefinition = "TEXT")
    private String aiSummary;

    @Column(name = "processing_status", nullable = false, length = 24)
    @Builder.Default
    private String processingStatus = "READY";

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @PrePersist
    protected void onCreate() {
        if (this.createdAt == null) {
            this.createdAt = Instant.now();
        }
    }
}

package com.memory.context.engine.domain.media.repository;

import com.memory.context.engine.domain.media.entity.MemoryMedia;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface MemoryMediaRepository extends JpaRepository<MemoryMedia, Long> {

    interface MediaMetadataView {
        Long getId();
        Long getMemoryId();
        String getFileName();
        String getMimeType();
        String getMediaType();
        long getSizeBytes();
        Integer getDurationSec();
        Integer getWidth();
        Integer getHeight();
        String getAiExtractedText();
        String getAiSummary();
        String getProcessingStatus();
        String getStorageProvider();
        java.time.Instant getCreatedAt();
    }

    @Query("SELECT m.id AS id, m.memoryId AS memoryId, m.fileName AS fileName, m.mimeType AS mimeType, " +
            "m.mediaType AS mediaType, m.sizeBytes AS sizeBytes, m.durationSec AS durationSec, " +
            "m.width AS width, m.height AS height, m.aiExtractedText AS aiExtractedText, " +
            "m.aiSummary AS aiSummary, m.processingStatus AS processingStatus, " +
            "m.storageProvider AS storageProvider, m.createdAt AS createdAt " +
            "FROM MemoryMedia m WHERE m.memoryId = :memoryId AND m.userId = :userId ORDER BY m.createdAt ASC")
    List<MediaMetadataView> findMetadataByMemoryIdAndUserId(
            @Param("memoryId") Long memoryId,
            @Param("userId") String userId);

    @Query("SELECT m.objectKey FROM MemoryMedia m WHERE m.userId = :userId AND m.objectKey IS NOT NULL")
    List<String> findR2ObjectKeysByUserId(@Param("userId") String userId);

    @Modifying
    void deleteByUserId(String userId);
}

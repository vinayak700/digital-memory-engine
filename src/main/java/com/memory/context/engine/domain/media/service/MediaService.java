package com.memory.context.engine.domain.media.service;

import com.memory.context.engine.domain.common.exception.ResourceNotFoundException;
import com.memory.context.engine.domain.intelligence.GeminiService;
import com.memory.context.engine.domain.media.entity.MemoryMedia;
import com.memory.context.engine.domain.media.repository.MemoryMediaRepository;
import com.memory.context.engine.domain.media.storage.MediaObjectStorageService;
import com.memory.context.engine.domain.memory.entity.Memory;
import com.memory.context.engine.domain.memory.repository.MemoryRepository;
import com.memory.context.engine.domain.search.service.EmbeddingService;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class MediaService {

    private static final long MAX_BYTES = 12L * 1024 * 1024; // 12MB per file
    private static final int MAX_BATCH_FILES = 10;

    private final MemoryMediaRepository mediaRepository;
    private final MemoryRepository memoryRepository;
    private final GeminiService geminiService;
    private final EmbeddingService embeddingService;
    private final MediaObjectStorageService objectStorage;
    private final com.memory.context.engine.domain.media.storage.ChunkedMediaCipher mediaCipher;
    private final com.memory.context.engine.domain.brain.crypto.FieldEncryptionService fieldCrypto;
    private final JdbcTemplate jdbcTemplate;
    private final com.memory.context.engine.infrastructure.cache.UserCacheEvictor userCacheEvictor;
    private final org.springframework.transaction.support.TransactionTemplate transactionTemplate;

    private final com.github.benmanes.caffeine.cache.Cache<String, com.memory.context.engine.domain.media.storage.ChunkedMediaCipher.Header> headerCache =
            com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                    .maximumSize(2000)
                    .expireAfterWrite(java.time.Duration.ofHours(6))
                    .build();

    public MediaDto uploadMedia(
            Long memoryId,
            MultipartFile file,
            Integer durationSec,
            Integer width,
            Integer height) {
        return uploadMedia(memoryId, file, durationSec, width, height, false);
    }

    public MediaDto uploadMedia(
            Long memoryId,
            MultipartFile file,
            Integer durationSec,
            Integer width,
            Integer height,
            boolean skipAiExtract) {
        List<MediaDto> res = uploadMediaBatch(
                memoryId,
                List.of(file),
                durationSec != null ? List.of(durationSec) : null,
                width != null ? List.of(width) : null,
                height != null ? List.of(height) : null,
                skipAiExtract);
        return res.get(0);
    }

    /**
     * Convenience wrapper for saving in-memory bytes (e.g. voice command audio or pinned screen capture)
     * through the exact same ChunkedMediaCipher + opaque R2 .enc upload pipeline.
     */
    public MediaDto uploadRawBytes(Long memoryId, byte[] bytes, String fileName, String mimeType) {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("Media payload is empty");
        }
        String safeName = (fileName == null || fileName.isBlank()) ? "capture.bin" : fileName;
        String safeMime = (mimeType == null || mimeType.isBlank()) ? "application/octet-stream" : mimeType;
        MultipartFile adapted = new MultipartFile() {
            @Override public String getName() { return "file"; }
            @Override public String getOriginalFilename() { return safeName; }
            @Override public String getContentType() { return safeMime; }
            @Override public boolean isEmpty() { return bytes.length == 0; }
            @Override public long getSize() { return bytes.length; }
            @Override public byte[] getBytes() { return bytes; }
            @Override public java.io.InputStream getInputStream() { return new java.io.ByteArrayInputStream(bytes); }
            @Override public void transferTo(java.io.File dest) throws java.io.IOException {
                java.nio.file.Files.write(dest.toPath(), bytes);
            }
        };
        return uploadMedia(memoryId, adapted, null, null, null, false);
    }

    /**
     * Uploads one or more mixed media files WITHOUT holding a DB connection open
     * during external Gemini multimodal HTTP calls (prevents HikariCP pool starvation).
     */
    public List<MediaDto> uploadMediaBatch(
            Long memoryId,
            List<MultipartFile> files,
            List<Integer> durations,
            List<Integer> widths,
            List<Integer> heights) {
        return uploadMediaBatch(memoryId, files, durations, widths, heights, false);
    }

    public List<MediaDto> uploadMediaBatch(
            Long memoryId,
            List<MultipartFile> files,
            List<Integer> durations,
            List<Integer> widths,
            List<Integer> heights,
            boolean skipAiExtract) {
        if (files == null || files.isEmpty()) {
            throw new IllegalArgumentException("At least one file is required");
        }
        if (files.size() > MAX_BATCH_FILES) {
            throw new IllegalArgumentException("Maximum " + MAX_BATCH_FILES + " files can be uploaded per batch");
        }

        String userId = currentUser();

        // 1. Fast read-only authorization check (releases DB connection immediately)
        transactionTemplate.executeWithoutResult(status -> {
            Memory mem = memoryRepository.findById(memoryId)
                    .orElseThrow(() -> new ResourceNotFoundException("Memory not found"));
            if (!mem.getUserId().equals(userId)) {
                throw new AccessDeniedException("You do not have access to this memory");
            }
        });

        // 2. Read bytes + call Gemini multimodal + upload to Cloudflare R2 OUTSIDE any DB transaction
        record PreparedUpload(
                String fileName,
                String mimeType,
                String mediaType,
                byte[] bytes,
                long sizeBytes,
                String storageProvider,
                String objectKey,
                String etag,
                Integer durationSec,
                Integer width,
                Integer height,
                ExtractionPreview extraction) {}

        boolean useR2 = objectStorage.isR2Active();
        List<String> uploadedR2Keys = new ArrayList<>();
        List<PreparedUpload> prepared = new ArrayList<>();
        try {
            for (int i = 0; i < files.size(); i++) {
                MultipartFile file = files.get(i);
                if (file == null || file.isEmpty()) {
                    continue;
                }
                if (file.getSize() > MAX_BYTES) {
                    throw new IllegalArgumentException(
                            "File '" + file.getOriginalFilename() + "' exceeds maximum allowed size of 12 MB");
                }
                String fileName = sanitizeFileName(file.getOriginalFilename());
                String mimeType = (file.getContentType() != null && !file.getContentType().isBlank())
                        ? file.getContentType()
                        : "application/octet-stream";
                String mediaType = detectMediaType(mimeType, fileName);

                byte[] bytes;
                try {
                    bytes = file.getBytes();
                } catch (Exception e) {
                    throw new IllegalArgumentException("Could not read uploaded file: " + fileName);
                }

                ExtractionPreview extraction = skipAiExtract
                        ? new ExtractionPreview(fileName, mediaType, mimeType, "", "", false)
                        : runExtraction(bytes, mimeType, mediaType, fileName);
                Integer durationSec = (durations != null && i < durations.size()) ? durations.get(i) : null;
                Integer width = (widths != null && i < widths.size()) ? widths.get(i) : null;
                Integer height = (heights != null && i < heights.size()) ? heights.get(i) : null;

                String storageProvider = MediaObjectStorageService.PROVIDER_POSTGRES;
                String objectKey = null;
                String etag = null;
                byte[] encryptedBytes;
                if (useR2) {
                    String candidateKey = objectStorage.buildObjectKey(userId, memoryId, fileName);
                    encryptedBytes = mediaCipher.encrypt(userId, candidateKey, bytes);
                    MediaObjectStorageService.StoredObject stored =
                            objectStorage.putObject(candidateKey, encryptedBytes, "application/octet-stream", "attachment");
                    uploadedR2Keys.add(stored.objectKey());
                    storageProvider = stored.provider();
                    objectKey = stored.objectKey();
                    etag = stored.etag();
                } else {
                    encryptedBytes = mediaCipher.encrypt(userId, "pg:" + memoryId, bytes);
                }

                prepared.add(new PreparedUpload(
                        fileName,
                        mimeType,
                        mediaType,
                        useR2 ? null : encryptedBytes,
                        bytes.length,
                        storageProvider,
                        objectKey,
                        etag,
                        durationSec,
                        width,
                        height,
                        extraction));
            }
        } catch (RuntimeException ex) {
            if (!uploadedR2Keys.isEmpty()) {
                objectStorage.deleteObjectsQuietly(uploadedR2Keys);
            }
            throw ex;
        }

        if (prepared.isEmpty()) {
            throw new IllegalArgumentException("No non-empty files provided");
        }

        // 3. Persist all media metadata rows + update parent memory atomically in one tiny DB transaction
        List<MediaDto> results;
        try {
            results = transactionTemplate.execute(status -> {
                Memory memory = memoryRepository.findById(memoryId)
                        .orElseThrow(() -> new ResourceNotFoundException("Memory not found"));
                if (!memory.getUserId().equals(userId)) {
                    throw new AccessDeniedException("You do not have access to this memory");
                }

                String plainTitle = fieldCrypto.decrypt(userId,
                        com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_TITLE, memory.getTitle());
                String plainContent = fieldCrypto.decrypt(userId,
                        com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTENT, memory.getContent());
                Map<String, Object> plainContext = fieldCrypto.decryptJsonMap(userId,
                        com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTEXT, memory.getContext());

                List<MediaDto> savedList = new ArrayList<>();
                StringBuilder extractedAppend = new StringBuilder();

                for (PreparedUpload p : prepared) {
                    String encName = fieldCrypto.encrypt(userId,
                            com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEDIA_NAME, p.fileName());
                    String encSummary = fieldCrypto.encrypt(userId,
                            com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEDIA_SUMMARY, p.extraction().getSummary());
                    String encText = fieldCrypto.encrypt(userId,
                            com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEDIA_TEXT, p.extraction().getExtractedText());

                    MemoryMedia media = MemoryMedia.builder()
                            .memoryId(memoryId)
                            .userId(userId)
                            .fileName(encName)
                            .mimeType(p.mimeType())
                            .mediaType(p.mediaType())
                            .sizeBytes(p.sizeBytes())
                            .durationSec(p.durationSec())
                            .width(p.width())
                            .height(p.height())
                            .data(p.bytes())
                            .storageProvider(p.storageProvider())
                            .objectKey(p.objectKey())
                            .etag(p.etag())
                            .aiSummary(encSummary)
                            .aiExtractedText(encText)
                            .processingStatus("READY")
                            .build();

                    media = mediaRepository.save(media);
                    plainContext = mergeIntoPlainMemoryContext(plainContext, media, p.fileName(), p.extraction().getSummary(), p.extraction().getExtractedText());

                    if (p.extraction().getExtractedText() != null
                            && !p.extraction().getExtractedText().isBlank()
                            && !"text".equals(p.mediaType())) {
                        String marker = "[AI extracted from " + p.fileName() + "]";
                        String currentContent = plainContent != null ? plainContent : "";
                        if (!currentContent.contains(marker)) {
                            String snippet = p.extraction().getExtractedText().length() > 3500
                                    ? p.extraction().getExtractedText().substring(0, 3500) + "…"
                                    : p.extraction().getExtractedText();
                            String summaryLine = (p.extraction().getSummary() != null
                                    && !p.extraction().getSummary().isBlank())
                                    ? "**Summary:** " + p.extraction().getSummary() + "\n\n"
                                    : "";
                            extractedAppend.append("\n\n---\n### ").append(marker).append("\n")
                                    .append(summaryLine).append(snippet);
                        }
                    }

                    savedList.add(toDecryptedDto(media, userId));
                    log.info("Stored encrypted media id={} memoryId={} provider={} type={} size={}B extracted={}",
                            media.getId(), memoryId, p.storageProvider(), p.mediaType(), p.sizeBytes(), p.extraction().isExtracted());
                }

                if (extractedAppend.length() > 0) {
                    String base = plainContent != null ? plainContent.trim() : "";
                    plainContent = base + extractedAppend;
                }

                plainContext = recomputeEffectiveMediaTypePlain(plainContext);
                memory.setContent(fieldCrypto.encrypt(userId,
                        com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTENT, plainContent));
                memory.setContext(fieldCrypto.encryptJsonMap(userId,
                        com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTEXT, plainContext));
                memory.setSearchTokens(fieldCrypto.computeBlindTokens(userId, plainTitle, plainContent));
                memoryRepository.save(memory);
                return savedList;
            });
        } catch (RuntimeException ex) {
            // DB transaction failed — clean up already-uploaded R2 objects to prevent orphans
            if (!uploadedR2Keys.isEmpty()) {
                objectStorage.deleteObjectsQuietly(uploadedR2Keys);
            }
            throw ex;
        }

        evictMemoryCache(userId, memoryId);

        // 4. Single async re-embed pass (EmbeddingGeneratedEvent automatically triggers intelligent linking)
        final String ownerId = userId;
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            try {
                embeddingService.generateEmbedding(memoryId, ownerId);
            } catch (Exception e) {
                log.warn("Post-media async embed skipped for memoryId={}: {}", memoryId, e.getMessage());
            }
        });

        return results != null ? results : List.of();
    }

    @Transactional(readOnly = true)
    public List<MediaDto> listForMemory(Long memoryId) {
        String userId = currentUser();
        Memory memory = memoryRepository.findById(memoryId)
                .orElseThrow(() -> new ResourceNotFoundException("Memory not found"));
        if (!memory.getUserId().equals(userId)) {
            throw new AccessDeniedException("You do not have access to this memory");
        }
        return mediaRepository.findMetadataByMemoryIdAndUserId(memoryId, userId)
                .stream()
                .map(v -> toDecryptedDto(v, userId))
                .toList();
    }

    @Transactional(readOnly = true)
    public MemoryMedia loadAuthorizedBinary(Long mediaId) {
        String userId = currentUser();
        MemoryMedia media = mediaRepository.findById(mediaId)
                .orElseThrow(() -> new ResourceNotFoundException("Media not found"));
        if (!media.getUserId().equals(userId)) {
            throw new AccessDeniedException("You do not have access to this media");
        }
        // Dual-read: only initialize lazy BYTEA when stored in Postgres
        if (!MediaObjectStorageService.PROVIDER_R2.equalsIgnoreCase(media.getStorageProvider())
                && media.getData() != null) {
            int ignored = media.getData().length;
        }
        return media;
    }

    @Transactional(readOnly = true)
    public SignedUrlDto getSignedMediaUrl(Long mediaId) {
        MemoryMedia media = loadAuthorizedBinary(mediaId);
        boolean isR2 = MediaObjectStorageService.PROVIDER_R2.equalsIgnoreCase(media.getStorageProvider())
                && media.getObjectKey() != null
                && !media.getObjectKey().isBlank()
                && objectStorage.isR2Active();
        // Encrypted R2 objects (.enc) MUST stream-decrypt through /api/v1/media/{id} so raw ciphertext never reaches browser elements.
        if (isR2 && !MediaObjectStorageService.isEncryptedObjectKey(media.getObjectKey())) {
            String plainName = decryptFileName(media);
            String disposition = contentDispositionFor(media.getMimeType(), plainName);
            String url = objectStorage.createPresignedGetUrl(media.getObjectKey(), media.getMimeType(), disposition);
            return new SignedUrlDto(url, objectStorage.getPresignTtlSeconds(), MediaObjectStorageService.PROVIDER_R2, true);
        }
        return new SignedUrlDto("/api/v1/media/" + mediaId, 0,
                isR2 ? MediaObjectStorageService.PROVIDER_R2 : MediaObjectStorageService.PROVIDER_POSTGRES, false);
    }

    public String decryptFileName(MemoryMedia media) {
        return fieldCrypto.decrypt(media.getUserId(),
                com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEDIA_NAME,
                media.getFileName());
    }

    public boolean isEncryptedBytes(byte[] bytes) {
        return mediaCipher.isEncrypted(bytes);
    }

    public byte[] decryptPostgresBytes(MemoryMedia media) {
        byte[] raw = media.getData();
        if (raw == null || raw.length == 0) {
            return new byte[0];
        }
        return mediaCipher.decryptFull(media.getUserId(), "pg:" + media.getMemoryId(), raw);
    }

    public byte[] readObjectBytes(String userId, String objectKey) {
        byte[] raw = objectStorage.getObject(objectKey);
        return mediaCipher.decryptFull(userId, objectKey, raw);
    }

    /**
     * O(1) random-access HTTP Range decryption for video/audio seeking on encrypted R2 objects.
     * Caches immutable 38-byte DMEE1 headers so repeat seeks execute 1 single R2 RTT.
     */
    public byte[] readObjectRange(String userId, String objectKey, long start, long end) {
        if (!MediaObjectStorageService.isEncryptedObjectKey(objectKey)) {
            return objectStorage.getObjectRange(objectKey, start, end);
        }
        com.memory.context.engine.domain.media.storage.ChunkedMediaCipher.Header header =
                headerCache.get(objectKey, k -> {
                    byte[] hdrBytes = objectStorage.getObjectRange(
                            k, 0, com.memory.context.engine.domain.media.storage.ChunkedMediaCipher.HEADER_BYTES - 1L);
                    return mediaCipher.parseHeader(hdrBytes);
                });
        if (header == null || header.plaintextSize() == 0) {
            return new byte[0];
        }
        long safeEnd = Math.min(end, header.plaintextSize() - 1L);
        var sliceSpec = mediaCipher.computeEncryptedSlice(header, start, safeEnd);
        byte[] encryptedSlice = objectStorage.getObjectRange(objectKey, sliceSpec.encStartByte(), sliceSpec.encEndByte());
        return mediaCipher.decryptRange(userId, objectKey, header, start, safeEnd, sliceSpec.firstChunk(), encryptedSlice);
    }

    public String createPresignedUrlFor(MemoryMedia media) {
        return objectStorage.createPresignedGetUrl(
                media.getObjectKey(),
                media.getMimeType(),
                contentDispositionFor(media.getMimeType(), decryptFileName(media)));
    }

    public int getPresignTtlSeconds() {
        return objectStorage.getPresignTtlSeconds();
    }

    public static String contentDispositionFor(String rawMime, String rawFileName) {
        String mime = rawMime != null ? rawMime.trim().toLowerCase(Locale.ROOT) : "application/octet-stream";
        boolean unsafeInline = mime.contains("html")
                || mime.contains("svg")
                || mime.contains("xml")
                || mime.contains("javascript")
                || mime.contains("ecmascript");
        String safeFileName = (rawFileName == null || rawFileName.isBlank())
                ? "attachment"
                : rawFileName.replaceAll("[\\r\\n\";\\\\]", "_");
        return (unsafeInline ? "attachment" : "inline") + "; filename=\"" + safeFileName + "\"";
    }

    @Transactional
    public void deleteMedia(Long mediaId) {
        String userId = currentUser();
        MemoryMedia media = mediaRepository.findById(mediaId)
                .orElseThrow(() -> new ResourceNotFoundException("Media not found"));
        if (!media.getUserId().equals(userId)) {
            throw new AccessDeniedException("You do not have access to this media");
        }
        Long memoryId = media.getMemoryId();
        String r2ObjectKey = media.getObjectKey();
        if (r2ObjectKey != null) {
            headerCache.invalidate(r2ObjectKey);
        }
        mediaRepository.delete(media);
        mediaRepository.flush();

        if (r2ObjectKey != null && !r2ObjectKey.isBlank()) {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        objectStorage.deleteObjectQuietly(r2ObjectKey);
                    }
                });
            } else {
                objectStorage.deleteObjectQuietly(r2ObjectKey);
            }
        }

        memoryRepository.findById(memoryId).ifPresent(mem -> {
            Map<String, Object> ctx = fieldCrypto.decryptJsonMap(userId,
                    com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTEXT,
                    mem.getContext());
            ctx = ctx != null ? new LinkedHashMap<>(ctx) : new LinkedHashMap<>();
            Object raw = ctx.get("attachments");
            if (raw instanceof List<?> list) {
                List<Object> filtered = new ArrayList<>();
                for (Object item : list) {
                    if (item instanceof Map<?, ?> m) {
                        Object cloudId = m.get("cloudMediaId");
                        if (cloudId != null && String.valueOf(cloudId).equals(String.valueOf(mediaId))) {
                            continue;
                        }
                    }
                    filtered.add(item);
                }
                ctx.put("attachments", filtered);
            }
            ctx = recomputeEffectiveMediaTypePlain(ctx);
            mem.setContext(fieldCrypto.encryptJsonMap(userId,
                    com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEM_CONTEXT, ctx));
            memoryRepository.save(mem);
            evictMemoryCache(userId, memoryId);
        });
    }

    public StorageStatusDto getStorageStatus() {
        MediaObjectStorageService.BucketHealth health = objectStorage.checkHealth();
        long r2Count = Optional.ofNullable(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM memory_media WHERE storage_provider = 'R2'", Long.class)).orElse(0L);
        long pgCount = Optional.ofNullable(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM memory_media WHERE storage_provider = 'POSTGRES'", Long.class)).orElse(0L);
        long pgBytes = Optional.ofNullable(jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(octet_length(data)), 0) FROM memory_media WHERE storage_provider = 'POSTGRES' AND data IS NOT NULL",
                Long.class)).orElse(0L);
        return new StorageStatusDto(
                health.r2Configured(),
                health.r2Active(),
                health.bucket(),
                health.endpoint(),
                health.reachable(),
                health.error(),
                r2Count,
                pgCount,
                pgBytes);
    }

    /**
     * Safely migrates up to `batchSize` legacy Postgres BYTEA rows into Cloudflare R2.
     * Idempotent: verifies R2 PUT succeeded before nulling `data` and flipping `storage_provider='R2'`.
     */
    public MigrationResultDto migrateLegacyMediaToR2(int batchSize) {
        if (!objectStorage.isR2Active()) {
            throw new IllegalStateException(
                    "Cloudflare R2 storage is not active. Set R2_ACCOUNT_ID (or R2_ENDPOINT), R2_BUCKET, R2_ACCESS_KEY_ID, and R2_SECRET_ACCESS_KEY first.");
        }
        int safeBatch = Math.max(1, Math.min(batchSize, 100));
        record LegacyRow(long id, String userId, long memoryId, String fileName, String mimeType, byte[] data) {}

        List<LegacyRow> rows = jdbcTemplate.query(
                """
                        SELECT id, user_id, memory_id, file_name, mime_type, data
                        FROM memory_media
                        WHERE storage_provider = 'POSTGRES' AND data IS NOT NULL
                        ORDER BY id ASC
                        LIMIT ?
                        """,
                (rs, rowNum) -> new LegacyRow(
                        rs.getLong("id"),
                        rs.getString("user_id"),
                        rs.getLong("memory_id"),
                        rs.getString("file_name"),
                        rs.getString("mime_type"),
                        rs.getBytes("data")),
                safeBatch);

        int migrated = 0;
        int failed = 0;
        long bytesMoved = 0L;
        List<String> errors = new ArrayList<>();

        for (LegacyRow row : rows) {
            if (row.data() == null) continue;
            try {
                byte[] plainBytes = mediaCipher.decryptFull(row.userId(), "pg:" + row.memoryId(), row.data());
                String plainName = fieldCrypto.decrypt(row.userId(),
                        com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEDIA_NAME, row.fileName());
                String key = objectStorage.buildObjectKey(row.userId(), row.memoryId(), plainName);
                byte[] encryptedBytes = mediaCipher.encrypt(row.userId(), key, plainBytes);
                MediaObjectStorageService.StoredObject stored =
                        objectStorage.putObject(key, encryptedBytes, "application/octet-stream", "attachment");
                String encName = fieldCrypto.encrypt(row.userId(),
                        com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEDIA_NAME, plainName);

                int updated = jdbcTemplate.update(
                        """
                                UPDATE memory_media
                                SET storage_provider = 'R2',
                                    object_key = ?,
                                    etag = ?,
                                    file_name = ?,
                                    data = NULL
                                WHERE id = ? AND storage_provider = 'POSTGRES'
                                """,
                        stored.objectKey(), stored.etag(), encName, row.id());
                if (updated == 1) {
                    migrated++;
                    bytesMoved += encryptedBytes.length;
                } else {
                    // Concurrent worker migrated this row already; remove duplicate object
                    objectStorage.deleteObjectQuietly(stored.objectKey());
                }
            } catch (Exception e) {
                failed++;
                errors.add("mediaId=" + row.id() + ": " + e.getMessage());
                log.warn("Failed to migrate mediaId={} to R2: {}", row.id(), e.getMessage());
            }
        }

        long remaining = Optional.ofNullable(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM memory_media WHERE storage_provider = 'POSTGRES' AND data IS NOT NULL",
                Long.class)).orElse(0L);
        log.info("R2 backfill batch complete: migrated={} failed={} bytesMoved={} remaining={}",
                migrated, failed, bytesMoved, remaining);
        return new MigrationResultDto(migrated, failed, bytesMoved, remaining, errors);
    }

    public ExtractionPreview extractPreview(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("File is empty");
        }
        if (file.getSize() > MAX_BYTES) {
            throw new IllegalArgumentException("File exceeds maximum allowed size of 12 MB");
        }
        String fileName = sanitizeFileName(file.getOriginalFilename());
        String mimeType = (file.getContentType() != null && !file.getContentType().isBlank())
                ? file.getContentType()
                : "application/octet-stream";
        String mediaType = detectMediaType(mimeType, fileName);

        try {
            return runExtraction(file.getBytes(), mimeType, mediaType, fileName);
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to extract media context");
        }
    }

    private ExtractionPreview runExtraction(byte[] bytes, String mimeType, String mediaType, String fileName) {
        if ("text".equals(mediaType) && bytes.length <= 250_000) {
            String text = new String(bytes, StandardCharsets.UTF_8).trim();
            if (text.length() > 6000) text = text.substring(0, 6000);
            String summary = text.length() > 220 ? text.substring(0, 220) + "…" : text;
            return ExtractionPreview.builder()
                    .fileName(fileName)
                    .mediaType(mediaType)
                    .mimeType(mimeType)
                    .summary(summary)
                    .extractedText(text)
                    .extracted(!text.isBlank())
                    .build();
        }

        boolean supportedByGemini = "image".equals(mediaType)
                || "audio".equals(mediaType)
                || "video".equals(mediaType)
                || mimeType.equalsIgnoreCase("application/pdf");
        if (supportedByGemini) {
            GeminiService.MediaExtraction ex = geminiService.extractMediaContext(bytes, mimeType, mediaType, fileName);
            return ExtractionPreview.builder()
                    .fileName(fileName)
                    .mediaType(mediaType)
                    .mimeType(mimeType)
                    .summary(ex.summary())
                    .extractedText(ex.extractedText())
                    .extracted(ex.success())
                    .build();
        }

        return ExtractionPreview.builder()
                .fileName(fileName)
                .mediaType(mediaType)
                .mimeType(mimeType)
                .summary("")
                .extractedText("")
                .extracted(false)
                .build();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> mergeIntoPlainMemoryContext(
            Map<String, Object> plainContext,
            MemoryMedia media,
            String plainFileName,
            String plainSummary,
            String plainExtractedText) {
        Map<String, Object> ctx = plainContext != null
                ? new LinkedHashMap<>(plainContext)
                : new LinkedHashMap<>();

        List<Map<String, Object>> attachments = new ArrayList<>();
        if (ctx.get("attachments") instanceof List<?> existing) {
            for (Object obj : existing) {
                if (obj instanceof Map<?, ?> m) {
                    attachments.add(new LinkedHashMap<>((Map<String, Object>) m));
                }
            }
        }

        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("id", "cloud-" + media.getId());
        entry.put("cloudMediaId", media.getId());
        entry.put("name", plainFileName);
        entry.put("mimeType", media.getMimeType());
        entry.put("mediaType", media.getMediaType());
        entry.put("size", media.getSizeBytes());
        entry.put("durationSec", media.getDurationSec());
        entry.put("width", media.getWidth());
        entry.put("height", media.getHeight());
        entry.put("aiSummary", plainSummary);
        entry.put("aiExtractedText", plainExtractedText);
        entry.put("storedLocally", false);
        entry.put("cloudUrl", "/media/" + media.getId());
        entry.put("createdAt", Instant.now().toString());
        attachments.add(entry);
        ctx.put("attachments", attachments);
        return ctx;
    }

    private Map<String, Object> recomputeEffectiveMediaTypePlain(Map<String, Object> plainContext) {
        Map<String, Object> ctx = plainContext != null
                ? new LinkedHashMap<>(plainContext)
                : new LinkedHashMap<>();
        Set<String> types = new LinkedHashSet<>();
        Object raw = ctx.get("attachments");
        if (raw instanceof List<?> list) {
            for (Object obj : list) {
                if (obj instanceof Map<?, ?> m && m.get("mediaType") != null) {
                    types.add(String.valueOf(m.get("mediaType")));
                }
            }
        }
        if (types.isEmpty()) {
            ctx.put("mediaType", "text");
        } else if (types.size() == 1) {
            ctx.put("mediaType", types.iterator().next());
        } else {
            ctx.put("mediaType", "mixed");
        }
        return ctx;
    }

    private MediaDto toDecryptedDto(MemoryMedia m, String userId) {
        return MediaDto.builder()
                .id(m.getId())
                .memoryId(m.getMemoryId())
                .fileName(fieldCrypto.decrypt(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEDIA_NAME, m.getFileName()))
                .mimeType(m.getMimeType())
                .mediaType(m.getMediaType())
                .sizeBytes(m.getSizeBytes())
                .durationSec(m.getDurationSec())
                .width(m.getWidth())
                .height(m.getHeight())
                .aiSummary(fieldCrypto.decrypt(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEDIA_SUMMARY, m.getAiSummary()))
                .aiExtractedText(fieldCrypto.decrypt(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEDIA_TEXT, m.getAiExtractedText()))
                .processingStatus(m.getProcessingStatus())
                .storageProvider(m.getStorageProvider())
                .createdAt(m.getCreatedAt())
                .build();
    }

    private MediaDto toDecryptedDto(MemoryMediaRepository.MediaMetadataView v, String userId) {
        return MediaDto.builder()
                .id(v.getId())
                .memoryId(v.getMemoryId())
                .fileName(fieldCrypto.decrypt(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEDIA_NAME, v.getFileName()))
                .mimeType(v.getMimeType())
                .mediaType(v.getMediaType())
                .sizeBytes(v.getSizeBytes())
                .durationSec(v.getDurationSec())
                .width(v.getWidth())
                .height(v.getHeight())
                .aiSummary(fieldCrypto.decrypt(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEDIA_SUMMARY, v.getAiSummary()))
                .aiExtractedText(fieldCrypto.decrypt(userId, com.memory.context.engine.domain.brain.crypto.FieldEncryptionService.SCOPE_MEDIA_TEXT, v.getAiExtractedText()))
                .processingStatus(v.getProcessingStatus())
                .storageProvider(v.getStorageProvider())
                .createdAt(v.getCreatedAt())
                .build();
    }

    private void evictMemoryCache(String userId, Long memoryId) {
        userCacheEvictor.evictAllForUser(userId, memoryId);
    }

    private String detectMediaType(String mime, String name) {
        String lm = mime.toLowerCase();
        String ln = name.toLowerCase();
        if (lm.startsWith("image/")) return "image";
        if (lm.startsWith("audio/")) return "audio";
        if (lm.startsWith("video/")) return "video";
        if (lm.startsWith("text/") || ln.endsWith(".md") || ln.endsWith(".txt")
                || ln.endsWith(".json") || ln.endsWith(".csv")) {
            return "text";
        }
        return "file";
    }

    private String sanitizeFileName(String raw) {
        if (raw == null || raw.isBlank()) return "attachment";
        String clean = raw.replaceAll("[\\\\/]+", "_").trim();
        return clean.length() > 200 ? clean.substring(clean.length() - 200) : clean;
    }

    private String currentUser() {
        return SecurityContextHolder.getContext().getAuthentication().getName();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class MediaDto {
        private Long id;
        private Long memoryId;
        private String fileName;
        private String mimeType;
        private String mediaType;
        private long sizeBytes;
        private Integer durationSec;
        private Integer width;
        private Integer height;
        private String aiSummary;
        private String aiExtractedText;
        private String processingStatus;
        private String storageProvider;
        private Instant createdAt;

        public static MediaDto from(MemoryMedia m) {
            return MediaDto.builder()
                    .id(m.getId())
                    .memoryId(m.getMemoryId())
                    .fileName(m.getFileName())
                    .mimeType(m.getMimeType())
                    .mediaType(m.getMediaType())
                    .sizeBytes(m.getSizeBytes())
                    .durationSec(m.getDurationSec())
                    .width(m.getWidth())
                    .height(m.getHeight())
                    .aiSummary(m.getAiSummary())
                    .aiExtractedText(m.getAiExtractedText())
                    .processingStatus(m.getProcessingStatus())
                    .storageProvider(m.getStorageProvider())
                    .createdAt(m.getCreatedAt())
                    .build();
        }

        public static MediaDto fromView(MemoryMediaRepository.MediaMetadataView v) {
            return MediaDto.builder()
                    .id(v.getId())
                    .memoryId(v.getMemoryId())
                    .fileName(v.getFileName())
                    .mimeType(v.getMimeType())
                    .mediaType(v.getMediaType())
                    .sizeBytes(v.getSizeBytes())
                    .durationSec(v.getDurationSec())
                    .width(v.getWidth())
                    .height(v.getHeight())
                    .aiSummary(v.getAiSummary())
                    .aiExtractedText(v.getAiExtractedText())
                    .processingStatus(v.getProcessingStatus())
                    .storageProvider(v.getStorageProvider())
                    .createdAt(v.getCreatedAt())
                    .build();
        }
    }

    public record SignedUrlDto(String url, int expiresInSeconds, String storageProvider, boolean direct) {}

    public record StorageStatusDto(
            boolean r2Configured,
            boolean r2Active,
            String bucket,
            String endpoint,
            boolean bucketReachable,
            String healthError,
            long r2Objects,
            long postgresLegacyObjects,
            long postgresLegacyBytes) {}

    public record MigrationResultDto(
            int migrated,
            int failed,
            long bytesMoved,
            long remainingPostgresObjects,
            List<String> errors) {}

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ExtractionPreview {
        private String fileName;
        private String mediaType;
        private String mimeType;
        private String summary;
        private String extractedText;
        private boolean extracted;
    }
}

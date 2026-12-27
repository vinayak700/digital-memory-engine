package com.memory.context.engine.domain.media.api;

import com.memory.context.engine.domain.media.entity.MemoryMedia;
import com.memory.context.engine.domain.media.service.MediaService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.Arrays;
import java.util.List;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class MediaController {

    private final MediaService mediaService;

    @PostMapping(value = "/memories/{memoryId}/media", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<MediaService.MediaDto> uploadMedia(
            @PathVariable Long memoryId,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "durationSec", required = false) Integer durationSec,
            @RequestParam(value = "width", required = false) Integer width,
            @RequestParam(value = "height", required = false) Integer height,
            @RequestParam(value = "skipAiExtract", required = false, defaultValue = "false") boolean skipAiExtract) {
        MediaService.MediaDto dto = mediaService.uploadMedia(memoryId, file, durationSec, width, height, skipAiExtract);
        return ResponseEntity.status(HttpStatus.CREATED).body(dto);
    }

    @PostMapping(value = "/memories/{memoryId}/media/batch", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<List<MediaService.MediaDto>> uploadMediaBatch(
            @PathVariable Long memoryId,
            @RequestParam("files") List<MultipartFile> files,
            @RequestParam(value = "durations", required = false) List<Integer> durations,
            @RequestParam(value = "widths", required = false) List<Integer> widths,
            @RequestParam(value = "heights", required = false) List<Integer> heights) {
        List<MediaService.MediaDto> result = mediaService.uploadMediaBatch(
                memoryId, files, durations, widths, heights);
        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }

    @GetMapping("/memories/{memoryId}/media")
    public ResponseEntity<List<MediaService.MediaDto>> listMedia(@PathVariable Long memoryId) {
        return ResponseEntity.ok(mediaService.listForMemory(memoryId));
    }

    @GetMapping("/media/{mediaId}/url")
    public ResponseEntity<MediaService.SignedUrlDto> getSignedUrl(@PathVariable Long mediaId) {
        return ResponseEntity.ok(mediaService.getSignedMediaUrl(mediaId));
    }

    @GetMapping("/media/{mediaId}")
    public ResponseEntity<byte[]> streamMedia(
            @PathVariable Long mediaId,
            @RequestParam(value = "redirect", defaultValue = "false") boolean redirect,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader) {
        MemoryMedia media = mediaService.loadAuthorizedBinary(mediaId);
        boolean isR2 = "R2".equalsIgnoreCase(media.getStorageProvider())
                && media.getObjectKey() != null
                && !media.getObjectKey().isBlank();
        boolean isEncryptedR2 = isR2 && com.memory.context.engine.domain.media.storage.MediaObjectStorageService
                .isEncryptedObjectKey(media.getObjectKey());

        // Only redirect directly to R2 for legacy unencrypted objects; encrypted blobs stream-decrypt securely here
        if (isR2 && !isEncryptedR2 && redirect) {
            String signedUrl = mediaService.createPresignedUrlFor(media);
            return ResponseEntity.status(HttpStatus.FOUND)
                    .header(HttpHeaders.LOCATION, signedUrl)
                    .header(HttpHeaders.CACHE_CONTROL, "private, max-age=" + Math.max(10, mediaService.getPresignTtlSeconds() - 15))
                    .build();
        }

        String plainFileName = mediaService.decryptFileName(media);
        String rawMime = media.getMimeType() != null ? media.getMimeType().trim().toLowerCase() : MediaType.APPLICATION_OCTET_STREAM_VALUE;
        MediaType contentType;
        try {
            contentType = MediaType.parseMediaType(rawMime);
        } catch (IllegalArgumentException e) {
            contentType = MediaType.APPLICATION_OCTET_STREAM;
        }
        String disposition = MediaService.contentDispositionFor(media.getMimeType(), plainFileName);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(contentType);
        headers.set(HttpHeaders.ACCEPT_RANGES, "bytes");
        headers.set(HttpHeaders.CACHE_CONTROL, "private, max-age=86400");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("X-Media-Storage", isR2 ? "R2" : "POSTGRES");
        if (isEncryptedR2 || (!isR2 && mediaService.isEncryptedBytes(media.getData()))) {
            headers.set("X-Media-Encrypted", "AES-256-GCM");
        }
        headers.set(HttpHeaders.CONTENT_DISPOSITION, disposition);

        byte[] pgData = isR2 ? null : mediaService.decryptPostgresBytes(media);
        long total = isR2 ? media.getSizeBytes() : (pgData != null ? pgData.length : 0L);

        // Support RFC 9110 single byte-range requests (including suffix ranges bytes=-500)
        // For encrypted R2 objects, fetches & decrypts ONLY the covering 256KB chunk(s) (O(1) seek latency)
        if (rangeHeader != null && rangeHeader.startsWith("bytes=") && total > 0) {
            String spec = rangeHeader.substring(6).split(",")[0].trim();
            int dash = spec.indexOf('-');
            if (dash < 0) {
                headers.set(HttpHeaders.CONTENT_RANGE, "bytes */" + total);
                return new ResponseEntity<>(headers, HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE);
            }
            String startPart = spec.substring(0, dash).trim();
            String endPart = spec.substring(dash + 1).trim();
            try {
                long start;
                long end;
                if (startPart.isEmpty() && !endPart.isEmpty()) {
                    long suffix = Long.parseLong(endPart);
                    if (suffix <= 0) {
                        headers.set(HttpHeaders.CONTENT_RANGE, "bytes */" + total);
                        return new ResponseEntity<>(headers, HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE);
                    }
                    start = Math.max(0, total - suffix);
                    end = total - 1;
                } else {
                    start = Long.parseLong(startPart);
                    end = endPart.isEmpty() ? total - 1 : Long.parseLong(endPart);
                }
                if (start < 0 || start >= total || end < start) {
                    headers.set(HttpHeaders.CONTENT_RANGE, "bytes */" + total);
                    return new ResponseEntity<>(headers, HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE);
                }
                end = Math.min(end, total - 1);
                byte[] slice = isR2
                        ? mediaService.readObjectRange(media.getUserId(), media.getObjectKey(), start, end)
                        : Arrays.copyOfRange(pgData, (int) start, (int) end + 1);
                headers.set(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + total);
                headers.setContentLength(slice.length);
                return new ResponseEntity<>(slice, headers, HttpStatus.PARTIAL_CONTENT);
            } catch (NumberFormatException e) {
                headers.set(HttpHeaders.CONTENT_RANGE, "bytes */" + total);
                return new ResponseEntity<>(headers, HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE);
            }
        }

        byte[] body = isR2
                ? mediaService.readObjectBytes(media.getUserId(), media.getObjectKey())
                : (pgData != null ? pgData : new byte[0]);
        headers.setContentLength(body.length);
        return new ResponseEntity<>(body, headers, HttpStatus.OK);
    }

    @DeleteMapping("/media/{mediaId}")
    public ResponseEntity<Void> deleteMedia(@PathVariable Long mediaId) {
        mediaService.deleteMedia(mediaId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/media/extract-preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<MediaService.ExtractionPreview> extractPreview(
            @RequestParam("file") MultipartFile file) {
        return ResponseEntity.ok(mediaService.extractPreview(file));
    }

    @GetMapping("/system/media/storage-status")
    public ResponseEntity<MediaService.StorageStatusDto> getStorageStatus() {
        return ResponseEntity.ok(mediaService.getStorageStatus());
    }

    @PostMapping("/system/media/migrate-to-r2")
    public ResponseEntity<MediaService.MigrationResultDto> migrateLegacyMediaToR2(
            @RequestParam(defaultValue = "25") int batchSize) {
        return ResponseEntity.ok(mediaService.migrateLegacyMediaToR2(batchSize));
    }
}

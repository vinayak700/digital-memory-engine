package com.memory.context.engine.domain.media.storage;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Cloudflare R2 (S3-compatible) object storage gateway for memory_media binaries.
 *
 * - provider=auto     : activates R2 when accountId/endpoint, bucket, accessKeyId, and secretAccessKey are set;
 *                       otherwise falls back cleanly to Postgres BYTEA.
 * - provider=r2       : requires complete R2 config (fails fast on startup if missing).
 * - provider=postgres : forces legacy Postgres BYTEA mode.
 */
@Slf4j
@Service
@EnableConfigurationProperties(MediaStorageProperties.class)
public class MediaObjectStorageService {

    public static final String PROVIDER_R2 = "R2";
    public static final String PROVIDER_POSTGRES = "POSTGRES";

    private final MediaStorageProperties props;

    private volatile S3Client s3Client;
    private volatile S3Presigner s3Presigner;
    private volatile boolean r2Active = false;

    public record StoredObject(String objectKey, String etag, String provider) {}

    public record BucketHealth(boolean r2Configured, boolean r2Active, String bucket, String endpoint, boolean reachable, String error) {}

    public MediaObjectStorageService(MediaStorageProperties props) {
        this.props = props;
    }

    @PostConstruct
    public void init() {
        String mode = props.getProvider() == null ? "auto" : props.getProvider().trim().toLowerCase(Locale.ROOT);
        if ("postgres".equals(mode)) {
            log.info("Media object storage forced to POSTGRES (BYTEA) mode");
            return;
        }

        boolean complete = props.hasCompleteR2Config();
        if (!complete) {
            if ("r2".equals(mode)) {
                throw new IllegalStateException(
                        "MEDIA_STORAGE_PROVIDER=r2 requires R2_ACCOUNT_ID (or R2_ENDPOINT), R2_BUCKET, R2_ACCESS_KEY_ID, and R2_SECRET_ACCESS_KEY.");
            }
            log.info("Cloudflare R2 not configured yet; media uploads will use POSTGRES (BYTEA) fallback until R2_* env vars are set.");
            return;
        }

        String endpoint = props.resolvedEndpoint();
        String regionName = (props.getRegion() == null || props.getRegion().isBlank()) ? "auto" : props.getRegion().trim();
        AwsBasicCredentials creds = AwsBasicCredentials.create(
                props.getAccessKeyId().trim(),
                props.getSecretAccessKey().trim());

        S3Configuration s3Config = S3Configuration.builder()
                .pathStyleAccessEnabled(true)
                .chunkedEncodingEnabled(false)
                .build();

        this.s3Client = S3Client.builder()
                .endpointOverride(URI.create(endpoint))
                .region(Region.of(regionName))
                .credentialsProvider(StaticCredentialsProvider.create(creds))
                .serviceConfiguration(s3Config)
                .httpClientBuilder(UrlConnectionHttpClient.builder()
                        .connectionTimeout(Duration.ofSeconds(10))
                        .socketTimeout(Duration.ofSeconds(30)))
                .build();

        this.s3Presigner = S3Presigner.builder()
                .endpointOverride(URI.create(endpoint))
                .region(Region.of(regionName))
                .credentialsProvider(StaticCredentialsProvider.create(creds))
                .serviceConfiguration(s3Config)
                .build();

        this.r2Active = true;
        log.info("Cloudflare R2 media storage ACTIVE (bucket={}, endpoint={}, prefix={})",
                props.getBucket().trim(), endpoint, props.normalizedPrefix());
    }

    @PreDestroy
    public void shutdown() {
        try {
            if (s3Presigner != null) s3Presigner.close();
        } catch (Exception ignored) {}
        try {
            if (s3Client != null) s3Client.close();
        } catch (Exception ignored) {}
    }

    public boolean isR2Active() {
        return r2Active && s3Client != null;
    }

    public int getPresignTtlSeconds() {
        return Math.max(30, Math.min(props.getPresignTtlSeconds(), 3600));
    }

    public String getBucket() {
        return props.getBucket() == null ? "" : props.getBucket().trim();
    }

    /**
     * Generates an opaque, non-identifying object key for encrypted R2 blobs.
     * Never leaks userId, memoryId, or original filenames into bucket listings or URLs.
     */
    public String buildObjectKey(String userId, Long memoryId, String safeFileName) {
        return props.normalizedPrefix() + "/" + UUID.randomUUID() + ".enc";
    }

    public static boolean isEncryptedObjectKey(String objectKey) {
        return objectKey != null && objectKey.endsWith(".enc");
    }

    public StoredObject putObject(String objectKey, byte[] bytes, String contentType, String contentDisposition) {
        requireR2();
        boolean encrypted = isEncryptedObjectKey(objectKey);
        PutObjectRequest req = PutObjectRequest.builder()
                .bucket(getBucket())
                .key(objectKey)
                .contentType(encrypted ? "application/octet-stream"
                        : (contentType != null && !contentType.isBlank() ? contentType : "application/octet-stream"))
                .contentLength((long) bytes.length)
                .contentDisposition(encrypted ? "attachment" : contentDisposition)
                .cacheControl("private, max-age=31536000, immutable")
                .build();

        PutObjectResponse res = s3Client.putObject(req, RequestBody.fromBytes(bytes));
        String etag = res.eTag() != null ? res.eTag().replace("\"", "") : null;
        return new StoredObject(objectKey, etag, PROVIDER_R2);
    }

    public byte[] getObject(String objectKey) {
        requireR2();
        GetObjectRequest req = GetObjectRequest.builder()
                .bucket(getBucket())
                .key(objectKey)
                .build();
        ResponseBytes<GetObjectResponse> res = s3Client.getObjectAsBytes(req);
        return res.asByteArray();
    }

    public byte[] getObjectRange(String objectKey, long startInclusive, long endInclusive) {
        requireR2();
        GetObjectRequest req = GetObjectRequest.builder()
                .bucket(getBucket())
                .key(objectKey)
                .range("bytes=" + startInclusive + "-" + endInclusive)
                .build();
        ResponseBytes<GetObjectResponse> res = s3Client.getObjectAsBytes(req);
        return res.asByteArray();
    }

    public String createPresignedGetUrl(String objectKey, String contentType, String contentDisposition) {
        requireR2();
        GetObjectRequest.Builder getReq = GetObjectRequest.builder()
                .bucket(getBucket())
                .key(objectKey);
        if (contentType != null && !contentType.isBlank()) {
            getReq.responseContentType(contentType);
        }
        if (contentDisposition != null && !contentDisposition.isBlank()) {
            getReq.responseContentDisposition(contentDisposition);
        }

        GetObjectPresignRequest presignReq = GetObjectPresignRequest.builder()
                .signatureDuration(Duration.ofSeconds(getPresignTtlSeconds()))
                .getObjectRequest(getReq.build())
                .build();

        PresignedGetObjectRequest presigned = s3Presigner.presignGetObject(presignReq);
        return presigned.url().toString();
    }

    public void deleteObjectQuietly(String objectKey) {
        if (!isR2Active() || objectKey == null || objectKey.isBlank()) return;
        try {
            s3Client.deleteObject(DeleteObjectRequest.builder()
                    .bucket(getBucket())
                    .key(objectKey)
                    .build());
        } catch (Exception e) {
            log.warn("Failed to delete R2 object key={}: {}", objectKey, e.getMessage());
        }
    }

    public void deleteObjectsQuietly(List<String> objectKeys) {
        if (!isR2Active() || objectKeys == null || objectKeys.isEmpty()) return;
        List<String> clean = objectKeys.stream()
                .filter(k -> k != null && !k.isBlank())
                .distinct()
                .toList();
        for (int i = 0; i < clean.size(); i += 1000) {
            List<ObjectIdentifier> batch = clean.subList(i, Math.min(clean.size(), i + 1000)).stream()
                    .map(k -> ObjectIdentifier.builder().key(k).build())
                    .toList();
            try {
                DeleteObjectsResponse res = s3Client.deleteObjects(DeleteObjectsRequest.builder()
                        .bucket(getBucket())
                        .delete(Delete.builder().objects(batch).quiet(true).build())
                        .build());
                if (res.hasErrors() && !res.errors().isEmpty()) {
                    log.warn("Partial R2 batch delete errors: count={} first={}",
                            res.errors().size(), res.errors().get(0).message());
                }
            } catch (Exception e) {
                log.warn("Failed to batch-delete {} R2 objects: {}", batch.size(), e.getMessage());
            }
        }
    }

    public BucketHealth checkHealth() {
        String endpoint = props.resolvedEndpoint();
        if (!isR2Active()) {
            return new BucketHealth(props.hasCompleteR2Config(), false, getBucket(), endpoint, false, null);
        }
        try {
            s3Client.headBucket(HeadBucketRequest.builder().bucket(getBucket()).build());
            return new BucketHealth(true, true, getBucket(), endpoint, true, null);
        } catch (Exception e) {
            return new BucketHealth(true, true, getBucket(), endpoint, false, e.getMessage());
        }
    }

    private void requireR2() {
        if (!isR2Active()) {
            throw new IllegalStateException("Cloudflare R2 storage is not active.");
        }
    }
}

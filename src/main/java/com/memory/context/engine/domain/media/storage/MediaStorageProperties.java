package com.memory.context.engine.domain.media.storage;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for Cloudflare R2 (S3-compatible) media object storage.
 * Prefix: app.media.storage
 */
@Data
@ConfigurationProperties(prefix = "app.media.storage")
public class MediaStorageProperties {

    /**
     * Storage mode:
     * - auto     : use R2 if credentials/bucket/endpoint are configured, otherwise fallback to Postgres BYTEA
     * - r2       : require R2 (fail startup if R2 config is incomplete)
     * - postgres : force Postgres BYTEA storage even if R2 env vars exist
     */
    private String provider = "auto";

    /** Cloudflare Account ID (used to derive https://<accountId>.r2.cloudflarestorage.com if endpoint is blank). */
    private String accountId = "";

    /** Explicit S3-compatible endpoint override (e.g. https://<accountId>.r2.cloudflarestorage.com). */
    private String endpoint = "";

    /** R2 bucket name. */
    private String bucket = "";

    /** R2 API token Access Key ID. */
    private String accessKeyId = "";

    /** R2 API token Secret Access Key. */
    private String secretAccessKey = "";

    /** Optional custom CDN / public domain (not used for private user files unless explicitly enabled). */
    private String publicBaseUrl = "";

    /** Key prefix inside the bucket (e.g. "media" or "prod/media"). */
    private String keyPrefix = "media";

    /** Region for AWS SigV4 signing (Cloudflare R2 uses "auto"). */
    private String region = "auto";

    /** TTL in seconds for short-lived SigV4 presigned GET URLs. */
    private int presignTtlSeconds = 300;

    public String resolvedEndpoint() {
        if (endpoint != null && !endpoint.isBlank()) {
            return endpoint.trim().replaceAll("/+$", "");
        }
        if (accountId != null && !accountId.isBlank()) {
            return "https://" + accountId.trim() + ".r2.cloudflarestorage.com";
        }
        return "";
    }

    public boolean hasCompleteR2Config() {
        return !resolvedEndpoint().isBlank()
                && bucket != null && !bucket.isBlank()
                && accessKeyId != null && !accessKeyId.isBlank()
                && secretAccessKey != null && !secretAccessKey.isBlank();
    }

    public String normalizedPrefix() {
        String p = keyPrefix == null ? "media" : keyPrefix.trim();
        p = p.replaceAll("^/+|/+$", "");
        return p.isEmpty() ? "media" : p;
    }
}

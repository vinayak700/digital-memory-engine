package com.memory.context.engine.domain.llm;

import java.net.InetAddress;
import java.net.URI;
import java.util.Locale;
import java.util.Set;

/**
 * SSRF guard for user-supplied LLM endpoint URLs.
 * - Cloud providers must use HTTPS and may never target link-local, metadata, or RFC1918 private IPs.
 * - Local presets (Ollama, LM Studio, vLLM/Custom) may use HTTP strictly on loopback / host.docker.internal.
 */
public final class LlmUrlValidator {

    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "::1", "[::1]", "host.docker.internal");

    private LlmUrlValidator() {}

    public static String validateAndNormalize(String rawUrl, boolean allowLocal) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("Base URL is required.");
        }
        String normalized = LlmProviderPreset.normalizeBaseUrl(rawUrl);
        validateEndpointUrl(normalized, allowLocal, false);
        return normalized;
    }

    /**
     * Validates a full outbound endpoint URL (without stripping paths):
     * - Rejects blank URLs, malformed URIs, embedded userinfo, and out-of-range ports.
     * - Loopback hosts may use http:// or https:// only when allowLoopbackHttp is true.
     * - Non-loopback hosts must always use https://.
     * - Unless allowPrivateEndpoints is true, blocks obfuscated IPv4, .internal/.local/.localhost,
     *   metadata hosts, and DNS answers resolving to private/reserved IP ranges.
     */
    public static URI validateEndpointUrl(String rawUrl, boolean allowLoopbackHttp, boolean allowPrivateEndpoints) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("Endpoint URL is required.");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (Exception ex) {
            throw new IllegalArgumentException("Invalid endpoint URL format.");
        }

        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.isBlank()) {
            throw new IllegalArgumentException("Endpoint URL must include a valid host.");
        }
        if (uri.getUserInfo() != null) {
            throw new IllegalArgumentException("Endpoint URL must not include embedded credentials.");
        }
        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            throw new IllegalArgumentException("Endpoint URL port must be between 1 and 65535.");
        }

        boolean isLoopbackHost = LOCAL_HOSTS.contains(host);
        if (isLoopbackHost) {
            if (!allowLoopbackHttp) {
                throw new IllegalArgumentException("Localhost URLs are only allowed for Local / Custom endpoints.");
            }
            if (!scheme.equals("http") && !scheme.equals("https")) {
                throw new IllegalArgumentException("Local URL must use http:// or https://.");
            }
            return uri;
        }

        if (!scheme.equals("https")) {
            throw new IllegalArgumentException("Remote endpoints must use https://.");
        }

        if (!allowPrivateEndpoints) {
            // Reject obfuscated single-integer/hex/octal IPv4 literals (e.g. 2852039166, 0xa9fea9fe, 127.1)
            if (isObfuscatedIpv4(host)) {
                throw new IllegalArgumentException("Endpoint host is not permitted for security reasons.");
            }
            // Resolve ALL DNS answers to stop DNS-to-private-IP / nip.io / metadata SSRF bypasses
            if (isBlockedHostOrResolvedIp(host)) {
                throw new IllegalArgumentException("Endpoint host is not permitted for security reasons.");
            }
        }
        return uri;
    }

    private static boolean isObfuscatedIpv4(String host) {
        if (host.matches("0x[0-9a-f]+") || host.matches("\\d+")) {
            return true;
        }
        String[] parts = host.split("\\.");
        if (parts.length >= 2 && parts.length <= 4) {
            boolean allNumericLike = true;
            for (String p : parts) {
                if (!p.matches("(0x[0-9a-f]+|\\d+)")) {
                    allNumericLike = false;
                    break;
                }
            }
            if (allNumericLike && parts.length < 4) {
                return true;
            }
            if (allNumericLike) {
                for (String p : parts) {
                    if (p.startsWith("0x") || (p.length() > 1 && p.startsWith("0"))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isBlockedHostOrResolvedIp(String host) {
        String clean = host.replace("[", "").replace("]", "");
        if (clean.endsWith(".internal") || clean.endsWith(".local") || clean.endsWith(".localhost")) {
            return true;
        }
        if (clean.equals("metadata.google.internal") || clean.equals("0.0.0.0")) {
            return true;
        }
        try {
            InetAddress[] addresses = InetAddress.getAllByName(clean);
            if (addresses.length == 0) {
                return true;
            }
            for (InetAddress addr : addresses) {
                if (isPrivateOrReserved(addr)) {
                    return true;
                }
            }
            return false;
        } catch (Exception ex) {
            // Fail closed on unresolvable hostnames to prevent blind SSRF probes
            return true;
        }
    }

    private static boolean isPrivateOrReserved(InetAddress addr) {
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] b = addr.getAddress();
        if (b.length == 4) {
            int o0 = b[0] & 0xFF;
            int o1 = b[1] & 0xFF;
            // CGNAT 100.64.0.0/10
            if (o0 == 100 && o1 >= 64 && o1 <= 127) return true;
            // 0.0.0.0/8, 198.18.0.0/15 benchmarking, 240.0.0.0/4 reserved
            if (o0 == 0 || (o0 == 198 && (o1 == 18 || o1 == 19)) || o0 >= 240) return true;
        } else if (b.length == 16) {
            // IPv6 Unique Local Address fc00::/7
            int first = b[0] & 0xFF;
            if ((first & 0xFE) == 0xFC) return true;
        }
        return false;
    }
}

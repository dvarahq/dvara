/*
 * Copyright 2026 DVARA Labs, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.dvarahq.gateway.core.aws;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * AWS Signature Version 4, with no SDK. The one signer of the paid build: the CloudWatch SIEM exporter and
 * the MCP and A2A upstreams behind IAM both use it.
 *
 * <p>The canonical request, the string to sign and the derived key are computed as AWS documents them, for every
 * service but S3: each path segment is encoded again (the path on the wire is already encoded once), the path is
 * normalized, the query is decoded and encoded again and sorted, header values are trimmed and runs of spaces folded.
 * {@code AwsSigV4SignerTest} checks it against every header-signing case of AWS's published SigV4 test suite.</p>
 *
 * <p>The payload is always hashed: {@code UNSIGNED-PAYLOAD} is never sent.</p>
 *
 * <p>The gateway image ships no AWS SDK. The SDK's signer and credential chain would add about 5 MiB of jars and a
 * second HTTP client, for one algorithm that fits here.</p>
 */
public final class AwsSigV4Signer {

    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private static final String ALGORITHM = "AWS4-HMAC-SHA256";

    private AwsSigV4Signer() {
    }

    /** AWS credentials. The secret and the session token never appear in {@link #toString()}. */
    public record Credentials(String accessKeyId, String secretAccessKey, String sessionToken) {

        /** An access key id as AWS issues them: upper-case letters and digits. */
        private static final Pattern ACCESS_KEY_ID = Pattern.compile("[A-Z0-9]{16,128}");

        private static final ObjectMapper JSON = new ObjectMapper();

        /** The credentials, or null when either key is blank. */
        public static Credentials of(String accessKeyId, String secretAccessKey, String sessionToken) {
            if (blank(accessKeyId) || blank(secretAccessKey)) {
                return null;
            }
            return new Credentials(accessKeyId.trim(), secretAccessKey.trim(), blank(sessionToken) ? null : sessionToken.trim());
        }

        /** From {@code AWS_ACCESS_KEY_ID}, {@code AWS_SECRET_ACCESS_KEY} and {@code AWS_SESSION_TOKEN}, or null. */
        public static Credentials fromEnvironment() {
            return of(System.getenv("AWS_ACCESS_KEY_ID"), System.getenv("AWS_SECRET_ACCESS_KEY"),
                    System.getenv("AWS_SESSION_TOKEN"));
        }

        /**
         * Reads a stored credential's value. Two forms are accepted: JSON with {@code accessKeyId},
         * {@code secretAccessKey} and an optional {@code sessionToken} (any letter case, so the {@code Credentials}
         * object {@code aws sts} prints works, alone or wrapped), or {@code ACCESS_KEY_ID:SECRET[:SESSION_TOKEN]}.
         *
         * @return the credentials, or null when the value is not one of these. The reason is never the value.
         */
        public static Credentials parse(String value) {
            if (blank(value)) {
                return null;
            }
            String text = value.strip();
            Credentials parsed = text.startsWith("{") ? fromJson(text) : fromColons(text);
            return parsed != null && parsed.wellFormed() ? parsed : null;
        }

        private static Credentials fromJson(String text) {
            try {
                JsonNode node = JSON.readTree(text);
                JsonNode inner = field(node, "credentials");
                if (inner != null && inner.isObject()) {
                    node = inner;
                }
                return of(text(field(node, "accessKeyId")), text(field(node, "secretAccessKey")),
                        text(field(node, "sessionToken")));
            } catch (Exception e) {
                return null;
            }
        }

        private static JsonNode field(JsonNode node, String name) {
            if (node == null || !node.isObject()) {
                return null;
            }
            var names = node.fieldNames();
            while (names.hasNext()) {
                String candidate = names.next();
                if (candidate.equalsIgnoreCase(name)) {
                    return node.get(candidate);
                }
            }
            return null;
        }

        private static String text(JsonNode node) {
            return node != null && node.isTextual() ? node.asText() : null;
        }

        private static Credentials fromColons(String text) {
            String[] parts = text.split(":", -1);
            if (parts.length < 2 || parts.length > 3) {
                return null;
            }
            return of(parts[0], parts[1], parts.length == 3 ? parts[2] : null);
        }

        private boolean wellFormed() {
            return ACCESS_KEY_ID.matcher(accessKeyId).matches() && printable(secretAccessKey)
                    && (sessionToken == null || printable(sessionToken));
        }

        private static boolean printable(String s) {
            return !s.isEmpty() && s.chars().allMatch(c -> c > 0x20 && c < 0x7f);
        }

        @Override
        public String toString() {
            return "Credentials[accessKeyId=" + accessKeyId + ", secretAccessKey=***"
                    + (sessionToken != null ? ", sessionToken=***" : "") + "]";
        }
    }

    /**
     * One request to sign, as it goes on the wire.
     *
     * @param rawPath  the path, percent-encoded as sent; null or empty is {@code /}
     * @param rawQuery the query, percent-encoded as sent, without {@code ?}; null is none
     * @param host     the {@code Host} header: the host, and the port when it is not the scheme's default
     * @param headers  the request's headers, in order, names in any case; repeated names allowed
     * @param body     the body; null is empty
     */
    public record Request(String method, String rawPath, String rawQuery, String host,
                          List<Map.Entry<String, String>> headers, byte[] body) {
    }

    /** What signing produced; {@link #headers} are the ones to add to the request. */
    public record Signed(String canonicalRequest, String stringToSign, String signature, String signedHeaders,
                         Map<String, String> headers) {

        @Override
        public String toString() {
            return "Signed[signedHeaders=" + signedHeaders + "]";
        }
    }

    /**
     * Signs one request.
     *
     * @param normalizePath   remove {@code .} and {@code ..} segments and empty segments, as every service but S3
     *                        expects
     * @param signHeader      which of the request's headers are signed, by lower-case name; {@code host},
     *                        {@code x-amz-date} and {@code x-amz-security-token} always are
     * @param contentSha256   also send and sign {@code x-amz-content-sha256}
     */
    public static Signed sign(Request request, Credentials credentials, String region, String service, Instant now,
                              boolean normalizePath, Predicate<String> signHeader, boolean contentSha256) {
        String amzDate = AMZ_DATE.format(now);
        String date = amzDate.substring(0, 8);
        String payloadHash = hex(sha256(request.body()));

        TreeMap<String, List<String>> canonical = new TreeMap<>();
        if (request.headers() != null) {
            for (Map.Entry<String, String> header : request.headers()) {
                String name = header.getKey().toLowerCase(Locale.ROOT).trim();
                if (name.equals("host") || name.equals("x-amz-date") || name.equals("x-amz-security-token")
                        || name.equals("authorization") || !signHeader.test(name)) {
                    continue;
                }
                canonical.computeIfAbsent(name, k -> new ArrayList<>()).add(foldSpaces(header.getValue()));
            }
        }
        canonical.put("host", List.of(request.host()));
        canonical.put("x-amz-date", List.of(amzDate));
        if (contentSha256) {
            canonical.put("x-amz-content-sha256", List.of(payloadHash));
        }
        if (credentials.sessionToken() != null) {
            canonical.put("x-amz-security-token", List.of(credentials.sessionToken()));
        }
        String canonicalHeaders = canonical.entrySet().stream()
                .map(e -> e.getKey() + ":" + String.join(",", e.getValue()) + "\n")
                .collect(Collectors.joining());
        String signedHeaders = String.join(";", canonical.keySet());

        String canonicalRequest = request.method().toUpperCase(Locale.ROOT) + "\n"
                + canonicalPath(request.rawPath(), normalizePath) + "\n"
                + canonicalQuery(request.rawQuery()) + "\n"
                + canonicalHeaders + "\n"
                + signedHeaders + "\n"
                + payloadHash;
        String scope = date + "/" + region + "/" + service + "/aws4_request";
        String stringToSign = ALGORITHM + "\n" + amzDate + "\n" + scope + "\n"
                + hex(sha256(canonicalRequest.getBytes(StandardCharsets.UTF_8)));

        byte[] key = hmac(("AWS4" + credentials.secretAccessKey()).getBytes(StandardCharsets.UTF_8), date);
        key = hmac(key, region);
        key = hmac(key, service);
        key = hmac(key, "aws4_request");
        String signature = hex(hmac(key, stringToSign));

        Map<String, String> added = new LinkedHashMap<>();
        added.put("X-Amz-Date", amzDate);
        if (contentSha256) {
            added.put("X-Amz-Content-Sha256", payloadHash);
        }
        if (credentials.sessionToken() != null) {
            added.put("X-Amz-Security-Token", credentials.sessionToken());
        }
        added.put("Authorization", ALGORITHM + " Credential=" + credentials.accessKeyId() + "/" + scope
                + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature);
        return new Signed(canonicalRequest, stringToSign, signature, signedHeaders, added);
    }

    /**
     * Signs one request, signing every header given (the original form, kept for the CloudWatch exporter).
     *
     * @param headers the headers to sign besides {@code host} and {@code x-amz-date}, which are added here
     * @return the headers to add to the request: {@code X-Amz-Date}, {@code X-Amz-Security-Token} when there is a
     *         session token, and {@code Authorization}
     */
    public static Map<String, String> sign(String method, URI uri, Map<String, String> headers, byte[] payload,
                                           Credentials credentials, String region, String service, Instant now) {
        Request request = new Request(method, uri.getRawPath(), uri.getRawQuery(), hostHeader(uri),
                new ArrayList<>(headers.entrySet()), payload);
        return sign(request, credentials, region, service, now, true, name -> true, false).headers();
    }

    /** The {@code Host} header for a URI: the host, with the port only when it is not the scheme's default. */
    public static String hostHeader(URI uri) {
        int port = uri.getPort();
        boolean defaultPort = port == -1
                || ("https".equalsIgnoreCase(uri.getScheme()) && port == 443)
                || ("http".equalsIgnoreCase(uri.getScheme()) && port == 80);
        return defaultPort ? uri.getHost() : uri.getHost() + ":" + port;
    }

    /** The path, normalized when asked, each segment encoded again. */
    static String canonicalPath(String rawPath, boolean normalize) {
        String path = rawPath == null || rawPath.isEmpty() ? "/" : rawPath;
        if (normalize) {
            Deque<String> kept = new ArrayDeque<>();
            for (String segment : path.split("/")) {
                if (segment.isEmpty() || segment.equals(".")) {
                    continue;
                }
                if (segment.equals("..")) {
                    kept.pollLast();
                } else {
                    kept.addLast(segment);
                }
            }
            boolean trailing = path.endsWith("/") && !kept.isEmpty();
            path = "/" + String.join("/", kept) + (trailing ? "/" : "");
        }
        StringBuilder out = new StringBuilder();
        for (String piece : path.split("(?=/)|(?<=/)")) {
            out.append(piece.equals("/") ? "/" : encode(piece));
        }
        return out.toString();
    }

    /** The query: each name and value decoded as sent, encoded as AWS asks, sorted by name then value. */
    static String canonicalQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return "";
        }
        List<String[]> pairs = new ArrayList<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String name = eq < 0 ? pair : pair.substring(0, eq);
            String value = eq < 0 ? "" : pair.substring(eq + 1);
            pairs.add(new String[] {encode(percentDecode(name)), encode(percentDecode(value))});
        }
        pairs.sort((a, b) -> a[0].equals(b[0]) ? a[1].compareTo(b[1]) : a[0].compareTo(b[0]));
        return pairs.stream().map(p -> p[0] + "=" + p[1]).collect(Collectors.joining("&"));
    }

    /** RFC 3986 encoding as SigV4 asks: unreserved characters kept, every other byte as upper-case {@code %XX}. */
    static String encode(String value) {
        StringBuilder out = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~') {
                out.append((char) c);
            } else {
                out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
            }
        }
        return out.toString();
    }

    /** Decodes {@code %XX} only; {@code +} stays {@code +}, as in a URI. A malformed escape is kept as it is. */
    static String percentDecode(String value) {
        if (value.indexOf('%') < 0) {
            return value;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] == '%' && i + 2 < bytes.length
                    && Character.digit(bytes[i + 1], 16) >= 0 && Character.digit(bytes[i + 2], 16) >= 0) {
                out.write((Character.digit(bytes[i + 1], 16) << 4) | Character.digit(bytes[i + 2], 16));
                i += 2;
            } else {
                out.write(bytes[i]);
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    /** A header value trimmed, with each run of spaces, tabs and line breaks folded to one space. */
    static String foldSpaces(String value) {
        return value == null ? "" : value.strip().replaceAll("\\s+", " ");
    }

    /** SHA-256 of {@code data}; null is empty. */
    public static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data == null ? new byte[0] : data);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 is unavailable", e);
        }
    }

    /** Lower-case hex. */
    public static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}

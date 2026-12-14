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

import com.sun.net.httpserver.Filter;
import com.sun.net.httpserver.HttpExchange;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks a SigV4 signature as an AWS service does, for tests: a second, deliberately plain implementation that
 * shares no code with {@link AwsSigV4Signer}, so a test against it does not check the signer with itself. It works
 * from the request as the server received it: the raw path and query, the headers the signature names, the body
 * bytes. A signature more than five minutes from the server's clock is refused, as AWS refuses it.
 *
 * <p>{@link #filter} puts it in front of any {@code com.sun.net.httpserver} handler: each request is checked and
 * recorded; a bad one is answered 403 with the server's {@code Date}, as AWS answers, unless the filter only records.
 */
public final class SigV4Verifier {

    private static final Pattern AUTH = Pattern.compile(
            "AWS4-HMAC-SHA256 Credential=([^/]+)/(\\d{8})/([^/]+)/([^/]+)/aws4_request, "
                    + "SignedHeaders=([^,]+), Signature=([0-9a-f]{64})");
    private static final DateTimeFormatter AMZ = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC);

    /** One checked request. */
    public record Checked(String method, String path, String query, boolean valid, String reason, String accessKeyId,
                          List<String> signedHeaders, String sessionToken, Map<String, List<String>> headers) {
        public String header(String name) {
            return headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(name))
                    .map(e -> e.getValue().getFirst()).findFirst().orElse(null);
        }
    }

    private final Map<String, String> secrets;
    private final String region;
    private final String service;
    private final Supplier<Instant> clock;

    /** What every request was found to be, in order. */
    public final List<Checked> checked = new CopyOnWriteArrayList<>();

    /** Refuse a bad signature with 403 (true, as AWS does) or only record it (false). */
    public volatile boolean enforce = true;

    /**
     * @param secrets the secret access key of each access key id the server knows
     * @param clock   the server's clock
     */
    public SigV4Verifier(Map<String, String> secrets, String region, String service, Supplier<Instant> clock) {
        this.secrets = secrets;
        this.region = region;
        this.service = service;
        this.clock = clock;
    }

    /** Checks each request before {@code chain} sees it; the body is read here and handed on unchanged. */
    public Filter filter() {
        return new Filter() {
            @Override
            public void doFilter(HttpExchange exchange, Chain chain) throws IOException {
                byte[] body = exchange.getRequestBody().readAllBytes();
                Checked result = check(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                        exchange.getRequestURI().getRawQuery(), exchange.getRequestHeaders(), body);
                checked.add(result);
                if (enforce && !result.valid()) {
                    byte[] answer = ("{\"message\":\"" + result.reason() + "\"}").getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.getResponseHeaders().add("Date",
                            DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.ofInstant(clock.get(),
                                    ZoneOffset.UTC)));
                    exchange.sendResponseHeaders(403, answer.length);
                    exchange.getResponseBody().write(answer);
                    exchange.close();
                    return;
                }
                exchange.setStreams(new ByteArrayInputStream(body), null);
                chain.doFilter(exchange);
            }

            @Override
            public String description() {
                return "SigV4 verifier";
            }
        };
    }

    /** Whether every request so far carried a valid signature, and there was at least one. */
    public boolean allValid() {
        return !checked.isEmpty() && checked.stream().allMatch(Checked::valid);
    }

    /** Checks one request as received. */
    public Checked check(String method, String rawPath, String rawQuery, Map<String, List<String>> headers,
                         byte[] body) {
        Map<String, List<String>> lower = new TreeMap<>();
        headers.forEach((k, v) -> lower.put(k.toLowerCase(Locale.ROOT), v));
        String authorization = first(lower, "authorization");
        String token = first(lower, "x-amz-security-token");
        if (authorization == null) {
            return new Checked(method, rawPath, rawQuery, false, "missing Authorization", null, List.of(), token,
                    headers);
        }
        Matcher m = AUTH.matcher(authorization);
        if (!m.matches()) {
            return new Checked(method, rawPath, rawQuery, false, "not a SigV4 Authorization", null, List.of(), token,
                    headers);
        }
        String keyId = m.group(1);
        List<String> signed = List.of(m.group(5).split(";"));
        String amzDate = first(lower, "x-amz-date");
        String secret = secrets.get(keyId);
        String reason = null;
        if (secret == null) {
            reason = "unknown access key";
        } else if (amzDate == null || !signed.contains("x-amz-date") || !signed.contains("host")) {
            reason = "host and x-amz-date must be signed";
        } else if (!m.group(2).equals(amzDate.substring(0, 8)) || !region.equals(m.group(3))
                || !service.equals(m.group(4))) {
            reason = "wrong credential scope";
        } else if (Duration.between(Instant.from(AMZ.parse(amzDate)), clock.get()).abs()
                .compareTo(Duration.ofMinutes(5)) > 0) {
            reason = "Signature expired: the request time is too skewed";
        } else if (token != null && !signed.contains("x-amz-security-token")) {
            reason = "the session token must be signed";
        } else {
            StringBuilder canonical = new StringBuilder();
            canonical.append(method).append('\n').append(path(rawPath)).append('\n').append(query(rawQuery))
                    .append('\n');
            for (String name : signed) {
                List<String> values = lower.get(name);
                if (values == null) {
                    reason = "signed header " + name + " is missing";
                    break;
                }
                List<String> folded = new ArrayList<>();
                values.forEach(v -> folded.add(v.strip().replaceAll("\\s+", " ")));
                canonical.append(name).append(':').append(String.join(",", folded)).append('\n');
            }
            if (reason == null) {
                canonical.append('\n').append(String.join(";", signed)).append('\n').append(hex(sha(body)));
                String scope = amzDate.substring(0, 8) + "/" + region + "/" + service + "/aws4_request";
                String toSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + scope + "\n"
                        + hex(sha(canonical.toString().getBytes(StandardCharsets.UTF_8)));
                byte[] k = mac(("AWS4" + secret).getBytes(StandardCharsets.UTF_8), amzDate.substring(0, 8));
                k = mac(k, region);
                k = mac(k, service);
                k = mac(k, "aws4_request");
                if (!hex(mac(k, toSign)).equals(m.group(6))) {
                    reason = "The request signature we calculated does not match the signature you provided";
                }
            }
        }
        return new Checked(method, rawPath, rawQuery, reason == null, reason, keyId, signed, token, headers);
    }

    /** Each segment of the path as received, encoded once more (every service but S3). */
    private static String path(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "/";
        }
        StringBuilder out = new StringBuilder();
        for (String piece : raw.split("(?=/)|(?<=/)")) {
            out.append(piece.equals("/") ? "/" : encode(piece));
        }
        return out.toString();
    }

    private static String query(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        TreeMap<String, List<String>> params = new TreeMap<>();
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String name = URLDecoder.decode((eq < 0 ? pair : pair.substring(0, eq)).replace("+", "%2B"),
                    StandardCharsets.UTF_8);
            String value = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1).replace("+", "%2B"),
                    StandardCharsets.UTF_8);
            params.computeIfAbsent(encode(name), x -> new ArrayList<>()).add(encode(value));
        }
        List<String> out = new ArrayList<>();
        params.forEach((name, values) -> values.stream().sorted().forEach(v -> out.add(name + "=" + v)));
        return String.join("&", out);
    }

    private static String encode(String s) {
        StringBuilder out = new StringBuilder();
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xff);
            if (Character.isLetterOrDigit(c) && c < 128 || c == '-' || c == '_' || c == '.' || c == '~') {
                out.append(c);
            } else {
                out.append(String.format("%%%02X", b & 0xff));
            }
        }
        return out.toString();
    }

    private static String first(Map<String, List<String>> headers, String name) {
        List<String> values = headers.get(name);
        return values == null || values.isEmpty() ? null : values.getFirst();
    }

    private static byte[] sha(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] mac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }
}

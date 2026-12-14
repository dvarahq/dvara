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
package com.dvarahq.gateway.core.oauth;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A local OAuth 2.0 token endpoint for tests: it issues a new access token on each client credentials request
 * ({@code token-1}, {@code token-2}, ...), keeps what each request carried, and can be told to refuse, answer slowly
 * or answer with something that is not a usable token. Listens on loopback over plain HTTP, which only a test egress
 * check lets the token client use.
 *
 * <p>A token exchange request (RFC 8693 grant) is answered with a JWT ({@code exchanged-N} as its {@code jti})
 * whose {@code sub} is the subject token's own {@code sub} when it is a JWT (else the subject token itself), whose
 * {@code act.sub} is the client id, and whose {@code aud} is the audience asked for. {@link #exchangeFormat} and
 * {@link #exchangeScope} change the answer; {@link #error} names the OAuth error of a refusal.
 */
public final class StubTokenEndpoint implements AutoCloseable {

    /** One request the endpoint received. */
    public record Received(String authorization, Map<String, String> form) {
    }

    public final List<Received> received = new CopyOnWriteArrayList<>();
    private final AtomicInteger issued = new AtomicInteger();
    private final HttpServer server;

    /** The status to answer with; 200 issues a token. */
    public volatile int status = 200;
    /** The token lifetime to report, in seconds; null leaves {@code expires_in} out. */
    public volatile Long expiresIn = 3600L;
    /** The token type to report. */
    public volatile String tokenType = "Bearer";
    /** When set, the whole body to answer with instead of a token. */
    public volatile String body;
    /** How long to wait before answering, in milliseconds. */
    public volatile long delayMillis;
    /** The OAuth {@code error} code of a refusal (any status other than 200). */
    public volatile String error = "invalid_client";
    /** What a token exchange issues: {@code jwt} (with {@code act}), {@code jwt-no-act} or {@code opaque}. */
    public volatile String exchangeFormat = "jwt";
    /** The {@code scope} a token exchange answers with; null leaves it out. */
    public volatile String exchangeScope;
    /** The {@code issued_token_type} a token exchange answers with. */
    public volatile String issuedTokenType = "urn:ietf:params:oauth:token-type:access_token";
    /** Every token this endpoint issued, in order. */
    public final List<String> issuedTokens = new CopyOnWriteArrayList<>();

    public StubTokenEndpoint() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/oauth/token", exchange -> {
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            received.add(new Received(exchange.getRequestHeaders().getFirst("Authorization"), parse(raw)));
            if (delayMillis > 0) {
                try {
                    Thread.sleep(delayMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            String answer;
            if (body != null) {
                answer = body;
            } else if (status != 200) {
                answer = "{\"error\":\"" + error + "\",\"error_description\":\"bad secret s3cr3t\"}";
            } else if (TOKEN_EXCHANGE.equals(received.getLast().form().get("grant_type"))) {
                answer = exchangeAnswer(received.getLast());
            } else {
                String token = "token-" + issued.incrementAndGet();
                issuedTokens.add(token);
                answer = "{\"access_token\":\"" + token + "\",\"token_type\":\"" + tokenType
                        + "\"" + (expiresIn != null ? ",\"expires_in\":" + expiresIn : "") + "}";
            }
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    /** The RFC 8693 grant type. */
    public static final String TOKEN_EXCHANGE = "urn:ietf:params:oauth:grant-type:token-exchange";

    private String exchangeAnswer(Received request) {
        int n = issued.incrementAndGet();
        String subject = request.form().get("subject_token");
        String sub = subject;
        String[] parts = subject == null ? new String[0] : subject.split("\\.");
        if (parts.length == 3) {
            String json = new String(java.util.Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"sub\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
            if (m.find()) {
                sub = m.group(1);
            }
        }
        String clientId = request.form().get("client_id");
        if (clientId == null && request.authorization() != null && request.authorization().startsWith("Basic ")) {
            String pair = new String(java.util.Base64.getDecoder().decode(request.authorization().substring(6)),
                    StandardCharsets.UTF_8);
            clientId = pair.substring(0, pair.indexOf(':'));
        }
        String token;
        if ("opaque".equals(exchangeFormat)) {
            token = "exchanged-" + n;
        } else {
            String audience = request.form().get("audience");
            String claims = "{\"jti\":\"exchanged-" + n + "\",\"sub\":\"" + sub + "\""
                    + (audience != null ? ",\"aud\":\"" + audience + "\"" : "")
                    + ("jwt-no-act".equals(exchangeFormat) ? "" : ",\"act\":{\"sub\":\"" + clientId + "\"}") + "}";
            token = jwt(claims);
        }
        issuedTokens.add(token);
        return "{\"access_token\":\"" + token + "\",\"token_type\":\"" + tokenType + "\",\"issued_token_type\":\""
                + issuedTokenType + "\"" + (expiresIn != null ? ",\"expires_in\":" + expiresIn : "")
                + (exchangeScope != null ? ",\"scope\":\"" + exchangeScope + "\"" : "") + "}";
    }

    /** An unsigned JWT with these claims: enough for the gateway, which reads an issued token and never verifies it. */
    public static String jwt(String claimsJson) {
        java.util.Base64.Encoder b64 = java.util.Base64.getUrlEncoder().withoutPadding();
        return b64.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + b64.encodeToString(claimsJson.getBytes(StandardCharsets.UTF_8)) + ".c2ln";
    }

    /** The token URL, {@code http://127.0.0.1:<port>/oauth/token}. */
    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/oauth/token";
    }

    /** How many tokens were requested. */
    public int requests() {
        return received.size();
    }

    /** The last request. */
    public Received last() {
        return received.getLast();
    }

    private static Map<String, String> parse(String form) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String pair : form.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String value = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            out.put(key, value);
        }
        return out;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}

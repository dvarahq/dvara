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

import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.gateway.core.net.EgressGuardedHttp;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import com.fasterxml.jackson.core.type.TypeReference;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Obtains OAuth 2.0 access tokens for MCP servers and A2A agents with the client credentials grant, and keeps
 * each one in memory until shortly before it expires.
 *
 * <ul>
 *   <li><b>Where tokens live.</b> In this object, on this pod, keyed by a SHA-256 of the owner (workspace and server or
 *   agent), the token URL, the client, the scopes, the audience, the resource and the client secret. A token is never
 *   stored, logged, audited or exported; records carry its fingerprint. A rotated client secret is a new key, so the
 *   next call asks for a new token. Each pod asks for its own token: a client credentials token can be obtained by any
 *   pod at any time, so there is nothing to share across the cluster.</li>
 *   <li><b>Expiry.</b> A token is used until {@code expires_in} minus the skew. One that does not say when it
 *   expires is kept for {@link #DEFAULT_LIFETIME}. One that expires within the skew is used once and not kept.</li>
 *   <li><b>One request at a time.</b> Calls for the same key wait for the one request in flight, so a burst of calls
 *   after expiry asks the token endpoint once.</li>
 *   <li><b>Fail closed.</b> Any failure is a {@link Failure}; the caller refuses the call. There is no fallback to a
 *   stored token or to the caller's own token.</li>
 *   <li><b>The endpoint.</b> {@code https://} only, address-checked like every call to a registered upstream
 *   ({@link RegisteredUpstreamEgress}), no redirects. A test context's egress check lets a plain {@code http://} test
 *   server on loopback through; nothing else does.</li>
 * </ul>
 */
public class UpstreamOAuthTokenClient {

    private static final Logger log = LoggerFactory.getLogger(UpstreamOAuthTokenClient.class);

    /** How long a token that does not say when it expires is kept. */
    public static final Duration DEFAULT_LIFETIME = Duration.ofSeconds(60);

    /** The most of a token endpoint's answer that is read. */
    static final int MAX_RESPONSE_BYTES = 64 * 1024;

    /** The longest access token accepted. */
    static final int MAX_TOKEN_LENGTH = 8192;

    /** Past this many keys, expired tokens are dropped before a new one is kept. */
    static final int PRUNE_AT = 10_000;

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    /** What a call for a token gives back. */
    public sealed interface Outcome permits Token, Exchanged, Failure {
    }

    /**
     * A token the authorization server issued in exchange for the caller's, to send in place of it.
     *
     * @param audit what the call is recorded as; never a token
     */
    public record Exchanged(String accessToken, TokenExchangeAudit audit) implements Outcome {
        @Override
        public String toString() {
            return "Exchanged[audit=" + audit + "]";   // never the token
        }
    }

    /**
     * A token to send.
     *
     * @param cached whether it came from memory rather than from the token endpoint just now
     */
    public record Token(String accessToken, Instant expiresAt, boolean cached) implements Outcome {
        @Override
        public String toString() {
            return "Token[expiresAt=" + expiresAt + ", cached=" + cached + "]";   // never the token
        }
    }

    /**
     * No token: the call must be refused.
     *
     * @param reason  a short, stable reason for the audit record, such as {@code token_endpoint_status}
     * @param message plain words for the caller and the log; never a secret, a token or the endpoint's answer
     */
    public record Failure(String reason, String message) implements Outcome {
    }

    private record Cached(String accessToken, Instant expiresAt) {
    }

    /** An exchanged token kept in memory, with what its records say. */
    private record CachedExchange(String accessToken, TokenExchangeAudit audit) {
    }

    /** The RFC 8693 grant type. */
    public static final String TOKEN_EXCHANGE_GRANT = "urn:ietf:params:oauth:grant-type:token-exchange";

    /** The JWT bearer grant Entra's on-behalf-of flow uses (RFC 7523), with requested_token_use=on_behalf_of. */
    public static final String JWT_BEARER_GRANT = "urn:ietf:params:oauth:grant-type:jwt-bearer";

    /** The default most exchanged tokens kept per pod; the least recently used goes first. */
    public static final int DEFAULT_EXCHANGE_CACHE_SIZE = 10_000;

    /** A fixed set of locks shared by key, so a burst for one key asks once without a lock object per caller kept forever. */
    private static final int EXCHANGE_LOCK_STRIPES = 64;

    private final EgressGuardedHttp http;
    private final boolean loopbackHttpAllowed;

    /**
     * Plain {@code http://} token URLs an operator listed by hand ({@code dvara.upstream-oauth.plaintext-token-urls}),
     * such as the control plane's own token endpoint inside a Compose or cluster network. Exact match; empty by default.
     */
    private volatile java.util.Set<String> plaintextTokenUrls = java.util.Set.of();
    private final Duration skew;
    private final Clock clock;
    private final ConcurrentHashMap<String, Cached> tokens = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ReentrantLock> inFlight = new ConcurrentHashMap<>();
    private final Map<String, CachedExchange> exchanged;
    private final ReentrantLock[] exchangeLocks = new ReentrantLock[EXCHANGE_LOCK_STRIPES];

    public UpstreamOAuthTokenClient(RegisteredUpstreamEgress egress, Duration connectTimeout, Duration readTimeout,
                                    Duration skew, Clock clock) {
        this(egress, connectTimeout, readTimeout, skew, clock, DEFAULT_EXCHANGE_CACHE_SIZE);
    }

    /**
     * @param exchangeCacheSize the most exchanged tokens kept; at least 1
     */
    public UpstreamOAuthTokenClient(RegisteredUpstreamEgress egress, Duration connectTimeout, Duration readTimeout,
                                    Duration skew, Clock clock, int exchangeCacheSize) {
        this.http = egress.http().connectTimeout(connectTimeout).readTimeout(readTimeout).build();
        this.loopbackHttpAllowed = egress.loopbackAllowed();
        this.skew = skew;
        this.clock = clock;
        int bound = Math.max(1, exchangeCacheSize);
        this.exchanged = java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, CachedExchange> eldest) {
                return size() > bound;
            }
        });
        for (int i = 0; i < exchangeLocks.length; i++) {
            exchangeLocks[i] = new ReentrantLock();
        }
    }

    /**
     * Allows these exact {@code http://} token URLs, besides {@code https://} ones. For a token endpoint inside
     * the install's own network, such as the control plane's, never one on the internet: the client secret is sent to it.
     */
    public UpstreamOAuthTokenClient allowPlaintextTokenUrls(java.util.Collection<String> urls) {
        this.plaintextTokenUrls = urls == null ? java.util.Set.of() : urls.stream()
                .filter(u -> u != null && !u.isBlank()).map(String::trim)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        return this;
    }

    /**
     * A token for {@code owner}, from memory or from the token endpoint.
     *
     * @param owner        who the token is for, such as {@code mcp:<workspace>:<server>}; part of the key, so two
     *                     servers with the same client never share a token
     * @param clientSecret the resolved client secret; null or blank fails
     */
    public Outcome token(String owner, UpstreamOAuth oauth, String clientSecret) {
        if (oauth == null) {
            return new Failure("invalid_settings", "No OAuth settings");
        }
        List<String> problems = UpstreamOAuthRules.problems(oauth, true);
        if (!problems.isEmpty()) {
            return new Failure("invalid_settings", "The OAuth settings are not valid: " + String.join(" ", problems));
        }
        if (clientSecret == null || clientSecret.isBlank()) {
            return new Failure("client_secret_unresolved", "The OAuth client secret could not be resolved");
        }
        URI tokenUrl = URI.create(oauth.getTokenUrl().trim());
        if (!"https".equalsIgnoreCase(tokenUrl.getScheme()) && !(loopbackHttpAllowed && isLoopback(tokenUrl))
                && !plaintextTokenUrls.contains(oauth.getTokenUrl().trim())) {
            return new Failure("token_url_not_https", "The token URL must start with https://");
        }
        String key = key(owner, oauth, clientSecret);
        Token cached = fresh(key);
        if (cached != null) {
            return cached;
        }
        ReentrantLock lock = inFlight.computeIfAbsent(key, k -> new ReentrantLock());
        lock.lock();
        try {
            cached = fresh(key);   // another call may have fetched it while this one waited
            if (cached != null) {
                return cached;
            }
            Outcome fetched = fetch(tokenUrl, oauth, clientSecret);
            if (fetched instanceof Token token && token.expiresAt().minus(skew).isAfter(clock.instant())) {
                if (tokens.size() >= PRUNE_AT) {
                    Instant now = clock.instant();
                    tokens.values().removeIf(c -> !c.expiresAt().minus(skew).isAfter(now));
                }
                tokens.put(key, new Cached(token.accessToken(), token.expiresAt()));
            }
            if (fetched instanceof Failure failure) {
                log.warn("Upstream OAuth token refused: owner={} token_url={} reason={} detail={}", owner,
                        tokenUrl, failure.reason(), failure.message());
            }
            return fetched;
        } finally {
            lock.unlock();
        }
    }


    /**
     * Exchanges the caller's token for one scoped to the upstream (RFC 8693), with the gateway, authenticated as
     * the setting's client, as the actor. Kept in this pod's memory, per caller, until the earlier of the issued
     * token's expiry and the caller's token's own {@code exp} (minus the skew).
     *
     * <ul>
     *   <li><b>Per caller.</b> The key holds a SHA-256 of the caller's token and the API key id, besides the owner and
     *   the setting, so one caller's exchanged token is never served to another: not to a caller with another token,
     *   and not to another key that copied the same token. The {@code sub} claim of a token nobody verified is never
     *   part of the key, since it could be forged.</li>
     *   <li><b>Checked.</b> The answer must hold a bearer access token of type {@code access_token} or {@code jwt};
     *   a {@code scope} wider than the one asked for is refused, as is (with {@code requireActClaim}) an issued JWT
     *   with no {@code act} claim. The issued JWT is read, not verified: only the upstream can verify it.</li>
     *   <li><b>Fail closed.</b> Any failure is a {@link Failure} and nothing is sent: not the caller's token, not a
     *   stored credential. {@code invalid_grant} is reported as reason {@code invalid_grant}, so the caller can be
     *   told its token was refused (403); every other reason needs an administrator (502).</li>
     * </ul>
     *
     * @param owner        who the token is for, such as {@code mcp:<workspace>:<server>}
     * @param clientSecret the resolved client secret
     * @param subjectToken the caller's token; null or blank fails
     * @param callerKey    the caller's API key id (or another stable caller identity); part of the cache key
     */
    public Outcome exchange(String owner, UpstreamOAuth oauth, String clientSecret, String subjectToken,
                            String callerKey) {
        return exchange(owner, oauth, clientSecret, subjectToken, callerKey, java.util.Map.of());
    }

    /**
     * As {@link #exchange(String, UpstreamOAuth, String, String, String)}, with extra form parameters the
     * authorization server reads (the control plane's {@code dvara_calling_agent} and {@code dvara_calling_api_key}). They are
     * part of the cache key, so a token exchanged for one calling agent is never served to another.
     */
    public Outcome exchange(String owner, UpstreamOAuth oauth, String clientSecret, String subjectToken,
                            String callerKey, java.util.Map<String, String> extraForm) {
        java.util.Map<String, String> extra = extraForm == null ? java.util.Map.of() : new java.util.TreeMap<>(extraForm);
        if (oauth == null || !oauth.isTokenExchange()) {
            return new Failure("invalid_settings", "No token exchange settings");
        }
        List<String> problems = UpstreamOAuthRules.problems(oauth, true);
        if (!problems.isEmpty()) {
            return new Failure("invalid_settings", "The OAuth settings are not valid: " + String.join(" ", problems));
        }
        if (clientSecret == null || clientSecret.isBlank()) {
            return new Failure("client_secret_unresolved", "The OAuth client secret could not be resolved");
        }
        if (subjectToken == null || subjectToken.isBlank()) {
            return new Failure("subject_token_missing", "There is no caller token to exchange");
        }
        URI tokenUrl = URI.create(oauth.getTokenUrl().trim());
        if (!"https".equalsIgnoreCase(tokenUrl.getScheme()) && !(loopbackHttpAllowed && isLoopback(tokenUrl))
                && !plaintextTokenUrls.contains(oauth.getTokenUrl().trim())) {
            return new Failure("token_url_not_https", "The token URL must start with https://");
        }
        String subjectFingerprint = TokenExchangeAudit.fingerprint(subjectToken);
        String key = exchangeKey(owner, oauth, clientSecret, subjectToken,
                (callerKey == null ? "" : callerKey) + (extra.isEmpty() ? "" : "\u0000" + extra));
        Exchanged cached = freshExchange(key);
        if (cached != null) {
            return cached;
        }
        ReentrantLock lock = exchangeLocks[Math.floorMod(key.hashCode(), exchangeLocks.length)];
        lock.lock();
        try {
            cached = freshExchange(key);   // another call may have exchanged it while this one waited
            if (cached != null) {
                return cached;
            }
            String actorToken = null;
            if (oauth.effectiveActor() == UpstreamOAuthActor.CLIENT_CREDENTIALS_TOKEN) {
                // The gateway's own client credentials token from the same client, kept like any other. No scope,
                // audience or resource: it says who the actor is, not what the upstream allows.
                UpstreamOAuth actorSetting = UpstreamOAuth.builder().grant(UpstreamOAuth.CLIENT_CREDENTIALS)
                        .tokenUrl(oauth.getTokenUrl()).clientId(oauth.getClientId())
                        .clientSecretRef(oauth.getClientSecretRef()).clientAuth(oauth.getClientAuth()).build();
                Outcome actor = token(owner + "\u0000actor", actorSetting, clientSecret);
                if (!(actor instanceof Token actorTokenOutcome)) {
                    Failure f = (Failure) actor;
                    return new Failure("actor_token_failed", "No actor token: " + f.message());
                }
                actorToken = actorTokenOutcome.accessToken();
            }
            Outcome fetched = fetchExchange(tokenUrl, oauth, clientSecret, subjectToken, actorToken,
                    subjectFingerprint, extra);
            if (fetched instanceof Exchanged ex && ex.audit().expiresAt().minus(skew).isAfter(clock.instant())) {
                exchanged.put(key, new CachedExchange(ex.accessToken(), ex.audit()));
            }
            if (fetched instanceof Failure failure) {
                log.warn("Upstream OAuth token exchange refused: owner={} token_url={} reason={} detail={} "
                        + "subject_token_fingerprint={}", owner, tokenUrl, failure.reason(), failure.message(),
                        subjectFingerprint);
            }
            return fetched;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Where the access of an authorization code connection comes from: the control plane, which holds and renews the
     * grant (owner decision, 9 December 2026). Null, the default, refuses the grant.
     */
    private volatile com.dvarahq.gateway.core.upstreamaccess.UpstreamAccessSource accessSource;

    /** The accesses of authorization code connections, kept like client credentials tokens. */
    private final ConcurrentHashMap<String, Cached> accesses = new ConcurrentHashMap<>();

    /** Sets where authorization code accesses come from; null refuses the grant. */
    public UpstreamOAuthTokenClient accessSource(com.dvarahq.gateway.core.upstreamaccess.UpstreamAccessSource source) {
        this.accessSource = source;
        return this;
    }

    /** Whether this pod can use the authorization code grant: only with the channel to the control plane. */
    public boolean authorizationCodeAvailable() {
        return accessSource != null;
    }

    /**
     * The short-lived access of an upstream connected with the authorization code grant, from this pod's memory
     * or from the control plane, which holds and renews the long-lived grant. Kept in memory until {@code expiresAt} minus the
     * skew, one request at a time per connection, never stored or logged.
     *
     * <ul>
     *   <li>{@code unavailable}: this pod has no channel to the control plane, or the control plane could not answer.</li>
     *   <li>{@code not_connected}: nobody connected the server or agent, or it was disconnected.</li>
     *   <li>{@code invalid_grant}: the authorization server refused the control plane's renewal; someone must connect it
     *   again. What this pod kept for the connection is dropped.</li>
     *   <li>{@code forbidden}: The control plane says this pod's certificate does not cover the workspace.</li>
     * </ul>
     * Any failure refuses the call; nothing is sent in place of the access.
     *
     * @param owner       who the access is for, such as {@code mcp:<workspace>:<server>}
     * @param workspaceId the workspace that owns the server or agent
     */
    public Outcome authorizationCode(String owner, String workspaceId, UpstreamOAuth oauth) {
        if (oauth == null || !oauth.isAuthorizationCode()) {
            return new Failure("invalid_settings", "No authorization code settings");
        }
        var source = accessSource;
        if (source == null) {
            return new Failure("unavailable", "This gateway has no channel to the control plane for authorization code "
                    + "connections");
        }
        String connection = oauth.getRefreshTokenRef() == null ? "" : oauth.getRefreshTokenRef().trim();
        if (connection.isEmpty()) {
            return new Failure(com.dvarahq.gateway.core.upstreamaccess.UpstreamAccess.NOT_CONNECTED,
                    "The server or agent is not connected yet: an administrator must connect it in the control plane");
        }
        List<String> scopes = oauth.getScopes() == null ? List.of()
                : oauth.getScopes().stream().filter(x -> x != null && !x.isBlank()).map(String::trim).toList();
        String key = sha256(String.join("\u0000", "authorization_code", owner == null ? "" : owner,
                workspaceId == null ? "" : workspaceId, connection, String.join(" ", scopes.stream().sorted().toList())));
        Token cached = freshAccess(key);
        if (cached != null) {
            return cached;
        }
        ReentrantLock lock = inFlight.computeIfAbsent(key, k -> new ReentrantLock());
        lock.lock();
        try {
            cached = freshAccess(key);   // another call may have asked while this one waited
            if (cached != null) {
                return cached;
            }
            var answer = source.fetch(workspaceId, connection, scopes);
            if (answer instanceof com.dvarahq.gateway.core.upstreamaccess.UpstreamAccess.Granted g) {
                String token = g.accessToken();
                if (token == null || token.isBlank() || token.length() > MAX_TOKEN_LENGTH || !printable(token)) {
                    return new Failure("unavailable", "The control plane's answer holds no usable access");
                }
                if (!scopes.isEmpty() && !scopes.containsAll(g.scopes())) {
                    return new Failure("scope_widened", "The control plane's access carries scopes that were not asked for");
                }
                Instant expiresAt = Instant.ofEpochSecond(g.expiresAt());
                if (expiresAt.minus(skew).isAfter(clock.instant())) {
                    accesses.put(key, new Cached(token, expiresAt));
                }
                return new Token(token, expiresAt, false);
            }
            var refused = (com.dvarahq.gateway.core.upstreamaccess.UpstreamAccess.Refused) answer;
            accesses.remove(key);
            String reason = refused == null || refused.reason() == null ? "unavailable" : refused.reason();
            log.warn("Upstream authorization code access refused: owner={} connection={} reason={}", owner, connection,
                    reason);
            return new Failure(reason, switch (reason) {
                case "invalid_grant" -> "The upstream refused the stored grant: connect the server or agent again in "
                        + "The control plane";
                case "not_connected" -> "The server or agent is not connected: an administrator must connect it in "
                        + "The control plane";
                case "forbidden" -> "The control plane refused this gateway the access for this workspace";
                default -> "The control plane could not give the access now";
            });
        } finally {
            lock.unlock();
        }
    }

    private Token freshAccess(String key) {
        Cached c = accesses.get(key);
        if (c == null) {
            return null;
        }
        if (!c.expiresAt().minus(skew).isAfter(clock.instant())) {
            accesses.remove(key, c);
            return null;
        }
        return new Token(c.accessToken(), c.expiresAt(), true);
    }

    /** How many exchanged tokens this pod keeps now. For tests and the bound's own check. */
    public int exchangedTokenCount() {
        return exchanged.size();
    }

    private Exchanged freshExchange(String key) {
        CachedExchange c = exchanged.get(key);
        if (c == null) {
            return null;
        }
        if (!c.audit().expiresAt().minus(skew).isAfter(clock.instant())) {
            exchanged.remove(key);
            return null;
        }
        TokenExchangeAudit a = c.audit();
        return new Exchanged(c.accessToken(), new TokenExchangeAudit(a.subjectTokenFingerprint(),
                a.issuedTokenFingerprint(), a.subject(), a.actorClientId(), a.actorSubject(), a.audience(),
                a.resource(), a.scopesRequested(), a.scopesGranted(), a.issuedTokenType(), a.tokenFormat(),
                a.expiresAt(), true));
    }

    private Outcome fetchExchange(URI tokenUrl, UpstreamOAuth oauth, String clientSecret, String subjectToken,
                                  String actorToken, String subjectFingerprint, java.util.Map<String, String> extra) {
        List<String> requested = oauth.getScopes() == null ? List.of()
                : oauth.getScopes().stream().map(String::trim).toList();
        List<String> form = new ArrayList<>();
        if (oauth.isOnBehalfOf()) {
            // Entra's on-behalf-of flow: the caller's token is the assertion, the target is named by scope.
            form.add("grant_type=" + enc(JWT_BEARER_GRANT));
            form.add("assertion=" + enc(subjectToken));
            form.add("requested_token_use=on_behalf_of");
            form.add("scope=" + enc(String.join(" ", requested)));
        } else {
            form.add("grant_type=" + enc(TOKEN_EXCHANGE_GRANT));
            form.add("subject_token=" + enc(subjectToken));
            form.add("subject_token_type=" + enc(oauth.effectiveSubjectTokenType()));
            if (actorToken != null) {
                form.add("actor_token=" + enc(actorToken));
                form.add("actor_token_type=" + enc(UpstreamOAuth.ACCESS_TOKEN_TYPE));
            }
            form.add("requested_token_type=" + enc(oauth.effectiveRequestedTokenType()));
            if (!requested.isEmpty()) {
                form.add("scope=" + enc(String.join(" ", requested)));
            }
            if (oauth.getAudience() != null && !oauth.getAudience().isBlank()) {
                form.add("audience=" + enc(oauth.getAudience().trim()));
            }
            if (oauth.getResource() != null && !oauth.getResource().isBlank()) {
                form.add("resource=" + enc(oauth.getResource().trim()));
            }
        }
        if (oauth.getIdentityProvider() == null) {
            // Parameters for the control plane's own exchange endpoint; an identity provider is never sent them.
            extra.forEach((name, value) -> {
                if (name != null && value != null && !value.isBlank()) {
                    form.add(enc(name) + "=" + enc(value));
                }
            });
        }
        HttpPost post = new HttpPost(tokenUrl);
        post.setHeader("Accept", "application/json");
        String clientId = oauth.getClientId().trim();
        if (oauth.effectiveClientAuth() == UpstreamOAuthClientAuth.CLIENT_SECRET_POST) {
            form.add("client_id=" + enc(clientId));
            form.add("client_secret=" + enc(clientSecret));
        } else {
            String pair = enc(clientId) + ":" + enc(clientSecret);
            post.setHeader("Authorization", "Basic "
                    + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8)));
        }
        post.setEntity(new StringEntity(String.join("&", form), ContentType.APPLICATION_FORM_URLENCODED));
        Instant asked = clock.instant();
        try {
            return http.client().execute(post, response -> {
                String body = read(response.getEntity() != null ? response.getEntity().getContent() : null);
                int status = response.getCode();
                if (status < 200 || status >= 300) {
                    String error = errorCode(body);
                    if ("invalid_grant".equals(error)) {
                        return new Failure("invalid_grant", "The authorization server refused the caller's token ("
                                + status + " invalid_grant)");
                    }
                    return new Failure("token_endpoint_status", "The token endpoint answered " + status
                            + (error != null ? " (" + error + ")" : ""));
                }
                return parseExchange(body, asked, oauth, requested, subjectToken, subjectFingerprint);
            });
        } catch (EgressGuardedHttp.BlockedAddressException e) {
            return new Failure("token_endpoint_refused", "The token endpoint's address is not allowed");
        } catch (IOException e) {
            if (EgressGuardedHttp.refused(e)) {
                return new Failure("token_endpoint_refused", "The token endpoint's address is not allowed");
            }
            return new Failure("token_endpoint_unreachable", "The token endpoint could not be reached ("
                    + e.getClass().getSimpleName() + ")");
        } catch (RuntimeException e) {
            return new Failure("token_endpoint_unreachable", "The token endpoint could not be reached ("
                    + e.getClass().getSimpleName() + ")");
        }
    }

    private Outcome parseExchange(String body, Instant asked, UpstreamOAuth oauth, List<String> requested,
                                  String subjectToken, String subjectFingerprint) {
        Map<String, Object> answer;
        try {
            answer = body == null ? null : JsonMapper.instance().readValue(body, MAP);
        } catch (Exception e) {
            answer = null;
        }
        if (answer == null) {
            return new Failure("token_response_invalid", "The token endpoint's answer is not JSON");
        }
        if (!(answer.get("access_token") instanceof String token) || token.isBlank()
                || token.length() > MAX_TOKEN_LENGTH || !printable(token)) {
            return new Failure("token_response_invalid", "The token endpoint's answer holds no usable access token");
        }
        // RFC 8693 section 2.2.1: token_type is required. N_A means the token is not an access token: the upstream
        // would not accept it, so it is never sent.
        if (!(answer.get("token_type") instanceof String type) || !"bearer".equalsIgnoreCase(type.trim())) {
            return new Failure("token_type_not_bearer", "The token endpoint issued a token that is not a bearer token");
        }
        String issuedType = answer.get("issued_token_type") instanceof String t ? t.trim() : null;
        if (issuedType == null && oauth.isOnBehalfOf()) {
            // The on-behalf-of answer has no issued_token_type: it is always an access token.
            issuedType = UpstreamOAuth.ACCESS_TOKEN_TYPE;
        }
        if (issuedType == null || !UpstreamOAuthRules.REQUESTED_TOKEN_TYPES.contains(issuedType)) {
            return new Failure("issued_token_type_unsupported", "The token endpoint issued a token of type "
                    + (issuedType == null ? "(none)" : safe(issuedType)) + "; an access token or a JWT is needed");
        }
        List<String> granted = null;
        if (answer.get("scope") instanceof String scope) {
            granted = java.util.Arrays.stream(scope.trim().split("\\s+")).filter(x -> !x.isEmpty()).toList();
            if (!requested.isEmpty()) {
                // Narrower is accepted, wider never: RFC 8693 lets the server answer with a different scope.
                List<String> wider = granted.stream().filter(g -> !requested.contains(g)).toList();
                if (!wider.isEmpty()) {
                    return new Failure("scope_widened", "The token endpoint granted scopes that were not asked for");
                }
            }
        }
        Map<String, Object> claims = jwtClaims(token);
        String actorSubject = null;
        if (claims != null) {
            Object act = claims.get("act");
            if (act instanceof Map<?, ?> actMap && actMap.get("sub") instanceof String sub) {
                actorSubject = safe(sub);
            }
            if (act == null && oauth.effectiveRequireActClaim()) {
                return new Failure("act_claim_missing", "The issued token does not name the gateway as the actor "
                        + "(no act claim)");
            }
        }
        Duration lifetime = DEFAULT_LIFETIME;
        Object expiresIn = answer.get("expires_in");
        if (expiresIn instanceof Number n) {
            lifetime = Duration.ofSeconds(Math.max(0, n.longValue()));
        } else if (expiresIn instanceof String s && s.trim().matches("\\d{1,10}")) {
            lifetime = Duration.ofSeconds(Long.parseLong(s.trim()));
        }
        Instant expiresAt = asked.plus(lifetime);
        // Never kept past the caller's own token: an exchanged token must not outlive the authority it came from.
        Map<String, Object> subjectClaims = jwtClaims(subjectToken);
        if (subjectClaims != null && subjectClaims.get("exp") instanceof Number exp) {
            Instant subjectExpiry = Instant.ofEpochSecond(exp.longValue());
            if (subjectExpiry.isBefore(expiresAt)) {
                expiresAt = subjectExpiry;
            }
        }
        return new Exchanged(token, new TokenExchangeAudit(subjectFingerprint, TokenExchangeAudit.fingerprint(token),
                null, oauth.getClientId().trim(), actorSubject, blankToNull(oauth.getAudience()),
                blankToNull(oauth.getResource()), requested, granted, issuedType, claims != null ? "jwt" : "opaque",
                expiresAt, false));
    }

    /** The claims of a JWT, read without verifying it; null when the token is not one. */
    static Map<String, Object> jwtClaims(String token) {
        if (token == null) {
            return null;
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || parts[1].isEmpty()) {
            return null;
        }
        try {
            byte[] json = Base64.getUrlDecoder().decode(parts[1]);
            return JsonMapper.instance().readValue(json, MAP);
        } catch (Exception e) {
            return null;
        }
    }

    /** A value from an answer, bounded and printable, for a record; never a token. */
    private static String safe(String value) {
        String v = value.length() > 256 ? value.substring(0, 256) : value;
        StringBuilder out = new StringBuilder(v.length());
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            out.append(c < 0x20 || c == 0x7f ? '?' : c);
        }
        return out.toString();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String exchangeKey(String owner, UpstreamOAuth oauth, String clientSecret, String subjectToken,
                                      String callerKey) {
        String joined = String.join("\u0000", "exchange", key(owner, oauth, clientSecret),
                callerKey == null ? "" : callerKey, oauth.effectiveActor().name(), oauth.effectiveSubjectTokenType(),
                oauth.effectiveRequestedTokenType(), String.valueOf(oauth.effectiveRequireActClaim()),
                oauth.getIdentityProvider() == null ? "" : oauth.getIdentityProvider().name(),
                sha256(subjectToken));
        return sha256(joined);
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /** Forgets the token kept for this owner and setting, so the next call asks for a new one. */
    public void invalidate(String owner, UpstreamOAuth oauth, String clientSecret) {
        if (oauth != null && clientSecret != null) {
            tokens.remove(key(owner, oauth, clientSecret));
        }
    }

    private Token fresh(String key) {
        Cached c = tokens.get(key);
        if (c == null) {
            return null;
        }
        if (!c.expiresAt().minus(skew).isAfter(clock.instant())) {
            tokens.remove(key, c);
            return null;
        }
        return new Token(c.accessToken(), c.expiresAt(), true);
    }

    private Outcome fetch(URI tokenUrl, UpstreamOAuth oauth, String clientSecret) {
        List<String> form = new ArrayList<>();
        form.add("grant_type=client_credentials");
        if (oauth.getScopes() != null && !oauth.getScopes().isEmpty()) {
            form.add("scope=" + enc(String.join(" ", oauth.getScopes().stream().map(String::trim).toList())));
        }
        if (oauth.getAudience() != null && !oauth.getAudience().isBlank()) {
            form.add("audience=" + enc(oauth.getAudience().trim()));
        }
        if (oauth.getResource() != null && !oauth.getResource().isBlank()) {
            form.add("resource=" + enc(oauth.getResource().trim()));
        }
        HttpPost post = new HttpPost(tokenUrl);
        post.setHeader("Accept", "application/json");
        String clientId = oauth.getClientId().trim();
        if (oauth.effectiveClientAuth() == UpstreamOAuthClientAuth.CLIENT_SECRET_POST) {
            form.add("client_id=" + enc(clientId));
            form.add("client_secret=" + enc(clientSecret));
        } else {
            // RFC 6749 section 2.3.1: each part form-encoded, then joined and Base64-encoded.
            String pair = enc(clientId) + ":" + enc(clientSecret);
            post.setHeader("Authorization", "Basic "
                    + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8)));
        }
        post.setEntity(new StringEntity(String.join("&", form), ContentType.APPLICATION_FORM_URLENCODED));
        Instant asked = clock.instant();
        try {
            return http.client().execute(post, response -> {
                String body = read(response.getEntity() != null ? response.getEntity().getContent() : null);
                int status = response.getCode();
                if (status < 200 || status >= 300) {
                    String error = errorCode(body);
                    return new Failure("token_endpoint_status", "The token endpoint answered " + status
                            + (error != null ? " (" + error + ")" : ""));
                }
                return parse(body, asked);
            });
        } catch (EgressGuardedHttp.BlockedAddressException e) {
            return new Failure("token_endpoint_refused", "The token endpoint's address is not allowed");
        } catch (IOException e) {
            if (EgressGuardedHttp.refused(e)) {
                return new Failure("token_endpoint_refused", "The token endpoint's address is not allowed");
            }
            return new Failure("token_endpoint_unreachable", "The token endpoint could not be reached ("
                    + e.getClass().getSimpleName() + ")");
        } catch (RuntimeException e) {
            return new Failure("token_endpoint_unreachable", "The token endpoint could not be reached ("
                    + e.getClass().getSimpleName() + ")");
        }
    }

    private Outcome parse(String body, Instant asked) {
        Map<String, Object> answer;
        try {
            answer = body == null ? null : JsonMapper.instance().readValue(body, MAP);
        } catch (Exception e) {
            answer = null;
        }
        if (answer == null) {
            return new Failure("token_response_invalid", "The token endpoint's answer is not JSON");
        }
        if (!(answer.get("access_token") instanceof String token) || token.isBlank()
                || token.length() > MAX_TOKEN_LENGTH || !printable(token)) {
            return new Failure("token_response_invalid", "The token endpoint's answer holds no usable access token");
        }
        Object type = answer.get("token_type");
        if (type != null && !(type instanceof String t && "bearer".equalsIgnoreCase(t.trim()))) {
            return new Failure("token_type_not_bearer", "The token endpoint issued a token that is not a bearer token");
        }
        Duration lifetime = DEFAULT_LIFETIME;
        Object expiresIn = answer.get("expires_in");
        if (expiresIn instanceof Number n) {
            lifetime = Duration.ofSeconds(Math.max(0, n.longValue()));
        } else if (expiresIn instanceof String s && s.trim().matches("\\d{1,10}")) {
            lifetime = Duration.ofSeconds(Long.parseLong(s.trim()));
        }
        return new Token(token, asked.plus(lifetime), false);
    }

    /**
     * The token endpoint's OAuth {@code error} code that a failure names, such as {@code invalid_client}, for a
     * record; null when the endpoint gave none (unreachable, or an answer with no code). Never the description.
     */
    public static String providerError(Failure failure) {
        if (failure == null || failure.message() == null) {
            return null;
        }
        var m = PROVIDER_ERROR.matcher(failure.message());
        return m.find() ? m.group(1) : null;
    }

    /** How {@link #fetch} and {@link #fetchExchange} write an endpoint's error code into a failure's message. */
    private static final java.util.regex.Pattern PROVIDER_ERROR =
            java.util.regex.Pattern.compile("answered \\d{3} \\(([a-z_]{1,64})\\)$");

    /** The OAuth {@code error} code of a refusal, such as {@code invalid_client}, when it is one; never the description. */
    private static String errorCode(String body) {
        try {
            Map<String, Object> answer = body == null ? null : JsonMapper.instance().readValue(body, MAP);
            if (answer != null && answer.get("error") instanceof String e && e.matches("[a-z_]{1,64}")) {
                return e;
            }
        } catch (Exception ignored) {
            // not JSON: no code to report
        }
        return null;
    }

    private static String read(InputStream in) throws IOException {
        if (in == null) {
            return null;
        }
        try (in) {
            byte[] bytes = in.readNBytes(MAX_RESPONSE_BYTES + 1);
            if (bytes.length > MAX_RESPONSE_BYTES) {
                return null;   // too long to be a token answer
            }
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static boolean isLoopback(URI url) {
        String host = url.getHost();
        if (host == null) {
            return false;
        }
        if ("localhost".equalsIgnoreCase(host)) {
            return true;
        }
        try {
            String literal = host.startsWith("[") ? host.substring(1, host.length() - 1) : host;
            return literal.matches("[0-9.]+|[0-9a-fA-F:]+") && InetAddress.getByName(literal).isLoopbackAddress();
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean printable(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x21 || c > 0x7e) {
                return false;
            }
        }
        return true;
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String key(String owner, UpstreamOAuth oauth, String clientSecret) {
        String joined = String.join("\u0000", owner == null ? "" : owner, oauth.getTokenUrl().trim(),
                oauth.getClientId().trim(), oauth.effectiveClientAuth().name(),
                oauth.getScopes() == null ? "" : String.join(" ", oauth.getScopes().stream().map(String::trim)
                        .sorted().toList()),
                oauth.getAudience() == null ? "" : oauth.getAudience().trim(),
                oauth.getResource() == null ? "" : oauth.getResource().trim().toLowerCase(Locale.ROOT),
                clientSecret);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(joined.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}

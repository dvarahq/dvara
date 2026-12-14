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
package com.dvarahq.a2a.core;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.card.A2aCardSigner;
import com.dvarahq.gateway.core.a2a.card.A2aCardSigningKey;
import com.dvarahq.gateway.core.a2a.card.A2aCardSigningKeyRepository;
import com.nimbusds.jose.jwk.ECKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Signs the Agent Card the gateway serves with the active card signing key from the config bundle, and
 * answers the gateway's key set. See {@code docs/adr/A2A-SERVED-CARD-SIGNING.md}.
 *
 * <ul>
 *   <li><b>No active key</b>: the card is served unsigned, as it did before. Nothing is logged: it is the
 *       default until an operator makes a key.</li>
 *   <li><b>A key this gateway cannot use</b> (its {@code dvara.encryption.master-password} does not decrypt it, or is
 *       not set): the card is served unsigned, never with a signature that would not verify. One WARN line and one
 *       {@code A2A_CARD_SIGNING_FAILED} event per key and reason an hour.</li>
 *   <li><b>The same card is signed once.</b> An ECDSA signature differs on every run, so a card signed on each
 *       request would change its bytes, and its {@code ETag}, every time. The signed card is kept per unsigned card,
 *       key and {@code jku} (at most {@link #CACHE_SIZE}), so a caller's {@code If-None-Match} still matches.</li>
 * </ul>
 * The decrypted private key is kept in memory only, per key id and ciphertext, and never logged.
 */
public class A2aServedCardSigning {

    private static final Logger log = LoggerFactory.getLogger(A2aServedCardSigning.class);

    static final int CACHE_SIZE = 1024;
    private static final Duration AUDIT_EVERY = Duration.ofHours(1);

    private final A2aCardSigningKeyRepository keys;
    private final String masterPassword;
    private final A2aAuditWriter auditWriter;
    private final Clock clock;
    private volatile A2aCardClearKeys clearKeys;

    private final Map<String, ECKey> decrypted = new ConcurrentHashMap<>();
    private final Map<String, Instant> lastFailureAudit = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> signed = java.util.Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Map<String, Object>> eldest) {
                    return size() > CACHE_SIZE;
                }
            });

    public A2aServedCardSigning(A2aCardSigningKeyRepository keys, String masterPassword, A2aAuditWriter auditWriter,
                                Clock clock) {
        this.keys = keys != null ? keys : A2aCardSigningKeyRepository.NONE;
        this.masterPassword = masterPassword;
        this.auditWriter = auditWriter;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /**
     * Keys this gateway holds in clear, read from a file at start. They are used first, by key id; a key not
     * among them is decrypted as before.
     */
    public void setClearKeys(A2aCardClearKeys clearKeys) {
        this.clearKeys = clearKeys;
    }

    /**
     * The card signed with the active key, in the forms {@code version}'s verifiers rebuild; the card unchanged when
     * there is no key or this gateway cannot use it.
     *
     * @param jku the absolute URL of this gateway's key set, {@code <origin>/a2a/.well-known/jwks.json}
     */
    public Map<String, Object> sign(Map<String, Object> card, String version, String jku) {
        A2aCardSigningKey active = keys.active().orElse(null);
        if (active == null) {
            return card;
        }
        ECKey key;
        A2aCardClearKeys clear = clearKeys;
        ECKey held = clear == null ? null : clear.privateKey(active.kid()).orElse(null);
        try {
            key = held != null ? held : decrypted.computeIfAbsent(active.kid() + ":" + digest(active.encryptedPrivateKey()),
                    k -> A2aCardSigner.privateKey(active, masterPassword));
        } catch (A2aCardSigner.SigningException e) {
            failed(active.kid(), e.getMessage());
            return card;
        }
        String cacheKey;
        try {
            cacheKey = active.kid() + "|" + version + "|" + jku + "|"
                    + digest(com.dvarahq.core.util.JsonMapper.instance().writeValueAsString(card));
        } catch (Exception e) {
            failed(active.kid(), "the card could not be written");
            return card;
        }
        Map<String, Object> hit = signed.get(cacheKey);
        if (hit != null) {
            return hit;
        }
        try {
            Map<String, Object> result = A2aCardSigner.sign(card, version, key, jku);
            signed.put(cacheKey, result);
            return result;
        } catch (A2aCardSigner.SigningException e) {
            failed(active.kid(), e.getMessage());
            return card;
        }
    }

    /** The key set: the public part of the active key and of keys retired less than 30 days ago. */
    public Map<String, Object> jwks() {
        List<A2aCardSigningKey> published = keys.published(clock.instant());
        return A2aCardSigner.jwks(published);
    }

    private void failed(String kid, String reason) {
        log.warn("A2A card signing key {} cannot be used on this gateway; the Agent Card is served unsigned: {}",
                kid, reason);
        String key = kid + "|" + reason;
        Instant now = clock.instant();
        Instant last = lastFailureAudit.get(key);
        if (last != null && now.isBefore(last.plus(AUDIT_EVERY))) {
            return;
        }
        lastFailureAudit.put(key, now);
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("kid", kid);
            payload.put("reason", reason);
            auditWriter.write(new AuditEvent(Ids.newId(), now, null,
                    com.dvarahq.a2a.core.audit.A2aAuditEvents.CARD_SIGNING_FAILED, payload));
        } catch (Exception e) {
            log.warn("Failed to write A2A_CARD_SIGNING_FAILED audit event: {}", e.getClass().getSimpleName());
        }
    }

    private static String digest(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(String.valueOf(s).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}

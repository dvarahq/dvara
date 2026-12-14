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
package com.dvarahq.a2a.core.delegation;

import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.gateway.core.a2a.A2aDelegationChain;
import com.dvarahq.gateway.core.a2a.A2aDelegationMode;
import com.fasterxml.jackson.core.type.TypeReference;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Signs and verifies the {@code X-Dvara-Delegation} token: base64url JSON, a dot, and a base64url
 * HMAC-SHA256 tag over the encoded JSON.
 *
 * <pre>{"v":2,"ws":"acme-travel","sid":"trip-42","chain":[{"a":"planner","s":"plan"},{"a":"budget","s":"price"}],"iat":…,"exp":…}</pre>
 *
 * <p>Format 2 keeps each hop's agent and skill apart. Format 1 wrote {@code "chain":["planner::plan",…]} and
 * split each entry at the first {@code ::}, which an agent id or skill containing {@code ::} broke. The gateway signs
 * only format 2, and still verifies format 1, as format 1 was read, until those chains expire (15 minutes).
 *
 * <p>The key, decided 2026-09-28:
 * <ol>
 *   <li>{@code dvara.a2a.delegation.signing-secret} ({@code DVARA_A2A_DELEGATION_SIGNING_SECRET}) when set, so the
 *       delegation key can rotate on its own schedule;</li>
 *   <li>otherwise {@code HMAC-SHA256(auditSecret, "dvara-a2a-delegation-v1")}. Every gateway pod already shares the
 *       audit secret, so every pod derives the same key with no new setup, and the audit secret itself is never
 *       used as this key;</li>
 *   <li>with neither, there is no key: {@link #available()} is false and the guard runs as {@code off}. The gateway
 *       never forwards an unsigned chain.</li>
 * </ol>
 *
 * <p><b>A secret anyone can read is refused.</b> A placeholder DVARA publishes (the audit secret's built-in
 * default among them) or a secret shorter than {@value #MIN_SECRET_BYTES} bytes gives a key anyone could compute, and
 * so chains anyone could forge. Such a secret gives no key: {@link #keySource()} is {@link KeySource#REFUSED} and
 * {@link #refusal()} says why. The gateway then refuses to start on a production-class profile, and runs the guard as
 * {@code off} with a WARN on a dev one.
 *
 * <p>Neither the token nor the tag is ever logged. A caller learns only that its chain was refused and why.
 */
public final class A2aDelegationSigner {

    /** The label the derived key is computed under; a new label is a new key. */
    public static final String DERIVATION_LABEL = "dvara-a2a-delegation-v1";

    /** A token longer than this is refused unread. A 32-hop chain of long ids fits several times over. */
    static final int MAX_TOKEN_LENGTH = 16_384;

    private static final String ALGORITHM = "HmacSHA256";
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    /** Where the key came from, for the startup log line. Never the key. */
    public enum KeySource { CONFIGURED, DERIVED_FROM_AUDIT_SECRET, NONE, REFUSED }

    /** The shortest secret accepted, in UTF-8 bytes: {@code openssl rand -base64 32} gives 44. */
    public static final int MIN_SECRET_BYTES = 32;

    /**
     * Every placeholder DVARA publishes for these secrets, in its defaults, Compose files and examples. A key
     * computed from one is a key anyone can compute.
     */
    public static final java.util.Set<String> PUBLISHED_PLACEHOLDERS = java.util.Set.of(
            "default-dev-secret-change-in-production",
            "dev-only-change-me",
            "local-only-change-me",
            "replace-with-openssl-rand-output");

    private final byte[] key;
    private final KeySource source;
    private final String refusal;

    private A2aDelegationSigner(byte[] key, KeySource source) {
        this(key, source, null);
    }

    private A2aDelegationSigner(byte[] key, KeySource source, String refusal) {
        this.key = key;
        this.source = source;
        this.refusal = refusal;
    }

    /**
     * @param signingSecret {@code dvara.a2a.delegation.signing-secret}, or blank
     * @param auditSecret   the audit HMAC secret, or blank
     */
    public static A2aDelegationSigner fromSecrets(String signingSecret, String auditSecret) {
        if (signingSecret != null && !signingSecret.isBlank()) {
            String unsafe = unsafe(signingSecret, "dvara.a2a.delegation.signing-secret");
            if (unsafe != null) {
                return new A2aDelegationSigner(null, KeySource.REFUSED, unsafe);
            }
            return new A2aDelegationSigner(signingSecret.getBytes(StandardCharsets.UTF_8), KeySource.CONFIGURED);
        }
        if (auditSecret != null && !auditSecret.isBlank()) {
            String unsafe = unsafe(auditSecret, "dvara.audit.hmac-secret");
            if (unsafe != null) {
                return new A2aDelegationSigner(null, KeySource.REFUSED, unsafe + " (the delegation key is derived from"
                        + " it while dvara.a2a.delegation.signing-secret is unset)");
            }
            return new A2aDelegationSigner(hmac(auditSecret.getBytes(StandardCharsets.UTF_8),
                    DERIVATION_LABEL.getBytes(StandardCharsets.UTF_8)), KeySource.DERIVED_FROM_AUDIT_SECRET);
        }
        return new A2aDelegationSigner(null, KeySource.NONE);
    }

    /** Why {@code secret} cannot give a key, naming the property and never the value; null when it can. */
    private static String unsafe(String secret, String property) {
        if (PUBLISHED_PLACEHOLDERS.contains(secret.trim())) {
            return property + " is a placeholder DVARA publishes, so anyone could forge delegation chains with it";
        }
        if (secret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
            return property + " is shorter than " + MIN_SECRET_BYTES + " bytes";
        }
        return null;
    }

    /**
     * {@link #fromSecrets}, for a starting gateway: a refused secret stops the start on a production-class
     * profile, and gives a keyless signer (the guard runs as {@code off}) on a dev one.
     *
     * @throws IllegalStateException when the secret is refused and no dev profile is active
     */
    public static A2aDelegationSigner forStartup(String signingSecret, String auditSecret, String[] activeProfiles) {
        return forStartup(signingSecret, auditSecret, activeProfiles, A2aDelegationMode.ENFORCE);
    }

    /**
     * {@link #forStartup(String, String, String[])}, knowing the fleet's configured mode. With no secret at all,
     * a production-class profile also refuses to start, unless the fleet asks for {@code off}: the guard was asked to
     * run and cannot. This used to be stopped only by the audit secret's own check, in another module.
     *
     * @param configuredMode {@code a2a.delegation.mode}, the fleet default
     * @throws IllegalStateException when the secret is refused, or missing while the guard is asked to run, and no
     *                               dev profile is active
     */
    public static A2aDelegationSigner forStartup(String signingSecret, String auditSecret, String[] activeProfiles,
                                                 A2aDelegationMode configuredMode) {
        A2aDelegationSigner signer = fromSecrets(signingSecret, auditSecret);
        if (signer.keySource() == KeySource.NONE && configuredMode != A2aDelegationMode.OFF
                && !isDevProfile(activeProfiles)) {
            throw new IllegalStateException("Refusing to start: a2a.delegation.mode is " + configuredMode.value()
                    + ", and neither dvara.a2a.delegation.signing-secret nor dvara.audit.hmac-secret is set, so "
                    + "delegation chains cannot be signed. Set DVARA_A2A_DELEGATION_SIGNING_SECRET (or "
                    + "DVARA_AUDIT_HMAC_SECRET) to a secret of at least " + MIN_SECRET_BYTES + " bytes, the same on "
                    + "every gateway pod; generate one with `openssl rand -base64 32`. To run the guard off, set "
                    + "a2a.delegation.mode=off.");
        }
        if (signer.keySource() == KeySource.REFUSED && !isDevProfile(activeProfiles)) {
            throw new IllegalStateException("Refusing to start: " + signer.refusal() + ". Set "
                    + "DVARA_A2A_DELEGATION_SIGNING_SECRET (or DVARA_AUDIT_HMAC_SECRET) to a secret of at least "
                    + MIN_SECRET_BYTES + " bytes, the same on every gateway pod; generate one with "
                    + "`openssl rand -base64 32`. To run without one in a non-production environment, activate one of "
                    + "these Spring profiles: dev, test, ci, local, default.");
        }
        return signer;
    }

    /** The Spring profiles on which an unsafe secret turns the guard off instead of stopping the start. */
    public static final java.util.Set<String> DEV_PROFILES = java.util.Set.of("dev", "test", "ci", "local", "default");

    /**
     * True when a dev profile is active, or none is (Spring's {@code default}): the same rule and
     * allow-list the audit secret's check uses.
     */
    public static boolean isDevProfile(String[] activeProfiles) {
        if (activeProfiles == null || activeProfiles.length == 0) {
            return true;
        }
        return java.util.Arrays.stream(activeProfiles).anyMatch(DEV_PROFILES::contains);
    }

    /** Why the configured secret was refused ({@link KeySource#REFUSED}), or null. Never the secret. */
    public String refusal() {
        return refusal;
    }

    /** False when no key is configured: nothing can be signed, and the guard runs as {@code off}. */
    public boolean available() {
        return key != null;
    }

    public KeySource keySource() {
        return source;
    }

    /** The signed token for {@code chain}. */
    public String sign(A2aDelegationChain chain) {
        if (key == null) {
            throw new IllegalStateException("No A2A delegation signing key is configured");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("v", A2aDelegationChain.VERSION);   // Always format 2, whatever format the chain was read in
        body.put("ws", chain.workspace());
        body.put("sid", chain.sessionId());
        List<Map<String, String>> hops = new ArrayList<>(chain.entries().size());
        for (A2aDelegationChain.Hop hop : chain.entries()) {
            Map<String, String> entry = new LinkedHashMap<>();
            entry.put("a", hop.agent());
            entry.put("s", hop.skill());
            hops.add(entry);
        }
        body.put("chain", hops);
        body.put("iat", chain.issuedAt());
        body.put("exp", chain.expiresAt());
        if (chain.caller() != null) {
            // Who the run is for: identity and groups only, never a token. Absent when there is no caller, so
            // a chain without one is signed exactly as before.
            Map<String, Object> caller = new LinkedHashMap<>();
            caller.put("sub", chain.caller().subject());
            if (chain.caller().issuer() != null) {
                caller.put("iss", chain.caller().issuer());
            }
            caller.put("groups", chain.caller().groups());
            body.put("caller", caller);
        }
        String payload;
        try {
            payload = ENCODER.encodeToString(JsonMapper.instance().writeValueAsBytes(body));
        } catch (Exception e) {
            throw new IllegalStateException("Could not encode an A2A delegation chain", e);
        }
        return payload + "." + ENCODER.encodeToString(hmac(key, payload.getBytes(StandardCharsets.US_ASCII)));
    }

    /**
     * Checks the tag and reads the chain. The workspace, session and expiry are the caller's to check against the
     * hop; see {@link A2aDelegation}.
     *
     * @return the chain, or the reason it was refused
     */
    public Verification verify(String token) {
        if (key == null) {
            return Verification.refused("no_key");
        }
        if (token == null || token.isBlank() || token.length() > MAX_TOKEN_LENGTH) {
            return Verification.refused("malformed");
        }
        int dot = token.indexOf('.');
        if (dot <= 0 || dot != token.lastIndexOf('.') || dot == token.length() - 1) {
            return Verification.refused("malformed");
        }
        String payload = token.substring(0, dot);
        byte[] tag;
        try {
            tag = DECODER.decode(token.substring(dot + 1));
        } catch (IllegalArgumentException e) {
            return Verification.refused("malformed");
        }
        byte[] expected = hmac(key, payload.getBytes(StandardCharsets.US_ASCII));
        if (!MessageDigest.isEqual(expected, tag)) {
            // A changed chain, or one signed with another key: the two cannot be told apart, by design.
            return Verification.refused("signature");
        }
        try {
            Map<String, Object> body = JsonMapper.instance().readValue(DECODER.decode(payload), MAP);
            if (!(body.get("v") instanceof Number v)
                    || (v.intValue() != A2aDelegationChain.VERSION && v.intValue() != A2aDelegationChain.VERSION_1)) {
                return Verification.refused("version");
            }
            if (!(body.get("chain") instanceof List<?> raw)) {
                return Verification.refused("malformed");
            }
            List<A2aDelegationChain.Hop> entries = new ArrayList<>(raw.size());
            for (Object entry : raw) {
                A2aDelegationChain.Hop hop = v.intValue() == A2aDelegationChain.VERSION_1
                        ? (entry instanceof String s ? A2aDelegationChain.Hop.fromV1(s) : null)
                        : hop(entry);
                if (hop == null || hop.agent().isBlank()) {
                    return Verification.refused("malformed");
                }
                entries.add(hop);
            }
            A2aDelegationChain.Caller caller = null;
            if (body.containsKey("caller")) {
                caller = caller(body.get("caller"));
                if (caller == null) {
                    return Verification.refused("malformed");
                }
            }
            return Verification.valid(new A2aDelegationChain(v.intValue(), text(body.get("ws")), text(body.get("sid")),
                    entries, number(body.get("iat")), number(body.get("exp")), caller));
        } catch (Exception e) {
            return Verification.refused("malformed");
        }
    }

    /** {@code {"sub": …, "iss": …, "groups": [...]}}; null when it is not one. */
    private static A2aDelegationChain.Caller caller(Object value) {
        if (!(value instanceof Map<?, ?> map) || !(map.get("sub") instanceof String sub) || sub.isBlank()) {
            return null;
        }
        Object iss = map.get("iss");
        if (iss != null && !(iss instanceof String)) {
            return null;
        }
        List<String> groups = new ArrayList<>();
        Object raw = map.get("groups");
        if (raw != null) {
            if (!(raw instanceof List<?> list)) {
                return null;
            }
            for (Object g : list) {
                if (!(g instanceof String group)) {
                    return null;
                }
                groups.add(group);
            }
        }
        return new A2aDelegationChain.Caller(sub, (String) iss, groups);
    }

    /** A format-2 entry, {@code {"a": agent, "s": skill}}; null when it is not one. */
    private static A2aDelegationChain.Hop hop(Object entry) {
        if (!(entry instanceof Map<?, ?> map) || !(map.get("a") instanceof String agent)) {
            return null;
        }
        Object skill = map.get("s");
        if (skill != null && !(skill instanceof String)) {
            return null;
        }
        return A2aDelegationChain.Hop.of(agent, (String) skill);
    }

    private static String text(Object value) {
        return value instanceof String s ? s : null;
    }

    private static long number(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }

    private static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(key, ALGORITHM));
            return mac.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 is not available", e);
        }
    }

    /** The outcome of {@link #verify}: a chain, or a short reason safe to log and return. */
    public record Verification(A2aDelegationChain chain, String reason) {

        static Verification valid(A2aDelegationChain chain) {
            return new Verification(chain, null);
        }

        static Verification refused(String reason) {
            return new Verification(null, reason);
        }

        public boolean ok() {
            return chain != null;
        }
    }
}

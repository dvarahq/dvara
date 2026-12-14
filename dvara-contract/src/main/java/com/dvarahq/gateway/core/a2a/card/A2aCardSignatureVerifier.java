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
package com.dvarahq.gateway.core.a2a.card;

import com.dvarahq.gateway.core.a2a.A2aCardTrustState;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.Ed25519Verifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.OctetKeyPair;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.util.Base64URL;
import org.erdtman.jcs.JsonCanonicalizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Verifies a discovered A2A Agent Card's JWS signature(s). A card is signed as a <b>detached JWS</b>
 * (RFC 7515) whose payload is the RFC 8785 (JCS) canonicalization of the card <b>without</b> its {@code signatures}
 * array. The signing input is {@code ASCII(BASE64URL(protected) || '.' || BASE64URL(JCS(payload)))}.
 *
 * <p>The payload is rebuilt the way the card's own version says, never by reading a v1.0 card as v0.3.
 * A2A v1.0.1 §8.4.3 has the verifier "remove properties with default values from the received Agent Card" before
 * canonicalizing. The card was canonicalized only as served, so a v1.0 card signed by the spec's rules
 * (or by the a2a-python SDK) verified {@code INVALID} whenever it was served with a default value or with the v0.3
 * fields a dual-version server adds. {@link A2aCardCanonicalForms} lists the forms tried for each version; a
 * signature verifies when it matches one of them. See {@code docs/adr/A2A-AGENT-CARD-SIGNATURES.md}.
 *
 * <p>Pure + side-effect-free (unit-testable). Returns a {@link A2aCardTrustState}, the verified key (as a JWK) — the
 * delegation chain's trust root when {@link A2aCardTrustState#VERIFIED} — the form it verified over, and the card
 * the gateway may govern on: for a v1.0 form, only the fields of the v1.0 card, because nothing else was signed.
 *
 * <p>The verify key is the operator-pinned {@code A2aAgent.agentPublicKey} (→ {@code VERIFIED}) or a {@code jwk}
 * embedded in the JWS header (→ {@code SELF_SIGNED}). The pin may be a JWK Set ({@code {"keys": [...]}}): the
 * key whose {@code kid} the signature names is used, so a peer that publishes its next key ahead of a rotation can be
 * pinned to both. A {@code jku} key-set URL is fetched only through a {@link KeySetSource}, which the gateway passes for
 * an agent the operator allowed it for, and only when no key is pinned; a key from it gives {@code SELF_SIGNED}, never
 * {@code VERIFIED}. With no source a
 * {@code jku} is never fetched. A card whose structure does not match its version, or that carries a signature
 * entry that cannot be read, is {@code INVALID}: it is never read as unsigned.
 *
 * <p>A2A v1.0.1 §8.4.2: the protected header "MUST include: {@code alg} …, {@code typ}: SHOULD be set to
 * "JOSE" for JWS, {@code kid}". A signature whose protected header has no {@code kid}, or no {@code typ} of
 * {@code JOSE} ({@code JOSE+JSON} is also taken; case is ignored, RFC 7515 §4.1.9), is not checked: it counts as a
 * signature that does not verify, so a card that has only such signatures is {@code INVALID}.
 */
public final class A2aCardSignatureVerifier {

    private static final Logger log = LoggerFactory.getLogger(A2aCardSignatureVerifier.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Why a signature's protected header is not accepted, as the detail says it. */
    static final String MISSING_KID_OR_TYP =
            "no signature's protected header has the kid and typ JOSE that A2A v1.0.1 §8.4.2 requires";

    /**
     * Verification outcome: the trust state, the verified key as a JWK (null unless VERIFIED/SELF_SIGNED) — usable as
     * the delegation-chain trust root — a human-readable reason, the form the signature verified over (null
     * unless verified), and the card to govern on (null unless verified).
     */
    public record Result(A2aCardTrustState state, JWK verifiedKey, String detail,
                         A2aCardCanonicalForms.Form form, Map<String, Object> signedCard) {
        static Result of(A2aCardTrustState s, String detail) {
            return new Result(s, null, detail, null, null);
        }
    }

    /**
     * @param card      the parsed Agent Card JSON (may include a {@code signatures} array)
     * @param pinnedKey operator-pinned verify key as a JWK (JSON) — or {@code null}/blank (PEM: §follow-up)
     */
    public Result verify(Map<String, Object> card, String pinnedKey) {
        return verify(card, pinnedKey, null);
    }

    /** The key set a {@code jku} names, or why it was not fetched. */
    public record KeySetAnswer(com.nimbusds.jose.jwk.JWKSet keys, String refusal) {
        public static KeySetAnswer refused(String why) {
            return new KeySetAnswer(null, why);
        }
    }

    /** Fetches a {@code jku}. The gateway's checks (allowed for the agent, origin, egress) are its own. */
    @FunctionalInterface
    public interface KeySetSource {
        KeySetAnswer fetch(String jku);
    }

    /**
     * As {@link #verify(Map, String)}, and with no pinned key, a signature's {@code jku} is fetched through
     * {@code keySets} (null: never fetched). A key from it gives {@code SELF_SIGNED}.
     */
    public Result verify(Map<String, Object> card, String pinnedKey, KeySetSource keySets) {
        if (card == null) {
            return Result.of(A2aCardTrustState.UNSIGNED, "no card");
        }
        A2aAgentCard parsed;
        try {
            parsed = A2aAgentCard.parse(card);
        } catch (A2aAgentCard.Malformed e) {
            return Result.of(A2aCardTrustState.INVALID, "the card is malformed: " + e.getMessage());
        }
        if (parsed.signatures().isEmpty()) {
            return Result.of(A2aCardTrustState.UNSIGNED, "card carries no signatures");
        }

        // payload = BASE64URL( JCS( the card, rebuilt in each form its version defines ) )
        List<A2aCardCanonicalForms.Form> forms = new ArrayList<>();
        List<String> payloads = new ArrayList<>();
        for (A2aCardCanonicalForms.Form form : A2aCardCanonicalForms.formsFor(parsed.version())) {
            try {
                String canonical = new JsonCanonicalizer(JSON.writeValueAsString(
                        A2aCardCanonicalForms.rebuild(card, form))).getEncodedString();
                String payloadB64 = Base64URL.encode(canonical.getBytes(StandardCharsets.UTF_8)).toString();
                if (!payloads.contains(payloadB64)) {
                    forms.add(form);
                    payloads.add(payloadB64);
                }
            } catch (Exception e) {
                return Result.of(A2aCardTrustState.INVALID, "canonicalization failed: " + e.getMessage());
            }
        }

        com.nimbusds.jose.jwk.JWKSet pinnedSet = parseKeySetQuietly(pinnedKey);
        JWK pinned = pinnedSet == null ? parseKeyQuietly(pinnedKey) : null;
        boolean anyPin = pinned != null || pinnedSet != null;
        int unreadable = 0;
        int headerRefused = 0;
        String keySetNote = null;

        for (A2aAgentCard.Signature entry : parsed.signatures()) {
            JWSHeader header;
            Base64URL sig;
            try {
                header = JWSHeader.parse(new Base64URL(entry.protectedHeader()));
                sig = new Base64URL(entry.signature());
            } catch (Exception e) {
                log.debug("A2A card signature entry parse failed: {}", e.getMessage());
                unreadable++;
                continue;
            }
            if (!hasRequiredHeaders(header)) {
                headerRefused++;
                continue;
            }
            JWK key;
            boolean fromPin = anyPin;
            boolean fromKeySet = false;
            if (pinnedSet != null) {
                key = pinnedSet.getKeyByKeyId(header.getKeyID());
            } else if (pinned != null) {
                key = pinned;
            } else if (header.getJWK() != null) {
                key = header.getJWK();
            } else if (header.getJWKURL() != null) {
                if (keySets == null) {
                    keySetNote = "the jku key set is not fetched: key-set fetch is not allowed for this agent";
                    continue;
                }
                KeySetAnswer answer;
                try {
                    answer = keySets.fetch(header.getJWKURL().toString());
                } catch (RuntimeException e) {
                    answer = KeySetAnswer.refused("the jku key set could not be fetched");
                }
                if (answer == null || answer.keys() == null) {
                    keySetNote = answer != null && answer.refusal() != null ? answer.refusal()
                            : "the jku key set could not be fetched";
                    continue;
                }
                key = answer.keys().getKeyByKeyId(header.getKeyID());
                fromKeySet = true;
                if (key == null) {
                    keySetNote = "the jku key set has no key " + header.getKeyID();
                    continue;
                }
            } else {
                key = null;
            }
            if (key == null) {
                continue;
            }
            for (int i = 0; i < forms.size(); i++) {
                byte[] signingInput = (entry.protectedHeader() + "." + payloads.get(i)).getBytes(StandardCharsets.US_ASCII);
                if (verifies(header, signingInput, sig, key)) {
                    A2aCardCanonicalForms.Form form = forms.get(i);
                    Map<String, Object> signedCard = form == A2aCardCanonicalForms.Form.AS_SERVED
                            || form == A2aCardCanonicalForms.Form.V0_3_REFERENCE_SDK
                            ? card : A2aCardCanonicalForms.v1Fields(card);
                    // 1) operator-pinned key → VERIFIED (the highest-trust, operator-anchored path)
                    // 2) key embedded in the JWS header → SELF_SIGNED (key continuity, no operator anchor)
                    return fromPin
                            ? new Result(A2aCardTrustState.VERIFIED, key.toPublicJWK(),
                                    "verified against pinned agent key (" + form.label() + ")", form, signedCard)
                            : new Result(A2aCardTrustState.SELF_SIGNED, key.toPublicJWK(), (fromKeySet
                                    ? "valid against a key from the signature's jku key set, no pinned anchor ("
                                    : "valid against card-embedded key, no pinned anchor (") + form.label() + ")",
                                    form, signedCard);
                }
            }
        }

        if (unreadable == parsed.signatures().size()) {
            return Result.of(A2aCardTrustState.INVALID, "no signature entry could be read");
        }
        if (unreadable + headerRefused == parsed.signatures().size()) {
            return Result.of(A2aCardTrustState.INVALID, MISSING_KID_OR_TYP);
        }
        return Result.of(A2aCardTrustState.INVALID, anyPin
                ? "no signature verifies against the pinned agent key"
                : "signature present but no verifiable key (no pinned key, no embedded jwk)"
                        + (keySetNote != null ? "; " + keySetNote : ""));
    }

    /** The {@code kid} and {@code typ} §8.4.2 requires in the protected header. */
    private static boolean hasRequiredHeaders(JWSHeader header) {
        if (header.getKeyID() == null || header.getKeyID().isBlank() || header.getType() == null) {
            return false;
        }
        String typ = header.getType().toString();
        return "JOSE".equalsIgnoreCase(typ) || "JOSE+JSON".equalsIgnoreCase(typ);
    }

    private static boolean verifies(JWSHeader header, byte[] signingInput, Base64URL sig, JWK jwk) {
        try {
            return verifierFor(jwk).verify(header, signingInput, sig);
        } catch (Exception e) {
            return false;
        }
    }

    /** Build the right Nimbus verifier for the key type (EdDSA needs the OKP path, not a java PublicKey). */
    public static JWSVerifier verifierFor(JWK jwk) throws JOSEException {
        if (jwk instanceof OctetKeyPair okp) {
            return new Ed25519Verifier(okp.toPublicJWK());
        }
        if (jwk instanceof ECKey ec) {
            return new ECDSAVerifier(ec.toPublicJWK());
        }
        if (jwk instanceof RSAKey rsa) {
            return new RSASSAVerifier(rsa.toPublicJWK());
        }
        throw new JOSEException("unsupported A2A card key type: " + jwk.getKeyType());
    }

    /**
     * Parse the operator-pinned key. v1 accepts a <b>JWK</b> (JSON). PEM (X.509 SPKI) support is a
     * follow-up (it pulls in BouncyCastle via Nimbus's PEM parser) — tracked with the build.
     */
    /** A pin that is a JWK Set ({@code {"keys": [...]}}), or null when it is not one. */
    private static com.nimbusds.jose.jwk.JWKSet parseKeySetQuietly(String key) {
        if (key == null || !key.trim().startsWith("{") || !key.contains("\"keys\"")) {
            return null;
        }
        try {
            return com.nimbusds.jose.jwk.JWKSet.parse(key.trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static JWK parseKeyQuietly(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        try {
            return JWK.parse(key.trim());
        } catch (Exception e) {
            log.warn("A2A pinned agent public key could not be parsed (expected a JWK): {}", e.getMessage());
            return null;
        }
    }
}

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

import com.dvarahq.core.secret.AesEncryptor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.util.Base64URL;
import org.erdtman.jcs.JsonCanonicalizer;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Signs the Agent Card the gateway serves, and makes and publishes the keys it signs with. See
 * {@code docs/adr/A2A-SERVED-CARD-SIGNING.md}.
 *
 * <p>The signature is the one {@link A2aCardSignatureVerifier} checks: a detached JWS (RFC 7515) over the RFC 8785
 * canonical form of the card without {@code signatures}, with a protected header of {@code alg}, {@code kid},
 * {@code typ: JOSE} and {@code jku} (the gateway's key set, A2A v1.0.1 §8.4.2). The card is signed in the version it is
 * served in, once over each form a verifier of that version rebuilds, when the forms differ:
 * <ul>
 *   <li>1.0: §8.4.3 ({@link A2aCardCanonicalForms.Form#V1_0}) and the a2a-python form
 *       ({@link A2aCardCanonicalForms.Form#V1_0_REFERENCE_SDK}). Neither covers the v0.3 interface fields or the
 *       {@code x-dvara-*} members, which are not part of the v1.0 card.</li>
 *   <li>0.3: {@link A2aCardCanonicalForms.Form#V0_3_REFERENCE_SDK}, which covers every member, and the members the
 *       v0.3 reference SDK's card model knows ({@link A2aCardCanonicalForms#v03SdkModel}).</li>
 * </ul>
 * Keys are P-256 ({@code ES256}): every JOSE library and both A2A SDKs' verifiers read it, and the JDK signs it with
 * no extra provider. The private key is a JWK encrypted with {@code dvara.encryption.master-password}
 * ({@link AesEncryptor}), never in clear in a store, the bundle, a log or an error.
 */
public final class A2aCardSigner {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Where the gateway publishes its card keys, under its A2A plane. */
    public static final String JWKS_PATH = "/a2a/.well-known/jwks.json";

    private A2aCardSigner() {
    }

    /** A signing key could not be made, read or used. The message never holds key material. */
    public static final class SigningException extends IllegalStateException {
        public SigningException(String message) {
            super(message);
        }
    }

    /**
     * A new active P-256 key, its private part encrypted with {@code masterPassword}.
     *
     * @throws SigningException when no master password is set: a key could not be stored safely
     */
    public static A2aCardSigningKey generate(String masterPassword, String createdBy, Instant now) {
        if (masterPassword == null || masterPassword.isBlank()) {
            throw new SigningException("dvara.encryption.master-password is not set, so the card signing key cannot be "
                    + "stored encrypted. Set it on the control plane and on every gateway, then try again.");
        }
        try {
            ECKey generated = new ECKeyGenerator(Curve.P_256).keyUse(KeyUse.SIGNATURE)
                    .algorithm(JWSAlgorithm.ES256).generate();
            String kid = generated.computeThumbprint().toString();
            ECKey key = new ECKey.Builder(generated).keyID(kid).build();
            return new A2aCardSigningKey(kid, JWSAlgorithm.ES256.getName(), key.toPublicJWK().toJSONString(),
                    AesEncryptor.encrypt(key.toJSONString(), masterPassword), A2aCardSigningKey.Status.ACTIVE,
                    now, null, createdBy);
        } catch (Exception e) {
            throw new SigningException("A card signing key could not be made: " + e.getClass().getSimpleName());
        }
    }

    /**
     * The private key of {@code key}, decrypted with {@code masterPassword}.
     *
     * @throws SigningException when the key cannot be decrypted or read; the message names the key id only
     */
    public static ECKey privateKey(A2aCardSigningKey key, String masterPassword) {
        if (key == null || key.encryptedPrivateKey() == null) {
            throw new SigningException("no private key for the card signing key");
        }
        if (masterPassword == null || masterPassword.isBlank()) {
            throw new SigningException("dvara.encryption.master-password is not set on this gateway, so card signing "
                    + "key " + key.kid() + " cannot be decrypted");
        }
        try {
            JWK jwk = JWK.parse(AesEncryptor.decrypt(key.encryptedPrivateKey(), masterPassword));
            if (!(jwk instanceof ECKey ec) || !ec.isPrivate()) {
                throw new SigningException("card signing key " + key.kid() + " is not a private P-256 key");
            }
            return ec;
        } catch (SigningException e) {
            throw e;
        } catch (Exception e) {
            throw new SigningException("card signing key " + key.kid() + " could not be decrypted with this "
                    + "gateway's dvara.encryption.master-password (" + e.getClass().getSimpleName() + ")");
        }
    }

    /**
     * A copy of {@code card} with the gateway's signatures, in the forms {@code version}'s verifiers rebuild. The card
     * must not carry {@code signatures}; any it carries are replaced.
     *
     * @param version {@code 1.0} or {@code 0.3}: the version the card is served in
     * @param jku     the absolute URL of the gateway's key set
     */
    public static Map<String, Object> sign(Map<String, Object> card, String version, ECKey key, String jku) {
        Map<String, Object> unsigned = new LinkedHashMap<>(card);
        unsigned.remove("signatures");
        List<Map<String, Object>> payloads = A2aAgentCard.V1_0.equals(version)
                ? List.of(A2aCardCanonicalForms.rebuild(unsigned, A2aCardCanonicalForms.Form.V1_0),
                        A2aCardCanonicalForms.rebuild(unsigned, A2aCardCanonicalForms.Form.V1_0_REFERENCE_SDK))
                : List.of(A2aCardCanonicalForms.rebuild(unsigned, A2aCardCanonicalForms.Form.V0_3_REFERENCE_SDK),
                        A2aCardCanonicalForms.v03SdkModel(unsigned));
        try {
            JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.getKeyID())
                    .type(JOSEObjectType.JOSE).jwkURL(URI.create(jku)).build();
            String protectedB64 = header.toBase64URL().toString();
            ECDSASigner signer = new ECDSASigner(key);
            List<String> seen = new ArrayList<>();
            List<Map<String, Object>> signatures = new ArrayList<>();
            for (Map<String, Object> payload : payloads) {
                String canonical = new JsonCanonicalizer(JSON.writeValueAsString(payload)).getEncodedString();
                String payloadB64 = Base64URL.encode(canonical.getBytes(StandardCharsets.UTF_8)).toString();
                if (seen.contains(payloadB64)) {
                    continue;
                }
                seen.add(payloadB64);
                Base64URL signature = signer.sign(header,
                        (protectedB64 + "." + payloadB64).getBytes(StandardCharsets.US_ASCII));
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("protected", protectedB64);
                entry.put("signature", signature.toString());
                signatures.add(entry);
            }
            unsigned.put("signatures", signatures);
            return unsigned;
        } catch (Exception e) {
            throw new SigningException("the card could not be signed with key " + key.getKeyID() + " ("
                    + e.getClass().getSimpleName() + ")");
        }
    }

    /** The key set at {@link #JWKS_PATH}: the public part of each published key, newest first. */
    public static Map<String, Object> jwks(List<A2aCardSigningKey> published) {
        List<Object> keys = new ArrayList<>();
        for (A2aCardSigningKey k : published) {
            try {
                keys.add(JWK.parse(k.publicJwk()).toPublicJWK().toJSONObject());
            } catch (Exception e) {
                // a key whose public part cannot be read is not published; nothing can verify with it anyway
            }
        }
        return Map.of("keys", keys);
    }
}

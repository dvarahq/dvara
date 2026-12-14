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
package com.dvarahq.a2a.core.delegation.verify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Reads an operator-pinned Ed25519 public key and the {@code kid} that names it (design § 7, source 1).
 *
 * <p>Three forms are read, as § 7 lists them: a JWK ({@code kty} {@code OKP}, {@code crv} {@code Ed25519}), an X.509
 * SubjectPublicKeyInfo in PEM, or the same in base64 DER. Any other key (RSA, EC, a key that does not decode) gives
 * nothing, so a block signed for it is refused {@code unresolved-key}.
 *
 * <p><b>The key's {@code kid}.</b> A block's {@code kid} must name the key (§ 7.1). A JWK names itself with its
 * {@code kid} member. A key with no {@code kid} (a PEM or DER key, or a JWK without one) is named by its RFC 7638 JWK
 * thumbprint, the base64url SHA-256 of {@code {"crv":"Ed25519","kty":"OKP","x":…}}, so every key has exactly one name
 * and a block can always say which key it was signed with.
 */
public final class DelegationPublicKeys {

    /** A pinned key and the one {@code kid} that names it. */
    public record PinnedKey(PublicKey key, String keyId) {
    }

    /** An Ed25519 SubjectPublicKeyInfo is this fixed 12-byte prefix and the 32-byte key. */
    private static final byte[] ED25519_SPKI_PREFIX = HexFormat.of().parseHex("302a300506032b6570032100");
    private static final int ED25519_KEY_BYTES = 32;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();

    private DelegationPublicKeys() {
    }

    /** The Ed25519 key in {@code text}, or empty when there is none or it is not Ed25519. */
    public static Optional<PinnedKey> parse(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        String trimmed = text.trim();
        try {
            if (trimmed.startsWith("{")) {
                return fromJwk(trimmed);
            }
            byte[] spki = trimmed.contains("-----BEGIN PUBLIC KEY-----") ? pemBody(trimmed) : base64(trimmed);
            return fromSpki(spki, null);
        } catch (RuntimeException | GeneralSecurityException | java.io.IOException e) {
            return Optional.empty();
        }
    }

    private static Optional<PinnedKey> fromJwk(String json) throws java.io.IOException, GeneralSecurityException {
        JsonNode jwk = JSON.readTree(json);
        if (jwk == null || !jwk.isObject() || !"OKP".equals(text(jwk, "kty")) || !"Ed25519".equals(text(jwk, "crv"))) {
            return Optional.empty();
        }
        String x = text(jwk, "x");
        if (x == null) {
            return Optional.empty();
        }
        byte[] raw = Base64.getUrlDecoder().decode(x);
        if (raw.length != ED25519_KEY_BYTES) {
            return Optional.empty();
        }
        byte[] spki = Arrays.copyOf(ED25519_SPKI_PREFIX, ED25519_SPKI_PREFIX.length + ED25519_KEY_BYTES);
        System.arraycopy(raw, 0, spki, ED25519_SPKI_PREFIX.length, ED25519_KEY_BYTES);
        String kid = text(jwk, "kid");
        return fromSpki(spki, kid == null || kid.isEmpty() ? null : kid);
    }

    private static Optional<PinnedKey> fromSpki(byte[] spki, String kid) throws GeneralSecurityException {
        if (spki.length != ED25519_SPKI_PREFIX.length + ED25519_KEY_BYTES
                || !Arrays.equals(Arrays.copyOf(spki, ED25519_SPKI_PREFIX.length), ED25519_SPKI_PREFIX)) {
            return Optional.empty();
        }
        PublicKey key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(spki));
        byte[] raw = Arrays.copyOfRange(spki, ED25519_SPKI_PREFIX.length, spki.length);
        return Optional.of(new PinnedKey(key, kid != null ? kid : thumbprint(raw)));
    }

    /** RFC 7638 thumbprint of an Ed25519 key: the required members in lexicographic order, no whitespace. */
    static String thumbprint(byte[] rawKey) throws GeneralSecurityException {
        String members = "{\"crv\":\"Ed25519\",\"kty\":\"OKP\",\"x\":\"" + B64URL.encodeToString(rawKey) + "\"}";
        return B64URL.encodeToString(MessageDigest.getInstance("SHA-256")
                .digest(members.getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] pemBody(String pem) {
        String body = pem.replace("-----BEGIN PUBLIC KEY-----", "").replace("-----END PUBLIC KEY-----", "");
        return Base64.getMimeDecoder().decode(body);
    }

    private static byte[] base64(String text) {
        String compact = text.replaceAll("\\s", "");
        return compact.indexOf('-') >= 0 || compact.indexOf('_') >= 0
                ? Base64.getUrlDecoder().decode(compact) : Base64.getDecoder().decode(compact);
    }

    private static String text(JsonNode node, String name) {
        JsonNode value = node.get(name);
        return value != null && value.isTextual() ? value.textValue() : null;
    }
}

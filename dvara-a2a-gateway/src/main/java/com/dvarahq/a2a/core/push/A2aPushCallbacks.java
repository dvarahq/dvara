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
package com.dvarahq.a2a.core.push;

import com.dvarahq.core.util.JsonMapper;
import com.fasterxml.jackson.core.type.TypeReference;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The callback a peer is given in place of the workspace's webhook.
 *
 * <p>The gateway has no database, and a peer may post a notification to any pod. So nothing is stored: the
 * workspace's webhook, its token and credentials, the workspace, agent and task are sealed (AES-256-GCM) into the
 * callback URL itself. Only a gateway holding the key can read or forge one. The key is derived from the audit HMAC
 * secret, which every pod already shares.</p>
 *
 * <p>The peer is also given a notification token, derived from the sealed callback. The A2A specification has the
 * peer send it back with each notification ({@code X-A2A-Notification-Token}); a notification without it did not
 * come from the peer the config was sent to.</p>
 */
public final class A2aPushCallbacks {

    /** The label the key is derived with, so it never equals a key used for anything else. */
    public static final String DERIVATION_LABEL = "dvara-a2a-push-v1";

    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};
    private static final SecureRandom RANDOM = new SecureRandom();

    /** What a callback carries. */
    public record Callback(String id, String workspaceId, String agentId, String taskId, String webhookUrl,
                           String webhookToken, String credentials, List<String> schemes, Instant expiresAt,
                           String callerVersion, String peerVersion) {

        /**
         * {@code callerVersion} is the A2A version of the caller that set the push config, and
         * {@code peerVersion} the one chosen for the peer then: a notification is read at the second and delivered at
         * the first. Null in a callback sealed before them, read as 0.3.
         */
        public Callback(String id, String workspaceId, String agentId, String taskId, String webhookUrl,
                        String webhookToken, String credentials, List<String> schemes, Instant expiresAt) {
            this(id, workspaceId, agentId, taskId, webhookUrl, webhookToken, credentials, schemes, expiresAt, null,
                    null);
        }
    }

    private final SecretKeySpec encryptionKey;
    private final SecretKeySpec macKey;

    private A2aPushCallbacks(byte[] root) {
        this.encryptionKey = new SecretKeySpec(hmac(root, "enc"), "AES");
        this.macKey = new SecretKeySpec(hmac(root, "mac"), "HmacSHA256");
    }

    /** Callbacks keyed from the audit HMAC secret, or null when it is not set. */
    public static A2aPushCallbacks fromAuditSecret(String auditSecret) {
        if (auditSecret == null || auditSecret.isBlank()) {
            return null;
        }
        return new A2aPushCallbacks(hmac(auditSecret.getBytes(StandardCharsets.UTF_8), DERIVATION_LABEL));
    }

    /** The sealed form of a callback, safe to put in a URL path. */
    public String seal(Callback callback) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("i", callback.id());
        m.put("w", callback.workspaceId());
        m.put("a", callback.agentId());
        m.put("t", callback.taskId());
        m.put("u", callback.webhookUrl());
        m.put("k", callback.webhookToken());
        m.put("c", callback.credentials());
        m.put("s", callback.schemes());
        m.put("e", callback.expiresAt().getEpochSecond());
        if (callback.callerVersion() != null) {
            m.put("v", callback.callerVersion());
        }
        if (callback.peerVersion() != null) {
            m.put("pv", callback.peerVersion());
        }
        try {
            byte[] plain = JsonMapper.instance().writeValueAsString(m).getBytes(StandardCharsets.UTF_8);
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, encryptionKey, new GCMParameterSpec(TAG_BITS, iv));
            byte[] sealed = cipher.doFinal(plain);
            byte[] out = new byte[iv.length + sealed.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(sealed, 0, out, iv.length, sealed.length);
            return ENCODER.encodeToString(out);
        } catch (Exception e) {
            throw new IllegalStateException("Could not seal an A2A push callback", e);
        }
    }

    /** The callback a sealed value carries, or null when it was not sealed with this key or was changed. */
    @SuppressWarnings("unchecked")
    public Callback open(String sealed) {
        if (sealed == null || sealed.isBlank() || sealed.length() > 16_384) {
            return null;
        }
        try {
            byte[] in = DECODER.decode(sealed);
            if (in.length <= IV_BYTES) {
                return null;
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, encryptionKey, new GCMParameterSpec(TAG_BITS, in, 0, IV_BYTES));
            byte[] plain = cipher.doFinal(in, IV_BYTES, in.length - IV_BYTES);
            Map<String, Object> m = JsonMapper.instance().readValue(new String(plain, StandardCharsets.UTF_8), MAP);
            Object schemes = m.get("s");
            return new Callback(str(m, "i"), str(m, "w"), str(m, "a"), str(m, "t"), str(m, "u"), str(m, "k"),
                    str(m, "c"), schemes instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of(),
                    Instant.ofEpochSecond(((Number) m.get("e")).longValue()), str(m, "v"), str(m, "pv"));
        } catch (Exception e) {
            return null;   // not base64, not ours, changed, or not the shape we seal
        }
    }

    /** The notification token the peer is given for this sealed callback. */
    public String peerToken(String sealed) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(macKey);
            return ENCODER.encodeToString(mac.doFinal(("token:" + sealed).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not derive an A2A push notification token", e);
        }
    }

    /** True when {@code presented} is the notification token for this sealed callback. Constant time. */
    public boolean tokenMatches(String sealed, String presented) {
        if (presented == null) {
            return false;
        }
        return MessageDigest.isEqual(peerToken(sealed).getBytes(StandardCharsets.UTF_8),
                presented.trim().getBytes(StandardCharsets.UTF_8));
    }

    private static String str(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v == null ? null : v.toString();
    }

    private static byte[] hmac(byte[] key, String label) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(label.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}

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
package com.dvarahq.mcp.core.tasks;

import com.dvarahq.gateway.core.mcp.task.McpTaskApproval;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The task ids the gateway gives its callers in place of an upstream server's.
 *
 * <p>The gateway has no database, and a caller's next poll may reach any pod. So nothing is stored: the workspace, the
 * server, the server's own task id and the caller that created the task are sealed (AES-256-GCM) into the id the
 * caller is given. Only a gateway holding the key can read or forge one. The key is derived from the audit HMAC secret,
 * which every pod already shares, as A2A push callbacks are.</p>
 *
 * <p>This keeps three promises. The caller never sees the server's id, so one workspace cannot name another's task on
 * a server they share. An id cannot be guessed or changed: the Tasks extension asks that a third party "cannot
 * enumerate or guess" one. And a handle names its owner, so a task is used only by the key that created it.</p>
 */
public final class McpTaskHandles {

    /** The label the key is derived with, so it never equals a key used for anything else. */
    public static final String DERIVATION_LABEL = "dvara-mcp-task-v1";

    /** Every handle starts with this, so one is told apart from an upstream's id in a log. */
    public static final String PREFIX = "dvt1.";

    /** How long a handle is honoured when nothing else is set. */
    public static final Duration DEFAULT_MAX_AGE = Duration.ofDays(7);

    /** A handle longer than this is not one of ours, and is not decoded. */
    static final int MAX_HANDLE_LENGTH = 4096;

    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};
    private static final SecureRandom RANDOM = new SecureRandom();

    /** No key: Tasks cannot be relayed. */
    public static final McpTaskHandles UNAVAILABLE = new McpTaskHandles(null, DEFAULT_MAX_AGE, Clock.systemUTC());

    /**
     * What a handle carries. {@code sessionId} is the session the task was created in, or {@code null}: a
     * kill of that session cancels the task. A handle sealed before 1.8.8 has none.
     *
     * <p>{@code toolName} is the tool whose call created the task, so a task method is checked against the
     * workspace's approval rules for that tool. {@code approval} is the approval the call was allowed under, bound to
     * this task; {@code null} when the call needed none. Sealed, so neither can be changed or moved to another task.</p>
     */
    public record Handle(String workspaceId, String serverId, String upstreamTaskId, String owner,
                         Instant expiresAt, String sessionId, String toolName, McpTaskApproval approval) {

        public Handle(String workspaceId, String serverId, String upstreamTaskId, String owner, Instant expiresAt) {
            this(workspaceId, serverId, upstreamTaskId, owner, expiresAt, null, null, null);
        }

        public Handle(String workspaceId, String serverId, String upstreamTaskId, String owner, Instant expiresAt,
                      String sessionId) {
            this(workspaceId, serverId, upstreamTaskId, owner, expiresAt, sessionId, null, null);
        }

        /** A short, stable reference for audit records: the same for every handle of one task. */
        public String ref() {
            return McpTaskHandles.ref(serverId, upstreamTaskId);
        }
    }

    /** Why a handle was not honoured. */
    public enum Problem {
        /** Not ours, changed, or not a handle at all. */
        UNKNOWN_TASK("unknown_task"),
        /** Ours, for another workspace. */
        OTHER_WORKSPACE("other_workspace"),
        /** Ours, past the age the gateway honours. */
        EXPIRED("expired");

        private final String value;

        Problem(String value) {
            this.value = value;
        }

        /** The reason recorded in audit. */
        public String value() {
            return value;
        }
    }

    /** A handle opened for a workspace: the handle, or the problem with it. */
    public record Opened(Handle handle, Problem problem) {
    }

    private final SecretKeySpec key;
    private final Duration maxAge;
    private final Clock clock;

    McpTaskHandles(byte[] root, Duration maxAge, Clock clock) {
        this.key = root == null ? null : new SecretKeySpec(root, "AES");
        this.maxAge = maxAge != null && !maxAge.isNegative() && !maxAge.isZero() ? maxAge : DEFAULT_MAX_AGE;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /** Handles keyed from the audit HMAC secret; {@link #UNAVAILABLE} when it is not set. */
    public static McpTaskHandles fromAuditSecret(String auditSecret, Duration maxAge, Clock clock) {
        if (auditSecret == null || auditSecret.isBlank()) {
            return UNAVAILABLE;
        }
        return new McpTaskHandles(hmac(auditSecret.getBytes(StandardCharsets.UTF_8), DERIVATION_LABEL), maxAge,
                clock);
    }

    /** Whether handles can be sealed: without them the gateway does not relay Tasks. */
    public boolean available() {
        return key != null;
    }

    /** How long a handle is honoured after the task was created. */
    public Duration maxAge() {
        return maxAge;
    }

    /** A new handle for a task the caller {@code owner} just created on {@code serverId}. */
    public String seal(String workspaceId, String serverId, String upstreamTaskId, String owner) {
        return seal(workspaceId, serverId, upstreamTaskId, owner, null);
    }

    /** A new handle for a task the caller {@code owner} just created on {@code serverId}, in session {@code sessionId}. */
    public String seal(String workspaceId, String serverId, String upstreamTaskId, String owner, String sessionId) {
        return seal(workspaceId, serverId, upstreamTaskId, owner, sessionId, null, null);
    }

    /**
     * A new handle that also names the tool whose call created the task, and the approval that call was allowed
     * under ({@code null} when it needed none).
     */
    public String seal(String workspaceId, String serverId, String upstreamTaskId, String owner, String sessionId,
                       String toolName, McpTaskApproval approval) {
        if (key == null) {
            throw new IllegalStateException("MCP task handles are not available: dvara.audit.hmac-secret is not set");
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("w", workspaceId);
        m.put("s", serverId);
        m.put("t", upstreamTaskId);
        m.put("o", owner);
        m.put("e", clock.instant().plus(maxAge).getEpochSecond());
        if (sessionId != null && !sessionId.isBlank()) {
            m.put("x", sessionId);
        }
        if (toolName != null && !toolName.isBlank()) {
            m.put("n", toolName);
        }
        if (approval != null && approval.approvalId() != null) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("i", approval.approvalId());
            a.put("d", approval.decision());
            a.put("h", approval.argumentsHash());
            a.put("e", approval.expiresAtMillis());
            m.put("a", a);
        }
        try {
            byte[] plain = JsonMapper.instance().writeValueAsString(m).getBytes(StandardCharsets.UTF_8);
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            // The prefix is authenticated too, so a handle cannot be moved to a later format.
            cipher.updateAAD(PREFIX.getBytes(StandardCharsets.UTF_8));
            byte[] sealed = cipher.doFinal(plain);
            byte[] out = new byte[iv.length + sealed.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(sealed, 0, out, iv.length, sealed.length);
            return PREFIX + ENCODER.encodeToString(out);
        } catch (Exception e) {
            throw new IllegalStateException("Could not seal an MCP task handle", e);
        }
    }

    /**
     * Opens a handle for the caller's workspace. A handle that is not ours, was changed, belongs to another workspace
     * or has expired is not honoured, and the problem says which, for the audit record only: the caller is told the
     * same "not found" for each.
     */
    public Opened open(String handle, String workspaceId) {
        Handle opened = read(handle);
        if (opened == null) {
            return new Opened(null, Problem.UNKNOWN_TASK);
        }
        if (workspaceId == null || !workspaceId.equals(opened.workspaceId())) {
            return new Opened(null, Problem.OTHER_WORKSPACE);
        }
        if (!clock.instant().isBefore(opened.expiresAt())) {
            return new Opened(null, Problem.EXPIRED);
        }
        return new Opened(opened, null);
    }

    /** What a handle carries, or {@code null} when it was not sealed with this key or was changed. */
    Handle read(String handle) {
        if (key == null || handle == null || !handle.startsWith(PREFIX) || handle.length() > MAX_HANDLE_LENGTH) {
            return null;
        }
        try {
            byte[] in = DECODER.decode(handle.substring(PREFIX.length()));
            if (in.length <= IV_BYTES) {
                return null;
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, in, 0, IV_BYTES));
            cipher.updateAAD(PREFIX.getBytes(StandardCharsets.UTF_8));
            byte[] plain = cipher.doFinal(in, IV_BYTES, in.length - IV_BYTES);
            Map<String, Object> m = JsonMapper.instance().readValue(new String(plain, StandardCharsets.UTF_8), MAP);
            String serverId = str(m.get("s"));
            String taskId = str(m.get("t"));
            if (serverId == null || taskId == null || !(m.get("e") instanceof Number expires)) {
                return null;
            }
            McpTaskApproval approval = null;
            if (m.get("a") instanceof Map<?, ?> a && a.get("i") != null) {
                approval = new McpTaskApproval(str(a.get("i")), str(a.get("d")), str(a.get("h")),
                        a.get("e") instanceof Number e ? e.longValue() : 0L);
            }
            return new Handle(str(m.get("w")), serverId, taskId, str(m.get("o")),
                    Instant.ofEpochSecond(expires.longValue()), str(m.get("x")), str(m.get("n")), approval);
        } catch (Exception e) {
            return null;   // not base64, not ours, changed, or not the shape we seal
        }
    }

    /** The first 16 hex characters of SHA-256 over the server and its task id. */
    public static String ref(String serverId, String upstreamTaskId) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((serverId + "\n" + upstreamTaskId).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String str(Object value) {
        return value == null ? null : value.toString();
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

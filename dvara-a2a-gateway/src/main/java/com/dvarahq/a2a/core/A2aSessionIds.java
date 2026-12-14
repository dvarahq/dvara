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

import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.trace.RequestIds;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The session id of a delegation hop. Every {@code message:send} and {@code message:stream} hop gets one, so
 * the session loop detector, the rate rule and the kill switch never skip a hop because its caller dropped
 * {@code X-Session-Id}.
 *
 * <ol>
 *   <li>A caller's {@code X-Session-Id} that passes {@link RequestIds#isSafe} always wins.</li>
 *   <li>Otherwise the session named by the delegation chain the hop carries, so an agent that forwards the
 *       chain but not the header stays in its root's session. The chain is verified later, for that session.</li>
 *   <li>Otherwise the A2A message's {@code contextId}, as {@code ctx:<contextId>}. A2A peers keep the
 *       {@code contextId} across a conversation, so this links the hops of an agent that drops the header.</li>
 *   <li>Otherwise a minted id.</li>
 * </ol>
 *
 * <p>Task operations are not delegations and keep the caller's header as it is.
 */
public final class A2aSessionIds {

    /** Prefix of a session id taken from the A2A {@code contextId}. */
    public static final String CONTEXT_PREFIX = "ctx:";

    private A2aSessionIds() {
    }

    /**
     * @param header    the caller's {@code X-Session-Id}, or null
     * @param contextId the inbound message's {@code contextId}, or null
     * @return the session id for the hop; never null
     */
    public static String resolve(String header, String contextId) {
        return resolve(header, null, contextId);
    }

    /**
     * @param header      the caller's {@code X-Session-Id}, or null
     * @param chainSession the session the hop's delegation chain names, unverified, or null
     * @param contextId   the inbound message's {@code contextId}, or null
     * @return the session id for the hop; never null
     */
    public static String resolve(String header, String chainSession, String contextId) {
        String checked = RequestIds.checked(header);
        if (checked != null) {
            return checked;
        }
        String fromChain = RequestIds.checked(chainSession);
        if (fromChain != null) {
            return fromChain;
        }
        if (contextId != null && !contextId.isBlank()) {
            String fromContext = CONTEXT_PREFIX + contextId;
            // A contextId the id check refuses (too long, or characters a log line must not carry) is still the
            // conversation's key: it is hashed rather than dropped, so its hops stay linked.
            return RequestIds.isSafe(fromContext) ? fromContext : CONTEXT_PREFIX + sha256Hex(contextId).substring(0, 32);
        }
        return Ids.newId();
    }

    private static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}

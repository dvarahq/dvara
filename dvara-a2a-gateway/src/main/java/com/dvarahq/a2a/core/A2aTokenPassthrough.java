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
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.apikey.DelegatedCredential;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A caller's DVARA API key is never sent to a peer agent. A DELEGATED agent sends the caller's
 * {@code X-Dvara-Delegated-Authorization} token on (passed through) or trades it in (token exchange); a caller who puts
 * the key it authenticated with in that header would have the key sent to the peer as a bearer token. The MCP plane
 * refuses the same thing ({@code MCP_TOKEN_PASSTHROUGH}). Checked on every A2A doorway before any agent is resolved:
 * the chain's {@code A2aAuthFilter}, which the stream, task and discovery doorways also run, and their fallbacks.
 *
 * <p>Any other DVARA API key or personal access token in that header is refused too, not only the caller's
 * own. The check is by shape ({@link DelegatedCredential}); the audit record says which case it was.
 */
public final class A2aTokenPassthrough {

    private static final Logger log = LoggerFactory.getLogger(A2aTokenPassthrough.class);

    /** The error code: 400, the caller can fix it. */
    public static final String CODE = "A2A_TOKEN_PASSTHROUGH";

    /** The audit event of the refusal. Names the key by id, never the key. */
    public static final String REFUSED_EVENT = "A2A_TOKEN_PASSTHROUGH_REFUSED";

    /** The message a caller reads. */
    public static final String MESSAGE = "The delegated token must not be the API key presented to the gateway; it "
            + "would be sent to the peer agent";

    /** The message when the delegated token is some other DVARA API key or personal access token. */
    public static final String OTHER_KEY_MESSAGE = "The delegated token must not be a DVARA API key or personal access "
            + "token; it would be sent to the peer agent";

    private A2aTokenPassthrough() {
    }

    /** Whether the delegated token must be refused: the caller's own API key, or any other DVARA credential. */
    public static boolean isPassthrough(String rawApiKey, String delegatedToken) {
        return reason(rawApiKey, delegatedToken) != null;
    }

    /**
     * Why the delegated token is refused, {@link DelegatedCredential#PASSTHROUGH} or
     * {@link DelegatedCredential#DVARA_CREDENTIAL}; null when it may be sent on.
     */
    public static String reason(String rawApiKey, String delegatedToken) {
        return DelegatedCredential.refusalReason(rawApiKey, delegatedToken).orElse(null);
    }

    /** The message a caller reads for {@code reason}. */
    public static String message(String reason) {
        return DelegatedCredential.DVARA_CREDENTIAL.equals(reason) ? OTHER_KEY_MESSAGE : MESSAGE;
    }

    /**
     * Records the refusal. Best-effort: the refusal does not depend on it.
     *
     * @param operation the A2A method, or {@code agent_card} for discovery
     */
    public static void record(AuditWriter auditWriter, String workspaceId, String apiKeyId, String targetAgentId,
                              String operation, String traceId) {
        record(auditWriter, workspaceId, apiKeyId, targetAgentId, operation, traceId, DelegatedCredential.PASSTHROUGH);
    }

    /**
     * Records the refusal, naming the reason. Best-effort: the refusal does not depend on it.
     *
     * @param reason {@link DelegatedCredential#PASSTHROUGH} or {@link DelegatedCredential#DVARA_CREDENTIAL}
     */
    public static void record(AuditWriter auditWriter, String workspaceId, String apiKeyId, String targetAgentId,
                              String operation, String traceId, String reason) {
        log.warn("A2A request refused: the delegated token is {}, key id={} agent={} trace_id={}",
                DelegatedCredential.DVARA_CREDENTIAL.equals(reason)
                        ? "a DVARA API key or access token" : "the caller's API key",
                apiKeyId, targetAgentId, traceId);
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("target_agent_id", targetAgentId);
            payload.put("operation", operation);
            payload.put("api_key_id", apiKeyId);
            payload.put("reason", reason);
            payload.put("error_code", CODE);
            payload.put("policy_decision", "DENY");
            payload.put("trace_id", traceId);
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), workspaceId, REFUSED_EVENT, payload));
        } catch (Exception e) {
            log.warn("Failed to write {} audit event: {}", REFUSED_EVENT, e.getMessage());
        }
    }

    /** The exception a doorway that does not run the chain throws. */
    public static GatewayException refusal() {
        return new GatewayException(CODE, MESSAGE);
    }

    /** The exception a doorway that does not run the chain throws, with the message for {@code reason}. */
    public static GatewayException refusal(String reason) {
        return new GatewayException(CODE, message(reason));
    }
}

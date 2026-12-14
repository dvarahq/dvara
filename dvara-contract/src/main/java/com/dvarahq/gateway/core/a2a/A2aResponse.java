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
package com.dvarahq.gateway.core.a2a;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

/**
 * The reply from a target agent B for a single governed A2A hop — the analogue of
 * {@code McpResponse} on the MCP plane. Carries the fields the A2A governance
 * engines need on the response side (latency, error, PII-in-response) without any
 * MCP typing.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class A2aResponse {

    /** Upstream HTTP status of the hop to the peer agent. */
    private int httpStatus;

    /**
     * Raw JSON-RPC result body returned by the peer. A peer can echo the message it was sent, the delegation token
     * included, so {@code toString()} shows the body with the token redacted.
     */
    @lombok.ToString.Exclude
    private Map<String, Object> body;

    /** {@link #body} as {@code toString()} shows it: the delegation token replaced by {@code [redacted]}. */
    @lombok.ToString.Include(name = "body")
    private Object bodyForLog() {
        return A2aDelegationChain.redacted(body);
    }

    /** End-to-end latency of the hop in milliseconds. */
    private long latencyMs;

    /** Gateway error code when the hop failed (null on success). */
    private String errorCode;

    /** Human-readable error detail (null on success). */
    private String errorMessage;

    /**
     * The peer's own JSON-RPC {@code error} object, when the hop failed because the peer answered one. The
     * plane passes on the peer's A2A code and reason from it, never its {@code data}. Null otherwise.
     */
    @lombok.ToString.Exclude
    private Map<String, Object> upstreamError;

    /**
     * Detail of a refusal the caller may branch on, beside {@link #errorCode}: members of the JSON-RPC error's
     * {@code data} at A2A 0.3, entries of its {@code ErrorInfo.metadata} at 1.0 (such as a delegation chain's
     * {@code reason}). Never the request's or the peer's content. Null when there is none.
     */
    private Map<String, String> errorDetail;
    /** Size of the response body in bytes. */
    private int responseBytes;

    /** True when the response-side PII scan flagged content in the reply. */
    private boolean piiInResponse;

    /**
     * The A2A protocol {@code contextId} from the peer's Task result ({@code result.contextId}),
     * or {@code null}. This is the server-generated, always-present conversation id — the
     * preferred source for hop-metering; falls back to {@link A2aRequest#messageContextId()}.
     *
     * <p>Since Q3-03-2 {@link #body} holds the peer's {@code result} (the Message or Task), so the
     * {@code contextId} is at the root. {@code result.contextId} is still read first, for a body built
     * before the connector unwrapped the envelope.
     */
    public String resultContextId() {
        if (body == null) {
            return null;
        }
        Object contextId = null;
        if (body.get("result") instanceof Map<?, ?> result) {
            contextId = result.get("contextId");
        }
        if (contextId == null) {
            contextId = body.get("contextId");
        }
        return contextId != null && !contextId.toString().isBlank() ? contextId.toString() : null;
    }
}
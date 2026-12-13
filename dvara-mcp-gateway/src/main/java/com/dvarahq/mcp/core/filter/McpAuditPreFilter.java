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
package com.dvarahq.mcp.core.filter;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpToolCallRecord;
import com.dvarahq.gateway.core.mcp.McpToolCallRepository;
import com.dvarahq.mcp.core.McpMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import com.dvarahq.gateway.core.tier.McpUsageThresholdEmitter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

public class McpAuditPreFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpAuditPreFilter.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private final AuditWriter auditWriter;
    private final MeterRegistry meterRegistry;
    private final McpToolCallRepository toolCallRepository;
    private final McpUsageThresholdEmitter mcpThresholdEmitter;

    public McpAuditPreFilter(AuditWriter auditWriter) {
        this(auditWriter, null);
    }

    public McpAuditPreFilter(AuditWriter auditWriter, McpToolCallRepository toolCallRepository) {
        this(auditWriter, toolCallRepository, McpUsageThresholdEmitter.NOOP);
    }

    public McpAuditPreFilter(AuditWriter auditWriter, McpToolCallRepository toolCallRepository,
                             McpUsageThresholdEmitter mcpThresholdEmitter) {
        this(auditWriter, toolCallRepository, mcpThresholdEmitter, null);
    }

    /** The overload that carries the meter registry. Added rather than widening the one
     *  above, so every existing caller and test keeps compiling; the registry is optional and a
     *  null one simply emits nothing. */
    public McpAuditPreFilter(AuditWriter auditWriter, McpToolCallRepository toolCallRepository,
                             McpUsageThresholdEmitter mcpThresholdEmitter, MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
        this.auditWriter = auditWriter;
        this.toolCallRepository = toolCallRepository;
        this.mcpThresholdEmitter = mcpThresholdEmitter != null
                ? mcpThresholdEmitter : McpUsageThresholdEmitter.NOOP;
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        writeIntentAudit(request);

        McpResponse response = chain.doFilter(request);

        // Inside recordingFinalOutcome the result is written there, once the response filters have run.
        ResultScope scope = RESULT_SCOPE.get();
        if (scope != null && scope.owner == null) {
            scope.owner = this;
            scope.request = request;
            scope.upstream = response;
        } else {
            recordResult(request, response);
        }

        return response;
    }

    private void recordResult(McpRequest request, McpResponse response) {
        writeResultAudit(request, response);
        saveToolCallRecord(request, response);
    }

    /** What this filter saw come back from the upstream, waiting for the outcome the caller gets. */
    private static final class ResultScope {
        McpAuditPreFilter owner;
        McpRequest request;
        McpResponse upstream;
    }

    private static final ThreadLocal<ResultScope> RESULT_SCOPE = new ThreadLocal<>();

    /**
     * Runs the rest of the chain and records the tool call's result with the outcome the caller got.
     *
     * <p>This filter writes MCP_TOOL_RESULT and the mcp_tool_calls row at order 700, and the PII (600) and
     * injection (650) filters act on the response after it: a response they refused was recorded as the upstream's
     * 200, and a rewritten one as unchanged. {@link McpAuditResultFilter} calls this ahead of them. The status, the
     * error and pii_in_response are the final response's; the latency and byte count stay the upstream's. A call
     * refused before this filter ran records nothing, as before. The chain runs on one thread, so the scope is a
     * thread-local.</p>
     */
    public static McpResponse recordingFinalOutcome(McpRequest request, McpFilterChain chain) {
        ResultScope previous = RESULT_SCOPE.get();
        ResultScope scope = new ResultScope();
        RESULT_SCOPE.set(scope);
        McpResponse outcome = null;
        try {
            outcome = chain.doFilter(request);
            return outcome;
        } finally {
            if (previous == null) {
                RESULT_SCOPE.remove();
            } else {
                RESULT_SCOPE.set(previous);
            }
            if (scope.owner != null) {
                scope.owner.recordResult(scope.request, outcome == null ? scope.upstream : McpResponse.builder()
                        .httpStatus(outcome.getHttpStatus())
                        .body(outcome.getBody())
                        .errorCode(outcome.getErrorCode())
                        .errorMessage(outcome.getErrorMessage())
                        .errorMessageQuotesContent(outcome.isErrorMessageQuotesContent())
                        .piiInResponse(outcome.isPiiInResponse() || scope.upstream.isPiiInResponse())
                        .latencyMs(scope.upstream.getLatencyMs())
                        .responseBytes(scope.upstream.getResponseBytes())
                        .build());
            }
        }
    }

    @Override
    public int order() {
        return 700;
    }

    private void writeIntentAudit(McpRequest request) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("server_id", request.getServerId());
            payload.put("operation", request.getOperation());
            if (request.getToolName() != null) {
                payload.put("tool_name", request.getToolName());
            }
            payload.put("trace_id", request.getTraceId());
            if (request.getSessionId() != null) {
                payload.put("session_id", request.getSessionId());
            }
            putAttribution(payload, request);
            putContainment(payload, request);
            if (request.getUserId() != null) {
                payload.put("user_id", request.getUserId());
            }
            // Who called, per tool call: how they authenticated and, for a token, which
            // authorization server vouched for them. user_id is then the token's sub.
            if (request.getAuthMethod() != null) {
                payload.put("auth_method", request.getAuthMethod());
            }
            if (request.getAuthIssuer() != null) {
                payload.put("auth_issuer", request.getAuthIssuer());
            }
            // The caller's credential beside the person it acts for, and the calling agent.
            if (request.getApiKeyId() != null) {
                payload.put("api_key_id", request.getApiKeyId());
            }
            if (request.getCallerPrincipal() != null) {
                payload.put("caller", request.getCallerPrincipal());
            }
            if (request.getBusinessTaskId() != null) {
                payload.put("business_task_id", request.getBusinessTaskId().toString());
            }
            if (request.getCallingAgent() != null) {
                payload.put("calling_agent", request.getCallingAgent());
            }
            if (request.getDelegatedUserId() != null) {
                payload.put("delegated_user", true);
                if (request.getDelegatedUserEmail() != null) {
                    payload.put("user_email", request.getDelegatedUserEmail());
                }
                if (request.getDelegatedUserGroups() != null) {
                    payload.put("user_groups", request.getDelegatedUserGroups());
                }
                if (request.getDelegatedUserIssuer() != null) {
                    payload.put("user_issuer", request.getDelegatedUserIssuer());
                }
            }
            // The OAuth client the token was issued to, and how it got its identifier.
            if (request.getClientId() != null) {
                payload.put("client_id", request.getClientId());
            }
            if (request.getClientRegistration() != null) {
                payload.put("client_registration", request.getClientRegistration());
            }
            if (request.isClientDeprecated()) {
                payload.put("client_registration_deprecated", true);
            }
            // The tool's risk hints in force when it ran, as the server declared them: what it claimed, so
            // "the server said this was read-only" can be answered afterwards. Empty when it declared none.
            if ("tools/call".equals(request.getOperation())) {
                var tool = com.dvarahq.gateway.core.mcp.McpToolAnnotations.find(request.getResolvedServer(),
                        request.getToolName());
                if (tool != null) {
                    payload.put("tool_annotations",
                            com.dvarahq.gateway.core.mcp.McpToolAnnotations.declared(tool.getAnnotations()));
                }
            }
            // What the MCP client said about itself on this request. Caller-supplied: evidence, not identity.
            if (request.getMcpProtocolVersion() != null) {
                payload.put("mcp_protocol_version", request.getMcpProtocolVersion());
            }
            // Header, meta or none: a request that named no revision is recorded as such.
            if (request.getMcpProtocolVersionSource() != null) {
                payload.put("mcp_protocol_version_source", request.getMcpProtocolVersionSource());
            }
            if (request.getMcpClientName() != null) {
                payload.put("mcp_client_name", request.getMcpClientName());
            }
            if (request.getMcpClientVersion() != null) {
                payload.put("mcp_client_version", request.getMcpClientVersion());
            }
            if (request.getMcpClientCapabilities() != null) {
                payload.put("mcp_client_capabilities", request.getMcpClientCapabilities());
            }
            if (request.getPolicyDecision() != null) {
                payload.put("policy_decision", request.getPolicyDecision());
            }
            if (request.getPiiAction() != null) {
                payload.put("pii_action", request.getPiiAction());
            }
            if (request.getAuthScopes() != null) {
                payload.put("scopes", request.getAuthScopes());
            }
            if (request.getDelegatedUserScopes() != null) {
                payload.put("delegated_user_scopes", request.getDelegatedUserScopes());
            }
            String argsHash = computeArgsHash(request.getBody());
            if (argsHash != null) {
                payload.put("args_hash", argsHash);
            }
            payload.put("pii_in_args", request.getPiiAction() != null);

            // Record the upstream auth mode. For DELEGATED, record a fingerprint of the caller's
            // on-behalf-of token — NEVER the token itself (it must not land in mcp_tool_calls / audit / logs).
            com.dvarahq.gateway.core.mcp.McpServer server = request.getResolvedServer();
            if (server != null && server.getAuthMode() != null) {
                payload.put("auth_mode", server.getAuthMode().name().toLowerCase());
                if (server.getAuthMode() == com.dvarahq.gateway.core.mcp.McpAuthMode.DELEGATED) {
                    if (request.getTokenExchange() != null) {
                        // Exchanged: who acted for whom, toward which upstream, by fingerprint; never a token
                        request.getTokenExchange().putOnAudit(payload);
                    } else {
                        if (request.getDelegationMode() != null) {
                            payload.put("delegation_mode", request.getDelegationMode());   // passthrough
                        }
                        if (request.getDelegatedToken() != null) {
                            payload.put("token_fingerprint", tokenFingerprint(request.getDelegatedToken()));
                        }
                    }
                }
            }
            // How the gateway authenticated to the server, and the names of the headers it sent. Never a value.
            if (server != null && server.getUpstreamAuth() != null && !server.getUpstreamAuth().isEmpty()) {
                payload.put("upstream_auth", server.getUpstreamAuth().effectivePlacement().name()
                        .toLowerCase(java.util.Locale.ROOT));
                java.util.List<String> names = new java.util.ArrayList<>();
                if (server.getUpstreamAuth().effectivePlacement()
                        == com.dvarahq.gateway.core.mcp.McpCredentialPlacement.HEADER) {
                    names.add(server.getUpstreamAuth().getHeaderName().trim());
                }
                if (server.getCallHeaders() != null) {
                    names.addAll(server.getCallHeaders().keySet());
                }
                payload.put("upstream_header_names", names);
            }

            AuditEvent event = new AuditEvent(
                    Ids.newId(),
                    java.time.Instant.now(),
                    request.getWorkspaceId(),
                    "MCP_TOOL_INTENT",
                    payload);
            auditWriter.write(event);
        } catch (Exception e) {
            log.warn("Failed to write MCP_TOOL_INTENT audit event: {}", e.getMessage());
        }
    }

    private void writeResultAudit(McpRequest request, McpResponse response) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("server_id", request.getServerId());
            payload.put("operation", request.getOperation());
            if (request.getToolName() != null) {
                payload.put("tool_name", request.getToolName());
            }
            payload.put("trace_id", request.getTraceId());
            if (request.getSessionId() != null) {
                payload.put("session_id", request.getSessionId());
            }
            putAttribution(payload, request);
            putContainment(payload, request);
            payload.put("http_status", response.getHttpStatus());
            payload.put("latency_ms", response.getLatencyMs());
            payload.put("response_bytes", response.getResponseBytes());
            boolean isError = response.getHttpStatus() >= 400 || response.getErrorCode() != null;
            payload.put("is_error", isError);
            payload.put("pii_in_response", response.isPiiInResponse());
            if (response.getErrorCode() != null) {
                payload.put("error_code", response.getErrorCode());
            }
            if (response.getErrorMessage() != null) {
                if (response.isErrorMessageQuotesContent()) {
                    // The message quotes the call's arguments or result. The caller had it; the record
                    // keeps the code and says a message was withheld, never the text.
                    payload.put("error_message_withheld", true);
                } else {
                    payload.put("error_message", response.getErrorMessage());
                }
            }
            if (request.getUpstreamProtocolVersion() != null) {
                // The revision the gateway spoke to the server, which can differ from the caller's own.
                payload.put("mcp_upstream_protocol_version", request.getUpstreamProtocolVersion());
            }
            if (request.getPolicyDecision() != null) {
                payload.put("policy_decision", request.getPolicyDecision());
            }
            if (request.getPiiAction() != null) {
                payload.put("pii_action", request.getPiiAction());
            }
            if (request.getResponseProjection() != null) {
                // The names of the fields the response projection saw or removed, never their values.
                payload.putAll(request.getResponseProjection());
            }

            AuditEvent event = new AuditEvent(
                    Ids.newId(),
                    java.time.Instant.now(),
                    request.getWorkspaceId(),
                    "MCP_TOOL_RESULT",
                    payload);
            auditWriter.write(event);
        } catch (Exception e) {
            log.warn("Failed to write MCP_TOOL_RESULT audit event: {}", e.getMessage());
        }
    }

    /**
     * The caller's end user and the call's recorded tags (its own, {@code user}, {@code session}) on an audit
     * payload, so one tag's trail reads the same across the three planes. Absent when the caller named none.
     */
    public static void putAttribution(Map<String, Object> payload, McpRequest request) {
        com.dvarahq.gateway.core.attribution.CallerAttribution.putOnAudit(payload, request.getAttribution(),
                request.getSessionId());
    }

    /**
     * The containment declared for the server that ran the call, as {@code containment}: {@code gateway-child}
     * for a STDIO server, otherwise what the owner declared, or {@code none}. What the owner said, not something the
     * gateway checked. Absent when the call resolved no server.
     */
    public static void putContainment(Map<String, Object> payload, McpRequest request) {
        String containment = containment(request);
        if (containment != null) {
            payload.put("containment", containment);
        }
    }

    /**
     * The containment the call's records carry, or null when it resolved no server. One method for the audit records
     * and the {@code mcp_tool_calls} row, so the two cannot differ.
     */
    public static String containment(McpRequest request) {
        com.dvarahq.gateway.core.mcp.McpContainment containment =
                com.dvarahq.gateway.core.mcp.McpContainment.effective(request.getResolvedServer());
        return containment == null ? null : containment.wire();
    }

    private void saveToolCallRecord(McpRequest request, McpResponse response) {
        if (toolCallRepository == null) return;
        try {
            boolean isError = response.getHttpStatus() >= 400 || response.getErrorCode() != null;
            McpToolCallRecord record = toolCallRecord(request, response);
            toolCallRepository.save(record);
            // Emit here, beside the row and the audit event, so all three describe the same
            // event and cannot drift. mcp_tool_calls_total and mcp_tool_call_latency_seconds were
            // documented and built but never incremented; nothing called their recorder at all.
            McpMetrics.toolCall(meterRegistry, record.getWorkspaceId(), record.getServerId(),
                    record.getToolName(), isError ? "error" : "success",
                    response.getLatencyMs());
            // Nudge on MCP-call over-band (fire-and-forget; never blocks).
            mcpThresholdEmitter.evaluate(record.getWorkspaceId());
        } catch (com.dvarahq.gateway.core.localstore.RecordNotKeptException e) {
            // The row is on disk before the call is answered, or the call is answered with an error.
            throw e;
        } catch (Exception e) {
            log.warn("Failed to save MCP tool call record: {}", e.getMessage());
        }
    }

    /**
     * The {@code mcp_tool_calls} row for a call and its outcome. Also what {@link McpPolicyFilter} records for a call
     * a policy denied, so the two rows cannot drift.
     */
    public static McpToolCallRecord toolCallRecord(McpRequest request, McpResponse response) {
        boolean isError = response.getHttpStatus() >= 400 || response.getErrorCode() != null;
        return McpToolCallRecord.builder()
                .id(Ids.newId())
                .workspaceId(request.getWorkspaceId())
                .sessionId(request.getSessionId())
                .traceId(request.getTraceId())
                .serverId(request.getServerId())
                .toolName(request.getToolName())
                .operation(request.getOperation())
                .userId(request.getUserId())
                .policyDecision(request.getPolicyDecision())
                .httpStatus(response.getHttpStatus())
                .latencyMs(response.getLatencyMs())
                .responseBytes(response.getResponseBytes())
                .isError(isError)
                .errorCode(response.getErrorCode())
                .piiInArgs(request.getPiiAction() != null)
                .piiInResponse(response.isPiiInResponse())
                .timestamp(Instant.now())
                .authMode(authMode(request))
                .credentialFingerprint(storedCredentialFingerprint(request))
                .tags(request.recordedTags())
                // How a DELEGATED call's token reached the server, and the exchanged token by fingerprint
                .delegationMode("DELEGATED".equals(authMode(request)) ? request.getDelegationMode() : null)
                .issuedTokenFingerprint(request.getTokenExchange() == null ? null
                        : request.getTokenExchange().issuedTokenFingerprint())
                .exchangeAudience(request.getTokenExchange() == null ? null : request.getTokenExchange().audience())
                .exchangeScopes(request.getTokenExchange() == null ? null : request.getTokenExchange().recordedScopes())
                .containment(containment(request))   // what MCP_TOOL_RESULT carries
                .build();
    }

    /** The server's auth mode, or null when the call never resolved a server. */
    private static String authMode(McpRequest request) {
        if (request.getResolvedServer() == null) {
            return null;
        }
        return request.getResolvedServer().getAuthMode() == com.dvarahq.gateway.core.mcp.McpAuthMode.DELEGATED
                ? "DELEGATED" : "STORED";
    }

    /**
     * The HMAC of the stored credential this call sent upstream, the LLM plane's
     * {@code CredentialFingerprint}. Null for a delegated call: the caller's own token is not a stored
     * credential, and fingerprinting it would put end-user tokens in the forensic index for stored ones.
     */
    private static String storedCredentialFingerprint(McpRequest request) {
        if (!"STORED".equals(authMode(request))) {
            return null;
        }
        return com.dvarahq.core.credential.CredentialFingerprint.of(request.getResolvedCredential());
    }

    /** A short SHA-256 hex prefix of the delegated token — an audit handle that never reveals the
     *  token (12 hex chars = 48 bits, enough to correlate calls without being reversible). */
    private static String tokenFingerprint(String token) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(hash).substring(0, 12);
        } catch (Exception e) {
            return "sha256:unavailable";
        }
    }

    private String computeArgsHash(Map<String, Object> body) {
        if (body == null || body.isEmpty()) return null;
        try {
            byte[] json = OBJECT_MAPPER.writeValueAsBytes(body);
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(json);
            return HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            log.debug("Failed to compute args hash: {}", e.getMessage());
            return null;
        }
    }
}

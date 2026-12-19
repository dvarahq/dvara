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
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.policy.PolicyContext;
import com.dvarahq.core.policy.PolicyDecision;
import com.dvarahq.core.policy.PolicyEngine;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class McpPolicyFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpPolicyFilter.class);

    private final PolicyEngine policyEngine;
    private final AuditWriter auditWriter;
    private final ObservationRegistry observationRegistry;

    /** Where a denied call's tool-call row goes; null records none. */
    private final com.dvarahq.gateway.core.mcp.McpToolCallRepository toolCallRepository;

    public McpPolicyFilter(PolicyEngine policyEngine, AuditWriter auditWriter,
                            ObservationRegistry observationRegistry) {
        this(policyEngine, auditWriter, observationRegistry, null);
    }

    public McpPolicyFilter(PolicyEngine policyEngine, AuditWriter auditWriter,
                            ObservationRegistry observationRegistry,
                            com.dvarahq.gateway.core.mcp.McpToolCallRepository toolCallRepository) {
        this.policyEngine = policyEngine;
        this.auditWriter = auditWriter;
        this.observationRegistry = observationRegistry;
        this.toolCallRepository = toolCallRepository;
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        Observation obs = Observation.createNotStarted("mcp.filter.policy", observationRegistry);
        obs.start();
        try {
            PolicyContext context = buildPolicyContext(request);
            ChatRequest chatRequest = buildSyntheticChatRequest(request);

            PolicyDecision decision = policyEngine.evaluate(context, chatRequest);
            if (McpRequest.SAMPLED_TOOL_OFFER.equals(request.getSampledToolCheck())) {
                // A tool a server offers a model in sampling, before the model call. Only a DENY refuses it: a hold
                // is decided when the model calls the tool, and an argument rule cannot be judged yet. No tool was
                // called, so there is no tool-call row.
                if (!decision.allowed() && !decision.approvalRequired()) {
                    obs.lowCardinalityKeyValue("decision", "DENY");
                    writeAuditEvent(request, decision, null);
                    return deniedResponse(decision);
                }
                obs.lowCardinalityKeyValue("decision", "ALLOW");
                return chain.doFilter(request);
            }
            String proposalCallId = null;
            if (decision.allowed() || decision.approvalRequired()) {
                // An after-the-answer rule matched the model's proposal this call carries out. Its DENY wins
                // over a live hold; its REQUIRE_APPROVAL holds a call the live rules allowed.
                var proposal = proposalRule(request);
                if (proposal != null && proposal.policyAction() != null) {
                    proposalCallId = proposal.callId();
                    String[] ids = ruleIds(proposal.policyRule());
                    if ("DENY".equals(proposal.policyAction())) {
                        decision = PolicyDecision.deny("Refused by policy rule " + ids[1] + ": it matched this tool "
                                + "call when the model proposed it", ids[0], ids[1]);
                    } else if ("REQUIRE_APPROVAL".equals(proposal.policyAction()) && !decision.approvalRequired()) {
                        decision = PolicyDecision.approvalRequired("Held by policy rule " + ids[1] + ": it matched "
                                + "this tool call when the model proposed it", ids[0], ids[1], decision.warnings());
                    }
                }
            }

            if (decision.approvalRequired()) {
                // A REQUIRE_APPROVAL rule matched (and no DENY did). The call waits for a person at the
                // approval gate (550), as a held chat call does on /v1; a gateway with approvals off refuses it there.
                obs.lowCardinalityKeyValue("decision", "REQUIRE_APPROVAL");
                request.setPolicyHold(holdRule(decision));
                request.setPolicyDecision("ALLOW");
            } else if (!decision.allowed()) {
                obs.lowCardinalityKeyValue("decision", "DENY");
                // The decision is on the request, as it is for an allowed call, so every record of the
                // call carries it.
                request.setPolicyDecision("DENY");
                writeAuditEvent(request, decision, proposalCallId);
                McpResponse denied = deniedResponse(decision);
                recordDenied(request, denied);
                return denied;
            } else {
                obs.lowCardinalityKeyValue("decision", "ALLOW");
                request.setPolicyDecision("ALLOW");
            }
        } catch (Exception e) {
            // Only *our own* policy evaluation is guarded here — a failure to evaluate the
            // policy surfaces as MCP_POLICY_ERROR.
            obs.error(e);
            log.error("Policy evaluation failed for MCP request to server {}: {}",
                    request.getServerId(), e.getMessage(), e);
            return McpResponse.builder()
                    .httpStatus(500)
                    .errorCode("MCP_POLICY_ERROR")
                    .errorMessage("Policy evaluation failed")
                    .body(Map.of("error", Map.of(
                            "message", "Policy evaluation failed",
                            "type", "mcp_error",
                            "code", "mcp_policy_error")))
                    .build();
        } finally {
            obs.stop();
        }
        // Downstream filters run OUTSIDE the policy-eval try/catch: their governance signals
        // (AGENT_LOOP_DETECTED, approval, guardrail, upstream errors) must propagate as-is and
        // never be masked as MCP_POLICY_ERROR.
        return chain.doFilter(request);
    }

    @Override
    public int order() {
        return 500;
    }

    /** A tool call a model asks for in sampling gets this check too, as a {@code tools/call} of that tool would. */
    @Override
    public boolean checksSampledToolCalls() {
        return true;
    }

    /**
     * A tool a server offers a model in sampling gets this check too, before the model call: a tool a policy denies is
     * refused there, so the model is never shown it. Rules on the tool's arguments are left out, as there are none yet.
     */
    @Override
    public boolean checksSampledToolOffers() {
        return true;
    }

    /**
     * The policy context attribute for a tool whose arguments are not known yet (an offered tool). An argument rule
     * ({@code McpArgRule.ARGUMENTS_NOT_YET_KNOWN}, the same text) does not match while it is set.
     */
    static final String ARGUMENTS_NOT_YET_KNOWN = "mcp.args.not_yet_known";

    private static McpResponse deniedResponse(PolicyDecision decision) {
        String reason = decision.reason() != null ? decision.reason() : "Request denied by policy";
        return McpResponse.builder()
                .httpStatus(403)
                .errorCode("MCP_POLICY_DENIED")
                .errorMessage(reason)
                .body(Map.of("error", Map.of(
                        "message", reason,
                        "type", "mcp_policy_denied",
                        "code", "mcp_policy_denied")))
                .build();
    }

    /** The rule name the approval gate records for a hold a policy rule asked for. */
    public static final String POLICY_HOLD_PREFIX = "policy:";

    static String holdRule(PolicyDecision decision) {
        return POLICY_HOLD_PREFIX + (decision.policyId() != null ? decision.policyId() : "draft") + "/"
                + (decision.ruleId() != null ? decision.ruleId() : "rule");
    }

    /**
     * The session's provenance for policy: {@code context.provenance} and the model's proposal a
     * call carries out. An add-on may supply it; the default adds nothing.
     */
    private volatile com.dvarahq.gateway.core.mcp.McpPolicyProvenance sessionProvenance =
            com.dvarahq.gateway.core.mcp.McpPolicyProvenance.NONE;

    public void setSessionProvenance(com.dvarahq.gateway.core.mcp.McpPolicyProvenance sessionProvenance) {
        this.sessionProvenance = sessionProvenance != null ? sessionProvenance
                : com.dvarahq.gateway.core.mcp.McpPolicyProvenance.NONE;
    }

    /** The model's proposal this {@code tools/call} carries out; null when there is none. */
    com.dvarahq.gateway.core.mcp.McpPolicyProvenance.Proposal proposalRule(McpRequest request) {
        if (!"tools/call".equals(request.getOperation()) || request.getToolName() == null) {
            return null;
        }
        try {
            return sessionProvenance.proposal(request);
        } catch (RuntimeException e) {
            log.warn("Could not read the model's proposal of tool {} on server {}: {}", request.getToolName(),
                    request.getServerId(), e.toString());
            return null;
        }
    }

    /** The policy and rule ids of {@code policy:<policy id>/<rule id>}. */
    static String[] ruleIds(String rule) {
        String body = rule != null && rule.startsWith(POLICY_HOLD_PREFIX) ? rule.substring(POLICY_HOLD_PREFIX.length())
                : rule == null ? "" : rule;
        int slash = body.indexOf('/');
        return slash < 0 ? new String[]{null, body.isEmpty() ? null : body}
                : new String[]{body.substring(0, slash), body.substring(slash + 1)};
    }

    /** The workspaces, for the provenance lists; null reads none, so the tool's hints decide. */
    private volatile java.util.function.Supplier<com.dvarahq.core.workspace.WorkspaceRepository> workspaces = () -> null;

    /** What {@code context.mcp_tool.consequential} reads on a {@code tools/call}: the workspace's lists. */
    public void setWorkspaces(java.util.function.Supplier<com.dvarahq.core.workspace.WorkspaceRepository> workspaces) {
        this.workspaces = workspaces != null ? workspaces : () -> null;
    }

    /**
     * The called tool's consequential answer and the session's provenance, as policy attributes. The same
     * answer the provenance rule gives ({@code McpProvenanceSettings.consequential}). The session's marks say
     * untrusted content was present in the session before this call, never that it caused the call; they are per
     * session, so no tool message is joined exactly. A failure leaves both out: the names then read false and empty.
     */
    private void putProvenance(Map<String, Object> attributes, McpRequest request,
                               com.dvarahq.gateway.core.mcp.McpToolDefinition tool) {
        try {
            Map<String, Object> settings = Map.of();
            var repository = workspaces.get();
            if (repository != null && request.getWorkspaceId() != null) {
                settings = repository.findById(request.getWorkspaceId())
                        .map(com.dvarahq.core.workspace.Workspace::governanceSettings).orElse(Map.of());
            }
            attributes.put(MCP_TOOL_CONSEQUENTIAL_ATTRIBUTE,
                    com.dvarahq.mcp.core.provenance.McpProvenanceSettings.consequential(settings,
                            request.getServerId(), tool, request.getToolName()) != null);
            sessionProvenance.attributes(attributes, request);
        } catch (RuntimeException e) {
            log.warn("Could not read the provenance of tool {} on server {} for policy: {}", request.getToolName(),
                    request.getServerId(), e.toString());
        }
    }

    /** The policy attribute {@code context.mcp_tool.consequential} reads. */
    public static final String MCP_TOOL_CONSEQUENTIAL_ATTRIBUTE = "mcp.tool_consequential";
    /** The policy attribute {@code context.provenance} reads (a {@code ContextProvenance}). */
    public static final String PROVENANCE_ATTRIBUTE =
            com.dvarahq.gateway.core.mcp.McpPolicyProvenance.PROVENANCE_ATTRIBUTE;

    /** The policy attributes holding the verified token's {@code sub} and groups. */
    public static final String AUTH_SUB_ATTRIBUTE = "mcp.auth.sub";
    public static final String AUTH_GROUPS_ATTRIBUTE = "mcp.auth.groups";

    /**
     * Whether the workspace's policy lets this caller call {@code toolName} on {@code server}, asked by
     * {@code tools/list} so a tool the caller may not call is not listed. The question is the one a {@code tools/call}
     * asks, with no arguments: a rule that denies by argument value is decided at call time, not here. Nothing is
     * audited: a listing records no denial. A failure to evaluate lists the tool (the call is still checked).
     */
    public boolean allowsListing(String workspaceId, com.dvarahq.gateway.core.mcp.McpServer server, String toolName,
                                 String authMethod, String authIssuer, String authSubject, List<String> authGroups) {
        McpRequest probe = McpRequest.builder()
                .workspaceId(workspaceId)
                .serverId(server.getServerId())
                .resolvedServer(server)
                .operation("tools/call")
                .toolName(toolName)
                .userId(authSubject)
                .authMethod(authMethod)
                .authIssuer(authIssuer)
                .authSubject(authSubject)
                .authGroups(authGroups)
                .build();
        try {
            return policyEngine.evaluate(buildPolicyContext(probe), buildSyntheticChatRequest(probe)).allowed();
        } catch (RuntimeException e) {
            log.warn("Policy evaluation failed while listing tool {} of server {}: {}", toolName,
                    server.getServerId(), e.getClass().getSimpleName());
            return true;
        }
    }

    /** The policy attribute holding a called tool's four risk hints in force. */
    public static final String TOOL_ANNOTATIONS_ATTRIBUTE = "mcp.tool_annotations";

    private PolicyContext buildPolicyContext(McpRequest request) {
        Map<String, Object> attributes = new LinkedHashMap<>();
        attributes.put("mcp.server_id", request.getServerId());
        attributes.put("mcp.operation", request.getOperation());
        if (request.getToolName() != null) {
            attributes.put("mcp.tool_name", request.getToolName());
        }
        if (request.getSessionId() != null) {
            attributes.put("mcp.session_id", request.getSessionId());
        }
        // The caller's identity, so a policy can tell a token from a key and one issuer from another.
        if (request.getAuthMethod() != null) {
            attributes.put("mcp.auth.method", request.getAuthMethod());
        }
        if (request.getAuthIssuer() != null) {
            attributes.put("mcp.auth.issuer", request.getAuthIssuer());
        }
        // The verified token's sub and groups, never a header or the body. CEL reads them as
        // context.auth.sub and context.auth.groups. Absent for an API key.
        if (request.getAuthSubject() != null) {
            attributes.put(AUTH_SUB_ATTRIBUTE, request.getAuthSubject());
        }
        if (request.getAuthGroups() != null && !request.getAuthGroups().isEmpty()) {
            attributes.put(AUTH_GROUPS_ATTRIBUTE, List.copyOf(request.getAuthGroups()));
        }
        // A tool offered in sampling has no arguments yet: a rule on them is left out until the model calls the tool.
        if (McpRequest.SAMPLED_TOOL_OFFER.equals(request.getSampledToolCheck())) {
            attributes.put(ARGUMENTS_NOT_YET_KNOWN, Boolean.TRUE);
        }
        // Whether the arguments were validated against the tool's inputSchema (absent: no schema).
        if (request.getArgumentsSchemaValid() != null) {
            attributes.put("mcp.args.schema_valid", request.getArgumentsSchemaValid());
        }
        // The OAuth client, so a workspace policy can allow-list published client identities.
        if (request.getClientId() != null) {
            attributes.put("mcp.client_id", request.getClientId());
        }
        if (request.getClientRegistration() != null) {
            attributes.put("mcp.client_registration", request.getClientRegistration());
        }
        // The end user and tags the caller named: caller-asserted, so a rule may scope a tool to a customer
        // but they are never an identity. CEL reads them as context.end_user and context.tags.
        putAttribution(attributes, request.getAttribution(), request.getSessionId());
        if (request.getResolvedServer() != null && request.getResolvedServer().getTags() != null) {
            attributes.put("mcp.server_tags", List.copyOf(request.getResolvedServer().getTags()));
        }
        // The tool's four risk hints in force, from the synced catalog (never from the caller), each with the
        // specification's default when the server declared none. A policy matches on them as claims.
        if ("tools/call".equals(request.getOperation()) && request.getToolName() != null) {
            var tool = com.dvarahq.gateway.core.mcp.McpToolAnnotations.find(request.getResolvedServer(),
                    request.getToolName());
            attributes.put(TOOL_ANNOTATIONS_ATTRIBUTE, com.dvarahq.gateway.core.mcp.McpToolAnnotations.effective(
                    tool != null ? tool.getAnnotations() : null));
            putProvenance(attributes, request, tool);
        }
        // The key's ID, never the key. PolicyContext specifies an id and the LLM plane passes one;
        // this passed getApiKey(), which is the live credential the request class keeps out of its
        // own toString. Nothing read it in a way that escaped, and that is the only reason this is a
        // correction rather than an incident.
        return new PolicyContext(request.getWorkspaceId(), request.getUserId(), request.getApiKeyId(), attributes);
    }

    /** The attribute names CelEnvironment reads {@code context.end_user} and {@code context.tags} from. */
    public static final String END_USER_ATTRIBUTE = "end_user";
    public static final String TAGS_ATTRIBUTE = "tags";

    /** The caller's end user and recorded tags (its own, {@code user}, {@code session}) on a policy context. */
    public static void putAttribution(Map<String, Object> attributes,
                                      com.dvarahq.gateway.core.attribution.CallerAttribution attribution,
                                      String sessionId) {
        if (attribution == null) {
            attribution = com.dvarahq.gateway.core.attribution.CallerAttribution.NONE;
        }
        if (attribution.endUser() != null) {
            attributes.put(END_USER_ATTRIBUTE, attribution.endUser());
        }
        Map<String, String> tags = attribution.recordedTags(sessionId);
        if (tags != null) {
            attributes.put(TAGS_ATTRIBUTE, tags);
        }
    }

    private ChatRequest buildSyntheticChatRequest(McpRequest request) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("mcp.server_id", request.getServerId());
        metadata.put("mcp.operation", request.getOperation());
        if (request.getToolName() != null) {
            metadata.put("mcp.tool_name", request.getToolName());
        }
        // The tool's arguments, as every other MCP filter reads them: body.arguments, not the whole body. The body is
        // {name, arguments}, so passing it made an mcp_arg rule look its argument up at the wrong level, find nothing
        // and match every call. A dry run passes the arguments map, and now a live call does too.
        if (request.getBody() != null) {
            metadata.put("mcp.args", McpToolInputSchemaFilter.arguments(request));
        }
        return ChatRequest.builder()
                .model(null)
                .messages(null)
                .stream(false)
                .metadata(metadata)
                .build();
    }

    /**
     * The tool-call row for a denied call. The audit filter records a call's row, and it runs after this one,
     * so a call a policy denied had no row at all: the control plane's tool-call list and session timeline never showed the
     * calls a policy blocked, and a query for {@code policy_decision = 'DENY'} found none. The row carries
     * {@code policy_decision = DENY}; the policy and rule that decided are on the {@code MCP_POLICY_DENIED} audit
     * event with the same trace id. The call never reached its server, so it is not counted as a governed call.
     */
    private void recordDenied(McpRequest request, McpResponse denied) {
        if (toolCallRepository == null) {
            return;
        }
        try {
            toolCallRepository.save(McpAuditPreFilter.toolCallRecord(request, denied));
        } catch (Exception e) {
            log.warn("Failed to save the tool-call row of a policy-denied MCP call: {}", e.getMessage());
        }
    }

    private void writeAuditEvent(McpRequest request, PolicyDecision decision, String proposalCallId) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("server_id", request.getServerId());
            payload.put("operation", request.getOperation());
            if (request.getToolName() != null) {
                payload.put("tool_name", request.getToolName());
            }
            payload.put("policy_decision", "DENY");
            payload.put("deny_reason", decision.reason());
            if (decision.policyId() != null) {
                payload.put("policy_id", decision.policyId());
            }
            if (decision.ruleId() != null) {
                payload.put("rule_id", decision.ruleId());
            }
            payload.put("trace_id", request.getTraceId());
            if (request.getSampledToolCheck() != null) {
                // Checked for a sampling exchange: "offer" (before the model call) or "call" (the model's tool call).
                payload.put("sampled_tool_check", request.getSampledToolCheck());
            }
            if (proposalCallId != null) {
                // Decided after the model's answer, on the proposal this call carries out.
                payload.put("proposed_tool_call_id", proposalCallId);
            }
            McpAuditPreFilter.putAttribution(payload, request);   // a denial per customer reads by tag

            AuditEvent event = new AuditEvent(
                    Ids.newId(),
                    Instant.now(),
                    request.getWorkspaceId(),
                    "MCP_POLICY_DENIED",
                    payload);
            auditWriter.write(event);
        } catch (Exception e) {
            log.warn("Failed to write MCP_POLICY_DENIED audit event: {}", e.getMessage());
        }
    }
}

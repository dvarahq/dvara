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
package com.dvarahq.mcp.core.input;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.id.Ids;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.policy.PolicyContext;
import com.dvarahq.core.policy.PolicyDecision;
import com.dvarahq.core.policy.PolicyEngine;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Governs MCP multi round-trip requests (MCP 2026-07-28).
 *
 * <p>A server can answer a call with {@code resultType: "input_required"}, a map of input requests and an opaque
 * {@code requestState}; the client gathers the input and retries the call with {@code inputResponses} and the same
 * state. Through a proxy each input request is a decision:
 * <ul>
 *   <li><b>{@code sampling/createMessage}</b> is a tool server asking the client to run a model call. Relayed, that
 *       call would not go through the LLM plane: no policy, no PII scan, no budget, no cost record, no audit. So it is
 *       <b>never relayed</b>. By default it is refused, with {@value #SAMPLING_REFUSED}. A workspace can choose
 *       ({@value #SAMPLING_MODE_KEY}{@code : gateway}) to have the gateway answer it itself: the model call goes
 *       through the LLM plane as the caller ({@link McpSamplingExecutor}), and the gateway retries the call to the
 *       server with the answer, so the caller sees one call. See {@code fulfil}.</li>
 *   <li><b>{@code elicitation/create}</b> is a question the server puts to a person. Relayed by default; its text then
 *       passes the injection filter (650) like any result. A workspace can refuse it.</li>
 *   <li><b>{@code roots/list}</b> discloses the client's filesystem roots to the server. Refused by default; a
 *       workspace can allow it.</li>
 *   <li>Anything else is refused: the specification allows only those three.</li>
 * </ul>
 * A type is decided by the workspace setting {@code mcp.input_requests.<type>} ({@code allow} or {@code refuse}), else
 * {@code dvara.mcp-gateway.input-requests.<type>}, and then the workspace's policies, which see operation
 * {@code input_requests/<type>}. One refused request refuses the whole result: a partial set would leave the server
 * unable to finish. A surface that cannot carry a round trip back ({@link McpRequest#isInputRequestsRelayable()}) relays
 * none, and refuses a retry, with {@value #UNSUPPORTED}.
 *
 * <p>{@code requestState} is attacker-controlled when the server is hostile. It is never parsed. It must be a string no
 * larger than {@code max-request-state-bytes}, both ways, or it is refused with {@value #STATE_INVALID}. It is recorded
 * as its size and SHA-256, never its content, so a retry ({@value #RESPONDED_EVENT}) can be joined to the result that
 * asked for it ({@value #REQUESTED_EVENT}): the round trips of one logical call. Each round trip is also a governed
 * call in its own right, so the budget, the rate limit and loop detection each count it.
 *
 * <p>Order 795: just inside routing, so it decides on the server's answer before any other filter reads it.
 */
public class McpInputRequestFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpInputRequestFilter.class);

    public static final String REQUESTED_EVENT = "MCP_INPUT_REQUESTED";
    public static final String RESPONDED_EVENT = "MCP_INPUT_RESPONDED";
    public static final String SAMPLING_REFUSED = "MCP_SAMPLING_REFUSED";
    /** The model call the gateway made for a server's sampling request was refused or failed on the LLM plane. */
    public static final String SAMPLING_FAILED = "MCP_SAMPLING_FAILED";
    /** One model call the gateway made for a server's sampling request. */
    public static final String SAMPLING_EVENT = "MCP_SAMPLING_CALL";
    /** One tool call a model asked for in sampling, checked as a {@code tools/call} of that tool would be. */
    public static final String SAMPLING_TOOL_CALL_EVENT = "MCP_SAMPLING_TOOL_CALL";
    /** A model's tool call in sampling failed a check: the answer is not sent to the server. */
    public static final String SAMPLING_TOOL_CALL_REFUSED = "MCP_SAMPLING_TOOL_CALL_REFUSED";
    /** The workspace setting: {@code allow} lets the model use the asking server's tools in sampling. */
    public static final String SAMPLING_TOOLS_KEY = McpSamplingSettings.TOOLS_KEY;
    /** The workspace setting: {@code gateway} has the gateway answer sampling; anything else refuses it. */
    public static final String SAMPLING_MODE_KEY = McpSamplingSettings.MODE_KEY;
    /** The workspace setting naming the model a sampling call asks the LLM plane for. */
    public static final String SAMPLING_MODEL_KEY = McpSamplingSettings.MODEL_KEY;
    /** The value of {@value #SAMPLING_MODE_KEY} that turns it on. */
    public static final String SAMPLING_BY_GATEWAY = McpSamplingSettings.GATEWAY;
    /** {@code metadata.dvara_origin} on the gateway's model call: asked for by a tool server, not the caller. */
    public static final String SAMPLING_ORIGIN = "mcp_sampling";
    public static final String REQUEST_REFUSED = "MCP_INPUT_REQUEST_REFUSED";
    public static final String UNSUPPORTED = "MCP_INPUT_REQUIRED_UNSUPPORTED";
    public static final String STATE_INVALID = "MCP_REQUEST_STATE_INVALID";
    /** The workspace setting prefix: {@code mcp.input_requests.elicitation}, {@code mcp.input_requests.roots}. */
    public static final String WORKSPACE_KEY_PREFIX = "mcp.input_requests.";
    /** The {@code mcp.operation} a policy sees: {@code input_requests/elicitation}, {@code input_requests/roots}. */
    public static final String POLICY_OPERATION_PREFIX = "input_requests/";

    /** More input requests than this in one result is refused: a hostile server must not fill the audit record. */
    static final int MAX_INPUT_REQUESTS = 32;

    static final String SAMPLING = "sampling/createMessage";
    static final String ELICITATION = "elicitation/create";
    static final String ROOTS = "roots/list";

    private final McpInputRequestProperties properties;
    private final WorkspaceRepository workspaces;
    private final PolicyEngine policyEngine;
    private final AuditWriter auditWriter;
    private final McpSamplingExecutor samplingExecutor;
    private final McpSampledToolChecks toolChecks;

    /** Without a sampling executor: every sampling request is refused, whatever the workspace says. */
    public McpInputRequestFilter(McpInputRequestProperties properties, WorkspaceRepository workspaces,
                                 PolicyEngine policyEngine, AuditWriter auditWriter) {
        this(properties, workspaces, policyEngine, auditWriter, null);
    }

    /**
     * @param workspaces       where a workspace's own setting is read; null uses the fleet setting
     * @param policyEngine     the workspace policies; null skips them
     * @param auditWriter      where round trips are recorded; null logs only
     * @param samplingExecutor makes the model call for a workspace that has the gateway answer sampling; null refuses
     *                         sampling everywhere
     */
    public McpInputRequestFilter(McpInputRequestProperties properties, WorkspaceRepository workspaces,
                                 PolicyEngine policyEngine, AuditWriter auditWriter,
                                 McpSamplingExecutor samplingExecutor) {
        this(properties, workspaces, policyEngine, auditWriter, samplingExecutor, null);
    }

    /**
     * @param toolChecks checks the tools a server offers in sampling and the tool calls the model asks for; null
     *                   refuses tool use in sampling everywhere, whatever the workspace says
     */
    public McpInputRequestFilter(McpInputRequestProperties properties, WorkspaceRepository workspaces,
                                 PolicyEngine policyEngine, AuditWriter auditWriter,
                                 McpSamplingExecutor samplingExecutor, McpSampledToolChecks toolChecks) {
        this.toolChecks = toolChecks;
        this.properties = properties;
        this.workspaces = workspaces;
        this.policyEngine = policyEngine;
        this.auditWriter = auditWriter;
        this.samplingExecutor = samplingExecutor;
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        McpResponse refusedRetry = checkRetry(request);
        if (refusedRetry != null) {
            return refusedRetry;
        }
        // Read before the call, because the upstream is told whether the gateway takes sampling requests.
        Map<String, Object> settings = null;
        if (samplingExecutor != null && SAMPLING_OPERATIONS.contains(request.getOperation())) {
            settings = workspaceSettings(request.getWorkspaceId());
            request.setSamplingByGateway(samplingOn(settings));
            request.setSamplingToolsByGateway(toolChecks != null && samplingOn(settings) && samplingToolsOn(settings));
        }
        McpResponse response = chain.doFilter(request);
        if (response == null || response.getBody() == null || !asksForInput(request, response.getBody())) {
            return response;
        }
        if (settings == null) {
            settings = workspaceSettings(request.getWorkspaceId());
        }
        if (request.isSamplingByGateway() && onlySampling(response.getBody())) {
            return fulfil(request, chain, response, settings);
        }
        return decide(request, response, settings);
    }

    static final String TOOLS_CALL = "tools/call";

    /**
     * The requests on which a 2026-07-28 server may answer {@code input_required}: "Servers MAY send
     * InputRequiredResult responses on the following client requests: prompts/get, resources/read, tools/call"
     * (patterns/mrtr). Each gets the same rules, including sampling answered by the gateway.
     */
    static final java.util.Set<String> MRTR_OPERATIONS = java.util.Set.of(TOOLS_CALL, "resources/read", "prompts/get");

    static final String TASKS_GET = "tasks/get";
    static final String TASKS_UPDATE = "tasks/update";

    /**
     * The requests on which the gateway answers sampling itself: the three MRTR requests and, a
     * {@code tasks/get} that finds the task waiting for input. A task's answers go back with {@code tasks/update}.
     */
    static final java.util.Set<String> SAMPLING_OPERATIONS =
            java.util.Set.of(TOOLS_CALL, "resources/read", "prompts/get", TASKS_GET);

    /** The call in words, for a refusal's message: "tool call", "resource read", "prompt request". */
    static String callName(McpRequest request) {
        String operation = request.getOperation();
        if ("resources/read".equals(operation)) {
            return "resource read";
        }
        if ("prompts/get".equals(operation)) {
            return "prompt request";
        }
        if (TASKS_GET.equals(operation)) {
            return "task poll";
        }
        return TOOLS_CALL.equals(operation) ? "tool call" : "call";
    }

    /** Whether the workspace has the gateway answer sampling: {@value #SAMPLING_MODE_KEY} is {@code gateway}. */
    static boolean samplingOn(Map<String, Object> settings) {
        Object mode = settings.get(SAMPLING_MODE_KEY);
        return mode != null && SAMPLING_BY_GATEWAY.equalsIgnoreCase(String.valueOf(mode).trim());
    }

    /** Whether the workspace lets the model use the server's tools in sampling: {@value #SAMPLING_TOOLS_KEY} is {@code allow}. */
    static boolean samplingToolsOn(Map<String, Object> settings) {
        Object tools = settings.get(SAMPLING_TOOLS_KEY);
        return tools != null && McpSamplingSettings.ALLOW.equalsIgnoreCase(String.valueOf(tools).trim());
    }

    /** Whether every input request in the result is a sampling request (one at least, at most the cap). */
    static boolean onlySampling(Map<String, Object> body) {
        if (!(body.get("inputRequests") instanceof Map<?, ?> requests) || requests.isEmpty()
                || requests.size() > MAX_INPUT_REQUESTS) {
            return false;
        }
        return requests.values().stream()
                .allMatch(r -> r instanceof Map<?, ?> m && SAMPLING.equals(m.get("method")));
    }

    /**
     * Whether a result carries the server's input requests: an MRTR {@code input_required} result, or a
     * task polled in status {@code input_required}, whose {@code inputRequests} the caller answers with
     * {@code tasks/update} (the Tasks extension: "the client provides responses via the {@code inputResponses} field
     * in one or more subsequent {@code tasks/update} requests"). Both are governed alike.
     */
    static boolean asksForInput(McpRequest request, Map<String, Object> body) {
        if ("input_required".equals(body.get("resultType"))) {
            return true;
        }
        return "tasks/get".equals(request.getOperation()) && "input_required".equals(body.get("status"));
    }

    @Override
    public int order() {
        // Just inside routing (800), outside the output schema check (790): the server's answer as it came.
        return 795;
    }

    // --- the retry --------------------------------------------------------------------------------

    /** A refusal for the retry, or null when it may go on (it is then recorded). Not a retry: null. */
    private McpResponse checkRetry(McpRequest request) {
        Map<String, Object> body = request.getBody();
        if (body == null || !(body.containsKey("inputResponses") || body.containsKey("requestState"))) {
            return null;
        }
        State state = State.of(body.get("requestState"));
        Map<String, Object> payload = basePayload(request);
        List<String> keys = new ArrayList<>();
        if (body.get("inputResponses") instanceof Map<?, ?> responses) {
            responses.keySet().forEach(k -> keys.add(String.valueOf(k)));
        }
        payload.put("input_response_keys", keys);
        state.putInto(payload);
        String refusal = null;
        String message = null;
        if (!request.isInputRequestsRelayable()) {
            refusal = UNSUPPORTED;
            message = "This endpoint cannot carry an MCP multi round-trip request, so it relayed no input requests "
                    + "and takes no input responses.";
        } else if (!state.valid(properties.getMaxRequestStateBytes())) {
            refusal = STATE_INVALID;
            message = stateMessage(state);
        }
        payload.put("outcome", refusal == null ? "forwarded" : "refused");
        if (refusal != null) {
            payload.put("error_code", refusal);
        }
        record(request, RESPONDED_EVENT, payload);
        return refusal == null ? null : refusal(400, refusal, message);
    }

    // --- the server's input requests --------------------------------------------------------------

    private McpResponse decide(McpRequest request, McpResponse response, Map<String, Object> workspaceSettings) {
        Map<String, Object> body = response.getBody();
        State state = State.of(body.get("requestState"));
        String samplingReason = samplingReason(request, workspaceSettings);

        List<Map<String, Object>> decisions = new ArrayList<>();
        boolean sampling = false;
        boolean refused = false;
        Object requests = body.get("inputRequests");
        boolean tooMany = requests instanceof Map<?, ?> all && all.size() > MAX_INPUT_REQUESTS;
        if (requests instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (decisions.size() == MAX_INPUT_REQUESTS) {
                    break;
                }
                String method = e.getValue() instanceof Map<?, ?> r && r.get("method") instanceof String m ? m : null;
                String reason = SAMPLING.equals(method) ? samplingReason
                        : reasonToRefuse(request, method, workspaceSettings);
                sampling |= SAMPLING.equals(method);
                refused |= reason != null;
                Map<String, Object> decision = new LinkedHashMap<>();
                decision.put("key", clean(String.valueOf(e.getKey())));
                decision.put("method", method != null ? clean(method) : "");
                decision.put("decision", reason == null ? "relayed" : "refused");
                if (reason != null) {
                    decision.put("reason", reason);
                }
                decisions.add(decision);
            }
        } else if (requests != null) {
            refused = true;   // not a map: not an InputRequests object
        }
        refused |= tooMany;

        String code = null;
        String message = null;
        if (sampling) {
            code = SAMPLING_REFUSED;
            message = samplingMessage(samplingReason, callName(request));
        } else if (!request.isInputRequestsRelayable()) {
            code = UNSUPPORTED;
            message = "The MCP server asked for more input (a multi round-trip request), which this endpoint cannot "
                    + "carry. Use MCP 2026-07-28 or the REST surface, or a server that does not need it.";
        } else if (refused) {
            code = REQUEST_REFUSED;
            message = "The MCP server asked for input this workspace does not allow ("
                    + refusedMethods(decisions) + "). The " + callName(request) + " was not completed.";
        } else if (!state.valid(properties.getMaxRequestStateBytes())) {
            code = STATE_INVALID;
            message = stateMessage(state);
        }

        Map<String, Object> payload = basePayload(request);
        payload.put("input_requests", decisions);
        if (tooMany) {
            payload.put("input_request_count", ((Map<?, ?>) requests).size());
        }
        state.putInto(payload);
        payload.put("outcome", code == null ? "relayed" : "refused");
        if (code != null) {
            payload.put("error_code", code);
            // Unrelayed, a refused request keeps the refusal in its row even when another rule decided the result.
            decisions.forEach(d -> d.put("decision", "refused"));
            String reason = reasonFor(code);
            decisions.stream().filter(d -> !d.containsKey("reason")).forEach(d -> d.put("reason", reason));
        }
        record(request, REQUESTED_EVENT, payload);
        if (code == null) {
            return response;
        }
        log.warn("MCP server '{}' tool '{}' (workspace {}) returned input requests; refused ({}): {}",
                request.getServerId(), request.getToolName(), request.getWorkspaceId(), code, refusedMethods(decisions));
        McpResponse refusal = refusal(SAMPLING_REFUSED.equals(code) || REQUEST_REFUSED.equals(code) ? 403 : 502,
                code, message);
        refusal.setLatencyMs(response.getLatencyMs());
        refusal.setResponseBytes(response.getResponseBytes());
        return refusal;
    }

    /**
     * Why a sampling request that reached {@code decide} is refused. It is never relayed: either the workspace has not
     * chosen to have the gateway answer it, or the gateway cannot answer this one.
     */
    private String samplingReason(McpRequest request, Map<String, Object> settings) {
        if (samplingExecutor == null || !samplingOn(settings)) {
            return "sampling_refused";
        }
        return SAMPLING_OPERATIONS.contains(request.getOperation()) ? "mixed_input_requests"
                : "operation_not_supported";
    }

    private static String samplingMessage(String reason, String call) {
        String why = switch (reason) {
            case "mixed_input_requests" -> " It asked for other input in the same result, which the gateway does not "
                    + "combine with a model call it makes itself.";
            case "operation_not_supported" -> " The gateway answers sampling only on tools/call, resources/read, "
                    + "prompts/get and tasks/get.";
            case "limit_reached" -> " The server asked for more model calls or round trips than the gateway allows "
                    + "for one " + call + ".";
            case "no_model" -> " This workspace names no model for sampling (" + SAMPLING_MODEL_KEY + ").";
            case "no_api_key" -> " The gateway makes that model call with the caller's API key, and this call "
                    + "was not made with one.";
            case "policy_denied", "policy_error" -> " A workspace policy does not allow it.";
            case McpSamplingRequest.TOOLS -> " It asked for tool use, which this workspace does not allow in sampling ("
                    + SAMPLING_TOOLS_KEY + ").";
            case TOOL_NOT_PERMITTED -> " It offered the model a tool the caller may not call.";
            case McpSamplingRequest.CONTEXT -> " It asked for context from MCP servers (includeContext), which the "
                    + "gateway does not give.";
            case McpSamplingRequest.CONTENT -> " It sent content other than text.";
            case McpSamplingRequest.MAX_TOKENS -> " It did not give a positive maxTokens.";
            case McpSamplingRequest.INVALID -> " The request was not well formed.";
            default -> " The gateway does not relay it: a model call goes through the LLM plane, where it is governed.";
        };
        return "The MCP server asked for a model call (sampling)." + why + " The " + call + " was not completed.";
    }

    private static String reasonFor(String code) {
        return switch (code) {
            case UNSUPPORTED -> "surface_cannot_relay";
            case STATE_INVALID -> "request_state_invalid";
            default -> "result_refused";
        };
    }

    // --- sampling answered by the gateway ---------------------------------------------------

    /**
     * Answers a server's sampling requests through the LLM plane and retries the call with the answers, until the
     * server returns something other than a sampling-only {@code input_required} result. The caller sees one call.
     *
     * <p>Each round is checked whole before any model call is made, so a refusal costs nothing: the round and model-call
     * bounds, the caller's API key (the call is made as the caller), the workspace's sampling model, its policies (which
     * see operation {@code input_requests/sampling}), and each request ({@link McpSamplingRequest}: no tool use, no
     * {@code includeContext} other than {@code none}, text only, a positive {@code maxTokens}, lowered to the fleet
     * bound). The model is the workspace's, never the server's {@code modelPreferences}. A model call that the LLM plane
     * refuses or that fails ends the call with {@value #SAMPLING_FAILED}; nothing is sent to the server in its
     * place, as the spec allows ("the client does not need to replay the initial call"). The same on
     * {@code tools/call}, {@code resources/read} and {@code prompts/get}: the retry is the caller's own body
     * with the answers added, so a read retries the same URI and a prompt the same name and arguments. On a
     * {@code tasks/get} that found the task waiting for input, the answers go to that task with
     * {@code tasks/update} and the task is read again.
     */
    private McpResponse fulfil(McpRequest request, McpFilterChain chain, McpResponse first,
                               Map<String, Object> settings) {
        McpInputRequestProperties.Sampling bounds = properties.getSampling();
        Map<String, Object> originalBody = request.getBody();
        McpResponse current = first;
        int modelCalls = 0;
        try {
            for (int round = 1; ; round++) {
                Map<String, Object> body = current.getBody();
                Map<?, ?> requests = (Map<?, ?>) body.get("inputRequests");
                State state = State.of(body.get("requestState"));

                String roundRefusal = roundRefusal(request, settings, round, modelCalls + requests.size(), bounds);
                Map<String, McpSamplingRequest> parsed = new LinkedHashMap<>();
                List<Map<String, Object>> decisions = new ArrayList<>();
                boolean refused = roundRefusal != null;
                for (Map.Entry<?, ?> e : requests.entrySet()) {
                    String key = String.valueOf(e.getKey());
                    McpSamplingRequest sampling = McpSamplingRequest.of(e.getValue(), bounds.getMaxTokens(),
                            request.isSamplingToolsByGateway());
                    parsed.put(key, sampling);
                    Map<String, Object> decision = new LinkedHashMap<>();
                    decision.put("key", clean(key));
                    decision.put("method", SAMPLING);
                    String reason = roundRefusal != null ? roundRefusal : sampling.refusal();
                    if (reason == null && sampling.usesTools()) {
                        decision.put("tools", sampling.toolNames().stream().map(McpInputRequestFilter::clean).toList());
                        String refusedTool = refusedOffer(request, sampling);
                        if (refusedTool != null) {
                            reason = TOOL_NOT_PERMITTED;
                            decision.put("refused_tool", clean(refusedTool));
                        }
                    }
                    refused |= reason != null;
                    decision.put("decision", "pending");
                    if (reason != null) {
                        decision.put("reason", reason);
                    }
                    decisions.add(decision);
                }
                Map<String, Object> payload = basePayload(request);
                payload.put("responder", "gateway");
                payload.put("round", round);
                payload.put("input_requests", decisions);
                state.putInto(payload);

                if (refused || !state.valid(properties.getMaxRequestStateBytes())) {
                    String code = refused ? SAMPLING_REFUSED : STATE_INVALID;
                    String firstReason = decisions.stream().map(d -> (String) d.get("reason"))
                            .filter(java.util.Objects::nonNull).findFirst().orElse("request_state_invalid");
                    decisions.forEach(d -> {
                        d.put("decision", "refused");
                        d.putIfAbsent("reason", firstReason);
                    });
                    payload.put("outcome", "refused");
                    payload.put("error_code", code);
                    record(request, REQUESTED_EVENT, payload);
                    log.warn("MCP server '{}' tool '{}' (workspace {}) asked for sampling; refused before any model "
                            + "call ({}, {})", request.getServerId(), request.getToolName(), request.getWorkspaceId(),
                            code, firstReason);
                    McpResponse refusal = refused ? refusal(403, code, samplingMessage(firstReason, callName(request)))
                            : refusal(502, code, stateMessage(state));
                    refusal.setLatencyMs(current.getLatencyMs());
                    return refusal;
                }

                Map<String, Object> responses = new LinkedHashMap<>();
                String model = String.valueOf(settings.get(SAMPLING_MODEL_KEY)).trim();
                List<String> rawKeys = new ArrayList<>(parsed.keySet());
                for (int i = 0; i < decisions.size(); i++) {
                    Map<String, Object> decision = decisions.get(i);
                    String key = (String) decision.get("key");
                    String rawKey = rawKeys.get(i);
                    McpSamplingRequest sampling = parsed.get(rawKey);
                    modelCalls++;
                    McpSamplingExecutor.Outcome outcome = samplingExecutor.complete(request,
                            new McpSamplingExecutor.Call(model, sampling.messages(), sampling.maxTokens(),
                                    sampling.temperature(), sampling.stop(), origin(request), sampling.tools(),
                                    sampling.toolChoice()));
                    recordModelCall(request, key, round, model, sampling, outcome);
                    if (outcome.succeeded() && sampling.usesTools()) {
                        McpResponse toolRefusal = checkToolCalls(request, key, round, sampling, outcome);
                        if (toolRefusal != null) {
                            decision.put("decision", "refused");
                            decision.put("reason", "tool_call_refused");
                            decisions.stream().filter(d -> "pending".equals(d.get("decision"))).forEach(d -> {
                                d.put("decision", "refused");
                                d.put("reason", "tool_call_refused");
                            });
                            payload.put("outcome", "refused");
                            payload.put("error_code", SAMPLING_TOOL_CALL_REFUSED);
                            record(request, REQUESTED_EVENT, payload);
                            toolRefusal.setLatencyMs(current.getLatencyMs());
                            return toolRefusal;
                        }
                    }
                    if (!outcome.succeeded()) {
                        decision.put("decision", "failed");
                        decision.put("reason", "model_call_failed");
                        decisions.stream().filter(d -> "pending".equals(d.get("decision"))).forEach(d -> {
                            d.put("decision", "refused");
                            d.put("reason", "model_call_failed");
                        });
                        payload.put("outcome", "refused");
                        payload.put("error_code", SAMPLING_FAILED);
                        record(request, REQUESTED_EVENT, payload);
                        return modelCallFailed(outcome, current, callName(request));
                    }
                    decision.put("decision", "fulfilled");
                    responses.put(rawKey, outcome.result());
                    // The server took in a model answer in this session; the provenance rule marks it.
                    request.setSamplingAnswered(true);
                }
                payload.put("outcome", "fulfilled");
                record(request, REQUESTED_EVENT, payload);

                boolean task = TASKS_GET.equals(request.getOperation());
                Map<String, Object> responded = basePayload(request);
                responded.put("responder", "gateway");
                responded.put("round", round);
                responded.put("input_response_keys", decisions.stream().map(d -> d.get("key")).toList());
                state.putInto(responded);
                if (task) {
                    responded.put("sent_with", TASKS_UPDATE);
                }
                responded.put("outcome", "forwarded");
                record(request, RESPONDED_EVENT, responded);

                if (task) {
                    // A task's answers go back with tasks/update, to the task that asked (its id came from the
                    // gateway's sealed handle, checked against the caller before this filter), then it is read again.
                    McpResponse updated = updateTask(request, chain, originalBody, responses);
                    if (updated != null) {
                        return updated;
                    }
                    request.setBody(originalBody);
                } else {
                    Map<String, Object> retry = new LinkedHashMap<>();
                    if (originalBody != null) {
                        retry.putAll(originalBody);
                    }
                    retry.put("inputResponses", responses);
                    if (state.present()) {
                        // "MUST echo back the exact value": the server's own state, never read.
                        retry.put("requestState", body.get("requestState"));
                    } else {
                        retry.remove("requestState");
                    }
                    request.setBody(retry);
                }

                current = chain.doFilter(request);
                if (current == null || current.getBody() == null || !asksForInput(request, current.getBody())) {
                    return current;
                }
                if (!onlySampling(current.getBody())) {
                    return decide(request, current, settings);
                }
            }
        } finally {
            request.setBody(originalBody);
        }
    }

    /**
     * Sends a task's answers to the server with {@code tasks/update}: the Tasks extension's "the client
     * provides responses via the {@code inputResponses} field in one or more subsequent {@code tasks/update}
     * requests". The update names only the task the caller polled. Returns the server's refusal of the update, which
     * ends the poll, or null when it was taken; the request is a {@code tasks/get} again either way.
     */
    private static McpResponse updateTask(McpRequest request, McpFilterChain chain, Map<String, Object> pollBody,
                                          Map<String, Object> responses) {
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("taskId", pollBody != null ? pollBody.get("taskId") : null);
        update.put("inputResponses", responses);
        request.setOperation(TASKS_UPDATE);
        request.setBody(update);
        McpResponse updated;
        try {
            updated = chain.doFilter(request);
        } finally {
            request.setOperation(TASKS_GET);
        }
        if (updated == null || updated.getHttpStatus() >= 400 || updated.getErrorCode() != null) {
            log.warn("MCP server '{}' did not take the gateway's answers for task {} (workspace {}): {}",
                    request.getServerId(), request.getTaskRef(), request.getWorkspaceId(),
                    updated == null ? "no answer" : updated.getErrorCode());
            return updated != null ? updated
                    : refusal(502, SAMPLING_FAILED, "The MCP server did not answer the task update.");
        }
        return null;
    }

    /** Why a whole round is refused before any model call, or null. */
    private String roundRefusal(McpRequest request, Map<String, Object> settings, int round, int modelCallsAfter,
                                McpInputRequestProperties.Sampling bounds) {
        if (round > bounds.getMaxRounds() || modelCallsAfter > bounds.getMaxModelCalls()) {
            return "limit_reached";
        }
        if (!"api_key".equals(request.getAuthMethod()) || request.getApiKey() == null
                || request.getApiKey().isBlank()) {
            return "no_api_key";
        }
        Object model = settings.get(SAMPLING_MODEL_KEY);
        if (model == null || String.valueOf(model).isBlank()) {
            return "no_model";
        }
        PolicyDecision decision = evaluatePolicy(request, "sampling");
        if (decision != null && !decision.allowed()) {
            return decision == POLICY_FAILED ? "policy_error" : "policy_denied";
        }
        return null;
    }

    /** The reason a round is refused when the server offered the model a tool the caller may not call. */
    static final String TOOL_NOT_PERMITTED = "tool_not_permitted";

    /** The first tool the server offers that the caller may not call, or null when it may call them all. */
    private String refusedOffer(McpRequest request, McpSamplingRequest sampling) {
        for (String tool : sampling.toolNames()) {
            if (!toolChecks.offer(request, tool).allowed()) {
                return tool;
            }
        }
        return null;
    }

    /**
     * Checks each tool call in the model's answer as a {@code tools/call} of that tool would be checked, and records
     * each. A call of a tool the server did not offer is refused too. A check may rewrite a call's arguments (a PII
     * redaction): the answer then carries the rewritten ones, as an upstream would have received them. Returns the
     * refusal that ends the caller's request when one fails, or null when the answer may go to the server.
     */
    @SuppressWarnings("unchecked")
    private McpResponse checkToolCalls(McpRequest request, String key, int round, McpSamplingRequest sampling,
                                       McpSamplingExecutor.Outcome outcome) {
        if (!(outcome.result().get("content") instanceof List<?> blocks)) {
            return null;
        }
        for (Object b : blocks) {
            if (!(b instanceof Map<?, ?> raw) || !"tool_use".equals(raw.get("type"))) {
                continue;
            }
            Map<String, Object> block = (Map<String, Object>) raw;
            String tool = String.valueOf(block.get("name"));
            Map<String, Object> input = block.get("input") instanceof Map<?, ?> i
                    ? (Map<String, Object>) i : new LinkedHashMap<>();
            McpSampledToolChecks.Checked checked = sampling.toolNames().contains(tool)
                    ? toolChecks.call(request, tool, input)
                    : new McpSampledToolChecks.Checked(refusal(403, "MCP_SAMPLING_TOOL_NOT_OFFERED",
                            "The model asked for tool '" + tool + "', which the server did not offer."), null);
            Map<String, Object> payload = basePayload(request);
            payload.put("key", key);
            payload.put("round", round);
            payload.put("sampled_tool_name", clean(tool));
            payload.put("tool_use_id", clean(String.valueOf(block.get("id"))));
            payload.put("outcome", checked.allowed() ? "allowed" : "refused");
            if (!checked.allowed()) {
                payload.put("error_code", SAMPLING_TOOL_CALL_REFUSED);
                payload.put("check_error_code", checked.code() != null ? clean(checked.code()) : "unknown");
            } else if (checked.arguments() != null && !checked.arguments().equals(input)) {
                payload.put("arguments_rewritten", true);
                block.put("input", checked.arguments());
            }
            record(request, SAMPLING_TOOL_CALL_EVENT, payload);
            if (!checked.allowed()) {
                log.warn("MCP server '{}' (workspace {}): the model asked in sampling for tool call '{}', refused "
                        + "by {}", request.getServerId(), request.getWorkspaceId(), tool, checked.code());
                return toolCallRefused(tool, checked, callName(request));
            }
        }
        return null;
    }

    /** The typed error for a model tool call that failed a check: the check's status and code ride along. */
    @SuppressWarnings("unchecked")
    private static McpResponse toolCallRefused(String tool, McpSampledToolChecks.Checked checked, String call) {
        McpResponse check = checked.refusal();
        int status = check.getHttpStatus() >= 400 && check.getHttpStatus() < 500 ? check.getHttpStatus() : 403;
        String checkCode = check.getErrorCode() != null ? clean(check.getErrorCode()) : "unknown";
        String message = "The MCP server asked for a model call (sampling). The model asked to call tool '"
                + clean(tool) + "', which a tools/call of that tool would not be allowed (" + checkCode + "): "
                + sentence(check.getErrorMessage()) + " The answer was not sent to the server, and the " + call
                + " was not completed.";
        McpResponse refusal = refusal(status, SAMPLING_TOOL_CALL_REFUSED, message);
        Map<String, Object> error = new LinkedHashMap<>((Map<String, Object>) refusal.getBody().get("error"));
        error.put("check_error_code", checkCode.toLowerCase(java.util.Locale.ROOT));
        refusal.setBody(Map.of("error", error));
        return refusal;
    }

    /** Marks the model call as asked for by an MCP server: {@code metadata} on the {@code /v1} request. */
    private static Map<String, Object> origin(McpRequest request) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("dvara_origin", SAMPLING_ORIGIN);
        metadata.put("mcp_server_id", request.getServerId() != null ? request.getServerId() : "");
        if (request.getToolName() != null) {
            metadata.put("mcp_tool_name", request.getToolName());
        }
        // A read or a prompt asked for it, not a tool call.
        metadata.put("mcp_operation", request.getOperation() != null ? request.getOperation() : "");
        if (request.getTaskRef() != null) {
            // A task waiting for input asked for it.
            metadata.put("mcp_task_ref", request.getTaskRef());
            if (request.getToolName() == null && request.getTaskToolName() != null) {
                metadata.put("mcp_tool_name", request.getTaskToolName());
            }
        }
        return metadata;
    }

    private void recordModelCall(McpRequest request, String key, int round, String model,
                                 McpSamplingRequest sampling, McpSamplingExecutor.Outcome outcome) {
        Map<String, Object> payload = basePayload(request);
        payload.put("key", key);
        payload.put("round", round);
        payload.put("model_requested", model);
        payload.put("max_tokens", sampling.maxTokens());
        if (!sampling.modelHints().isEmpty()) {
            payload.put("model_hints", sampling.modelHints());
        }
        payload.put("llm_status", outcome.status());
        payload.put("outcome", outcome.succeeded() ? "completed" : "failed");
        if (outcome.model() != null) {
            payload.put("model", outcome.model());
        }
        if (outcome.tokensTotal() != null) {
            payload.put("tokens_total", outcome.tokensTotal());
        }
        if (!outcome.succeeded()) {
            payload.put("error_code", SAMPLING_FAILED);
            if (outcome.errorCode() != null) {
                payload.put("llm_error_code", clean(outcome.errorCode()));
            }
        }
        record(request, SAMPLING_EVENT, payload);
    }

    /** A message from the LLM plane as one sentence, cut so it cannot fill the error. */
    private static String sentence(String message) {
        if (message == null || message.isBlank()) {
            return "no message.";
        }
        String m = message.strip();
        if (m.length() > 512) {
            m = m.substring(0, 512);
        }
        return m.endsWith(".") || m.endsWith("!") || m.endsWith("?") ? m : m + ".";
    }

    /** The LLM plane's own 4xx when it refused the call (the caller can act on it), else 502. */
    private static McpResponse modelCallFailed(McpSamplingExecutor.Outcome outcome, McpResponse current,
                                               String call) {
        int status = outcome.status() >= 400 && outcome.status() < 500 ? outcome.status() : 502;
        String llmCode = outcome.errorCode() != null ? clean(outcome.errorCode()) : "unknown";
        String message = "The MCP server asked for a model call (sampling). The gateway made it through the LLM plane, "
                + "which " + (status == 502 ? "failed" : "refused it") + " (" + llmCode + "): "
                + sentence(outcome.errorMessage()) + " The " + call + " was not completed.";
        McpResponse refusal = refusal(status, SAMPLING_FAILED, message);
        @SuppressWarnings("unchecked")
        Map<String, Object> error = new LinkedHashMap<>((Map<String, Object>) refusal.getBody().get("error"));
        error.put("llm_error_code", llmCode);
        refusal.setBody(Map.of("error", error));
        refusal.setLatencyMs(current.getLatencyMs());
        return refusal;
    }

    /** Why one input request is refused, or null when it may be relayed. */
    private String reasonToRefuse(McpRequest request, String method, Map<String, Object> workspaceSettings) {
        String type = ELICITATION.equals(method) ? "elicitation" : ROOTS.equals(method) ? "roots" : null;
        if (type == null) {
            return "unknown_type";
        }
        McpInputRequestProperties.Action own = McpInputRequestProperties.Action.parse(
                workspaceSettings.get(WORKSPACE_KEY_PREFIX + type));
        McpInputRequestProperties.Action action = own != null ? own
                : "elicitation".equals(type) ? properties.getElicitation() : properties.getRoots();
        if (action != McpInputRequestProperties.Action.ALLOW) {
            return own != null ? "workspace_setting" : "fleet_default";
        }
        PolicyDecision decision = evaluatePolicy(request, type);
        if (decision != null && !decision.allowed()) {
            return decision == POLICY_FAILED ? "policy_error" : "policy_denied";
        }
        return null;
    }

    private static final PolicyDecision POLICY_FAILED = PolicyDecision.deny("policy evaluation failed");

    private PolicyDecision evaluatePolicy(McpRequest request, String type) {
        if (policyEngine == null) {
            return null;
        }
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("mcp.operation", POLICY_OPERATION_PREFIX + type);
        values.put("mcp.server_id", request.getServerId() != null ? request.getServerId() : "");
        values.put("mcp.tool_name", request.getToolName() != null ? request.getToolName() : "");
        try {
            return policyEngine.evaluate(new PolicyContext(request.getWorkspaceId(), request.getUserId(), null, values),
                    ChatRequest.builder().model(null).messages(null).stream(false).metadata(values).build());
        } catch (RuntimeException e) {
            // Fail closed, as the tool-call policy filter does: only this round trip is lost.
            log.warn("Policy evaluation failed for MCP input request {} in workspace {}, refusing it: {}",
                    type, request.getWorkspaceId(), e.toString());
            return POLICY_FAILED;
        }
    }

    private Map<String, Object> workspaceSettings(String workspaceId) {
        if (workspaces == null || workspaceId == null) {
            return Map.of();
        }
        try {
            return workspaces.findById(workspaceId).map(Workspace::governanceSettings).orElse(Map.of());
        } catch (RuntimeException e) {
            // Unreadable, the fleet setting decides; sampling is refused whatever it says.
            log.warn("Could not read the MCP input-request settings of workspace {}: {}", workspaceId, e.toString());
            return Map.of();
        }
    }

    private static String refusedMethods(List<Map<String, Object>> decisions) {
        return String.join(", ", decisions.stream()
                .filter(d -> "refused".equals(d.get("decision")))
                .map(d -> String.valueOf(d.get("method"))).distinct().toList());
    }

    // --- recording and answers --------------------------------------------------------------------

    private static Map<String, Object> basePayload(McpRequest request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("server_id", request.getServerId());
        payload.put("operation", request.getOperation());
        if (request.getToolName() != null) {
            payload.put("tool_name", request.getToolName());
        }
        if (request.getTraceId() != null) {
            payload.put("trace_id", request.getTraceId());
        }
        if (request.getSessionId() != null) {
            payload.put("session_id", request.getSessionId());
        }
        if (request.getTaskRef() != null) {
            payload.put("task_ref", request.getTaskRef());
        }
        return payload;
    }

    private void record(McpRequest request, String eventType, Map<String, Object> payload) {
        if (auditWriter == null) {
            return;
        }
        try {
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(), eventType, payload));
        } catch (RuntimeException e) {
            // The decision stands without its record, as the other MCP filters do.
            log.warn("Could not record {} for MCP server '{}': {}", eventType, request.getServerId(), e.toString());
        }
    }

    private static McpResponse refusal(int status, String code, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", message);
        error.put("type", "mcp_error");
        error.put("code", code.toLowerCase(java.util.Locale.ROOT));
        return McpResponse.builder().httpStatus(status).errorCode(code).errorMessage(message)
                .body(Map.of("error", error)).latencyMs(0).responseBytes(0).build();
    }

    private String stateMessage(State state) {
        return state.isString
                ? "The MCP requestState is " + state.bytes + " bytes; the gateway relays at most "
                        + properties.getMaxRequestStateBytes() + "."
                : "The MCP requestState must be a string.";
    }

    /** A value from a server's answer, cut so a hostile server cannot fill the audit record. */
    private static String clean(String value) {
        return value.length() > 128 ? value.substring(0, 128) : value;
    }

    /** {@code requestState} as the gateway sees it: present or not, a string or not, its size and digest. */
    private record State(boolean present, boolean isString, int bytes, String sha256) {

        static State of(Object value) {
            if (value == null) {
                return new State(false, false, 0, null);
            }
            if (!(value instanceof String s)) {
                return new State(true, false, 0, null);
            }
            byte[] raw = s.getBytes(StandardCharsets.UTF_8);
            try {
                return new State(true, true, raw.length,
                        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw)));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        boolean valid(int maxBytes) {
            return !present || (isString && bytes <= maxBytes);
        }

        void putInto(Map<String, Object> payload) {
            if (!present) {
                return;
            }
            payload.put("request_state_bytes", bytes);
            if (sha256 != null) {
                payload.put("request_state_sha256", sha256);
            }
        }
    }
}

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
package com.dvarahq.mcp.server.web;

import com.dvarahq.gateway.core.trace.RequestIds;
import com.dvarahq.gateway.core.cost.BudgetCheckResult;
import com.dvarahq.gateway.core.mcp.McpGatewayService;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/mcp")
public class McpGatewayController {

    private final McpGatewayService mcpGatewayService;
    private final ObservationRegistry observationRegistry;

    public McpGatewayController(McpGatewayService mcpGatewayService, ObservationRegistry observationRegistry) {
        this.mcpGatewayService = mcpGatewayService;
        this.observationRegistry = observationRegistry;
    }

    @PostMapping("/{serverId}/tools/call")
    public ResponseEntity<Map<String, Object>> toolsCall(
            @PathVariable String serverId,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            HttpServletRequest httpRequest) {

        String toolName = body != null && body.get("name") instanceof String n ? n : null;
        return execute(serverId, "tools/call", toolName, body, authorization, sessionId, httpRequest);
    }

    @PostMapping("/{serverId}/tools/list")
    public ResponseEntity<Map<String, Object>> toolsList(
            @PathVariable String serverId,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            HttpServletRequest httpRequest) {

        return execute(serverId, "tools/list", null, body, authorization, sessionId, httpRequest);
    }

    /**
     * {@code server/discover} for one server. It runs the governed chain like {@code tools/list}: the key is
     * checked, the server is resolved in the caller's workspace, and the call is audited. The routing filter answers
     * it with the gateway's view of the server and never forwards it.
     */
    @PostMapping("/{serverId}/server/discover")
    public ResponseEntity<Map<String, Object>> serverDiscover(
            @PathVariable String serverId,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            HttpServletRequest httpRequest) {

        return execute(serverId, "server/discover", null, body, authorization, sessionId, httpRequest);
    }

    @PostMapping("/{serverId}/resources/{*resourcePath}")
    public ResponseEntity<Map<String, Object>> resources(
            @PathVariable String serverId,
            @PathVariable String resourcePath,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            HttpServletRequest httpRequest) {

        // The captured path starts with "/", which made "resources//list".
        String operation = "resources/" + resourcePath.replaceFirst("^/+", "");
        return execute(serverId, operation, null, body, authorization, sessionId, httpRequest);
    }

    @PostMapping("/{serverId}/prompts/{*promptPath}")
    public ResponseEntity<Map<String, Object>> prompts(
            @PathVariable String serverId,
            @PathVariable String promptPath,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            HttpServletRequest httpRequest) {

        String operation = "prompts/" + promptPath.replaceFirst("^/+", "");
        return execute(serverId, operation, null, body, authorization, sessionId, httpRequest);
    }

    /** The body with {@code dvarahq.com/end_user} and {@code dvarahq.com/tags} removed from its {@code _meta}. */
    static Map<String, Object> withoutAttributionMeta(Map<String, Object> body) {
        if (body == null || !(body.get("_meta") instanceof Map<?, ?> meta)
                || !(meta.containsKey(com.dvarahq.gateway.core.attribution.CallerAttribution.META_END_USER)
                        || meta.containsKey(com.dvarahq.gateway.core.attribution.CallerAttribution.META_TAGS))) {
            return body;
        }
        Map<Object, Object> kept = new java.util.LinkedHashMap<>(meta);
        kept.remove(com.dvarahq.gateway.core.attribution.CallerAttribution.META_END_USER);
        kept.remove(com.dvarahq.gateway.core.attribution.CallerAttribution.META_TAGS);
        Map<String, Object> copy = new java.util.LinkedHashMap<>(body);
        if (kept.isEmpty()) {
            copy.remove("_meta");
        } else {
            copy.put("_meta", kept);
        }
        return copy;
    }

    private static String singleHeader(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        String first = values.hasMoreElements() ? values.nextElement() : null;
        return values.hasMoreElements() ? null : first;
    }

    private ResponseEntity<Map<String, Object>> execute(
            String serverId,
            String operation,
            String toolName,
            Map<String, Object> body,
            String authorization,
            String sessionId,
            HttpServletRequest httpRequest) {

        // A session id that fails the trace filter's check joins no session: it is not tracked, not
        // kill-checked under that id and not sent upstream.
        sessionId = RequestIds.checked(sessionId);
        String traceId = (String) httpRequest.getAttribute(McpTraceIdFilter.ATTR);
        String apiKey = extractBearerToken(authorization);
        // Optional caller-supplied delegated (on-behalf-of) token, distinct from the DVARA API key.
        String delegatedToken = extractBearerToken(
                httpRequest.getHeader(NativeMcpEndpointFilter.DELEGATED_HEADER));

        // The end user and tags, from the headers and the body's _meta; a malformed value is a 400.
        com.dvarahq.gateway.core.attribution.CallerAttribution attribution;
        try {
            attribution = com.dvarahq.gateway.core.attribution.CallerAttribution.parse(
                    httpRequest.getHeader(com.dvarahq.gateway.core.attribution.CallerAttribution.END_USER_HEADER),
                    httpRequest.getHeader(com.dvarahq.gateway.core.attribution.CallerAttribution.TAGS_HEADER),
                    body != null && body.get("_meta") instanceof Map<?, ?> meta ? meta : null);
        } catch (com.dvarahq.gateway.core.attribution.CallerAttribution.InvalidAttributionException e) {
            throw new com.dvarahq.core.exception.GatewayException(DvaraNativeMcpHandler.ATTRIBUTION_INVALID,
                    e.getMessage());
        }
        // They are for the gateway: the body's _meta goes to the server, so the two keys are taken out of it.
        body = withoutAttributionMeta(body);

        McpRequest mcpRequest = McpRequest.builder()
                .serverId(serverId)
                .operation(operation)
                .toolName(toolName)
                .body(body != null ? body : Map.of())
                .apiKey(apiKey)
                .businessAuthorization(singleHeader(httpRequest, "Authorization"))
                .businessProof(singleHeader(httpRequest, "DPoP"))
                .businessRequestUri(httpRequest.getRequestURL().toString())
                .businessSessionPresent(httpRequest.getHeader("X-Session-Id") != null
                        || httpRequest.getHeader("Mcp-Session-Id") != null
                        || httpRequest.getHeader("Last-Event-ID") != null)
                .delegatedToken(delegatedToken)
                // The delegation chain a run's runtime passes on with the agent's own token.
                .delegationChainToken(httpRequest.getHeader(com.dvarahq.gateway.core.a2a.DelegationChainReader.HEADER))
                // The client's headers a server may have forwarded; it forwards only those it lists.
                .clientHeaders(McpClientHeaders.capture(httpRequest))
                .traceId(traceId)
                .sessionId(sessionId)
                .attribution(attribution)
                // This surface passes a result and a retry through as JSON, so it can carry a round trip.
                .inputRequestsRelayable(true)
                .build();

        Observation obs = Observation.createNotStarted("dvara.mcp-gateway.request", observationRegistry)
                .lowCardinalityKeyValue("server_id", serverId)
                .lowCardinalityKeyValue("operation", operation);
        if (toolName != null) {
            obs.lowCardinalityKeyValue("tool_name", toolName);
        }
        if (sessionId != null) {
            obs.highCardinalityKeyValue("session_id", sessionId);
        }
        obs.start();

        McpResponse mcpResponse;
        try {
            mcpResponse = mcpGatewayService.execute(mcpRequest);

            obs.highCardinalityKeyValue("latency_ms", String.valueOf(mcpResponse.getLatencyMs()));
            obs.highCardinalityKeyValue("response_bytes", String.valueOf(mcpResponse.getResponseBytes()));
            obs.highCardinalityKeyValue("pii_in_response", String.valueOf(mcpResponse.isPiiInResponse()));
        } catch (Exception e) {
            obs.error(e);
            throw e;
        } finally {
            obs.stop();
        }

        // Set request attributes for access log and metrics enrichment
        httpRequest.setAttribute(McpAccessLogFilter.ATTR_SERVER_ID, serverId);
        httpRequest.setAttribute(McpAccessLogFilter.ATTR_OPERATION, operation);
        httpRequest.setAttribute(McpAccessLogFilter.ATTR_LATENCY_MS, mcpResponse.getLatencyMs());
        McpExceptionHandler.noteErrorCode(bodyCode(mcpResponse));
        if (mcpRequest.getWorkspaceId() != null) {
            httpRequest.setAttribute(McpAccessLogFilter.ATTR_WORKSPACE_ID, mcpRequest.getWorkspaceId());
        }

        ResponseEntity.BodyBuilder responseBuilder = ResponseEntity.status(mcpResponse.getHttpStatus())
                .header(McpTraceIdFilter.HEADER, traceId);
        // E.g. the WWW-Authenticate challenge on a refused credential.
        if (mcpResponse.getHeaders() != null) {
            mcpResponse.getHeaders().forEach(responseBuilder::header);
        }

        // Add budget headers from filter chain result
        BudgetCheckResult budgetResult = mcpRequest.getBudgetResult();
        if (budgetResult != null && budgetResult.hasBudget()) {
            int remainingPct = budgetResult.remainingPct();
            if (remainingPct >= 0) {
                responseBuilder.header("X-Budget-Remaining-Pct", String.valueOf(remainingPct));
            }
        }

        return responseBuilder.body(withTraceId(mcpResponse.getBody(), traceId));
    }

    /**
     * A refusal's {@code error} object with the request's trace id, the value of its {@code X-Trace-ID}. The filters
     * build their own refusal bodies, and some ({@code mcp_server_not_found}, {@code mcp_server_unavailable}) left it
     * out, so the body could not be matched to its audit row. Stamped here, once, for every refusal the chain
     * returns; a body that already carries one, and any success body, is returned as it is.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> withTraceId(Map<String, Object> body, String traceId) {
        if (body == null || !(body.get("error") instanceof Map<?, ?> error) || error.containsKey("trace_id")) {
            return body;
        }
        Map<String, Object> stamped = new java.util.LinkedHashMap<>((Map<String, Object>) error);
        stamped.put("trace_id", traceId != null ? traceId : "");
        Map<String, Object> copy = new java.util.LinkedHashMap<>(body);
        copy.put("error", stamped);
        return copy;
    }

    /**
     * The code a refusal's body carries, which the metric and access log record; the response's own error code
     * when the body has none; {@code null} for a response that is not a refusal.
     */
    static String bodyCode(McpResponse response) {
        if (response.getBody() != null && response.getBody().get("error") instanceof Map<?, ?> error
                && error.get("code") instanceof String code && !code.isBlank()) {
            return code;
        }
        return response.getErrorCode();
    }

    private String extractBearerToken(String authorization) {
        if (authorization != null && authorization.startsWith("Bearer ")) {
            return authorization.substring(7);
        }
        return authorization;
    }
}

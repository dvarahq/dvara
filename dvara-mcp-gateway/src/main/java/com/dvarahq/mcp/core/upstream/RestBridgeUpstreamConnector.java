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
package com.dvarahq.mcp.core.upstream;

import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.mcp.core.upstream.OpenApiToolSynthesizer.Result;
import com.dvarahq.mcp.core.upstream.OpenApiToolSynthesizer.SynthesizedOperation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriUtils;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Upstream connector for {@code transport=REST_BRIDGE}. The upstream is a plain
 * REST API, not an MCP server:
 * <ul>
 *   <li>{@code tools/list} → synthesize governed MCP tools from the server's stored OpenAPI
 *       spec (no upstream call). Because it reads the current spec each time, an updated spec
 *       (re-loaded after the {@code mcp_servers} config-poll invalidation) re-synthesizes with
 *       no manual action.</li>
 *   <li>{@code tools/call} → resolve the operation by tool name, build the HTTP request from
 *       the tool arguments, and map the response back to an {@link McpResponse}.</li>
 * </ul>
 *
 * <p><b>Response/error mapping:</b> upstream <b>2xx</b> → the body as MCP
 * {@code text} content; upstream <b>4xx/5xx</b> → an MCP error ({@code httpStatus} + status/body
 * snippet). Everything before {@code McpRoutingFilter} (policy, PII, audit, approval) is reused
 * unchanged — this connector only maps the transport.
 *
 * <p>Auth: the credential resolved by the registry filter is placed as the server's upstream auth says
 * ({@link McpUpstreamAuthHeaders}): Bearer by default, a named header, or Basic. A server with only the
 * older {@code restBridgeAuthHeader} keeps sending the raw credential in that header.
 */
public class RestBridgeUpstreamConnector implements McpUpstreamConnector {

    private static final Logger log = LoggerFactory.getLogger(RestBridgeUpstreamConnector.class);

    private final RestClient restClient;
    private final OpenApiToolSynthesizer synthesizer;
    /** Most specs the synthesis cache holds before it is emptied (see {@link #synthesisFor}). */
    static final int MAX_CACHED_SPECS = 32;

    // Per-spec synthesis cache (specs rarely change; a config-poll spec update lands as a new string and misses
    // the cache, giving the auto-resync). Bounded: every spec edit adds a key and nothing removed the old ones.
    private final Map<String, Result> cache = new ConcurrentHashMap<>();

    private final com.dvarahq.gateway.core.net.ResponseLimitResolver limits;

    /** A connector that holds answers to the default response limits. */
    public RestBridgeUpstreamConnector(RestClient restClient, OpenApiToolSynthesizer synthesizer) {
        this(restClient, synthesizer, null);
    }

    /** @param limits the plane's response limits by workspace; null uses the defaults */
    public RestBridgeUpstreamConnector(RestClient restClient, OpenApiToolSynthesizer synthesizer,
                                       com.dvarahq.gateway.core.net.ResponseLimitResolver limits) {
        this.limits = McpResponseTooLarge.orDefaults(limits);
        this.restClient = McpResponseTooLarge.limited(restClient, this.limits);
        this.synthesizer = synthesizer;
    }

    public static boolean handles(McpTransport transport) {
        return transport == McpTransport.REST_BRIDGE;
    }


    /** Each host's clock skew for SigV4 servers. */
    private com.dvarahq.gateway.core.aws.AwsClockSkew clockSkew = new com.dvarahq.gateway.core.aws.AwsClockSkew();

    public void setClockSkew(com.dvarahq.gateway.core.aws.AwsClockSkew clockSkew) {
        if (clockSkew != null) {
            this.clockSkew = clockSkew;
        }
    }

    @Override
    public McpResponse forward(McpRequest request) {
        McpServer server = request.getResolvedServer();
        long start = System.currentTimeMillis();
        try {
            if (server.getOpenApiSpec() == null || server.getOpenApiSpec().isBlank()) {
                return error(400, "rest_bridge_no_spec",
                        "REST_BRIDGE server has no OpenAPI spec", start);
            }
            Result synthesis = synthesisFor(server.getOpenApiSpec());
            String op = request.getOperation();
            return switch (op == null ? "" : op) {
                case "tools/list" -> toolsList(synthesis, start);
                case "tools/call" -> toolsCall(request, server, synthesis, start);
                default -> error(400, "rest_bridge_unsupported_operation",
                        "REST_BRIDGE supports tools/list and tools/call, not '" + op + "'", start);
            };
        } catch (IllegalArgumentException e) {
            return error(400, "rest_bridge_invalid_spec", "Invalid OpenAPI spec: " + e.getMessage(), start);
        } catch (Exception e) {
            com.dvarahq.gateway.core.net.ResponseTooLargeException tooLarge =
                    com.dvarahq.gateway.core.net.ResponseTooLargeException.find(e);
            if (tooLarge != null) {
                log.warn("REST_BRIDGE answer refused, larger than {} bytes: server={} tool={}",
                        tooLarge.limitBytes(), server.getServerId(), request.getToolName());
                return McpResponseTooLarge.response(tooLarge, System.currentTimeMillis() - start);
            }
            // The exception's message can hold the URL, and the URL holds the call's arguments. The log and
            // the audit record name the failure's type; only the caller, who sent the arguments, gets the message.
            log.error("REST_BRIDGE error: server={} op={} failure={}",
                    server.getServerId(), request.getOperation(), e.getClass().getName());
            McpResponse failure = error(502, "rest_bridge_error", "REST bridge failure: " + e.getMessage(), start);
            failure.setErrorMessageQuotesContent(true);
            return failure;
        }
    }

    private McpResponse toolsList(Result synthesis, long start) {
        List<Map<String, Object>> tools = new ArrayList<>();
        for (SynthesizedOperation o : synthesis.operations()) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("name", o.toolName());
            t.put("description", o.description());
            t.put("inputSchema", o.inputSchema());
            tools.add(t);
        }
        return ok(Map.of("tools", tools), start);
    }

    @SuppressWarnings("unchecked")
    private McpResponse toolsCall(McpRequest request, McpServer server, Result synthesis, long start) {
        String toolName = request.getToolName();
        SynthesizedOperation operation = synthesis.byToolName(toolName);
        if (operation == null) {
            return error(404, "rest_bridge_tool_not_found",
                    "No REST_BRIDGE tool named '" + toolName + "'", start);
        }

        Map<String, Object> body = request.getBody() != null ? request.getBody() : Map.of();
        Object argsObj = body.get("arguments");
        Map<String, Object> args = (argsObj instanceof Map<?, ?> m) ? (Map<String, Object>) m : body;

        // Resolve path template + query string from the args.
        String path = operation.pathTemplate();
        for (String pp : operation.pathParams()) {
            Object v = args.get(pp);
            path = path.replace("{" + pp + "}", v == null ? "" : pathSegment(v.toString()));
        }
        StringBuilder query = new StringBuilder();
        for (String qp : operation.queryParams()) {
            Object v = args.get(qp);
            if (v == null) continue;
            query.append(query.isEmpty() ? "?" : "&").append(queryPart(qp)).append("=").append(queryPart(v.toString()));
        }
        String base = server.getUrl().endsWith("/")
                ? server.getUrl().substring(0, server.getUrl().length() - 1) : server.getUrl();
        String url = base + (path.startsWith("/") ? path : "/" + path) + query;

        HttpMethod method = HttpMethod.valueOf(operation.method().toUpperCase());
        // The URL is already encoded. Passed as a string, RestClient would encode it again and send %2F as %252F.
        RestClient.RequestBodySpec spec = restClient.method(method).uri(URI.create(url))
                .attribute(com.dvarahq.gateway.core.net.ResponseLimits.ATTRIBUTE,
                        limits.limitsFor(request.getWorkspaceId()));

        // Auth injection: the credential where the server puts it (a server with only restBridgeAuthHeader
        // keeps that header), then the call's extra headers.
        McpUpstreamAuthHeaders.apply(server, request.getResolvedCredential(), spec::header);
        if (request.getTraceId() != null) spec.header("X-Trace-Id", request.getTraceId());
        var signer = McpUpstreamSigV4.signer(server, request.getResolvedCredential(), clockSkew);
        if (signer != null) {
            // Signed last by UpstreamSigV4Interceptor, over the body as written
            spec.attribute(com.dvarahq.gateway.core.aws.UpstreamSigV4Signer.ATTRIBUTE, signer);
        }

        // Request body: the non-path/non-query args (or the explicit "body" arg).
        if (operation.hasBody()) {
            Object bodyArg = args.containsKey("body") ? args.get("body") : bodyArgs(operation, args);
            spec.contentType(MediaType.APPLICATION_JSON).body(bodyArg);
        }

        try {
            org.springframework.http.ResponseEntity<String> entity = spec.retrieve().toEntity(String.class);
            if (!entity.getStatusCode().is2xxSuccessful()) {
                // A redirect is not a result; it was returned as an empty successful call.
                return RestMcpUpstreamConnector.notAnAnswer(entity.getStatusCode().value(),
                        entity.getHeaders().getFirst(org.springframework.http.HttpHeaders.LOCATION),
                        server.getServerId() + "/" + toolName, request.getTraceId(), System.currentTimeMillis() - start);
            }
            String responseBody = entity.getBody();
            return ok(Map.of("content", List.of(Map.of(
                    "type", "text",
                    "text", responseBody != null ? responseBody : ""))), start);
        } catch (HttpClientErrorException | HttpServerErrorException e) {
            int status = e.getStatusCode().value();
            String snippet = truncate(e.getResponseBodyAsString());
            log.warn("REST_BRIDGE upstream error: server={} tool={} status={}",
                    server.getServerId(), toolName, status);
            return McpResponse.builder()
                    .httpStatus(status)
                    .body(Map.of("error", Map.of(
                            "message", "Upstream returned " + status + ": " + snippet,
                            "type", "mcp_error",
                            "code", "rest_bridge_upstream_error")))
                    .latencyMs(System.currentTimeMillis() - start)
                    .responseBytes(e.getResponseBodyAsString().getBytes(StandardCharsets.UTF_8).length)
                    .errorCode("rest_bridge_upstream_error")
                    .errorMessage("Upstream REST API returned " + status)
                    .build();
        }
    }

    /**
     * The synthesized tools for a spec. The cache is keyed by the whole spec text, so each edit is a new entry; once it
     * holds {@link #MAX_CACHED_SPECS} entries it is emptied rather than growing with every edit. A miss only costs a
     * re-synthesis.
     */
    private Result synthesisFor(String spec) {
        if (cache.size() >= MAX_CACHED_SPECS && !cache.containsKey(spec)) {
            cache.clear();
        }
        return cache.computeIfAbsent(spec, synthesizer::synthesize);
    }

    /** Test-only: how many specs the synthesis cache holds. */
    int cachedSpecCount() {
        return cache.size();
    }

    private static Map<String, Object> bodyArgs(SynthesizedOperation op, Map<String, Object> args) {
        Map<String, Object> body = new LinkedHashMap<>(args);
        op.pathParams().forEach(body::remove);
        op.queryParams().forEach(body::remove);
        return body;
    }

    private McpResponse ok(Map<String, Object> body, long start) {
        int bytes = body.toString().getBytes(StandardCharsets.UTF_8).length;
        return McpResponse.builder()
                .httpStatus(200).body(body)
                .latencyMs(System.currentTimeMillis() - start).responseBytes(bytes).build();
    }

    private McpResponse error(int status, String code, String message, long start) {
        return McpResponse.builder()
                .httpStatus(status)
                .body(Map.of("error", Map.of("message", message, "type", "mcp_error", "code", code)))
                .latencyMs(System.currentTimeMillis() - start)
                .errorCode(code).errorMessage(message).build();
    }

    /** A path parameter as one path segment: a space is %20 and a slash %2F, never the form encoding's "+". */
    private static String pathSegment(String v) {
        return UriUtils.encodePathSegment(v, StandardCharsets.UTF_8);
    }

    /** A query name or value. A plus sign is escaped too, because many servers read a bare "+" in a query as a space. */
    private static String queryPart(String v) {
        return UriUtils.encodeQueryParam(v, StandardCharsets.UTF_8).replace("+", "%2B");
    }

    private static String truncate(String s) {
        if (s == null) return "";
        return s.length() <= 500 ? s : s.substring(0, 500) + "…";
    }
}

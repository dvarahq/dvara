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
import com.dvarahq.core.util.JsonMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Legacy bespoke-REST upstream connector — {@code POST <url>/<operation>} with a plain
 * JSON body, as the proxy has always done. Default for {@code transport=REST} (and the
 * deprecated {@code HTTP_SSE}). This is the verbatim behaviour extracted from the old
 * {@code McpRoutingFilter}, so existing REST upstreams are unaffected by native MCP.
 */
public class RestMcpUpstreamConnector implements McpUpstreamConnector {

    private static final Logger log = LoggerFactory.getLogger(RestMcpUpstreamConnector.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final RestClient restClient;
    private final com.dvarahq.gateway.core.net.ResponseLimitResolver limits;

    /** A connector that holds answers to the default response limits. */
    public RestMcpUpstreamConnector(RestClient restClient) {
        this(restClient, null);
    }

    /** @param limits the plane's response limits by workspace; null uses the defaults */
    public RestMcpUpstreamConnector(RestClient restClient, com.dvarahq.gateway.core.net.ResponseLimitResolver limits) {
        this.limits = McpResponseTooLarge.orDefaults(limits);
        this.restClient = McpResponseTooLarge.limited(restClient, this.limits);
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
        String targetUrl = buildUrl(server.getUrl(), request.getOperation());
        long startTime = System.currentTimeMillis();

        try {
            RestClient.RequestBodySpec spec = restClient.post()
                    .uri(targetUrl)
                    .contentType(MediaType.APPLICATION_JSON)
                    .attribute(com.dvarahq.gateway.core.net.ResponseLimits.ATTRIBUTE,
                            limits.limitsFor(request.getWorkspaceId()));

            // The credential where the server puts it, then the call's extra headers.
            McpUpstreamAuthHeaders.apply(server, request.getResolvedCredential(), spec::header);
            var signer = McpUpstreamSigV4.signer(server, request.getResolvedCredential(), clockSkew);
            if (signer != null) {
                // Signed last by UpstreamSigV4Interceptor, over the body as written
                spec.attribute(com.dvarahq.gateway.core.aws.UpstreamSigV4Signer.ATTRIBUTE, signer);
            }
            if (request.getTraceId() != null) {
                spec.header("X-Trace-Id", request.getTraceId());
            }
            if (request.getSessionId() != null) {
                spec.header("X-Session-Id", request.getSessionId());
            }

            org.springframework.http.ResponseEntity<String> entity = spec
                    .body(request.getBody() != null ? request.getBody() : Map.of())
                    .retrieve()
                    .toEntity(String.class);
            long latencyMs = System.currentTimeMillis() - startTime;
            if (!entity.getStatusCode().is2xxSuccessful()) {
                return notAnAnswer(entity.getStatusCode().value(),
                        entity.getHeaders().getFirst(org.springframework.http.HttpHeaders.LOCATION),
                        targetUrl, request.getTraceId(), latencyMs);
            }
            String responseBody = entity.getBody();
            int responseBytes = responseBody != null ? responseBody.getBytes(StandardCharsets.UTF_8).length : 0;
            Map<String, Object> parsed = JsonMapper.instance().readValue(
                    responseBody != null ? responseBody : "{}", MAP_TYPE);

            return McpResponse.builder()
                    .httpStatus(200)
                    .body(parsed)
                    .latencyMs(latencyMs)
                    .responseBytes(responseBytes)
                    .build();

        } catch (HttpClientErrorException | HttpServerErrorException e) {
            long latencyMs = System.currentTimeMillis() - startTime;
            log.warn("MCP upstream error: url={} status={} trace_id={}",
                    targetUrl, e.getStatusCode().value(), request.getTraceId());

            Map<String, Object> errorBody;
            try {
                errorBody = JsonMapper.instance().readValue(e.getResponseBodyAsString(), MAP_TYPE);
            } catch (Exception parseEx) {
                errorBody = Map.of("error", Map.of(
                        "message", e.getResponseBodyAsString(),
                        "type", "mcp_error",
                        "code", "mcp_upstream_error"));
            }
            int responseBytes = e.getResponseBodyAsString().getBytes(StandardCharsets.UTF_8).length;

            return McpResponse.builder()
                    .httpStatus(e.getStatusCode().value())
                    .body(errorBody)
                    .latencyMs(latencyMs)
                    .responseBytes(responseBytes)
                    .errorCode("mcp_upstream_error")
                    .errorMessage("Upstream MCP server returned " + e.getStatusCode().value())
                    .build();

        } catch (Exception e) {
            long latencyMs = System.currentTimeMillis() - startTime;
            com.dvarahq.gateway.core.net.ResponseTooLargeException tooLarge =
                    com.dvarahq.gateway.core.net.ResponseTooLargeException.find(e);
            if (tooLarge != null) {
                log.warn("MCP server answer refused, larger than {} bytes: url={} trace_id={}",
                        tooLarge.limitBytes(), targetUrl, request.getTraceId());
                return McpResponseTooLarge.response(tooLarge, latencyMs);
            }
            log.error("MCP routing error: url={} trace_id={} error={}",
                    targetUrl, request.getTraceId(), e.getMessage());

            return McpResponse.builder()
                    .httpStatus(502)
                    .body(Map.of("error", Map.of(
                            "message", "Failed to reach MCP server: " + e.getMessage(),
                            "type", "mcp_error",
                            "code", "mcp_upstream_error")))
                    .latencyMs(latencyMs)
                    .responseBytes(0)
                    .errorCode("mcp_upstream_error")
                    .errorMessage("Failed to reach MCP server: " + e.getMessage())
                    .build();
        }
    }

    /**
     * An upstream status outside 2xx that {@code retrieve()} did not raise: in practice a redirect, which the client
     * does not follow. On 1.8.2-rc1 it was read as a successful call with an empty result, and
     * the audit and metrics recorded a success. Now 502, as A2A answers for the same thing. The target is
     * logged, never returned, because it can name an internal address.
     */
    static McpResponse notAnAnswer(int status, String location, String targetUrl, String traceId, long latencyMs) {
        boolean redirect = status >= 300 && status < 400;
        String code = redirect ? "mcp_upstream_redirect" : "mcp_upstream_error";
        String message = redirect
                ? "MCP server answered " + status + ", a redirect the gateway does not follow"
                : "MCP server answered " + status + " instead of a result";
        log.warn("MCP upstream answered {}: url={} location={} trace_id={}", status, targetUrl, location, traceId);
        return McpResponse.builder()
                .httpStatus(502)
                .body(Map.of("error", Map.of("message", message, "type", "mcp_error", "code", code)))
                .latencyMs(latencyMs)
                .responseBytes(0)
                .errorCode(code)
                .errorMessage(message)
                .build();
    }

    public static String buildUrl(String serverUrl, String operation) {
        String base = serverUrl.endsWith("/") ? serverUrl.substring(0, serverUrl.length() - 1) : serverUrl;
        String op = operation.startsWith("/") ? operation : "/" + operation;
        return base + op;
    }
}

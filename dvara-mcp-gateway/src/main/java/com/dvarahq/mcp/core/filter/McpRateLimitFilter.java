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

import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServerAlternativeFinder;
import com.dvarahq.core.ratelimit.RateLimitErrorDetail;
import com.dvarahq.core.ratelimit.RateLimitResult;
import com.dvarahq.core.ratelimit.RateLimiter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP filter (order 200) that enforces rate limits on MCP requests.
 * Returns rich 429 responses, with alternative server suggestions when a finder is installed.
 *
 * <p>The finder comes from an add-on. Without it the 429 names no alternative server.
 */
public class McpRateLimitFilter implements McpFilter {

    private final RateLimiter rateLimiter;
    private final McpServerAlternativeFinder alternativeFinder;

    /** Where a refused call's tool-call row goes, as for a call refused for its size. Null records none. */
    private com.dvarahq.gateway.core.mcp.McpToolCallRepository toolCalls;

    public void setToolCallRepository(com.dvarahq.gateway.core.mcp.McpToolCallRepository toolCalls) {
        this.toolCalls = toolCalls;
    }

    /** {@code alternativeFinder} may be null: then no alternative server is suggested. */
    public McpRateLimitFilter(RateLimiter rateLimiter, McpServerAlternativeFinder alternativeFinder) {
        this.rateLimiter = rateLimiter;
        this.alternativeFinder = alternativeFinder;
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        String rateLimitKey = buildRateLimitKey(request);
        RateLimitResult result = rateLimiter.checkLimit(rateLimitKey);

        if (result == null || result.allowed()) {
            return chain.doFilter(request);
        }

        List<String> alternatives = alternativeFinder == null ? List.of() : alternativeFinder.findAlternatives(
                request.getWorkspaceId(),
                request.getServerId(),
                request.getResolvedServer() != null ? request.getResolvedServer().getTags() : List.of());

        RateLimitErrorDetail detail = RateLimitErrorDetail.builder()
                .limitedResource(request.getServerId())
                .serverId(request.getServerId())
                .limitType("requests_per_minute")
                .retryAfterSeconds(result.retryAfterSeconds())
                .alternativeServers(alternatives)
                .build();

        Map<String, Object> errorBody = new LinkedHashMap<>();
        Map<String, Object> errorObj = new LinkedHashMap<>();
        errorObj.put("code", "rate_limit_exceeded");
        errorObj.put("message", result.reason() != null ? result.reason() : "Rate limit exceeded");
        errorObj.put("type", "rate_limit_error");

        Map<String, Object> rateLimitInfo = new LinkedHashMap<>();
        rateLimitInfo.put("limited_resource", detail.getLimitedResource());
        rateLimitInfo.put("server_id", detail.getServerId());
        rateLimitInfo.put("limit_type", detail.getLimitType());
        rateLimitInfo.put("retry_after_seconds", detail.getRetryAfterSeconds());
        if (!alternatives.isEmpty()) {
            rateLimitInfo.put("alternative_servers", alternatives);
        }
        errorObj.put("rate_limit", rateLimitInfo);

        errorBody.put("error", errorObj);

        // The refusal is a DENY, recorded in the call's tool-call row, and says when to retry in a header too.
        request.setPolicyDecision("DENY");
        McpResponse.McpResponseBuilder refused = McpResponse.builder()
                .httpStatus(429)
                .errorCode("rate_limit_exceeded")
                .errorMessage(result.reason() != null ? result.reason() : "Rate limit exceeded")
                .body(errorBody)
                .latencyMs(0)
                .responseBytes(0);
        if (result.retryAfterSeconds() > 0) {
            refused.headers(Map.of("Retry-After", String.valueOf(result.retryAfterSeconds())));
        }
        McpResponse response = refused.build();
        record(request, response);
        return response;
    }

    /**
     * The refused call's tool-call row, with decision DENY and status 429, as a call refused for its size is
     * recorded. Only a metric counted it before. Best effort: the 429 is the contract.
     */
    private void record(McpRequest request, McpResponse refused) {
        if (toolCalls == null) {
            return;
        }
        try {
            toolCalls.save(McpAuditPreFilter.toolCallRecord(request, refused));
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(McpRateLimitFilter.class)
                    .warn("Failed to save the tool-call row of a rate-limited MCP call: {}", e.getMessage());
        }
    }

    @Override
    public int order() {
        return 200;
    }

    /**
     * The bucket a request counts against: one per (workspace, API key), named by the key's <b>id</b>.
     *
     * <p>It used to be named by the raw key, which put a live credential in the limiter's store —
     * the embedded cluster, or Valkey/Redis where a shared cache is configured — as a plain
     * map key, readable by anyone who can list that store's keys. Same granularity either way: one
     * key, one bucket. Auth runs first (order 100 against this filter's 200), so the id is present.</p>
     *
     * <p>Re-keying resets existing buckets once on upgrade, which is worth one window of allowance
     * and no more.</p>
     */
    private String buildRateLimitKey(McpRequest request) {
        String workspace = request.getWorkspaceId() != null ? request.getWorkspaceId() : "unknown";
        if (request.getApiKeyId() == null && request.getAuthIssuer() != null && request.getUserId() != null) {
            // An OAuth caller has no key id. One bucket per (issuer, subject), named by a digest
            // so the limiter's store holds no identity it does not need; without this every token caller
            // in a workspace shared the "anonymous" bucket.
            return "mcp:" + workspace + ":oauth:" + digest(request.getAuthIssuer() + "\n" + request.getUserId());
        }
        String apiKeyId = request.getApiKeyId() != null ? request.getApiKeyId() : "anonymous";
        return "mcp:" + workspace + ":" + apiKeyId;
    }

    private static String digest(String value) {
        try {
            byte[] hash = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hash, 0, 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

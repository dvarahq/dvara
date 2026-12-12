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
package com.dvarahq.server.web;

import com.dvarahq.core.plane.GatewayPlane;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Structured access log filter that emits a single JSON log line per request
 * with all gateway-relevant context fields in the MDC.
 *
 * <p>Runs after {@link TraceIdFilter} (which sets {@code trace_id} in MDC)
 * and captures: method, path, status, latency_ms, api_key (the key's opaque id, or
 * {@code anonymous} — never the bearer token), model, provider, cache status, and
 * token usage.</p>
 */
@Component
// The recording filters run before auth and rate limiting, so a refused request is recorded too.
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class AccessLogFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AccessLogFilter.class);

    public static final String ATTR_MODEL = "gateway.model";
    public static final String ATTR_PROVIDER = "gateway.provider";
    public static final String ATTR_CACHE_STATUS = "gateway.cacheStatus";
    /**
     * How close the cached request was to this one, 0 to 1, set by a response cache on a hit: 1 for an exact
     * match, the measured score for a match by similarity. Absent when the cache sets none.
     */
    public static final String ATTR_CACHE_SIMILARITY = "gateway.cacheSimilarity";
    public static final String ATTR_TOKENS_PROMPT = "gateway.tokensPrompt";
    public static final String ATTR_TOKENS_COMPLETION = "gateway.tokensCompletion";
    public static final String ATTR_TOKENS_TOTAL = "gateway.tokensTotal";
    /** The part of the prompt tokens read from the provider's prompt cache; set only when there is one. */
    public static final String ATTR_TOKENS_CACHED = "gateway.tokensCached";
    /** The part of the completion tokens spent reasoning; set only when there is one. */
    public static final String ATTR_TOKENS_REASONING = "gateway.tokensReasoning";
    public static final String ATTR_STREAM = "gateway.stream";
    public static final String ATTR_ERROR_CODE = "gateway.errorCode";
    /** The HTTP status the provider's error stands for, when a call failed at the provider. */
    public static final String ATTR_PROVIDER_STATUS = "gateway.providerStatus";
    /** The provider's own error code, such as {@code insufficient_quota}, when it sent one. */
    public static final String ATTR_PROVIDER_ERROR_CODE = "gateway.providerErrorCode";
    /** Why the call failed, on one line, capped, with anything shaped like a key masked. */
    public static final String ATTR_ERROR_MESSAGE = "gateway.errorMessage";
    /**
     * When the gateway first saw the request — stamped by the trace filter, the first thing to run,
     * on the initial dispatch, and read on the async one. Shared by the access-log, metrics
     * and audit filters so all three report the same duration.
     */
    public static final String ATTR_START_NANOS = "gateway.startNanos";

    /**
     * The model a streamed answer's provider named on its chunks, set from the first chunk that names one.
     * Absent when the provider named none. A streamed call is recorded on its async dispatch, which reads it.
     */
    public static final String ATTR_PROVIDER_MODEL = "gateway.providerModel";
    /** The provider's {@code system_fingerprint} on a streamed answer, from the first chunk that sends one. */
    public static final String ATTR_SYSTEM_FINGERPRINT = "gateway.systemFingerprint";

    /**
     * Notes the model and the fingerprint a streamed chunk names, the first time each is seen. Call it from the
     * stream's own emit loop, before the call is recorded.
     */
    public static void noteProviderAnswer(jakarta.servlet.http.HttpServletRequest request,
                                          com.dvarahq.core.model.SseChunk chunk) {
        if (request == null || chunk == null) {
            return;
        }
        if (request.getAttribute(ATTR_PROVIDER_MODEL) == null && notBlank(chunk.getUpstreamModel())) {
            request.setAttribute(ATTR_PROVIDER_MODEL, chunk.getUpstreamModel());
        }
        if (request.getAttribute(ATTR_SYSTEM_FINGERPRINT) == null && notBlank(chunk.getSystemFingerprint())) {
            request.setAttribute(ATTR_SYSTEM_FINGERPRINT, chunk.getSystemFingerprint());
        }
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * A streaming request hands its emitter back and the chain returns while the upstream has not
     * even been opened; the response is finished later, on the async dispatch that completing the
     * emitter triggers. Recording at the first return logged every stream as 200 with the
     * preparation time as its latency and no provider, tokens or error. So the initial pass
     * of an async request records nothing, the async dispatch records, and a synchronous request
     * records at its return as before.
     */
    static boolean recordsNow(HttpServletRequest request) {
        return !request.isAsyncStarted();
    }

    /** The request's duration so far, from the stamp the initial dispatch left. */
    static long elapsedNanos(HttpServletRequest request, long fallbackStartNanos) {
        Object start = request.getAttribute(ATTR_START_NANOS);
        long startNanos = start instanceof Long l ? l : fallbackStartNanos;
        return System.nanoTime() - startNanos;
    }

    static long elapsedMillis(HttpServletRequest request, long fallbackStartNanos) {
        return elapsedNanos(request, fallbackStartNanos) / 1_000_000L;
    }

    static void stampStart(HttpServletRequest request) {
        if (request.getAttribute(ATTR_START_NANOS) == null) {
            request.setAttribute(ATTR_START_NANOS, System.nanoTime());
        }
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !GatewayPlane.LLM.owns(request.getRequestURI());
    }

    /** See {@link #recordsNow}: the async dispatch is where a stream's record is written. */
    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        long startNanos = System.nanoTime();
        stampStart(request);

        MDC.put("method", request.getMethod());
        MDC.put("path", request.getRequestURI());

        try {
            chain.doFilter(request, response);
        } finally {
            // No early return here: a return inside finally would swallow what the chain threw.
            if (recordsNow(request)) {
                record(request, response, startNanos);
            }
            clearMdc();
        }
    }

    private void record(HttpServletRequest request, HttpServletResponse response, long startNanos) {
        MDC.put("latency_ms", String.valueOf(elapsedMillis(request, startNanos)));
        MDC.put("status", String.valueOf(response.getStatus()));

        // Enrich from request attributes set by controllers/dispatcher
        putIfPresent(request, ATTR_MODEL, "model");
        putIfPresent(request, ATTR_PROVIDER, "provider");
        putIfPresent(request, ATTR_CACHE_STATUS, "cache_status");
        putIfPresent(request, ATTR_STREAM, "stream");
        putIfPresent(request, ATTR_TOKENS_PROMPT, "tokens_prompt");
        putIfPresent(request, ATTR_TOKENS_COMPLETION, "tokens_completion");
        putIfPresent(request, ATTR_TOKENS_TOTAL, "tokens_total");
        putIfPresent(request, ATTR_TOKENS_CACHED, "tokens_cached");
        putIfPresent(request, ATTR_TOKENS_REASONING, "tokens_reasoning");
        // Lower case, as the API returns it: the log and the reply must name one code the same way.
        Object errorCode = request.getAttribute(ATTR_ERROR_CODE);
        if (errorCode != null) {
            MDC.put("error_code", errorCode.toString().toLowerCase(java.util.Locale.ROOT));
        }

        // Priority tier
        Object priorityTier = request.getAttribute("priorityTier");
        if (priorityTier != null) {
            MDC.put("priority_tier", priorityTier.toString());
        }

        // The key's opaque id, never the bearer token or a slice of it.
        MDC.put("api_key", attribution((String) request.getAttribute(ApiKeyAuthFilter.API_KEY_ID_ATTR)));

        // Workspace ID (from API key context, if available)
        String workspaceId = (String) request.getAttribute("workspaceId");
        MDC.put("workspace_id", workspaceId != null ? workspaceId : "unknown");

        log.info("Request completed");
    }

    /**
     * Every MDC key the access line carries. A JSON log encoder that ships only the keys it names must name each
     * of these, or the field never reaches the log.
     */
    public static final java.util.List<String> MDC_KEYS = java.util.List.of("method", "path", "latency_ms", "status",
            "model", "provider", "cache_status", "stream", "tokens_prompt", "tokens_completion", "tokens_total",
            "tokens_cached", "tokens_reasoning", "error_code", "priority_tier", "api_key", "workspace_id");

    /** Clean up all MDC keys we added (trace_id is cleaned by TraceIdFilter). */
    private static void clearMdc() {
        for (String key : MDC_KEYS) {
            MDC.remove(key);
        }
    }

    private void putIfPresent(HttpServletRequest request, String attrName, String mdcKey) {
        Object value = request.getAttribute(attrName);
        if (value != null) {
            MDC.put(mdcKey, value.toString());
        }
    }

    /**
     * What the access log records as {@code api_key}: the key's opaque id, or
     * {@link ApiKeyAuthFilter#UNAUTHENTICATED} for a request that carried none — a refusal, or the
     * webhook approval path. The id is the same identifier budgets and usage rows carry, and it is
     * not a secret, so it is logged whole.
     */
    static String attribution(String apiKeyId) {
        return apiKeyId == null || apiKeyId.isBlank() ? ApiKeyAuthFilter.UNAUTHENTICATED : apiKeyId;
    }
}
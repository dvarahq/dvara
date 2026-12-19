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
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.exception.ErrorEnvelope;
import com.dvarahq.core.id.Ids;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Servlet filter that writes GATEWAY_RESPONSE audit events after request completion.
 * Only intercepts /v1/* paths (API calls). Captures the trace id, model, provider, status,
 * latency, tokens, workspace, and error info from request attributes.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 3)
public class AuditResponseFilter extends OncePerRequestFilter {

    private final AuditWriter auditWriter;

    public AuditResponseFilter(AuditWriter auditWriter) {
        this.auditWriter = auditWriter;
    }

    /** See {@link AccessLogFilter#recordsNow}: a stream is audited on its async dispatch. */
    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    /** Set by the images endpoints: the call's parameters and a SHA-256 of each image, for this record. */
    public static final String ATTR_IMAGES = "gateway.audit.images";

    /** Set by the speech endpoint: the voice, the format and a SHA-256 of the audio returned, for this record. */
    public static final String ATTR_SPEECH = "gateway.audit.speech";

    /** Set by the transcription endpoint: the model, language, duration and a SHA-256 of the audio, for this record. */
    public static final String ATTR_AUDIO = "gateway.audit.audio";

    /**
     * Set by the search endpoint: a SHA-256 of the query, the domain lists, the result count and the result URLs,
     * for this record. Never the query or the snippets.
     */
    public static final String ATTR_SEARCH = "gateway.audit.search";

    /**
     * Set by the Responses endpoint when the provider ran tools itself (web search, code interpreter, a remote MCP
     * server): each use with what identifies it, and how many of each type, for this record. Hashes of queries, code
     * and arguments, never the text.
     */
    public static final String ATTR_HOSTED_TOOLS = "gateway.audit.hosted_tools";

    /** Set by the videos endpoints: the job, its parameters and a SHA-256 of what was sent or downloaded. */
    public static final String ATTR_VIDEOS = "gateway.audit.videos";

    /** Set by the OCR endpoint: the model, the document's type and a SHA-256 of how it was named, and the pages. */
    public static final String ATTR_OCR = "gateway.audit.ocr";

    /**
     * Set by the decisions endpoint: the model, a SHA-256 of the state, and each question's id, type, chosen answer
     * and confidence. Never the state or the questions' text.
     */
    public static final String ATTR_DECISIONS = "gateway.audit.decisions";

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        long startNanos = System.nanoTime();
        AccessLogFilter.stampStart(request);

        try {
            chain.doFilter(request, response);
        } finally {
            // No early return here: a return inside finally would swallow what the chain threw.
            if (AccessLogFilter.recordsNow(request)) {
                record(request, response, startNanos);
            }
        }
    }

    private void record(HttpServletRequest request, HttpServletResponse response, long startNanos) {
        {
            long latencyMs = AccessLogFilter.elapsedMillis(request, startNanos);

            Map<String, Object> payload = new LinkedHashMap<>();
            // The id the client saw in X-Trace-ID, so that id finds this record as it finds the access-log line.
            putIfPresent(payload, "trace_id", traceIdOf(request, response));
            putIfPresent(payload, "model", request.getAttribute(AccessLogFilter.ATTR_MODEL));
            putIfPresent(payload, "provider", request.getAttribute(AccessLogFilter.ATTR_PROVIDER));
            payload.put("status", response.getStatus());
            payload.put("latency_ms", latencyMs);
            // The API the call came in on, from a fixed list, so spend and failures can be read per API.
            payload.put("doorway", com.dvarahq.core.metering.Doorway.of(request.getRequestURI()).wireName());

            // The key's opaque id: the same value budgets, usage and cost rows carry.
            payload.put("api_key", AccessLogFilter.attribution(
                    (String) request.getAttribute(ApiKeyAuthFilter.API_KEY_ID_ATTR)));

            putIfPresent(payload, "tokens_total", request.getAttribute(AccessLogFilter.ATTR_TOKENS_TOTAL));
            // An image call's parameters and a hash of each image returned, never the image.
            putIfPresent(payload, "images", request.getAttribute(ATTR_IMAGES));
            // A speech call's voice and format and a hash of the audio returned, never the text or the audio.
            putIfPresent(payload, "speech", request.getAttribute(ATTR_SPEECH));
            // A transcription's parameters and a hash of the audio, never the audio or the transcript.
            putIfPresent(payload, "audio", request.getAttribute(ATTR_AUDIO));
            // A search's query hash, domain lists and result URLs, never the query or the snippets.
            putIfPresent(payload, "search", request.getAttribute(ATTR_SEARCH));
            // The tools the provider ran itself, use by use, with hashes of what they ran, never the text.
            putIfPresent(payload, "hosted_tools", request.getAttribute(ATTR_HOSTED_TOOLS));
            // A video call's job and parameters, and a hash of what passed through, never the video.
            putIfPresent(payload, "videos", request.getAttribute(ATTR_VIDEOS));
            // An OCR call's model, document type, a hash of how the document was named and the pages, never the text.
            putIfPresent(payload, "ocr", request.getAttribute(ATTR_OCR));
            // A decision call's answers, question by question, and a hash of the state, never the state.
            putIfPresent(payload, "decisions", request.getAttribute(ATTR_DECISIONS));
            // Whether the answer came from the response cache, and on a hit how close the cached request was,
            // so a disputed cached answer can be explained from the record.
            putIfPresent(payload, "cache_status", request.getAttribute(AccessLogFilter.ATTR_CACHE_STATUS));
            if ("HIT".equals(request.getAttribute(AccessLogFilter.ATTR_CACHE_STATUS))) {
                putIfPresent(payload, "cache_similarity", request.getAttribute(AccessLogFilter.ATTR_CACHE_SIMILARITY));
            }
            putIfPresent(payload, "error_code", request.getAttribute(AccessLogFilter.ATTR_ERROR_CODE));
            // Why it failed, when the provider said: its status, its own code, and the message, masked.
            putIfPresent(payload, "provider_status", request.getAttribute(AccessLogFilter.ATTR_PROVIDER_STATUS));
            putIfPresent(payload, "provider_error_code", request.getAttribute(AccessLogFilter.ATTR_PROVIDER_ERROR_CODE));
            putIfPresent(payload, "error_message", request.getAttribute(AccessLogFilter.ATTR_ERROR_MESSAGE));
            putIfPresent(payload, "policy_decision", request.getAttribute("policy.decision"));
            putIfPresent(payload, "policy_id", request.getAttribute("policy.policyId"));
            putIfPresent(payload, "policy_rule_id", request.getAttribute("policy.ruleId"));
            // Which Anthropic beta features the caller asked for: they change what the provider does.
            if (ErrorEnvelope.anthropic(request.getRequestURI())) {
                putIfPresent(payload, "anthropic_beta", request.getHeader("anthropic-beta"));
            }

            String workspaceId = (String) request.getAttribute("workspaceId");

            AuditEvent event = new AuditEvent(
                    Ids.newId(),
                    java.time.Instant.now(),
                    workspaceId,
                    "GATEWAY_RESPONSE",
                    payload);

            auditWriter.write(event);
        }
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return !GatewayPlane.LLM.owns(path);
    }

    /** The trace id the trace filter gave this call: on the request, or else on the response header. */
    private static String traceIdOf(HttpServletRequest request, HttpServletResponse response) {
        Object onRequest = request.getAttribute(TraceIdFilter.ATTR);
        if (onRequest instanceof String id && !id.isBlank()) {
            return id;
        }
        String onResponse = response.getHeader(TraceIdFilter.HEADER);
        return onResponse == null || onResponse.isBlank() ? null : onResponse;
    }

    private void putIfPresent(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

}
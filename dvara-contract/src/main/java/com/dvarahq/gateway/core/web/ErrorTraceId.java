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
package com.dvarahq.gateway.core.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;

/**
 * The trace id a refusal written by a servlet filter outside the runtime carries in its body, so a caller can quote it.
 *
 * <p>The open {@code TraceIdFilter} runs first ({@code HIGHEST_PRECEDENCE}) and puts the id on the request
 * ({@code traceId}), on the response ({@code X-Trace-ID}) and in the MDC ({@code trace_id}). A filter outside the runtime that
 * refused a call wrote no id, so OpenAI's envelope said {@code "trace_id": ""} and Anthropic's had no
 * {@code request_id} (1.9.0 live run). The id is read from the request, then the response header, then the MDC.
 */
public final class ErrorTraceId {

    static final String REQUEST_ATTR = "traceId";
    static final String HEADER = "X-Trace-ID";
    static final String MDC_KEY = "trace_id";

    private ErrorTraceId() {
    }

    /** The request's trace id, or null when no filter gave it one. */
    public static String of(HttpServletRequest request, HttpServletResponse response) {
        Object attribute = request == null ? null : request.getAttribute(REQUEST_ATTR);
        if (attribute instanceof String id && !id.isBlank()) {
            return id;
        }
        String header = response == null ? null : response.getHeader(HEADER);
        if (header != null && !header.isBlank()) {
            return header;
        }
        String mdc = MDC.get(MDC_KEY);
        return mdc == null || mdc.isBlank() ? null : mdc;
    }
}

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
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Locale;

/**
 * Refuses a {@code /v1} request body larger than {@code dvara.llm-gateway.max-request-size} with a {@code 413},
 * before it is read into memory.
 *
 * <p>A body that declares its length is refused from the {@code Content-Length} header alone, without reading
 * it. A chunked body is counted as it is read, and reading stops one byte past the limit, so the gateway never
 * holds more than the limit of a body it refuses. Multipart uploads ({@code /v1/files}, audio, image and video
 * uploads) keep their own limit, {@code DVARA_BATCH_MAX_FILE_SIZE}, and are not counted here.</p>
 *
 * <p>It runs after the access log, metrics and audit filters, so a refused request is recorded like any other,
 * and before the key check, which does not read the body.</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 4)
public class RequestSizeLimitFilter extends OncePerRequestFilter {

    /** The code a refused body carries. */
    public static final String CODE = "request_too_large";

    private final long maxBytes;

    public RequestSizeLimitFilter(@Value("${dvara.llm-gateway.max-request-size:50MB}") String maxRequestSize) {
        this.maxBytes = DataSize.parse(maxRequestSize.trim()).toBytes();
    }

    /** The limit in bytes; zero or less turns the check off. */
    public long maxBytes() {
        return maxBytes;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (maxBytes <= 0 || !GatewayPlane.LLM.owns(request.getRequestURI())) {
            return true;
        }
        String method = request.getMethod();
        if (!"POST".equals(method) && !"PUT".equals(method) && !"PATCH".equals(method)) {
            return true;
        }
        String type = request.getContentType();
        return type != null && type.toLowerCase(Locale.ROOT).startsWith("multipart/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getContentLengthLong() > maxBytes) {
            refuse(request, response);
            return;
        }
        LimitedRequest limited = new LimitedRequest(request, maxBytes);
        try {
            chain.doFilter(limited, response);
        } catch (IOException | ServletException | RuntimeException e) {
            if (limited.exceeded() && !response.isCommitted()) {
                refuseAfterRead(request, response);
                return;
            }
            throw e;
        }
        // A handler that read the body itself may have answered with its own error, or none, once the
        // stream stopped. The caller is told what actually happened.
        if (limited.exceeded()) {
            if (response.getStatus() == 413) {
                request.setAttribute(AccessLogFilter.ATTR_ERROR_CODE, CODE);
            } else if (!response.isCommitted()) {
                refuseAfterRead(request, response);
            }
        }
    }

    private void refuseAfterRead(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String traceId = response.getHeader(TraceIdFilter.HEADER);
        response.reset();
        if (traceId != null) {
            response.setHeader(TraceIdFilter.HEADER, traceId);
        }
        refuse(request, response);
    }

    private void refuse(HttpServletRequest request, HttpServletResponse response) throws IOException {
        // The rest of the body is not read, so the connection cannot be reused for another request.
        response.setHeader("Connection", "close");
        Refusals.write(request, response, 413,
                "The request body exceeds the gateway's limit of " + maxBytes + " bytes",
                CODE, "input_size_error", null);
    }

    /** Thrown by the body stream once it has read one byte past the limit. */
    public static final class RequestTooLargeException extends IOException {
        RequestTooLargeException(long maxBytes) {
            super("The request body exceeds " + maxBytes + " bytes");
        }
    }

    /** True when {@code t} or one of its causes is the body stream stopping at the limit. */
    public static boolean isRequestTooLarge(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof RequestTooLargeException) {
                return true;
            }
        }
        return false;
    }

    private static final class LimitedRequest extends HttpServletRequestWrapper {

        private final long maxBytes;
        private LimitedStream stream;

        LimitedRequest(HttpServletRequest request, long maxBytes) {
            super(request);
            this.maxBytes = maxBytes;
        }

        boolean exceeded() {
            return stream != null && stream.exceeded;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (stream == null) {
                stream = new LimitedStream(super.getInputStream(), maxBytes);
            }
            return stream;
        }

        @Override
        public java.io.BufferedReader getReader() throws IOException {
            String encoding = getCharacterEncoding();
            return new java.io.BufferedReader(new java.io.InputStreamReader(getInputStream(),
                    encoding == null ? java.nio.charset.StandardCharsets.UTF_8
                            : java.nio.charset.Charset.forName(encoding)));
        }
    }

    private static final class LimitedStream extends ServletInputStream {

        private final ServletInputStream in;
        private final long maxBytes;
        private long count;
        private boolean exceeded;

        LimitedStream(ServletInputStream in, long maxBytes) {
            this.in = in;
            this.maxBytes = maxBytes;
        }

        private void counted(long n) throws RequestTooLargeException {
            if (n > 0) {
                count += n;
                if (count > maxBytes) {
                    exceeded = true;
                    throw new RequestTooLargeException(maxBytes);
                }
            }
        }

        @Override
        public int read() throws IOException {
            if (exceeded) {
                throw new RequestTooLargeException(maxBytes);
            }
            int b = in.read();
            if (b >= 0) {
                counted(1);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (exceeded) {
                throw new RequestTooLargeException(maxBytes);
            }
            // never asks for more than one byte past the limit
            int n = in.read(b, off, (int) Math.min(len, maxBytes - count + 1));
            counted(n);
            return n;
        }

        @Override
        public boolean isFinished() {
            return in.isFinished();
        }

        @Override
        public boolean isReady() {
            return in.isReady();
        }

        @Override
        public void setReadListener(ReadListener listener) {
            in.setReadListener(listener);
        }
    }
}

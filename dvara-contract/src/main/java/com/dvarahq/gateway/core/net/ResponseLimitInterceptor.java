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
package com.dvarahq.gateway.core.net;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Bounds the bytes a {@code RestClient} reads from an MCP server or an A2A peer.
 *
 * <p>The callers on these planes read the whole answer as one string, so the whole answer is held to
 * {@link ResponseLimits#maxBodyBytes()}, whatever its content type. It is read here, up to one byte past the limit,
 * before any converter or parser sees it. A stated {@code Content-Length} over the limit is refused before the body
 * is touched. The limits for one call come from the request attribute {@link ResponseLimits#ATTRIBUTE}, so a
 * workspace's own limits apply; without it, the defaults given here apply.</p>
 *
 * <p>A refusal is a {@link ResponseTooLargeException}, thrown from the call itself. The error body of a 4xx or 5xx
 * is held to the same limit, because the client reads it the same way.</p>
 */
public class ResponseLimitInterceptor implements ClientHttpRequestInterceptor {

    private final ResponseLimits defaults;

    public ResponseLimitInterceptor(ResponseLimits defaults) {
        this.defaults = defaults != null ? defaults : ResponseLimits.DEFAULTS;
    }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        ClientHttpResponse response = execution.execute(request, body);
        long limit = limitsFor(request).maxBodyBytes();
        if (limit <= 0) {
            return response;
        }
        if (response.getHeaders().getContentLength() > limit) {
            release(response.getBody());
            throw new ResponseTooLargeException(limit, false);
        }
        InputStream in = response.getBody();
        byte[] read = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, limit + 1));
        if (read.length > limit) {
            release(in);
            throw new ResponseTooLargeException(limit, false);
        }
        return new Read(response, read);
    }

    private ResponseLimits limitsFor(HttpRequest request) {
        return request.getAttributes().get(ResponseLimits.ATTRIBUTE) instanceof ResponseLimits limits
                ? limits : defaults;
    }

    /** Closes the body without reading the rest; closing the response would drain it first. */
    private static void release(InputStream in) {
        try {
            in.close();
        } catch (IOException | RuntimeException ignored) {
            // best effort
        }
    }

    /** The response with its body already read. */
    private static final class Read implements ClientHttpResponse {

        private final ClientHttpResponse delegate;
        private final byte[] body;

        Read(ClientHttpResponse delegate, byte[] body) {
            this.delegate = delegate;
            this.body = body;
        }

        @Override
        public HttpStatusCode getStatusCode() throws IOException {
            return delegate.getStatusCode();
        }

        @Override
        public String getStatusText() throws IOException {
            return delegate.getStatusText();
        }

        @Override
        public HttpHeaders getHeaders() {
            return delegate.getHeaders();
        }

        @Override
        public InputStream getBody() {
            return new ByteArrayInputStream(body);
        }

        @Override
        public void close() {
            delegate.close();
        }
    }
}

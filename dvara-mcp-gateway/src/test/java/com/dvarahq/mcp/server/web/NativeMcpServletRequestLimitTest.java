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

import com.dvarahq.mcp.core.McpGatewayProperties;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * The native {@code /mcp} servlet reads a request body only up to
 * {@code dvara.mcp-gateway.limits.max-request-bytes}. It reads the body before the SDK transport does, so this is the
 * bound that matters (GHSA-4x8c-5vv7-973f): a stated length over it is refused unread, and a body with no stated
 * length is refused once it passes the limit, with no more than one byte past it read.
 */
class NativeMcpServletRequestLimitTest {

    private static final int LIMIT = 1024;
    private static final McpJsonMapper JSON = new JacksonMcpJsonMapperSupplier().get();

    private final HttpServletStatelessServerTransport transport = mock(HttpServletStatelessServerTransport.class);
    private final NativeMcpServlet servlet = new NativeMcpServlet(transport, mock(DvaraNativeMcpHandler.class), JSON,
            LIMIT);

    @Test
    void aStatedLengthOverTheLimitIsRefusedWithoutReadingTheBody() throws Exception {
        CountingStream body = new CountingStream(LIMIT * 10L);
        MockHttpServletRequest request = post(body, LIMIT * 10L);
        MockHttpServletResponse response = new MockHttpServletResponse();

        servlet.service(request, response);

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(body.read.get()).as("bytes read").isZero();
        verify(transport, never()).service(any(), any());
    }

    @Test
    void aBodyWithNoStatedLengthIsRefusedOnePastTheLimit() throws Exception {
        CountingStream body = new CountingStream(LIMIT * 1000L);
        MockHttpServletResponse response = new MockHttpServletResponse();

        servlet.service(post(body, -1), response);

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(body.read.get()).as("bytes read").isEqualTo(LIMIT + 1);
        verify(transport, never()).service(any(), any());
    }

    @Test
    void aBodyAtTheLimitReachesTheTransportWhole() throws Exception {
        String json = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\",\"pad\":\"";
        String padded = json + "x".repeat(LIMIT - json.length() - 2) + "\"}";
        assertThat(padded.getBytes(StandardCharsets.UTF_8)).hasSize(LIMIT);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
        request.setContent(padded.getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();

        servlet.service(request, response);

        ArgumentCaptor<HttpServletRequest> passed = ArgumentCaptor.forClass(HttpServletRequest.class);
        verify(transport).service(passed.capture(), any());
        assertThat(new String(passed.getValue().getInputStream().readAllBytes(), StandardCharsets.UTF_8))
                .isEqualTo(padded);
    }

    @Test
    void aNonPostRequestGoesToTheTransportUnread() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/mcp");
        MockHttpServletResponse response = new MockHttpServletResponse();

        servlet.service(request, response);

        verify(transport).service(request, response);
    }

    @Test
    void theLimitMustBePositive() {
        assertThatThrownBy(() -> new NativeMcpServlet(transport, mock(DvaraNativeMcpHandler.class), JSON, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theSettingDefaultsTo4MiBAndOffMeansNoLimit() {
        McpGatewayProperties.Limits limits = new McpGatewayProperties().getLimits();
        assertThat(limits.getMaxRequestBytes()).isEqualTo(4L * 1024 * 1024);
        assertThat(limits.maxRequestBytesAsInt()).isEqualTo(4 * 1024 * 1024);

        limits.setMaxRequestBytes(0);
        assertThat(limits.maxRequestBytesAsInt()).isEqualTo(Integer.MAX_VALUE);
        limits.setMaxRequestBytes(10L * Integer.MAX_VALUE);
        assertThat(limits.maxRequestBytesAsInt()).isEqualTo(Integer.MAX_VALUE);
    }

    /** A POST whose body is {@code body}; {@code statedLength} -1 means no {@code Content-Length}. */
    private static MockHttpServletRequest post(ServletInputStream body, long statedLength) {
        return new MockHttpServletRequest("POST", "/mcp") {
            @Override
            public ServletInputStream getInputStream() {
                return body;
            }

            @Override
            public long getContentLengthLong() {
                return statedLength;
            }
        };
    }

    /** A body of {@code size} bytes that counts how many were read; it never holds them in memory. */
    private static final class CountingStream extends ServletInputStream {
        private final long size;
        final AtomicLong read = new AtomicLong();

        CountingStream(long size) {
            this.size = size;
        }

        @Override
        public int read() throws IOException {
            if (read.get() >= size) {
                return -1;
            }
            read.incrementAndGet();
            return 'x';
        }

        @Override
        public boolean isFinished() {
            return read.get() >= size;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            throw new UnsupportedOperationException();
        }
    }
}

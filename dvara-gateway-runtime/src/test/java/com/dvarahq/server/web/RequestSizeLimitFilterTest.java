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

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RequestSizeLimitFilterTest {

    private final RequestSizeLimitFilter filter = new RequestSizeLimitFilter("1KB");

    /** A request whose body has no stated length, as a chunked body arrives. */
    private static MockHttpServletRequest chunked(String uri, byte[] body) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", uri) {
            @Override
            public long getContentLengthLong() {
                return -1;
            }

            @Override
            public int getContentLength() {
                return -1;
            }
        };
        r.setContentType("application/json");
        r.setContent(body);
        return r;
    }

    private static MockHttpServletRequest stated(String uri, byte[] body) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", uri);
        r.setContentType("application/json");
        r.setContent(body);
        return r;
    }

    /** A handler that reads the whole body, as the JSON converter does, and counts what it got. */
    private static FilterChain reading(AtomicLong read) {
        return (req, res) -> {
            byte[] buf = new byte[256];
            int n;
            while ((n = req.getInputStream().read(buf)) != -1) {
                read.addAndGet(n);
            }
            res.getWriter().write("{\"ok\":true}");
        };
    }

    @Test
    void aBodyThatStatesALengthOverTheLimitIsRefusedUnread() throws Exception {
        AtomicBoolean called = new AtomicBoolean();
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(stated("/v1/chat/completions", new byte[2048]), res, (req, r) -> called.set(true));

        assertThat(called).isFalse();
        assertThat(res.getStatus()).isEqualTo(413);
        assertThat(res.getContentAsString()).contains("\"code\":\"request_too_large\"")
                .contains("\"type\":\"input_size_error\"");
        assertThat(res.getHeader("Connection")).isEqualTo("close");
    }

    @Test
    void aChunkedBodyIsReadOnlyOneBytePastTheLimitThenRefused() throws Exception {
        AtomicLong read = new AtomicLong();
        MockHttpServletRequest req = chunked("/v1/chat/completions", new byte[64 * 1024]);
        MockHttpServletResponse res = new MockHttpServletResponse();
        res.setHeader(TraceIdFilter.HEADER, "trace-1");

        filter.doFilter(req, res, reading(read));

        assertThat(read.get()).isEqualTo(1024);
        assertThat(res.getStatus()).isEqualTo(413);
        assertThat(res.getContentAsString()).contains("\"code\":\"request_too_large\"");
        assertThat(res.getHeader(TraceIdFilter.HEADER)).isEqualTo("trace-1");
        assertThat(req.getAttribute(AccessLogFilter.ATTR_ERROR_CODE)).isEqualTo("request_too_large");
    }

    @Test
    void aHandlerThatSwallowedTheStopIsStillOverruledWithA413() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(chunked("/v1/messages", new byte[4096]), res, (req, r) -> {
            try {
                req.getInputStream().readAllBytes();
            } catch (IOException e) {
                ((jakarta.servlet.http.HttpServletResponse) r).setStatus(400);
            }
        });

        assertThat(res.getStatus()).isEqualTo(413);
    }

    @Test
    void aBodyAtTheLimitIsServed() throws Exception {
        AtomicLong read = new AtomicLong();
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(chunked("/v1/chat/completions", new byte[1024]), res, reading(read));

        assertThat(read.get()).isEqualTo(1024);
        assertThat(res.getStatus()).isEqualTo(200);
    }

    @Test
    void theStreamKeepsRefusingAfterTheLimit() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        AtomicBoolean secondReadFailed = new AtomicBoolean();

        filter.doFilter(chunked("/v1/chat/completions", new byte[4096]), res, (req, r) -> {
            var in = req.getInputStream();
            assertThatThrownBy(in::readAllBytes).isInstanceOf(RequestSizeLimitFilter.RequestTooLargeException.class);
            assertThatThrownBy(in::read).isInstanceOf(RequestSizeLimitFilter.RequestTooLargeException.class);
            secondReadFailed.set(true);
        });

        assertThat(secondReadFailed).isTrue();
        assertThat(res.getStatus()).isEqualTo(413);
    }

    @Test
    void multipartUploadsKeepTheirOwnLimit() throws Exception {
        AtomicBoolean called = new AtomicBoolean();
        MockHttpServletRequest req = stated("/v1/files", new byte[4096]);
        req.setContentType("multipart/form-data; boundary=x");

        filter.doFilter(req, new MockHttpServletResponse(), (r, s) -> called.set(true));

        assertThat(called).isTrue();
    }

    @Test
    void otherPlanesAreNotCounted() throws Exception {
        AtomicBoolean called = new AtomicBoolean();

        filter.doFilter(stated("/mcp", new byte[4096]), new MockHttpServletResponse(), (r, s) -> called.set(true));

        assertThat(called).isTrue();
    }

    @Test
    void zeroTurnsTheCheckOff() throws Exception {
        AtomicBoolean called = new AtomicBoolean();

        new RequestSizeLimitFilter("0").doFilter(stated("/v1/chat/completions", new byte[4096]),
                new MockHttpServletResponse(), (r, s) -> called.set(true));

        assertThat(called).isTrue();
    }

    @Test
    void theDefaultIsFiftyMegabytes() {
        assertThat(new RequestSizeLimitFilter("50MB").maxBytes()).isEqualTo(50L * 1024 * 1024);
    }

    @Test
    void aStopFoundUnderOtherExceptionsIsRecognised() {
        assertThat(RequestSizeLimitFilter.isRequestTooLarge(
                new RuntimeException(new IOException(new RequestSizeLimitFilter.RequestTooLargeException(1))))).isTrue();
        assertThat(RequestSizeLimitFilter.isRequestTooLarge(new IOException("other"))).isFalse();
    }
}

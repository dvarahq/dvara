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
package com.dvarahq.gateway.core.plane;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;

/**
 * A client that hangs up before its response is finished is logged at DEBUG, not as an unhandled error.
 *
 * <p>When a caller abandons a stream, the servlet container tells Spring, and Spring raises
 * {@link AsyncRequestNotUsableException} ("Servlet container error notification for disconnected client"). Each
 * plane's advice has a catch-all for {@code Exception}, which logged it at ERROR as an unexpected failure. A client
 * that navigates away, times out or cancels is normal behaviour, and ERROR must stay the level an operator acts on.
 *
 * <p>This runs ahead of every other resolver, on every path, and answers only a disconnect. The response can no
 * longer be written, so it writes nothing. Every other exception passes through unchanged. What the stream recorded
 * (its summary and hop row) is the stream's own business and does not depend on this.
 */
public class ClientDisconnectExceptionResolver implements HandlerExceptionResolver, Ordered {

    /** Ahead of the planes' resolvers ({@link PlaneExceptionResolver#ORDER}) and the MVC composite. */
    public static final int ORDER = PlaneExceptionResolver.ORDER - 50;

    private static final Logger log = LoggerFactory.getLogger(ClientDisconnectExceptionResolver.class);

    /** Tomcat's own signal, raised when a write finds the client gone; matched by name to keep Tomcat optional. */
    private static final String CLIENT_ABORT = "org.apache.catalina.connector.ClientAbortException";

    @Override
    public @Nullable ModelAndView resolveException(HttpServletRequest request, HttpServletResponse response,
                                                   @Nullable Object handler, Exception ex) {
        if (!isClientDisconnect(ex)) {
            return null;
        }
        log.debug("Client disconnected before the response finished: {} {} [trace_id={}]",
                request.getMethod(), request.getRequestURI(), response.getHeader("X-Trace-ID"));
        return new ModelAndView();
    }

    /** True when {@code ex}, or anything that caused it, says the client has gone away. */
    public static boolean isClientDisconnect(@Nullable Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof AsyncRequestNotUsableException || CLIENT_ABORT.equals(t.getClass().getName())) {
                return true;
            }
        }
        return false;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }
}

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

import com.dvarahq.mcp.server.config.NativeMcpServerConfiguration;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The servlet at the native {@code /mcp} endpoint.
 *
 * <p>The MCP SDK's stateless transport answers every request with one JSON body, so a server cannot say anything to a
 * client between its request and its answer. A tool call held for human approval can wait minutes, and the client saw
 * nothing until the decision. MCP lets the server answer a request as an event stream that carries notifications
 * before the response, and lets the client ask for progress with a {@code progressToken} in {@code _meta}.
 *
 * <p>So a {@code tools/call} that carries a {@code progressToken} is answered here as an event stream: the handler
 * runs with a context that can send notifications, each one is written as it comes, and the response is the last
 * event. Every other request, and every other method, goes to the SDK transport unchanged. The upstream
 * server's progress for the call goes on the same stream, under the caller's token ({@link McpProgressRelay}).
 *
 * <p>The body is read only up to {@code dvara.mcp-gateway.limits.max-request-bytes}. This servlet reads it
 * before the SDK does, so the SDK's own limit alone would not have stopped an oversized body: it was read whole
 * here first (GHSA-4x8c-5vv7-973f). A stated {@code Content-Length} over the limit is refused unread; a body without
 * one is refused as soon as it passes the limit. Both answer {@code 413}, as the SDK transport does.
 *
 * <p>The {@code Mcp-Method}, {@code Mcp-Name} and {@code MCP-Protocol-Version} headers are checked by
 * {@link McpHeaderGate}: first on their own, before the body is read, and then against the body.
 *
 * <p><b>MCP 2026-07-28.</b> A request on the stateless revision ({@link McpStatelessCore#isStateless}) is
 * answered here, not by the SDK transport, which speaks only the handshake revisions: the handler runs as for any
 * request, and the answer is shaped as that revision requires ({@link McpStatelessCore#shape}) with the HTTP status
 * it requires (404 for a method not found). Nothing is kept between requests.
 *
 * <p><b>{@code subscriptions/listen}.</b> On 2026-07-28 it is answered by {@link McpSubscriptions} as a
 * long-lived event stream of tool-list changes, held in this one request. {@link #destroy()} ends every open stream with
 * its completion result.
 */
public class NativeMcpServlet extends HttpServlet {

    private static final Logger log = LoggerFactory.getLogger(NativeMcpServlet.class);

    private final HttpServletStatelessServerTransport transport;
    private final DvaraNativeMcpHandler handler;
    private final McpJsonMapper json;
    private final int maxRequestBytes;

    /** Decides on the {@code Mcp-Method}, {@code Mcp-Name} and {@code MCP-Protocol-Version} headers. */
    private McpHeaderGate headerGate;

    public void setHeaderGate(McpHeaderGate headerGate) {
        this.headerGate = headerGate;
    }

    /** Serves {@code subscriptions/listen} on 2026-07-28; absent, the method is not found. */
    private McpSubscriptions subscriptions;

    public void setSubscriptions(McpSubscriptions subscriptions) {
        this.subscriptions = subscriptions;
    }

    /** Decides the {@code ttlMs} of a 2026-07-28 result; absent, every result gets {@code 0}. */
    private McpCachePolicy cachePolicy = McpCachePolicy.NONE;

    public void setCachePolicy(McpCachePolicy cachePolicy) {
        this.cachePolicy = cachePolicy != null ? cachePolicy : McpCachePolicy.NONE;
    }

    /** The {@code ttlMs} for this request's result, from what the handler recorded in its context. */
    private long ttlMs(McpTransportContext context, McpSchema.JSONRPCRequest call) {
        Object upstream = context.get(McpCachePolicy.CONTEXT_KEY);
        return cachePolicy.ttlMs(call.method(), call.params(),
                upstream instanceof McpCachePolicy.Upstream u ? u : null);
    }

    /** Counts requests by protocol revision; absent, nothing is counted. */
    private io.micrometer.core.instrument.MeterRegistry meterRegistry;

    public void setMeterRegistry(io.micrometer.core.instrument.MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /**
     * @param maxRequestBytes the largest body read, in bytes; must be positive ({@code Integer.MAX_VALUE} when the
     *                        limit is off)
     */
    public NativeMcpServlet(HttpServletStatelessServerTransport transport, DvaraNativeMcpHandler handler,
                            McpJsonMapper json, int maxRequestBytes) {
        if (maxRequestBytes <= 0) {
            throw new IllegalArgumentException("maxRequestBytes must be positive");
        }
        this.transport = transport;
        this.handler = handler;
        this.json = json;
        this.maxRequestBytes = maxRequestBytes;
    }

    @Override
    public void init(ServletConfig config) throws ServletException {
        super.init(config);
        transport.init(config);
    }

    @Override
    public void destroy() {
        if (subscriptions != null) {
            // Each open stream ends with its completion result, so a client knows to open a new one.
            subscriptions.shutdown();
        }
        transport.destroy();
        super.destroy();
    }

    @Override
    protected void service(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            transport.service(request, response);
            return;
        }
        // So the handler can put a Retry-After header on the answer before it is sent.
        request.setAttribute(NativeMcpServerConfiguration.RESPONSE_ATTR, response);
        // What the headers alone decide is decided before a byte of the body is read.
        McpHeaderGate.Refusal early = headerGate != null ? headerGate.beforeBody(request) : null;
        if (early != null) {
            // Counted on what the headers say; the body was not read.
            McpProtocolRevisions.count(meterRegistry, McpProtocolRevisions.classify(
                    McpHeaderGate.header(request, McpHeaderGate.VERSION_HEADER),
                    McpHeaderGate.header(request, McpHeaderGate.METHOD_HEADER), null));
            // An unsupported version is decided on the header alone; the body is read, within the limit, only
            // so the error carries the request's id, as MCP requires of an error to a request it could read.
            Object id = McpHeaderGate.VERSION_UNSUPPORTED.equals(early.code()) ? idOf(request) : null;
            refuse(response, id, early);
            return;
        }
        if (request.getContentLengthLong() > maxRequestBytes) {
            refuseTooLarge(request, response);
            return;
        }
        // One byte past the limit is enough to know the body is too large, without reading the rest.
        byte[] body = request.getInputStream().readNBytes(maxRequestBytes == Integer.MAX_VALUE
                ? Integer.MAX_VALUE - 8 : maxRequestBytes + 1);
        if (body.length > maxRequestBytes) {
            refuseTooLarge(request, response);
            return;
        }
        McpSchema.JSONRPCMessage message = parse(body);
        if (message instanceof McpSchema.JSONRPCRequest r) {
            // Every request is counted under the revision it is on, refused or served.
            McpProtocolRevisions.count(meterRegistry, McpProtocolRevisions.classify(
                    McpHeaderGate.header(request, McpHeaderGate.VERSION_HEADER), r.method(), r.params()));
        }
        // A header that disagrees with the body is refused; neither is believed over the other.
        McpHeaderGate.Refusal mismatch = headerGate != null && message != null
                ? headerGate.mismatch(request, message) : null;
        if (mismatch != null) {
            refuse(response, message instanceof McpSchema.JSONRPCRequest r ? r.id() : null, mismatch);
            return;
        }
        // A method the caller's scopes do not cover is refused here, with HTTP 403 and the challenge, before
        // the handler runs. Inside the handler the refusal could only be a JSON-RPC error sent with HTTP 200.
        McpHeaderGate.Refusal scope = headerGate != null && message != null ? headerGate.scope(request, message) : null;
        if (scope != null) {
            refuse(response, ((McpSchema.JSONRPCRequest) message).id(), scope);
            return;
        }
        // A request on the stateless revision is served by its rules; any other goes on exactly as before.
        boolean stateless = message instanceof McpSchema.JSONRPCRequest r
                && McpStatelessCore.isStateless(McpHeaderGate.header(request, McpHeaderGate.VERSION_HEADER), r.params());
        // A subscriptions/listen on 2026-07-28 is a long-lived event stream of change notifications.
        if (stateless && subscriptions != null
                && McpSubscriptions.METHOD.equals(((McpSchema.JSONRPCRequest) message).method())) {
            subscriptions.listen((McpSchema.JSONRPCRequest) message,
                    NativeMcpServerConfiguration.transportContext(request, null), response);
            return;
        }
        McpSchema.JSONRPCRequest progressCall = progressCall(message);
        if (progressCall != null) {
            stream(request, response, progressCall, stateless);
            return;
        }
        if (stateless) {
            serveStateless(request, response, (McpSchema.JSONRPCRequest) message);
            return;
        }
        transport.service(new ReadAgain(request, body), response);
    }

    /**
     * One request on the stateless revision, answered as one JSON body: the handler's answer, shaped as the
     * revision requires, with the status it requires.
     */
    private void serveStateless(HttpServletRequest request, HttpServletResponse response,
                                McpSchema.JSONRPCRequest call) throws IOException {
        McpTransportContext context = NativeMcpServerConfiguration.transportContext(request, null);
        McpSchema.JSONRPCResponse answer;
        try {
            answer = handler.handleRequest(context, call)
                    .contextWrite(ctx -> ctx.put(McpTransportContext.KEY, context))
                    .block();
        } catch (RuntimeException e) {
            log.warn("MCP {} request failed: {}", McpStatelessCore.REVISION, e.toString());
            answer = McpSchema.JSONRPCResponse.error(call.id(),
                    new McpSchema.JSONRPCResponse.JSONRPCError(-32603, "Internal error", null));
        }
        McpSchema.JSONRPCResponse shaped = McpStatelessCore.shape(call.method(), answer, json, handler.serverVersion(),
                ttlMs(context, call));
        response.setStatus(McpStatelessCore.httpStatus(shaped));
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(json.writeValueAsString(shaped));
    }

    /**
     * The request's JSON-RPC id, read from a body within the limit; {@code null} when it is larger, unreadable or has
     * no id. Used only to address an error that was decided before the body.
     */
    private Object idOf(HttpServletRequest request) {
        try {
            if (request.getContentLengthLong() > maxRequestBytes) {
                return null;
            }
            byte[] body = request.getInputStream().readNBytes(maxRequestBytes == Integer.MAX_VALUE
                    ? Integer.MAX_VALUE - 8 : maxRequestBytes + 1);
            if (body.length > maxRequestBytes) {
                return null;
            }
            McpSchema.JSONRPCMessage message = parse(body);
            return message instanceof McpSchema.JSONRPCRequest r ? r.id() : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** {@code 413}, as the SDK transport answers an oversized body; the rest of the body is never read. */
    private void refuseTooLarge(HttpServletRequest request, HttpServletResponse response) throws IOException {
        log.warn("MCP request refused: body over {} bytes (Content-Length {})", maxRequestBytes,
                request.getContentLengthLong());
        response.sendError(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
    }

    /** The message, or {@code null} when the body is not one: the transport then reports what is wrong with it. */
    private McpSchema.JSONRPCMessage parse(byte[] body) {
        try {
            return McpSchema.deserializeJsonRpcMessage(json, new String(body, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** The request, when it is a {@code tools/call} that asked for progress; otherwise {@code null}. */
    private static McpSchema.JSONRPCRequest progressCall(McpSchema.JSONRPCMessage message) {
        if (message instanceof McpSchema.JSONRPCRequest call
                && McpSchema.METHOD_TOOLS_CALL.equals(call.method())
                && call.params() instanceof Map<?, ?> params
                && params.get("_meta") instanceof Map<?, ?> meta
                && meta.get("progressToken") != null) {
            return call;
        }
        return null;
    }

    /**
     * A refusal on the headers, as a JSON-RPC error with the refusal's code: MCP's own for a request that is
     * not valid as sent ({@code -32020}, {@code -32022}, {@code -32602}), {@code -32001} for one the gateway
     * denies. MCP's fields for the code come first in {@code data}, the gateway's after. Its id is {@code null} when
     * the body was not read.
     */
    private void refuse(HttpServletResponse response, Object id, McpHeaderGate.Refusal refusal) throws IOException {
        String traceId = response.getHeader(McpTraceIdFilter.HEADER);
        Map<String, Object> data = new java.util.LinkedHashMap<>(refusal.data());
        data.put("dvara_code", refusal.code());
        data.put("http_status", refusal.status());
        data.put("trace_id", traceId != null ? traceId : "");
        // Built as a map: the SDK's response type refuses a null id, which JSON-RPC requires when the id is unknown.
        Map<String, Object> error = new java.util.LinkedHashMap<>();
        error.put("code", refusal.rpcCode());
        error.put("message", refusal.message());
        error.put("data", data);
        Map<String, Object> answer = new java.util.LinkedHashMap<>();
        answer.put("jsonrpc", McpSchema.JSONRPC_VERSION);
        answer.put("id", id);
        answer.put("error", error);
        response.setStatus(refusal.status());
        if (headerGate != null) {
            // A scope refusal carries the insufficient_scope challenge, so an OAuth client can step up its token.
            headerGate.challenge(refusal).ifPresent(value -> response.setHeader("WWW-Authenticate", value));
        }
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(json.writeValueAsString(answer));
    }

    private void stream(HttpServletRequest request, HttpServletResponse response, McpSchema.JSONRPCRequest call,
                        boolean stateless) throws IOException {
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("text/event-stream");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Cache-Control", "no-cache");
        PrintWriter writer = response.getWriter();
        Object lock = new Object();

        Consumer<McpSchema.JSONRPCNotification> notify = notification -> {
            synchronized (lock) {
                try {
                    event(writer, json.writeValueAsString(notification));
                } catch (IOException | RuntimeException e) {
                    log.debug("Could not send an MCP notification: {}", e.toString());
                }
            }
        };
        McpTransportContext context = NativeMcpServerConfiguration.transportContext(request, notify);
        McpSchema.JSONRPCResponse answer = handler.handleRequest(context, call)
                .contextWrite(ctx -> ctx.put(McpTransportContext.KEY, context))
                .block();
        if (stateless) {
            // The last event is the answer, shaped as the revision requires; the status is already sent.
            answer = McpStatelessCore.shape(call.method(), answer, json, handler.serverVersion(),
                    ttlMs(context, call));
        }
        synchronized (lock) {
            event(writer, json.writeValueAsString(answer));
        }
    }

    private static void event(PrintWriter writer, String data) {
        writer.write("event: message\n");
        writer.write("data: " + data + "\n\n");
        writer.flush();
    }

    /** The request with its body readable again, for the transport after this servlet has read it. */
    private static final class ReadAgain extends HttpServletRequestWrapper {

        private final byte[] body;

        ReadAgain(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public boolean isFinished() {
                    return in.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException("A read body is read synchronously");
                }

                @Override
                public int read() {
                    return in.read();
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    return in.read(b, off, len);
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            String encoding = getCharacterEncoding();
            return new BufferedReader(new InputStreamReader(new ByteArrayInputStream(body),
                    encoding != null ? java.nio.charset.Charset.forName(encoding) : StandardCharsets.UTF_8));
        }
    }
}

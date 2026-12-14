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
package com.dvarahq.a2a.core.streaming;

import com.dvarahq.a2a.core.upstream.A2aAuthSchemeInjector;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.gateway.core.net.EgressGuardedHttp;
import com.dvarahq.gateway.core.net.RegisteredUpstreamEgress;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Opens the peer agent's {@code message/stream} SSE response for a governed A2A hop. Uses
 * {@link EgressGuardedHttp#open} (the A2A plane's {@code RestClient} can't stream) to POST the JSON-RPC
 * envelope with {@code Accept: text/event-stream}, injecting the peer's auth via
 * {@link A2aAuthSchemeInjector}, and returns a <b>lazy</b> iterator that yields each SSE {@code data:}
 * event as it arrives. Fail-soft: a non-2xx or unreachable peer yields a single error event, never a
 * crash.
 *
 * <p>The client checks the address it connects to: a peer's name that resolves to loopback, link-local or
 * cloud metadata, the any-address or multicast for the stream itself is refused before any connection, and the
 * stream is the same unreachable-peer error.</p>
 */
public class A2aStreamingConnector {

    private static final Logger log = LoggerFactory.getLogger(A2aStreamingConnector.class);

    private final EgressGuardedHttp httpClient;
    private final int readTimeoutSeconds;

    private final com.dvarahq.gateway.core.a2a.A2aEndpointTransport transport;

    /** A connector that reaches peers over https:// only. */
    public A2aStreamingConnector(A2aStreamingProperties properties) {
        this(properties, com.dvarahq.gateway.core.a2a.A2aEndpointTransport.httpsOnly());
    }

    public A2aStreamingConnector(A2aStreamingProperties properties,
                                 com.dvarahq.gateway.core.a2a.A2aEndpointTransport transport) {
        this(properties, transport, null);
    }

    /** The plane's response limits by workspace. */
    private final com.dvarahq.gateway.core.net.ResponseLimitResolver limits;

    /** @param limits the plane's response limits by workspace; null uses the defaults */
    public A2aStreamingConnector(A2aStreamingProperties properties,
                                 com.dvarahq.gateway.core.a2a.A2aEndpointTransport transport,
                                 com.dvarahq.gateway.core.net.ResponseLimitResolver limits) {
        this(properties, transport, limits, RegisteredUpstreamEgress.STANDARD);
    }

    /**
     * @param limits the plane's response limits by workspace; null uses the defaults
     * @param egress the address check for connections made without {@link #setPeerTls}
     */
    public A2aStreamingConnector(A2aStreamingProperties properties,
                                 com.dvarahq.gateway.core.a2a.A2aEndpointTransport transport,
                                 com.dvarahq.gateway.core.net.ResponseLimitResolver limits,
                                 RegisteredUpstreamEgress egress) {
        this.limits = limits != null ? limits : com.dvarahq.gateway.core.net.ResponseLimitResolver.fleetOnly(
                com.dvarahq.gateway.core.net.ResponseLimits.DEFAULTS);
        this.transport = transport;
        this.connectTimeout = Duration.ofSeconds(properties.getConnectTimeoutSeconds());
        this.readTimeoutSeconds = properties.getReadTimeoutSeconds();
        this.readTimeout = Duration.ofSeconds(readTimeoutSeconds);
        this.httpClient = egress.http()
                .connectTimeout(connectTimeout)
                .readTimeout(readTimeout)
                .build();
    }

    private final Duration connectTimeout;
    /** Waiting for the answer's headers, and between bytes of the stream: the same idle limit as before. */
    private final Duration readTimeout;

    /** The TLS for each peer (minimum version, the agent's own trust store); null keeps the JVM defaults. */
    private com.dvarahq.a2a.core.tls.A2aPeerTls peerTls;

    public void setPeerTls(com.dvarahq.a2a.core.tls.A2aPeerTls peerTls) {
        this.peerTls = peerTls;
    }

    /** The span of each stream hop and the trace context sent with it; none until set. */
    private com.dvarahq.a2a.core.A2aHopTracing tracing = com.dvarahq.a2a.core.A2aHopTracing.NONE;

    public void setTracing(com.dvarahq.a2a.core.A2aHopTracing tracing) {
        this.tracing = com.dvarahq.a2a.core.A2aHopTracing.orNone(tracing);
    }

    public Iterator<A2aStreamEvent> openStream(A2aRequest request) {
        A2aAgent agent = request.getResolvedAgent();
        // The checked URL of the card's interface, else the registered endpoint.
        String url = com.dvarahq.gateway.core.a2a.A2aPeerProtocol.hopUrl(agent);
        String transportRefusal = transport.reject(url);   // A2A requires HTTPS
        if (transportRefusal != null) {
            log.warn("A2A stream refused for its plaintext endpoint: agent={} trace_id={}",
                    agent.getAgentId(), request.getTraceId());
            return errorEvent("a2a_endpoint_not_https", transportRefusal);
        }
        String authRefusal = A2aAuthSchemeInjector.refusal(agent);
        if (authRefusal != null) {
            log.warn("A2A stream refused for its auth configuration: agent={} trace_id={}: {}",
                    agent.getAgentId(), request.getTraceId(), authRefusal);
            return errorEvent("a2a_auth_config_invalid", authRefusal);
        }
        // The agent's client certificate goes only to its registered origin, through a client that presents
        // it. A stream that should carry one and cannot is refused, never opened without it.
        String certRefusal = com.dvarahq.a2a.core.upstream.A2aClientCertificates.refusal(request, peerTls != null, url);
        if (certRefusal != null) {
            log.warn("A2A stream refused: its client certificate cannot be presented: agent={} trace_id={}: {}",
                    agent.getAgentId(), request.getTraceId(), certRefusal);
            return errorEvent("a2a_client_cert_required", certRefusal);
        }
        // The body is written at the peer's version before anything is sent. Content that version cannot
        // carry is refused, never dropped on the way.
        // A peer whose card puts HTTP+JSON first gets the operation's REST route (POST /message:stream or
        // POST /tasks/{id}:subscribe) with the same 1.0 request a JSON-RPC peer gets as params.
        boolean rest = com.dvarahq.a2a.core.upstream.A2aRestBinding.isRest(agent);
        Map<String, Object> envelope;
        URI target;
        try {
            if (rest) {
                var call = com.dvarahq.a2a.core.upstream.A2aUpstreamConnector.restCall(request, "message/stream");
                envelope = call.body() != null ? call.body() : Map.of();
                target = call.uri(url);
            } else {
                envelope = jsonRpcEnvelope(request);
                target = URI.create(url);
            }
        } catch (com.dvarahq.a2a.core.wire.A2aWireException e) {
            log.warn("A2A stream refused: its body cannot be sent at the peer's A2A version: agent={} trace_id={}: {}",
                    agent.getAgentId(), request.getTraceId(), e.getMessage());
            return errorEvent(com.dvarahq.a2a.core.upstream.A2aUpstreamConnector.wireRefusalCode(e)
                    .toLowerCase(java.util.Locale.ROOT), "The request cannot be sent to agent '" + agent.getAgentId()
                    + "' at A2A " + com.dvarahq.a2a.core.wire.A2aWire.peerVersion(request) + ": " + e.getMessage());
        }
        // The hop's span, ended when the stream ends; its context goes to the peer as traceparent.
        com.dvarahq.a2a.core.A2aHopTracing.Hop hop = tracing.start(request, "message/stream");
        request.setPeerReached(true);   // The stream is opened at the peer: the hop row is counted
        Iterator<A2aStreamEvent> events;
        try {
            events = send(request, agent, url, rest, envelope, target, hop);
        } catch (RuntimeException | Error e) {
            hop.end(0, "A2A_UPSTREAM_UNREACHABLE");
            throw e;
        }
        return hop.recording() ? new A2aTracedStream(events, hop) : events;
    }

    private Iterator<A2aStreamEvent> send(A2aRequest request, A2aAgent agent, String url, boolean rest,
                                          Map<String, Object> envelope, URI target,
                                          com.dvarahq.a2a.core.A2aHopTracing.Hop hop) {
        try {
            HttpPost post = new HttpPost(target);
            post.setHeader("Accept", "text/event-stream");
            // The type of the binding chosen for this peer; the answer is an event stream in every binding.
            ContentType contentType = ContentType.create(
                    com.dvarahq.a2a.core.A2aMediaTypes.peerContentType(agent).toString(), StandardCharsets.UTF_8);
            byte[] body = JsonMapper.instance().writeValueAsString(envelope).getBytes(StandardCharsets.UTF_8);
            post.setEntity(new org.apache.hc.core5.http.io.entity.ByteArrayEntity(body, contentType));
            A2aAuthSchemeInjector.authHeaders(agent, request).forEach(post::setHeader);
            // Every hop names its A2A version (§3.6.1): the one chosen for this peer.
            post.setHeader(com.dvarahq.a2a.core.A2aProtocolVersions.HEADER,
                    com.dvarahq.a2a.core.A2aProtocolVersions.peerVersion(agent));

            if (request.getTraceId() != null) post.setHeader("X-Trace-Id", request.getTraceId());
            hop.inject(post::setHeader);   // W3C Trace Context
            if (request.getSessionId() != null) post.setHeader("X-Session-Id", request.getSessionId());
            if (request.getOutboundDelegation() != null) {
                // The chain with this hop appended; the peer returns it on its own A2A calls.
                post.setHeader(com.dvarahq.a2a.core.delegation.A2aDelegation.HEADER, request.getOutboundDelegation());
            }
            if (request.getAgentCall() != null && request.getAgentCallHeader() != null) {
                // The calling runtime's verified agent-call field, unchanged.
                post.setHeader(com.dvarahq.gateway.core.a2a.A2aAgentCall.HEADER, request.getAgentCallHeader());
            }
            // The caller's verified chain, unchanged: the gateway mints and appends nothing.
            String verifiedChain = com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck.outbound(request);
            if (verifiedChain != null) {
                post.setHeader(com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck.HEADER, verifiedChain);
            }
            // Only the extensions active on the hop: asked for, allowed by the workspace, declared by the peer.
            String extensions = com.dvarahq.a2a.core.extension.A2aExtensions.headerValue(request.getActiveExtensions());
            if (extensions != null) {
                post.setHeader(com.dvarahq.a2a.core.extension.A2aExtensions.HEADER, extensions);
            }

            // An AWS_SIGV4 peer: signed last, once every header is set, over the body as sent. The stream's
            // events are the answer to this one signed POST. No signer for such a peer means no request at all.
            com.dvarahq.gateway.core.aws.UpstreamSigV4Signer signer = request.getUpstreamSigner();
            if (signer == null && agent.usesUpstreamSigV4()
                    && agent.getAuthMode() != com.dvarahq.gateway.core.a2a.A2aAuthMode.DELEGATED) {
                return errorEvent(com.dvarahq.a2a.core.upstream.A2aUpstreamSigV4.FAILED_CODE
                        .toLowerCase(java.util.Locale.ROOT), "The hop to agent '" + agent.getAgentId()
                        + "' cannot be signed with SigV4");
            }
            if (signer != null) {
                post.removeHeaders("Authorization");
                post.setHeader("Content-Type", contentType.toString());
                java.util.List<java.util.Map.Entry<String, String>> sent = new java.util.ArrayList<>();
                for (org.apache.hc.core5.http.Header h : post.getHeaders()) {
                    sent.add(java.util.Map.entry(h.getName(), h.getValue()));
                }
                signer.sign("POST", target, sent, body).forEach(post::setHeader);
            }
            // With the agent's client certificate when it has one (checked in openStream).
            EgressGuardedHttp client = peerTls != null
                    ? peerTls.httpClient(agent, request.getClientCertificate(), connectTimeout, readTimeout)
                    : httpClient;
            EgressGuardedHttp.Streamed resp = client.open(post);
            int status = resp.status();
            if (signer != null) {
                signer.observe(target, status, resp.header("Date"));   // Clock skew, per host
            }
            // What the peer says it activated, kept to what was sent; recorded on the stream's summary.
            String activated = resp.header(com.dvarahq.a2a.core.extension.A2aExtensions.HEADER);
            request.setPeerActivatedExtensions(com.dvarahq.a2a.core.extension.A2aExtensions.peerActivated(
                    activated == null ? null : java.util.List.of(activated), request.getActiveExtensions()));
            if (status < 200 || status >= 300) {
                // Any status outside 2xx is a failed hop. A redirect is not followed, and was
                // read as an empty event stream; its target is logged, never sent to the caller.
                boolean redirect = status >= 300 && status < 400;
                log.warn("A2A upstream stream error: url={} status={} location={} trace_id={}",
                        url, status, resp.header("Location"), request.getTraceId());
                // A peer that refuses the version it was sent is its own outcome, as on message:send.
                // A REST peer answers an A2A error as a google.rpc.Status with an error status (§ 11.6); it is
                // read (at most REFUSAL_BODY_LIMIT bytes) so its A2A reason reaches the caller.
                Map<?, ?> refusal = (status == 400 || rest) && !redirect ? errorBody(resp) : null;
                boolean versionRefused = status == 400 && refusal != null
                        && com.dvarahq.a2a.core.A2aProtocolVersions.isVersionNotSupported(refusal);
                resp.close();
                if (versionRefused) {
                    String sent = com.dvarahq.a2a.core.A2aProtocolVersions.peerVersion(agent);
                    log.warn("A2A peer refused the A2A version it was sent: agent={} version={} trace_id={}",
                            agent.getAgentId(), sent, request.getTraceId());
                    return errorEvent(com.dvarahq.a2a.core.A2aProtocolVersions.PEER_REFUSED_CODE
                            .toLowerCase(java.util.Locale.ROOT),
                            "Upstream agent '" + agent.getAgentId() + "' does not support A2A version " + sent);
                }
                if (rest && refusal != null && refusal.get("error") instanceof Map<?, ?> peerError) {
                    return errorEvent("a2a_upstream_error", "Upstream agent returned " + status,
                            upstreamOf(peerError));
                }
                return redirect
                        ? errorEvent("a2a_upstream_redirect",
                                "Upstream agent answered " + status + ", a redirect the gateway does not follow")
                        : errorEvent("a2a_upstream_error", "Upstream agent returned " + status);
            }
            // A 2xx answer that is not an event stream. A JSON one is a JSON-RPC answer in place of a stream, such
            // as an error; anything else, such as an HTML page, cannot be read. Both end the stream with their own
            // outcome; they used to be read as an event stream with no events. No Content-Type is read as a stream.
            String answered = resp.header("Content-Type");
            if (answered != null && !com.dvarahq.a2a.core.A2aMediaTypes.isEventStream(answered)) {
                return notAStream(agent, request, answered, resp);
            }
            // The stream is counted as it is read, and cut at the plane's stream limit. A stated length over
            // it is refused before anything is read.
            long streamLimit = limits.limitsFor(request.getWorkspaceId()).maxStreamBytes();
            if (streamLimit > 0 && resp.contentLength() > streamLimit) {
                log.warn("A2A peer stream refused, stated larger than {} bytes: url={} trace_id={}",
                        streamLimit, url, request.getTraceId());
                resp.close();
                return errorEvent(com.dvarahq.a2a.core.upstream.A2aUpstreamConnector.RESPONSE_TOO_LARGE
                        .toLowerCase(java.util.Locale.ROOT), "The upstream agent's stream was larger than the "
                        + "gateway's limit of " + streamLimit + " bytes, so it was refused.");
            }
            // The body gets its own idle timeout. Closing the reader ends the connection.
            // Each event is read at the peer's version into the one form the guards read, before any of them.
            A2aSseEventReader reader = new A2aSseEventReader(new BufferedReader(
                    new InputStreamReader(new IdleTimeoutInputStream(new com.dvarahq.gateway.core.net.LimitedInputStream(
                            resp.body(), streamLimit, true), readTimeout),
                    StandardCharsets.UTF_8)));
            // A REST stream's events are bare StreamResponse objects (§ 11.7). Each is put in the JSON-RPC
            // envelope a JSON-RPC peer's event has, so everything after the connector reads one form.
            return new com.dvarahq.a2a.core.wire.A2aWireStream(rest ? new RestEvents(reader,
                    request.getTraceId() != null ? request.getTraceId() : "1") : reader,
                    com.dvarahq.a2a.core.wire.A2aWire.peerVersion(request),
                    com.dvarahq.a2a.core.wire.A2aWire.callerVersion(request), agent.getAgentId());
        } catch (Exception e) {
            if (EgressGuardedHttp.refused(e)) {
                // The name passed the URL check but resolved to a refused address for this stream.
                log.warn("A2A upstream stream refused: agent={} trace_id={}: its host resolves to a private or "
                        + "reserved network address", agent.getAgentId(), request.getTraceId());
                return errorEvent("a2a_upstream_unreachable", "Upstream agent unreachable");
            }
            log.warn("A2A upstream stream unreachable: url={} trace_id={}: {}",
                    url, request.getTraceId(), e.getMessage());
            return errorEvent("a2a_upstream_unreachable", "Upstream agent unreachable");
        }
    }

    /**
     * The peer answered 2xx with something other than an event stream. A JSON answer (either JSON type) is read
     * up to {@value #REFUSAL_BODY_LIMIT} bytes: a version refusal is its own outcome, as on a 400; a JSON-RPC error
     * ends the stream as an upstream error that keeps the peer's code and reason ({@link #upstreamOf}). Its text
     * is not returned. Any other answer, JSON or not, ends it with
     * {@code a2a_upstream_content_type}, naming the type (cut and cleaned, never as it came).
     */
    private static Iterator<A2aStreamEvent> notAStream(A2aAgent agent, A2aRequest request, String contentType,
                                                       EgressGuardedHttp.Streamed resp) {
        String type = com.dvarahq.a2a.core.A2aMediaTypes.recorded(contentType);
        Map<?, ?> parsed = null;
        if (com.dvarahq.a2a.core.A2aMediaTypes.isJson(contentType)) {
            try {
                parsed = JsonMapper.instance().readValue(resp.body().readNBytes(REFUSAL_BODY_LIMIT), Map.class);
            } catch (Exception e) {
                parsed = null;
            }
        }
        resp.close();
        log.warn("A2A upstream answered {} instead of an event stream: agent={} trace_id={}",
                type, agent.getAgentId(), request.getTraceId());
        if (parsed != null && com.dvarahq.a2a.core.A2aProtocolVersions.isVersionNotSupported(parsed)) {
            String sent = com.dvarahq.a2a.core.A2aProtocolVersions.peerVersion(agent);
            return errorEvent(com.dvarahq.a2a.core.A2aProtocolVersions.PEER_REFUSED_CODE.toLowerCase(java.util.Locale.ROOT),
                    "Upstream agent '" + agent.getAgentId() + "' does not support A2A version " + sent);
        }
        if (parsed != null && parsed.get("error") instanceof Map<?, ?> peerError) {
            // The peer's A2A error reaches the caller with its spec code (TaskNotFoundError -32001 for a
            // subscription to an unknown task), as a unary hop's does; it was -32000 for every error before.
            return errorEvent("a2a_upstream_error", "Upstream agent answered a JSON-RPC error instead of a stream",
                    upstreamOf(peerError));
        }
        return errorEvent(CONTENT_TYPE_CODE.toLowerCase(java.util.Locale.ROOT),
                "Upstream agent answered " + type + ", not an event stream");
    }

    /** The code a stream ends with when the peer answers something other than an event stream. */
    public static final String CONTENT_TYPE_CODE = com.dvarahq.a2a.core.upstream.A2aUpstreamConnector.CONTENT_TYPE_CODE;

    /** The most of a refusal's body read to tell a version refusal from any other. */
    private static final int REFUSAL_BODY_LIMIT = 16 * 1024;

    /** A peer's failed answer as JSON, read up to {@value #REFUSAL_BODY_LIMIT} bytes; null when it is not JSON. */
    private static Map<?, ?> errorBody(EgressGuardedHttp.Streamed resp) {
        try {
            byte[] body = resp.body().readNBytes(REFUSAL_BODY_LIMIT);
            return JsonMapper.instance().readValue(body, Map.class);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * What the stream's error event keeps of a REST peer's {@code google.rpc.Status}: its code and its
     * {@code ErrorInfo} reason and domain, as {@code A2aRpcErrors.peerError} reads them. Its message and metadata are the
     * peer's own text and are not relayed.
     */
    static Map<String, Object> upstreamOf(Map<?, ?> peerError) {
        Map<String, Object> upstream = new LinkedHashMap<>();
        if (peerError.get("code") instanceof Number n) {
            upstream.put("code", n.intValue());
        }
        var reason = com.dvarahq.a2a.core.A2aRpcErrors.reasonOf(peerError);
        if (reason != null) {
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("@type", com.dvarahq.a2a.core.A2aRpcErrors.ERROR_INFO_TYPE);
            info.put("reason", com.dvarahq.a2a.core.A2aProtocolVersions.echo(reason.reason()));
            if (reason.domain() != null) {
                info.put("domain", com.dvarahq.a2a.core.A2aProtocolVersions.echo(reason.domain()));
            }
            upstream.put("details", List.of(info));
        }
        return upstream;
    }

    private static Iterator<A2aStreamEvent> errorEvent(String code, String message) {
        return errorEvent(code, message, null);
    }

    /** @param upstream the peer's error, as {@link #upstreamOf} keeps it; null when the failure is not the peer's answer */
    private static Iterator<A2aStreamEvent> errorEvent(String code, String message, Map<String, Object> upstream) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        error.put("type", "a2a_error");
        if (upstream != null) {
            error.put("upstream", upstream);
        }
        Map<String, Object> err = Map.of("error", error);
        List<A2aStreamEvent> events;
        try {
            events = List.of(A2aStreamEvent.of(JsonMapper.instance().writeValueAsString(err)));
        } catch (Exception e) {
            events = Collections.<A2aStreamEvent>emptyList();
        }
        return new UpstreamFailure(events.iterator(), code.toUpperCase(java.util.Locale.ROOT));
    }

    /**
     * The stream a peer that answered with an error status, or could not be reached, produces.
     *
     * <p>It carries the failure so the guard ends the stream with that error code. A plain list
     * iterator carried nothing, so the hop row said status 200, no error, and the stream summary had no
     * error code.
     */
    public static final class UpstreamFailure implements Iterator<A2aStreamEvent>, A2aUpstreamOutcome {
        private final Iterator<A2aStreamEvent> events;
        private final String errorCode;

        UpstreamFailure(Iterator<A2aStreamEvent> events, String errorCode) {
            this.events = events;
            this.errorCode = errorCode;
        }

        public String errorCode() {
            return errorCode;
        }

        @Override
        public String failureCode() {
            return errorCode;
        }

        @Override
        public boolean hasNext() {
            return events.hasNext();
        }

        @Override
        public A2aStreamEvent next() {
            return events.next();
        }
    }

    /**
     * A REST peer's events, each in a JSON-RPC envelope ({@code {"jsonrpc":"2.0","id":…,"result":event}}), the
     * id the one a JSON-RPC hop is sent with. An event that is not a JSON object passes as it came: the wire stream and
     * the PII guard refuse it.
     */
    static final class RestEvents implements Iterator<A2aStreamEvent>, java.io.Closeable, A2aUpstreamOutcome {
        private final A2aSseEventReader reader;
        private final String id;

        RestEvents(A2aSseEventReader reader, String id) {
            this.reader = reader;
            this.id = id;
        }

        @Override
        public boolean hasNext() {
            return reader.hasNext();
        }

        @Override
        public A2aStreamEvent next() {
            A2aStreamEvent raw = reader.next();
            if (raw.data() == null || raw.data().isBlank()) {
                return raw;
            }
            try {
                Object event = JsonMapper.instance().readValue(raw.data(), Object.class);
                if (!(event instanceof Map<?, ?>)) {
                    return raw;
                }
                Map<String, Object> envelope = new LinkedHashMap<>();
                envelope.put("jsonrpc", "2.0");
                envelope.put("id", id);
                envelope.put("result", event);
                return new A2aStreamEvent(JsonMapper.instance().writeValueAsString(envelope), raw.finishReason(),
                        raw.done());
            } catch (Exception notJson) {
                return raw;
            }
        }

        @Override
        public String failureCode() {
            return reader.failureCode();
        }

        @Override
        public void close() {
            reader.close();
        }
    }

    private static Map<String, Object> jsonRpcEnvelope(A2aRequest request) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("jsonrpc", "2.0");
        envelope.put("id", request.getTraceId() != null ? request.getTraceId() : "1");
        // The method's name at the peer's version (A2aMethods): SendStreamingMessage or SubscribeToTask to 1.0.
        envelope.put("method", com.dvarahq.a2a.core.A2aProtocolVersions.peerMethod(request, "message/stream"));
        // The peer gets the tenant the registry decides; the caller's own `tenant` is recorded, not forwarded.
        // And the body written at the peer's version.
        envelope.put("params", com.dvarahq.a2a.core.wire.A2aWire.peerParams(request, "message/stream"));
        return envelope;
    }
}

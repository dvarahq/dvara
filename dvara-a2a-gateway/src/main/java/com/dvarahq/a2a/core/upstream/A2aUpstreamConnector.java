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
package com.dvarahq.a2a.core.upstream;

import com.dvarahq.a2a.core.A2aErrors;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.core.util.JsonMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The terminal filter of the A2A chain (order 1000): forwards the governed hop to the peer
 * agent over HTTP, in the binding chosen from its Agent Card (JSON-RPC, or HTTP+JSON at 1.0), and returns its
 * reply. Mirrors {@code RestMcpUpstreamConnector}
 * but adds per-scheme auth injection ({@link A2aAuthSchemeInjector}). Does not call the rest
 * of the chain — it is the end of the line.
 *
 * <p><b>Fail-soft:</b> an upstream 4xx/5xx is surfaced with its status and body; an
 * unreachable peer becomes {@code 502 A2A_UPSTREAM_UNREACHABLE} — never an unhandled crash.</p>
 */
public class A2aUpstreamConnector implements A2aFilter {

    private static final Logger log = LoggerFactory.getLogger(A2aUpstreamConnector.class);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final RestClient restClient;
    private final com.dvarahq.gateway.core.a2a.A2aEndpointTransport transport;

    /** A connector that reaches peers over https:// only. */
    public A2aUpstreamConnector(RestClient restClient) {
        this(restClient, com.dvarahq.gateway.core.a2a.A2aEndpointTransport.httpsOnly());
    }

    public A2aUpstreamConnector(RestClient restClient,
                                com.dvarahq.gateway.core.a2a.A2aEndpointTransport transport) {
        this(restClient, transport, null);
    }

    /** The code a peer's answer larger than the plane's response limit is refused with. */
    public static final String RESPONSE_TOO_LARGE = "A2A_RESPONSE_TOO_LARGE";

    private final com.dvarahq.gateway.core.net.ResponseLimitResolver limits;

    /** @param limits the plane's response limits by workspace; null uses the defaults */
    public A2aUpstreamConnector(RestClient restClient,
                                com.dvarahq.gateway.core.a2a.A2aEndpointTransport transport,
                                com.dvarahq.gateway.core.net.ResponseLimitResolver limits) {
        this.limits = limits != null ? limits : com.dvarahq.gateway.core.net.ResponseLimitResolver.fleetOnly(
                com.dvarahq.gateway.core.net.ResponseLimits.DEFAULTS);
        this.restClient = restClient.mutate()
                .requestInterceptor(new com.dvarahq.gateway.core.net.ResponseLimitInterceptor(this.limits.fleet()))
                // Signs a hop to an AWS_SIGV4 peer last, over the body as written; other hops pass untouched
                .requestInterceptor(new com.dvarahq.gateway.core.aws.UpstreamSigV4Interceptor())
                .build();
        this.transport = transport;
    }

    /** The TLS for each peer; null keeps the client this connector was built with. */
    private com.dvarahq.a2a.core.tls.A2aPeerTls peerTls;
    private java.time.Duration connectTimeout;
    private java.time.Duration readTimeout;
    private final java.util.Map<String, RestClient> peerClients = new java.util.concurrent.ConcurrentHashMap<>();

    /** The runtimes this gateway fronts; none until set, so a hop to a runtime agent is refused. */
    private com.dvarahq.a2a.core.runtime.A2aRuntimes runtimes = com.dvarahq.a2a.core.runtime.A2aRuntimes.disabled();

    public void setRuntimes(com.dvarahq.a2a.core.runtime.A2aRuntimes runtimes) {
        this.runtimes = com.dvarahq.a2a.core.runtime.A2aRuntimes.orDisabled(runtimes);
    }

    /** The span of each hop and the trace context sent with it; none until set. */
    private com.dvarahq.a2a.core.A2aHopTracing tracing = com.dvarahq.a2a.core.A2aHopTracing.NONE;

    public void setTracing(com.dvarahq.a2a.core.A2aHopTracing tracing) {
        this.tracing = com.dvarahq.a2a.core.A2aHopTracing.orNone(tracing);
    }

    /** Connections to a peer use its TLS, with these timeouts. */
    public void setPeerTls(com.dvarahq.a2a.core.tls.A2aPeerTls peerTls, java.time.Duration connectTimeout,
                           java.time.Duration readTimeout) {
        this.peerTls = peerTls;
        this.connectTimeout = connectTimeout;
        this.readTimeout = readTimeout;
        peerClients.clear();
    }

    private RestClient restClientFor(A2aAgent agent, com.dvarahq.gateway.core.net.ClientCertificate certificate) {
        var tls = peerTls;
        if (tls == null) {
            return restClient;
        }
        // A client that presents the agent's certificate is kept per agent and certificate; a rotated one
        // replaces it.
        return com.dvarahq.a2a.core.tls.A2aPeerTls.cached(peerClients, tls.clientKey(agent, certificate),
                certificate == null ? null : com.dvarahq.a2a.core.tls.A2aPeerTls.scope(agent),
                () -> restClient.mutate()
                        .requestFactory(tls.requestFactory(agent, certificate, connectTimeout, readTimeout)).build(),
                null);
    }

    /** Routes hops to the agent runtime that holds their task; null sends each hop once, as resolved. */
    private com.dvarahq.a2a.core.routing.A2aRuntimeRouter router;

    public void setRouter(com.dvarahq.a2a.core.routing.A2aRuntimeRouter router) {
        this.router = router;
    }

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        A2aResponse answer = dispatch(request);
        if (router != null) {
            // A runtime that does not hold the task: sent once more only to the runtime the control plane names.
            var next = router.reroute(request, answer);
            if (next.isPresent()) {
                request.setResolvedAgent(next.get());
                answer = dispatch(request);
            }
            router.remember(request, answer);
        }
        return answer;
    }

    private A2aResponse dispatch(A2aRequest request) {
        A2aAgent agent = request.getResolvedAgent();
        if (agent == null) {
            // The registry filter did not run / resolve — fail closed.
            return A2aErrors.error(500, "A2A_AGENT_UNRESOLVED",
                    "Target agent was not resolved before dispatch");
        }
        // A message/send with no message was forwarded to the peer as a hop and answered 200. It is the
        // caller's mistake, refused here, after the governance chain, and before it counts as a hop.
        if ("message/send".equals(request.getOperation())
                && (request.getParams() == null || !(request.getParams().get("message") instanceof java.util.Map<?, ?>))) {
            // The request is a JSON-RPC request; its params are what is wrong, so -32602 (the A2A 0.3 TCK).
            return A2aErrors.error(400, "A2A_INVALID_PARAMS",
                    "message/send needs params.message (a message with role and parts)");
        }
        // A2A requires HTTPS. A hop carries the stored credential or the caller's delegated token, so an
        // http:// peer is never contacted, and the refusal never counts as a hop.
        // On the URL the hop is sent to: the registered endpoint, or the checked URL of the card's interface.
        String transportRefusal = transport.reject(com.dvarahq.gateway.core.a2a.A2aPeerProtocol.hopUrl(agent));
        if (transportRefusal != null) {
            log.warn("A2A hop refused for its plaintext endpoint: agent={} trace_id={}",
                    agent.getAgentId(), request.getTraceId());
            return A2aErrors.error(502, com.dvarahq.gateway.core.a2a.A2aEndpointTransport.REFUSED_CODE,
                    transportRefusal);
        }
        // A configuration A2A v1.0 does not allow never reaches the peer, and never counts as a hop.
        String authRefusal = A2aAuthSchemeInjector.refusal(agent);
        if (authRefusal != null) {
            log.warn("A2A hop refused for its auth configuration: agent={} trace_id={}: {}",
                    agent.getAgentId(), request.getTraceId(), authRefusal);
            return A2aErrors.error(502, A2aAuthSchemeInjector.AUTH_CONFIG_INVALID, authRefusal);
        }
        // A client certificate goes only to the peer's registered origin, and only through a client that can
        // present it. Neither is ever skipped: without it the peer would be called without the proof it asked for.
        // An AWS_SIGV4 peer is only ever sent a signed request. The services that resolve the agent put the
        // signer on the request; a hop that reaches here without one is refused, never sent unsigned.
        if (agent.usesUpstreamSigV4() && agent.getAuthMode() != com.dvarahq.gateway.core.a2a.A2aAuthMode.DELEGATED
                && request.getUpstreamSigner() == null) {
            log.warn("A2A hop refused: no SigV4 signer for agent={} trace_id={}", agent.getAgentId(),
                    request.getTraceId());
            return A2aErrors.error(502, A2aUpstreamSigV4.FAILED_CODE, "The hop to agent '" + agent.getAgentId()
                    + "' cannot be signed with SigV4");
        }
        String certRefusal = A2aClientCertificates.refusal(request, peerTls != null,
                com.dvarahq.gateway.core.a2a.A2aPeerProtocol.hopUrl(agent));
        if (certRefusal != null) {
            log.warn("A2A hop refused: its client certificate cannot be presented: agent={} trace_id={}: {}",
                    agent.getAgentId(), request.getTraceId(), certRefusal);
            return A2aErrors.error(502, A2aClientCertificates.REQUIRED_CODE, certRefusal);
        }
        // An agent runtime the gateway fronts is called through its adapter, after the same checks. One this
        // gateway may not call is refused here, before the hop counts, and nothing is sent.
        com.dvarahq.a2a.core.runtime.A2aRuntimeAdapter runtime = null;
        var runtimeRefusal = runtimes.refusal(agent);
        if (runtimeRefusal != null) {
            log.warn("A2A hop to a runtime agent refused: agent={} trace_id={}: {}", agent.getAgentId(),
                    request.getTraceId(), runtimeRefusal.message());
            return A2aErrors.error(502, runtimeRefusal.code(), runtimeRefusal.message());
        }
        if (com.dvarahq.a2a.core.runtime.A2aRuntimes.fronted(agent)) {
            runtime = runtimes.adapter(agent);
        }
        // The body is written at the peer's version before the hop counts. Content that version cannot carry
        // is refused here, never dropped on the way.
        // A peer whose card puts HTTP+JSON first gets the operation's REST call, with the same 1.0 request.
        Map<String, Object> envelope = null;
        A2aRestBinding.Call rest = null;
        try {
            if (runtime != null) {
                rest = runtime.send(request, agent);   // The runtime's own request
            } else if (A2aRestBinding.isRest(agent)) {
                rest = restCall(request, "message/send");
            } else {
                envelope = jsonRpcEnvelope(request);
            }
        } catch (com.dvarahq.a2a.core.wire.A2aWireException e) {
            log.warn("A2A hop refused: its body cannot be sent at the peer's A2A version: agent={} trace_id={}: {}",
                    agent.getAgentId(), request.getTraceId(), e.getMessage());
            return A2aErrors.error(400, wireRefusalCode(e), "The request cannot be sent to agent '"
                    + agent.getAgentId() + "' " + (runtime != null ? "on " + runtime.type()
                            : "at A2A " + com.dvarahq.a2a.core.wire.A2aWire.peerVersion(request))
                    + ": " + e.getMessage());
        }
        // The hop reaches its peer here; the cap filter counts it only once this is marked.
        com.dvarahq.gateway.core.tier.GovernedCallAdmission.reached();
        request.setPeerReached(true);   // And the hop row records it

        // The hop's span, a child of the request's; its context goes to the peer as traceparent.
        com.dvarahq.a2a.core.A2aHopTracing.Hop hop = tracing.start(request, "message/send");
        A2aResponse answer = null;
        try {
            answer = send(request, agent, envelope, rest, runtime, hop);
            return answer;
        } finally {
            hop.end(answer != null ? answer.getHttpStatus() : 0,
                    answer == null ? "A2A_UPSTREAM_ERROR" : answer.getErrorCode());
        }
    }

    private A2aResponse send(A2aRequest request, A2aAgent agent, Map<String, Object> envelope,
                             A2aRestBinding.Call rest, com.dvarahq.a2a.core.runtime.A2aRuntimeAdapter runtime,
                             com.dvarahq.a2a.core.A2aHopTracing.Hop hop) {
        String targetUrl = com.dvarahq.gateway.core.a2a.A2aPeerProtocol.hopUrl(agent);
        long startTime = System.currentTimeMillis();

        try {
            RestClient.RequestBodySpec spec = rest == null
                    ? restClientFor(agent, request.getClientCertificate()).post().uri(targetUrl)
                    : restClientFor(agent, request.getClientCertificate()).method(org.springframework.http.HttpMethod.valueOf(rest.httpMethod()))
                            .uri(rest.uri(targetUrl));
            Object payload = rest == null ? envelope : rest.body();
            if (payload != null) {
                // The type of the binding chosen for this peer. A GET or DELETE sends no body, so no type.
                // A runtime takes plain JSON.
                spec.contentType(runtime != null ? MediaType.APPLICATION_JSON
                        : com.dvarahq.a2a.core.A2aMediaTypes.peerContentType(agent));
            }
            spec.header(HttpHeaders.ACCEPT, com.dvarahq.a2a.core.A2aMediaTypes.JSON_ACCEPT)
                    .attribute(com.dvarahq.gateway.core.net.ResponseLimits.ATTRIBUTE,
                            limits.limitsFor(request.getWorkspaceId()));

            A2aAuthSchemeInjector.authHeaders(agent, request).forEach(spec::header);
            if (request.getUpstreamSigner() != null) {
                spec.attribute(com.dvarahq.gateway.core.aws.UpstreamSigV4Signer.ATTRIBUTE,
                        request.getUpstreamSigner());   // Signed last, by UpstreamSigV4Interceptor
            }
            // Every hop names its A2A version, as §3.6.1 requires of a client: the one chosen for this peer.
            // A runtime does not speak A2A, so it gets no A2A header of any kind (version, delegation chain,
            // extensions); only the credential and the trace and session ids.
            if (runtime == null) {
                spec.header(com.dvarahq.a2a.core.A2aProtocolVersions.HEADER,
                        com.dvarahq.a2a.core.A2aProtocolVersions.peerVersion(agent));
            }

            if (request.getTraceId() != null) {
                spec.header("X-Trace-Id", request.getTraceId());
            }
            hop.inject((name, value) -> spec.header(name, value));   // W3C Trace Context
            if (request.getSessionId() != null) {
                spec.header("X-Session-Id", request.getSessionId());
            }
            if (runtime == null && request.getOutboundDelegation() != null) {
                // The chain with this hop appended; the peer returns it on its own A2A calls.
                spec.header(com.dvarahq.a2a.core.delegation.A2aDelegation.HEADER, request.getOutboundDelegation());
            }
            // The caller's verified chain, unchanged: the gateway mints and appends nothing.
            String verifiedChain = com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck.outbound(request);
            if (runtime == null && verifiedChain != null) {
                spec.header(com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck.HEADER, verifiedChain);
            }
            // The calling runtime's verified agent-call field, unchanged, so the called agent's runtime starts the
            // run for the person it names and records the calling agent. Never a field the gateway did not verify.
            if (runtime == null && request.getAgentCall() != null && request.getAgentCallHeader() != null) {
                spec.header(com.dvarahq.gateway.core.a2a.A2aAgentCall.HEADER, request.getAgentCallHeader());
            }
            // Only the extensions active on the hop: asked for, allowed by the workspace, declared by the peer.
            String extensions = com.dvarahq.a2a.core.extension.A2aExtensions.headerValue(request.getActiveExtensions());
            if (runtime == null && extensions != null) {
                spec.header(com.dvarahq.a2a.core.extension.A2aExtensions.HEADER, extensions);
            }

            ResponseEntity<String> entity = (payload != null ? spec.body(payload) : spec)
                    .retrieve()
                    .toEntity(String.class);

            long latencyMs = System.currentTimeMillis() - startTime;
            // What the peer says it activated, kept to what was sent.
            request.setPeerActivatedExtensions(com.dvarahq.a2a.core.extension.A2aExtensions.peerActivated(
                    entity.getHeaders().get(com.dvarahq.a2a.core.extension.A2aExtensions.HEADER),
                    request.getActiveExtensions()));
            if (!entity.getStatusCode().is2xxSuccessful()) {
                // Retrieve() raises only on 4xx and 5xx, so a redirect used to reach this point and
                // become an empty success. It is not followed, so the peer never answered the hop.
                return notAnAnswer(entity, targetUrl, request, latencyMs);
            }
            MediaType answered = entity.getHeaders().getContentType();
            if (answered != null && !com.dvarahq.a2a.core.A2aMediaTypes.isJson(answered.toString())) {
                return notJson(answered.toString(), agent, request, latencyMs);
            }
            String responseBody = entity.getBody();
            int responseBytes = responseBody != null ? responseBody.getBytes(StandardCharsets.UTF_8).length : 0;
            // A REST answer is the operation's 1.0 response itself, with no envelope; an empty one (a delete)
            // is no result. An error comes with an error status (§ 11.6), so a 2xx body is only ever read as the answer.
            boolean restEmpty = rest != null && (responseBody == null || responseBody.isBlank());
            Map<String, Object> parsed = restEmpty ? Map.of() : JsonMapper.instance().readValue(
                    responseBody != null ? responseBody : "{}", MAP_TYPE);

            // Q3-03-2 — the peer answers a JSON-RPC envelope; the hop's result is what is inside it. The whole
            // envelope used to become the result, so a caller got result.jsonrpc, result.id and result.result, an
            // A2A client could not read it, and a peer's JSON-RPC error arrived as a successful result.
            if (rest == null && parsed.get("error") instanceof Map<?, ?> peerError && !parsed.containsKey("result")) {
                if (com.dvarahq.a2a.core.A2aProtocolVersions.isVersionNotSupported(parsed)) {
                    return peerRefusedVersion(agent, request, latencyMs, responseBytes);
                }
                Object message = peerError.get("message");
                String problem = com.dvarahq.a2a.core.A2aRpcErrors.peerProblem(peerError);
                if (problem != null) {
                    message = problem + ": " + (message != null ? message : "no message");
                }
                log.warn("A2A peer answered a JSON-RPC error: url={} code={} problem={} trace_id={}",
                        targetUrl, peerError.get("code"), problem, request.getTraceId());
                return A2aResponse.builder()
                        .httpStatus(502)
                        .body(Map.of("error", Map.of(
                                "message", "Upstream agent answered an error: " + (message != null ? message : "no message"),
                                "type", "a2a_error",
                                "code", "a2a_upstream_error")))
                        .latencyMs(latencyMs)
                        .errorCode("A2A_UPSTREAM_ERROR")
                        .errorMessage("Upstream agent answered a JSON-RPC error: " + message)
                        .upstreamError(peerErrorOf(peerError))   // Its A2A code and reason reach the caller
                        .responseBytes(responseBytes)
                        .build();
            }
            // The peer's answer is read at its version into the one form governance reads, and checked that
            // the caller's version can carry it. One the gateway cannot read is the peer's failure, never forwarded.
            Map<String, Object> result;
            try {
                // A runtime's answer is read by its adapter into the internal form, then checked the same way.
                result = com.dvarahq.a2a.core.wire.A2aWire.peerAnswer(request, "message/send",
                        runtime != null ? runtime.answer(request, agent, restEmpty ? Map.of() : parsed)
                                : rest != null ? (restEmpty ? null : parsed) : resultOf(parsed));
            } catch (com.dvarahq.a2a.core.runtime.A2aRuntimeAdapter.RunFailed e) {
                log.warn("A2A runtime run failed: agent={} trace_id={}: {}", agent.getAgentId(),
                        request.getTraceId(), e.getMessage());
                return A2aResponse.builder()
                        .httpStatus(502)
                        .body(Map.of("error", Map.of(
                                "message", "Upstream agent answered an error: " + e.getMessage(),
                                "type", "a2a_error",
                                "code", "a2a_upstream_error")))
                        .latencyMs(latencyMs)
                        .errorCode("A2A_UPSTREAM_ERROR")
                        .errorMessage("Upstream agent answered an error: " + e.getMessage())
                        .responseBytes(responseBytes)
                        .build();
            } catch (com.dvarahq.a2a.core.wire.A2aWireException e) {
                boolean invalid = e.kind() == com.dvarahq.a2a.core.wire.A2aWireException.Kind.INVALID;
                log.warn("A2A peer answer refused: agent={} trace_id={}: {}", agent.getAgentId(),
                        request.getTraceId(), e.getMessage());
                A2aResponse refused = A2aErrors.error(502, invalid ? com.dvarahq.a2a.core.wire.A2aWireStream.INVALID_CODE
                                : com.dvarahq.a2a.core.wire.A2aWireStream.UNTRANSLATABLE_CODE,
                        (invalid ? "Upstream agent answered in a shape the gateway cannot read: "
                                : "Upstream agent's answer cannot be carried at the caller's A2A version: ")
                                + e.getMessage());
                refused.setLatencyMs(latencyMs);
                refused.setResponseBytes(responseBytes);
                return refused;
            }

            return A2aResponse.builder()
                    .httpStatus(200)
                    .body(result)
                    .latencyMs(latencyMs)
                    .responseBytes(responseBytes)
                    .build();

        } catch (HttpClientErrorException | HttpServerErrorException e) {
            long latencyMs = System.currentTimeMillis() - startTime;
            log.warn("A2A upstream error: url={} status={} trace_id={}",
                    targetUrl, e.getStatusCode().value(), request.getTraceId());
            Map<String, Object> errorBody;
            try {
                errorBody = JsonMapper.instance().readValue(e.getResponseBodyAsString(), MAP_TYPE);
            } catch (Exception parseEx) {
                errorBody = Map.of("error", Map.of(
                        "message", e.getResponseBodyAsString(),
                        "type", "a2a_error",
                        "code", "a2a_upstream_error"));
            }
            if (runtime == null && com.dvarahq.a2a.core.A2aProtocolVersions.isVersionNotSupported(errorBody)) {
                return peerRefusedVersion(agent, request, latencyMs,
                        e.getResponseBodyAsString().getBytes(StandardCharsets.UTF_8).length);
            }
            // Stack finding: a peer that refuses with a problem document (an agent runtime's 503 RUNTIME_DRAINING) keeps its
            // code and message in the caller's error and the hop's record, as a JSON-RPC peer's error does.
            Map<String, Object> upstream = runtime == null && errorBody.get("error") instanceof Map<?, ?> peerError
                    ? peerErrorOf(peerError)   // A runtime's error is not an A2A error
                    : problemOf(errorBody);
            String problem = com.dvarahq.a2a.core.A2aRpcErrors.peerProblem(upstream);
            String peerMessage = com.dvarahq.a2a.core.A2aRpcErrors.peerMessage(upstream);
            return A2aResponse.builder()
                    .httpStatus(e.getStatusCode().value())
                    .body(errorBody)
                    .latencyMs(latencyMs)
                    .errorCode("A2A_UPSTREAM_ERROR")
                    .errorMessage("Upstream agent returned " + e.getStatusCode().value()
                            + (problem != null ? " " + problem + (peerMessage != null ? ": " + peerMessage : "") : ""))
                    // A JSON-RPC error, or a google.rpc.Status, sent with the failing status: the error a REST
                    // peer answers. Its A2A reason reaches the caller in the caller's own form.
                    .upstreamError(upstream)
                    .responseBytes(e.getResponseBodyAsString().getBytes(StandardCharsets.UTF_8).length)
                    .build();

        } catch (ResourceAccessException e) {
            long latencyMs = System.currentTimeMillis() - startTime;
            if (com.dvarahq.gateway.core.net.EgressGuardedHttp.refused(e)) {
                // The name passed the URL check but resolved to a refused address for this hop. Nothing was
                // sent. The caller gets the same unreachable answer as any other peer it cannot reach.
                log.warn("A2A upstream refused: agent={} trace_id={}: its host resolves to a private or reserved "
                        + "network address", agent.getAgentId(), request.getTraceId());
            } else {
                log.warn("A2A upstream unreachable: url={} trace_id={}: {}",
                        targetUrl, request.getTraceId(), e.getMessage());
            }
            return A2aResponse.builder()
                    .httpStatus(502)
                    .body(Map.of("error", Map.of(
                            "message", "Upstream agent unreachable",
                            "type", "a2a_error",
                            "code", "a2a_upstream_unreachable")))
                    .latencyMs(latencyMs)
                    .errorCode("A2A_UPSTREAM_UNREACHABLE")
                    // The caller never sees the peer's address, which can be an internal one.
                    .errorMessage("Upstream agent unreachable")
                    .build();

        } catch (Exception e) {
            // Fail-soft catch-all — e.g. a non-JSON peer reply (checked JsonProcessingException).
            long latencyMs = System.currentTimeMillis() - startTime;
            com.dvarahq.gateway.core.net.ResponseTooLargeException tooLarge =
                    com.dvarahq.gateway.core.net.ResponseTooLargeException.find(e);
            if (tooLarge != null) {
                return tooLarge(request, targetUrl, tooLarge, latencyMs);
            }
            log.warn("A2A upstream call failed: url={} trace_id={}: {}",
                    targetUrl, request.getTraceId(), e.getMessage());
            return A2aResponse.builder()
                    .httpStatus(502)
                    .body(Map.of("error", Map.of(
                            "message", "Invalid or failed upstream response",
                            "type", "a2a_error",
                            "code", "a2a_upstream_error")))
                    .latencyMs(latencyMs)
                    .errorCode("A2A_UPSTREAM_ERROR")
                    // A fixed sentence; the library's text ("Error while extracting response for type ...")
                    // is logged above, never returned.
                    .errorMessage("The upstream agent's answer could not be read")
                    .build();
        }
    }

    /**
     * The peer answered {@code VersionNotSupportedError} ({@code -32009}, or the REST binding's problem type)
     * for the version the gateway sent. It is its own outcome, not a generic upstream error, so an operator can find
     * the peers that moved to another version. 502, as for any failed hop; the caller is told which peer refused which
     * version. The peer's own text is logged, never returned.
     */
    /**
     * A problem document (RFC 9457) with a text {@code code}, as an agent runtime answers a refused run: its code and detail,
     * in the form {@link com.dvarahq.a2a.core.A2aRpcErrors#peerError} reads. Null for any other body.
     */
    static Map<String, Object> problemOf(Map<String, Object> body) {
        if (body == null || !(body.get("code") instanceof String code)
                || com.dvarahq.a2a.core.A2aRpcErrors.peerProblem(Map.of("code", code)) == null) {
            return null;
        }
        Map<String, Object> error = new java.util.LinkedHashMap<>();
        Object detail = body.get("detail") != null ? body.get("detail") : body.get("title");
        if (detail != null) {
            error.put("message", String.valueOf(detail));
        }
        error.put("data", Map.of("code", code));
        return error;
    }

    /** The peer's error object as the plane keeps it (a copy, so the parsed body is not shared). */
    private static Map<String, Object> peerErrorOf(Map<?, ?> peerError) {
        Map<String, Object> copy = new java.util.LinkedHashMap<>();
        peerError.forEach((k, v) -> copy.put(String.valueOf(k), v));
        return copy;
    }

    private static A2aResponse peerRefusedVersion(A2aAgent agent, A2aRequest request, long latencyMs,
                                                  int responseBytes) {
        String sent = com.dvarahq.a2a.core.A2aProtocolVersions.peerVersion(agent);
        log.warn("A2A peer refused the A2A version it was sent: agent={} version={} trace_id={}",
                agent.getAgentId(), sent, request.getTraceId());
        String message = "Upstream agent '" + agent.getAgentId() + "' does not support A2A version " + sent;
        A2aResponse response = A2aErrors.error(502, com.dvarahq.a2a.core.A2aProtocolVersions.PEER_REFUSED_CODE,
                message);
        response.setLatencyMs(latencyMs);
        response.setResponseBytes(responseBytes);
        return response;
    }

    /**
     * The peer's answer was larger than the plane's limit, and was refused as it was read, before it was
     * parsed. 502, like any failed hop, and not retried: the same hop would get the same answer. The decision is the
     * gateway's, so the hop's audit event and row record it as a DENY.
     */
    private static A2aResponse tooLarge(A2aRequest request, String targetUrl,
                                        com.dvarahq.gateway.core.net.ResponseTooLargeException refused,
                                        long latencyMs) {
        log.warn("A2A peer answer refused, larger than {} bytes: url={} trace_id={}",
                refused.limitBytes(), targetUrl, request.getTraceId());
        request.setPolicyDecision("DENY");
        A2aResponse response = A2aErrors.error(502, RESPONSE_TOO_LARGE, "The upstream agent's answer was larger "
                + "than the gateway's limit of " + refused.limitBytes() + " bytes, so it was refused.");
        response.setLatencyMs(latencyMs);
        return response;
    }

    /** The code a hop ends with when the peer answers a type the gateway cannot read. */
    public static final String CONTENT_TYPE_CODE = "A2A_UPSTREAM_CONTENT_TYPE";

    /**
     * The peer answered 2xx with a type that is neither {@code application/json} nor
     * {@code application/a2a+json}, such as an HTML error page. It used to be parsed as JSON and fail as a generic
     * upstream error; it is now its own outcome, and the hop records the type (cut and cleaned, never as it came). An
     * answer with no {@code Content-Type} is still read as JSON. 502, as for any failed hop.
     */
    private static A2aResponse notJson(String contentType, A2aAgent agent, A2aRequest request, long latencyMs) {
        String type = com.dvarahq.a2a.core.A2aMediaTypes.recorded(contentType);
        log.warn("A2A upstream answered a type that is not JSON: agent={} content_type={} trace_id={}",
                agent.getAgentId(), type, request.getTraceId());
        A2aResponse response = A2aErrors.error(502, CONTENT_TYPE_CODE,
                "Upstream agent answered " + type + ", not application/json or application/a2a+json");
        response.setLatencyMs(latencyMs);
        return response;
    }

    /**
     * A peer status outside 2xx that {@code retrieve()} did not raise: in practice a redirect. The caller gets
     * 502, as Agent Card discovery answers for the same peer. The redirect target is logged, never returned,
     * because it can name an internal address.
     */
    private static A2aResponse notAnAnswer(ResponseEntity<String> entity, String targetUrl,
                                           A2aRequest request, long latencyMs) {
        int status = entity.getStatusCode().value();
        boolean redirect = entity.getStatusCode().is3xxRedirection();
        String code = redirect ? "A2A_UPSTREAM_REDIRECT" : "A2A_UPSTREAM_ERROR";
        log.warn("A2A upstream answered {} instead of an A2A response: url={} location={} trace_id={}",
                status, targetUrl, entity.getHeaders().getFirst(HttpHeaders.LOCATION), request.getTraceId());
        String message = redirect
                ? "Upstream agent answered " + status + ", a redirect the gateway does not follow"
                : "Upstream agent answered " + status + " instead of an A2A response";
        return A2aResponse.builder()
                .httpStatus(502)
                .body(Map.of("error", Map.of(
                        "message", message,
                        "type", "a2a_error",
                        "code", code.toLowerCase(java.util.Locale.ROOT))))
                .latencyMs(latencyMs)
                .errorCode(code)
                .errorMessage(message)
                .build();
    }

    /**
     * The peer's {@code result} when it answered a JSON-RPC envelope; the body as it came when it did not, for a
     * peer that answers the Message or Task bare.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> unwrap(Map<String, Object> parsed) {
        if ("2.0".equals(parsed.get("jsonrpc")) && parsed.get("result") instanceof Map<?, ?> result) {
            return (Map<String, Object>) result;
        }
        return parsed;
    }

    /**
     * The JSON-RPC {@code result} of a peer's envelope, which may be an object, an array (a v0.3 push-config
     * list) or null (a v0.3 delete); a body that is not an envelope is read as the result itself.
     */
    static Object resultOf(Map<String, Object> parsed) {
        return "2.0".equals(parsed.get("jsonrpc")) && parsed.containsKey("result") ? parsed.get("result") : parsed;
    }

    /** The plane's code for a body the gateway would not write at the peer's version. */
    public static String wireRefusalCode(com.dvarahq.a2a.core.wire.A2aWireException e) {
        return e.kind() == com.dvarahq.a2a.core.wire.A2aWireException.Kind.INVALID
                ? "A2A_INVALID_PARAMS" : "A2A_UNTRANSLATABLE";
    }

    /**
     * The REST call forwarded to an HTTP+JSON peer: the operation's route, and the same 1.0 request a JSON-RPC
     * peer gets as {@code params}, with the tenant the registry decides.
     */
    public static A2aRestBinding.Call restCall(A2aRequest request, String fallbackOperation) {
        com.dvarahq.a2a.core.A2aMethods.Method method = com.dvarahq.a2a.core.wire.A2aWire.method(request,
                fallbackOperation);
        if (method == null) {
            throw com.dvarahq.a2a.core.wire.A2aWireException.untranslatable("method",
                    "the operation has no HTTP+JSON route");
        }
        return A2aRestBinding.call(method, com.dvarahq.a2a.core.wire.A2aWire.peerParams(request, fallbackOperation));
    }

    /** Build the JSON-RPC 2.0 envelope forwarded to the peer. */
    private static Map<String, Object> jsonRpcEnvelope(A2aRequest request) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("jsonrpc", "2.0");
        envelope.put("id", request.getTraceId() != null ? request.getTraceId() : "1");
        // The method's name at the peer's version (A2aMethods): SendMessage to a 1.0 peer, message/send to 0.3.
        envelope.put("method", com.dvarahq.a2a.core.A2aProtocolVersions.peerMethod(request, "message/send"));
        // The peer gets the tenant the registry decides; the caller's own `tenant` is recorded, not forwarded.
        // And the body written at the peer's version.
        envelope.put("params", com.dvarahq.a2a.core.wire.A2aWire.peerParams(request, "message/send"));
        return envelope;
    }

    @Override
    public int order() {
        return 1000;
    }
}

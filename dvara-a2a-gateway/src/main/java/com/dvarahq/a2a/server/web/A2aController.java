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
package com.dvarahq.a2a.server.web;

import com.dvarahq.gateway.core.trace.RequestIds;
import com.dvarahq.gateway.core.a2a.A2aDiscoveryService;
import com.dvarahq.gateway.core.a2a.A2aMessagePart;
import com.dvarahq.gateway.core.a2a.A2aGatewayService;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aSkillResolution;
import com.dvarahq.a2a.core.A2aSkills;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import com.dvarahq.gateway.core.a2a.A2aStreamingService;
import com.dvarahq.gateway.core.a2a.A2aTaskService;
import com.dvarahq.core.exception.GatewayException;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import com.dvarahq.a2a.core.A2aMediaTypes;
import com.dvarahq.a2a.core.A2aMethods;
import com.dvarahq.a2a.core.A2aRpcErrors;
import com.dvarahq.a2a.core.A2aSessionIds;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The A2A plane's front door: {@code POST /a2a/{agentId}/message:send} (JSON-RPC
 * {@code message/send}). Extracts the caller principal (DVARA API key), session, and
 * optional on-behalf-of token, builds an {@link A2aRequest} (with the message decomposed
 * into typed {@link A2aMessagePart}s), and runs it through the A2A filter chain via
 * {@link A2aGatewayService}. Mirrors {@code McpGatewayController}.
 *
 * <p>The agent-registry lookup, workspace resolution, per-hop governance, and the terminal
 * upstream connector are contributed filters.</p>
 *
 * <p>Every route that reads a body accepts {@code application/json} and {@code application/a2a+json}, and
 * nothing else: any other type is 415, whose {@code Accept} header names the two. Without the list, Spring's JSON
 * reader also took YAML and any other {@code +json} type. An answer is {@code application/json}, as the JSON-RPC
 * binding requires (§9.1), unless the caller accepts only {@code application/a2a+json}. See {@link A2aMediaTypes}.</p>
 */
@RestController
@RequestMapping("/a2a")
public class A2aController {

    /** Style on-behalf-of token header (same name as the MCP plane). */
    public static final String DELEGATED_HEADER = "X-Dvara-Delegated-Authorization";

    private static final Logger log = LoggerFactory.getLogger(A2aController.class);
    private static final long STREAM_TIMEOUT_MS = 300_000L;

    private final A2aGatewayService a2aGatewayService;
    private final A2aDiscoveryService a2aDiscoveryService;
    private final A2aStreamingService a2aStreamingService;
    private final A2aTaskService a2aTaskService;
    private final ObservationRegistry observationRegistry;

    /** The versions the served Agent Card advertises; the default policy (0.3) when there is no bean. */
    private com.dvarahq.a2a.core.A2aProtocolVersions protocolVersions;

    /** The served card's {@code max-age}; the property's default when there is no bean. */
    private com.dvarahq.a2a.core.A2aDiscoveryProperties discoveryProperties;

    /** Carries the request's trace onto the thread a stream is read on; none when there is no bean. */
    private com.dvarahq.a2a.core.A2aHopTracing hopTracing = com.dvarahq.a2a.core.A2aHopTracing.NONE;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setHopTracing(com.dvarahq.a2a.core.A2aHopTracing hopTracing) {
        this.hopTracing = com.dvarahq.a2a.core.A2aHopTracing.orNone(hopTracing);
    }

    /** Takes the hop's own token out of the peer's answer, and audits it; none when there is no bean. */
    private com.dvarahq.a2a.core.delegation.A2aDelegation delegation;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDelegation(com.dvarahq.a2a.core.delegation.A2aDelegation delegation) {
        this.delegation = delegation;
    }

    /**
     * The peer's answer without the exact delegation token the gateway minted for this hop, wherever the peer
     * copied it: the result, its error and message. Audited with the count only. Nothing to do on a hop that minted
     * no token (mode off, a task read).
     */
    private void removeEchoedToken(A2aRequest request, A2aResponse response) {
        com.dvarahq.a2a.core.delegation.A2aDelegation.EchoRemover echo =
                com.dvarahq.a2a.core.delegation.A2aDelegation.echoRemover(request);
        if (!echo.active() || response == null) {
            return;
        }
        response.setBody(echo.body(response.getBody()));
        response.setUpstreamError(echo.body(response.getUpstreamError()));
        response.setErrorMessage(echo.text(response.getErrorMessage()));
        if (delegation != null) {
            delegation.recordEchoRemoved(request, echo.removed());
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDiscoveryProperties(com.dvarahq.a2a.core.A2aDiscoveryProperties discoveryProperties) {
        this.discoveryProperties = discoveryProperties;
    }

    /** Signs the served card, and answers the key set; none when there is no bean (the card is unsigned). */
    private com.dvarahq.a2a.core.A2aServedCardSigning cardSigning;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCardSigning(com.dvarahq.a2a.core.A2aServedCardSigning cardSigning) {
        this.cardSigning = cardSigning;
    }

    /** The HTTP status of a JSON-RPC error: 200 unless the setting restores the refusal's own. */
    private com.dvarahq.a2a.core.A2aRpcErrorStatus rpcErrorStatus = com.dvarahq.a2a.core.A2aRpcErrorStatus.DEFAULT;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRpcErrorStatus(com.dvarahq.a2a.core.A2aRpcErrorStatus rpcErrorStatus) {
        this.rpcErrorStatus = com.dvarahq.a2a.core.A2aRpcErrorStatus.orDefault(rpcErrorStatus);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProtocolVersions(com.dvarahq.a2a.core.A2aProtocolVersions protocolVersions) {
        this.protocolVersions = protocolVersions;
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.a2a.A2aBusinessTasks> businessTasks;

    private boolean businessAgent(String agentId) {
        var authorizer = businessTasks == null ? null : businessTasks.getIfAvailable();
        return authorizer != null && authorizer.protects(agentId);
    }

    private static String uniqueHeader(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        String first = values.hasMoreElements() ? values.nextElement() : null;
        return values.hasMoreElements() ? null : first;
    }

    private ResponseEntity<Map<String, Object>> businessOperationRefusal(HttpServletRequest request,
            Map<String, Object> body) {
        return methodRefusal(request, (String) request.getAttribute(A2aTraceIdFilter.ATTR),
                body == null ? null : body.get("id"), 403, -32004, "A2A_BUSINESS_AUTHORITY_REQUIRED",
                "This operation is unavailable on the configured business task route", null);
    }

    public A2aController(A2aGatewayService a2aGatewayService, A2aDiscoveryService a2aDiscoveryService,
                         A2aStreamingService a2aStreamingService, A2aTaskService a2aTaskService,
                         ObservationRegistry observationRegistry) {
        this.a2aStreamingService = a2aStreamingService;
        this.a2aTaskService = a2aTaskService;
        this.a2aGatewayService = a2aGatewayService;
        this.a2aDiscoveryService = a2aDiscoveryService;
        this.observationRegistry = observationRegistry;
    }

    /** The JSON-RPC method the caller named on the JSON-RPC endpoint; absent on a route doorway. */
    static final String ATTR_CALLER_METHOD = "a2a.callerMethod";

    private static String callerMethod(HttpServletRequest httpRequest) {
        return httpRequest.getAttribute(ATTR_CALLER_METHOD) instanceof String m ? m : null;
    }

    /**
     * The JSON-RPC endpoint: {@code POST /a2a/{agentId}}, the URL the served Agent Card advertises. The
     * method comes from the envelope, read at the request's version with the one table in {@link A2aMethods}: a 0.3
     * name at 0.3, a 1.0 name at 1.0. A name from the other version is {@code -32601}; a 1.0 method whose 1.0 shape
     * is not implemented yet is {@code -32004} with the reason. A served method runs the same doorway as its
     * route ({@code …/message:send} and the rest), so the governance chain, audit, metrics, quotas and hop limits
     * are the same. The refusals here come before authentication, like a version or media-type refusal.
     *
     * <p>{@code POST /a2a/{agentId}/} is the same endpoint. A client that joins {@code "/"} to the card's URL
     * (the A2A TCK's does) sends the slash; without this it got a 404 and a {@code -32601} for every method.
     */
    @PostMapping(value = {"/{agentId}", "/{agentId}/"},
            consumes = {MediaType.APPLICATION_JSON_VALUE, A2aMediaTypes.A2A_JSON_VALUE})
    public Object jsonRpc(
            @PathVariable String agentId,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {
        String traceId = (String) httpRequest.getAttribute(A2aTraceIdFilter.ATTR);
        Object id = body != null ? body.get("id") : null;
        if (body == null || !(body.get("method") instanceof String name) || name.isBlank()) {
            return methodRefusal(httpRequest, traceId, id, 400, A2aMethods.INVALID_REQUEST,
                    A2aMethods.INVALID_REQUEST_CODE,
                    "The request is not a JSON-RPC 2.0 request: it names no method", null);
        }
        if (id != null && !(id instanceof String) && !(id instanceof Number)) {
            // JSON-RPC 2.0 § 4: an id "MUST contain a String, Number, or NULL value". One that is not is an
            // invalid request, answered with a null id, before the params are read (the A2A 0.3 TCK checks it).
            return methodRefusal(httpRequest, traceId, null, 400, A2aMethods.INVALID_REQUEST,
                    A2aMethods.INVALID_REQUEST_CODE,
                    "The request is not a JSON-RPC 2.0 request: \"id\" must be a string, a number or null", null);
        }
        if (!"2.0".equals(body.get("jsonrpc"))) {
            // JSON-RPC 2.0 § 4: "jsonrpc" MUST be exactly "2.0". Without it the request was served.
            return methodRefusal(httpRequest, traceId, id, 400, A2aMethods.INVALID_REQUEST,
                    A2aMethods.INVALID_REQUEST_CODE,
                    "The request is not a JSON-RPC 2.0 request: \"jsonrpc\" must be \"2.0\"", null);
        }
        String version = A2aVersionFilter.version(httpRequest);
        A2aMethods.Resolution resolved = A2aMethods.resolve(name, version);
        if (resolved.outcome() == A2aMethods.Outcome.NOT_FOUND) {
            // A method an extension adds is never forwarded: the gateway cannot read its body, so it could not
            // scan, police or meter it. A caller that asked for extensions is told so.
            String message = resolved.method() == null && requestedExtensions(httpRequest) != null
                    ? resolved.message() + ". Methods that an A2A extension adds are not forwarded by this gateway"
                    : resolved.message();
            return methodRefusal(httpRequest, traceId, id, 404, A2aMethods.METHOD_NOT_FOUND,
                    A2aMethods.NOT_FOUND_CODE, message, resolved.method());
        }
        if (resolved.outcome() == A2aMethods.Outcome.UNSUPPORTED) {
            return methodRefusal(httpRequest, traceId, id, 400, A2aMethods.UNSUPPORTED_OPERATION,
                    A2aMethods.UNSUPPORTED_CODE, resolved.message(), resolved.method());
        }
        httpRequest.setAttribute(ATTR_CALLER_METHOD, name);
        return switch (resolved.method()) {
            case SEND_MESSAGE -> messageSend(agentId, body, authorization, sessionId, httpRequest, httpResponse);
            case SEND_STREAMING_MESSAGE ->
                    messageStream(agentId, body, authorization, sessionId, httpRequest, httpResponse);
            case SUBSCRIBE_TO_TASK -> tasksResubscribe(agentId, body, authorization, sessionId, httpRequest);
            default -> taskUnary(agentId, resolved.method().operation(), body, authorization, sessionId, httpRequest);
        };
    }

    /**
     * A JSON-RPC refusal of the endpoint's method: the spec's numeric code, the plane's code in {@code data.code} at
     * 0.3 and in the {@code ErrorInfo}'s {@code metadata.code} at 1.0.
     */
    private ResponseEntity<Map<String, Object>> methodRefusal(
            HttpServletRequest httpRequest, String traceId, Object id, int status, int rpcCode, String code,
            String message, A2aMethods.Method method) {
        httpRequest.setAttribute(A2aAccessLogFilter.ATTR_ERROR_CODE, code);
        String version = A2aVersionFilter.version(httpRequest);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("a2aVersion", version);
        if (method != null) {
            extra.put("operation", method.operation());
        }
        Map<String, Object> envelope = A2aRpcErrors.response(id,
                A2aRpcErrors.error(version, rpcCode, code, message, traceId, extra));
        A2aAccessLogFilter.noteRpcError(httpRequest::setAttribute, envelope);
        ResponseEntity.BodyBuilder answer = ResponseEntity.status(rpcErrorStatus.status(status));
        if (traceId != null) {
            answer.header(A2aTraceIdFilter.HEADER, traceId);
        }
        return answer.contentType(MediaType.APPLICATION_JSON).body(envelope);
    }

    /**
     * The caller's params, read at its version into the one form the plane governs (the v0.3 shape). A part,
     * enum or member the gateway does not know is refused here, before authentication, never skipped: {@code -32602}
     * for a body that is not valid A2A at its version, {@code -32004} for content the gateway cannot carry. A v0.3
     * body keeps its shape; its parts are checked.
     */
    private static Map<String, Object> internalParams(String operation, Map<String, Object> params,
                                                      HttpServletRequest httpRequest) {
        return com.dvarahq.a2a.core.wire.A2aWire.decodeParams(A2aMethods.byOperation(operation),
                A2aVersionFilter.version(httpRequest), params);
    }

    /**
     * The end user and tags the caller names: {@code X-Dvara-End-User} / {@code X-Dvara-Tags}, else the
     * {@code dvarahq.com/} keys of {@code params.metadata}, else of {@code params.message.metadata}. A malformed value is
     * refused as invalid params, before authentication, as a malformed body is.
     */
    static com.dvarahq.gateway.core.attribution.CallerAttribution attribution(Map<String, Object> params,
                                                                                HttpServletRequest httpRequest) {
        Map<Object, Object> meta = new LinkedHashMap<>();
        if (params.get("message") instanceof Map<?, ?> message && message.get("metadata") instanceof Map<?, ?> m) {
            meta.putAll(m);
        }
        if (params.get("metadata") instanceof Map<?, ?> m) {
            meta.putAll(m);
        }
        try {
            return com.dvarahq.gateway.core.attribution.CallerAttribution.parse(
                    httpRequest.getHeader(com.dvarahq.gateway.core.attribution.CallerAttribution.END_USER_HEADER),
                    httpRequest.getHeader(com.dvarahq.gateway.core.attribution.CallerAttribution.TAGS_HEADER),
                    meta.isEmpty() ? null : meta);
        } catch (com.dvarahq.gateway.core.attribution.CallerAttribution.InvalidAttributionException e) {
            throw com.dvarahq.a2a.core.wire.A2aWireException.invalid("attribution", e.getMessage());
        }
    }

    /** The refusal of a body {@link #internalParams} would not read. */
    private ResponseEntity<Map<String, Object>> wireRefusal(HttpServletRequest httpRequest, Object id,
            String operation, com.dvarahq.a2a.core.wire.A2aWireException e) {
        boolean invalid = e.kind() == com.dvarahq.a2a.core.wire.A2aWireException.Kind.INVALID;
        String traceId = (String) httpRequest.getAttribute(A2aTraceIdFilter.ATTR);
        return methodRefusal(httpRequest, traceId, id, 400,
                invalid ? INVALID_PARAMS : A2aMethods.UNSUPPORTED_OPERATION,
                invalid ? INVALID_PARAMS_CODE : UNTRANSLATABLE_CODE,
                (invalid ? "Invalid params: " : "Cannot be carried: ") + e.getMessage(),
                A2aMethods.byOperation(operation));
    }

    /** JSON-RPC {@code InvalidParamsError}. */
    static final int INVALID_PARAMS = A2aRpcErrors.INVALID_PARAMS;
    /** The plane's codes for the two refusals of a body. */
    static final String INVALID_PARAMS_CODE = "a2a_invalid_params";
    static final String UNTRANSLATABLE_CODE = "a2a_untranslatable";

    @SuppressWarnings("unchecked")
    private static Map<String, Object> rawParams(Map<String, Object> body) {
        return body != null && body.get("params") instanceof Map<?, ?> p
                ? new LinkedHashMap<>((Map<String, Object>) p) : new LinkedHashMap<>();
    }

    /**
     * Governed streaming hop: {@code POST /a2a/{agentId}/message:stream} (JSON-RPC
     * {@code message/stream}). Runs the same pre-stream governance as {@code message:send} via
     * {@link A2aStreamingService}, then emits the peer's PII-enforced SSE events to the client on a
     * virtual thread. A governance refusal, or a peer that refuses the stream before its first event, is a
     * plain JSON-RPC error response; a failure after the stream opened is one SSE error event.
     */
    @PostMapping(value = "/{agentId}/message:stream",
            consumes = {MediaType.APPLICATION_JSON_VALUE, A2aMediaTypes.A2A_JSON_VALUE})
    public Object messageStream(
            @PathVariable String agentId,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {

        String traceId = (String) httpRequest.getAttribute(A2aTraceIdFilter.ATTR);
        String apiKey = extractBearerToken(authorization);
        String delegatedToken = delegatedBearer(httpRequest);

        Map<String, Object> params;
        com.dvarahq.gateway.core.attribution.CallerAttribution attribution;
        try {
            params = internalParams("message/stream", rawParams(body), httpRequest);
            attribution = attribution(params, httpRequest);
        } catch (com.dvarahq.a2a.core.wire.A2aWireException e) {
            return wireRefusal(httpRequest, body != null ? body.get("id") : null, "message/stream", e);
        }

        A2aRequest request = A2aRequest.builder()
                .targetAgentId(agentId)
                .principal(apiKey)
                .businessAuthorization(uniqueHeader(httpRequest, "Authorization"))
                .businessProof(uniqueHeader(httpRequest, "DPoP"))
                .businessRequestUri(httpRequest.getRequestURL().toString())
                .businessSessionPresent(sessionId != null || httpRequest.getHeader("Last-Event-ID") != null)
                .operation("message/stream")
                .params(params)
                .attribution(attribution)
                .skill(skillOf(params)).skillResolution(A2aSkills.resolve(params).resolution())
                .messageParts(extractMessageParts(params))
                .traceId(traceId)
                .protocolVersion(A2aVersionFilter.version(httpRequest))
                .protocolVersionSource(A2aVersionFilter.source(httpRequest))
                .callerMethod(callerMethod(httpRequest))
                .requestedExtensions(requestedExtensions(httpRequest))
                .delegatedToken(delegatedToken).delegationChainHeader(delegationChain(httpRequest))
                .agentCallHeader(agentCallHeader(httpRequest))
                .build();
        assignSessionId(request, sessionId, httpRequest, httpResponse);
        httpRequest.setAttribute(A2aAccessLogFilter.ATTR_REQUEST, request);

        return driveGovernedStream(traceId, agentId, request, body != null ? body.get("id") : null,
                () -> a2aStreamingService.openStream(request), httpRequest);
    }

    /**
     * Drives a governed A2A SSE stream on a virtual thread: emits each PII-enforced event, and in a
     * {@code finally} <b>closes the iterator</b> — releasing the peer connection and, for the guarded
     * iterators, writing the stream-end summary + metering row even when the client disconnected or the
     * emitter timed out mid-stream (no FD leak, no dropped audit).
     */
    private Object driveGovernedStream(String traceId, String agentId, A2aRequest request, Object rpcId,
                                       java.util.function.Supplier<Iterator<A2aStreamEvent>> open,
                                       HttpServletRequest httpRequest) {
        // Decide before the stream opens: governance runs and the peer's first answer is read here, on the
        // request's thread, so a refusal of either is a plain JSON-RPC error response, not a 200 event stream holding
        // the error (A2A TCK STREAM-SUB-004; the official SDK's server answers a refused subscription this way too).
        Iterator<A2aStreamEvent> opened;
        try {
            opened = open.get();
        } catch (GatewayException ge) {
            return streamRefusal(httpRequest, request, rpcId, traceId, ge.getCode(), ge.getMessage(),
                    ge.getDetails());
        } catch (RuntimeException e) {
            log.warn("A2A stream failed: agentId={} trace_id={}: {}", agentId, traceId, e.getMessage());
            return streamRefusal(httpRequest, request, rpcId, traceId, "a2a_internal_error",
                    "An unexpected error occurred", null);
        }
        String failedAtOnce = opened instanceof com.dvarahq.a2a.core.streaming.A2aGuardedSseIterator g
                ? g.failedBeforeAnyEvent() : com.dvarahq.a2a.core.streaming.A2aUpstreamOutcome.of(opened);
        if (failedAtOnce != null) {
            return peerRefusedAtOnce(httpRequest, request, rpcId, traceId, failedAtOnce, opened);
        }
        Iterator<A2aStreamEvent> firstOpened = opened;
        SseEmitter emitter = new SseEmitter(STREAM_TIMEOUT_MS);
        AtomicBoolean completed = new AtomicBoolean(false);
        // Set when the container reports the client gone, as opposed to a normal end or a timeout.
        AtomicBoolean clientGone = new AtomicBoolean(false);
        emitter.onCompletion(() -> completed.set(true));
        emitter.onTimeout(() -> completed.set(true));
        emitter.onError(e -> {
            clientGone.set(true);
            completed.set(true);
        });

        // The stream is read on its own thread, in the request's trace, so its hop joins that trace.
        var reader = Thread.ofVirtual().unstarted(hopTracing.wrap(() -> {
            Iterator<A2aStreamEvent> events = null;
            String lastEvent = null;
            boolean taskObserved = false;
            var business = businessTasks == null ? null : businessTasks.getIfAvailable();
            // Made once the stream is open: opening it mints the hop's token.
            com.dvarahq.a2a.core.delegation.A2aDelegation.EchoRemover echo = null;
            try {
                events = firstOpened;
                echo = com.dvarahq.a2a.core.delegation.A2aDelegation.echoRemover(request);
                // Checked before reading on: once the client has gone, the peer is not read from again.
                while (!completed.get() && events.hasNext() && !completed.get()) {
                    A2aStreamEvent ev = events.next();
                    if (completed.get()) {
                        break;
                    }
                    if (request.getBusinessStreamCurrent() != null && !request.getBusinessStreamCurrent().getAsBoolean()) {
                        throw new GatewayException("A2A_BUSINESS_AUTHORITY_REQUIRED", "Business stream authority expired or was revoked");
                    }
                    if (completed.get()) {
                        break;
                    }
                    lastEvent = ev.data();
                    if (!taskObserved && business != null && request.getBusinessStreamActor() != null
                            && "message/stream".equals(request.getOperation())) {
                        String taskId = observedStreamTaskId(lastEvent);
                        if (taskId != null) {
                            taskObserved = true;
                            business.remember(request, taskId);
                        }
                    }
                    if (ev.data() != null && !ev.data().isBlank()) {
                        // A peer's event can echo the message the gateway forwarded, token included.
                        // And it is written at the caller's version, out of the form the guards read.
                        // And the hop's own token, wherever else the peer copied it.
                        emitter.send(SseEmitter.event().data(callerEvent(request, rpcId, traceId,
                                echo.event(com.dvarahq.a2a.core.delegation.A2aDelegation.eventWithoutToken(
                                        ev.data()))), MediaType.APPLICATION_JSON));
                    }
                    if (ev.done()) {
                        break;
                    }
                }
                if (!completed.get()) {
                    // A stream the peer broke off or failed ended with [DONE] like a complete one, so a
                    // caller could not tell a broken answer from a whole one. It now ends with an error event.
                    String failure = events instanceof com.dvarahq.a2a.core.streaming.A2aGuardedSseIterator g
                            ? g.upstreamFailure() : null;
                    if (failure != null) {
                        if ("A2A_UPSTREAM_TRUNCATED".equals(failure)) {
                            emitter.send(SseEmitter.event().data(gatewayEvent(request, rpcId, "A2A_UPSTREAM_TRUNCATED",
                                    "The upstream agent stopped before the stream ended", traceId),
                                    MediaType.APPLICATION_JSON));
                        } else if (com.dvarahq.a2a.core.upstream.A2aUpstreamConnector.RESPONSE_TOO_LARGE.equals(failure)) {
                            // The gateway cut the peer's stream at its response limit.
                            emitter.send(SseEmitter.event().data(gatewayEvent(request, rpcId, "A2A_RESPONSE_TOO_LARGE",
                                    "The upstream agent's stream was larger than the gateway's limit, so it was cut",
                                    traceId), MediaType.APPLICATION_JSON));
                        }
                        // Any other failure already reached the caller as the peer's or the connector's error event.
                    }
                    // A whole stream ends by closing, at every version, with no "[DONE]" line: every event of
                    // an A2A stream is a JSON-RPC response (v0.3.0 § 7.2, v1.0.1 § 9.4.2), and the official SDKs
                    // (0.3 and 1.0) parse each one as JSON, so a "[DONE]" line failed them after a complete answer.
                    // It was stopped at 1.0 first; a 0.3 caller still got it.
                    emitter.complete();
                }
                if (clientGone.get()) {
                    clientDisconnected(agentId, request, lastEvent, traceId);
                }
            } catch (java.io.IOException gone) {
                // The client went away; the guard's close() below still writes the summary and the hop row.
                clientDisconnected(agentId, request, lastEvent, traceId);
            } catch (GatewayException ge) {
                // A refusal once the stream is open (a refusal before it is a plain JSON-RPC error): one
                // error event, then close.
                emitError(emitter, completed, request, rpcId, ge.getCode(), ge.getMessage(), traceId,
                        ge.getDetails());
            } catch (Exception e) {
                log.warn("A2A stream failed: agentId={} trace_id={}: {}", agentId, traceId, e.getMessage());
                emitError(emitter, completed, request, rpcId, "a2a_internal_error", "An unexpected error occurred",
                        traceId);
            } finally {
                if (echo != null && delegation != null) {
                    delegation.recordEchoRemoved(request, echo.removed());   // Once, for the whole stream
                }
                if (events instanceof AutoCloseable c) {
                    try {
                        c.close();
                    } catch (Exception ignored) {
                        // best-effort — the guard's close() finalizes + releases the peer connection
                    }
                }
            }
        }));
        reader.start();
        if (request.getBusinessStreamCurrent() != null) {
            Thread.startVirtualThread(() -> {
                try {
                    while (!completed.get() && reader.isAlive()) {
                        Thread.sleep(1000);
                        if (!completed.get() && reader.isAlive() && !request.getBusinessStreamCurrent().getAsBoolean()) {
                            emitError(emitter, completed, request, rpcId, "A2A_BUSINESS_AUTHORITY_REQUIRED",
                                    "Business stream authority expired or was revoked", traceId);
                            reader.interrupt();
                            break;
                        }
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
        }
        return emitter;
    }

    /**
     * A stream refused before it opened (governance, or an error opening it): the JSON-RPC error a unary call
     * gets, with the call's id, answered with the status {@link com.dvarahq.a2a.core.A2aRpcErrorStatus} gives (200 by
     * default). The refusal was audited and recorded where it was made.
     */
    private ResponseEntity<Map<String, Object>> streamRefusal(HttpServletRequest httpRequest, A2aRequest request,
                                                             Object rpcId, String traceId, String code,
                                                             String message, Map<String, ?> detail) {
        String version = com.dvarahq.a2a.core.wire.A2aWire.callerVersion(request);
        String wire = A2aRpcErrors.wireCode(code);
        httpRequest.setAttribute(A2aAccessLogFilter.ATTR_ERROR_CODE, wire);
        Map<String, Object> envelope = A2aRpcErrors.response(rpcId, A2aRpcErrors.error(version, code,
                request.getOperation(), message != null ? message : "A2A stream refused", traceId, detail));
        return refusedStreamAnswer(httpRequest, envelope, A2aRpcErrors.httpStatus(code), traceId);
    }

    /**
     * The peer refused the stream at once (an error status, a JSON-RPC error in place of a stream, or no
     * answer): its one error event is read here, which also lets the stream's guard write the summary and the hop row
     * as a failed hop, and the caller gets that error, the peer's code kept, as a plain JSON-RPC error response.
     */
    private ResponseEntity<Map<String, Object>> peerRefusedAtOnce(HttpServletRequest httpRequest, A2aRequest request,
                                                                 Object rpcId, String traceId, String failureCode,
                                                                 Iterator<A2aStreamEvent> events) {
        String last = null;
        try {
            while (events.hasNext()) {
                A2aStreamEvent ev = events.next();
                if (ev.data() != null && !ev.data().isBlank()) {
                    last = ev.data();
                }
                if (ev.done()) {
                    break;
                }
            }
        } finally {
            if (events instanceof AutoCloseable c) {
                try {
                    c.close();
                } catch (Exception ignored) {
                    // best-effort — the guard's close() finalizes the hop
                }
            }
        }
        String code = A2aRpcErrors.wireCode(failureCode);
        Map<String, Object> envelope = null;
        if (last != null) {
            try {
                Map<String, Object> parsed = com.dvarahq.core.util.JsonMapper.instance().readValue(
                        callerEvent(request, rpcId, traceId, last),
                        new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
                if (parsed.get("error") instanceof Map<?, ?>) {
                    envelope = parsed;
                }
            } catch (Exception notJson) {
                // falls back to the gateway's own error below
            }
        }
        if (envelope == null) {
            envelope = A2aRpcErrors.response(rpcId, A2aRpcErrors.error(
                    com.dvarahq.a2a.core.wire.A2aWire.callerVersion(request), failureCode, request.getOperation(),
                    "The upstream agent refused the stream", traceId));
        }
        envelope.put("id", rpcId);
        httpRequest.setAttribute(A2aAccessLogFilter.ATTR_ERROR_CODE, code);
        return refusedStreamAnswer(httpRequest, envelope, A2aRpcErrors.httpStatus(failureCode), traceId);
    }

    private ResponseEntity<Map<String, Object>> refusedStreamAnswer(HttpServletRequest httpRequest,
                                                                   Map<String, Object> envelope, int refusalStatus,
                                                                   String traceId) {
        A2aAccessLogFilter.noteRpcError(httpRequest::setAttribute, envelope);
        ResponseEntity.BodyBuilder answer = ResponseEntity.status(rpcErrorStatus.status(refusalStatus))
                .contentType(MediaType.APPLICATION_JSON);
        if (traceId != null) {
            answer.header(A2aTraceIdFilter.HEADER, traceId);
        }
        return answer.body(envelope);
    }

    // --- Task lifecycle ---

    /** {@code POST /a2a/{agentId}/tasks:get} — governed task read (JSON-RPC {@code tasks/get}). */
    @PostMapping(value = "/{agentId}/tasks:get",
            consumes = {MediaType.APPLICATION_JSON_VALUE, A2aMediaTypes.A2A_JSON_VALUE})
    public ResponseEntity<Map<String, Object>> tasksGet(
            @PathVariable String agentId, @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            HttpServletRequest httpRequest) {
        return taskUnary(agentId, "tasks/get", body, authorization, sessionId, httpRequest);
    }

    /** {@code POST /a2a/{agentId}/tasks:list} — governed task list (JSON-RPC {@code tasks/list}). */
    @PostMapping(value = "/{agentId}/tasks:list",
            consumes = {MediaType.APPLICATION_JSON_VALUE, A2aMediaTypes.A2A_JSON_VALUE})
    public ResponseEntity<Map<String, Object>> tasksList(
            @PathVariable String agentId, @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            HttpServletRequest httpRequest) {
        return taskUnary(agentId, "tasks/list", body, authorization, sessionId, httpRequest);
    }

    /** {@code POST /a2a/{agentId}/tasks:cancel} — governed task cancel (JSON-RPC {@code tasks/cancel}). */
    @PostMapping(value = "/{agentId}/tasks:cancel",
            consumes = {MediaType.APPLICATION_JSON_VALUE, A2aMediaTypes.A2A_JSON_VALUE})
    public ResponseEntity<Map<String, Object>> tasksCancel(
            @PathVariable String agentId, @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            HttpServletRequest httpRequest) {
        return taskUnary(agentId, "tasks/cancel", body, authorization, sessionId, httpRequest);
    }

    // --- Push-notification config — SSRF-guarded webhook config CRUD ---

    /** {@code POST /a2a/{agentId}/pushConfig:set} — governed {@code tasks/pushNotificationConfig/set}. */
    @PostMapping(value = "/{agentId}/pushConfig:set",
            consumes = {MediaType.APPLICATION_JSON_VALUE, A2aMediaTypes.A2A_JSON_VALUE})
    public ResponseEntity<Map<String, Object>> pushConfigSet(
            @PathVariable String agentId, @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            HttpServletRequest httpRequest) {
        return taskUnary(agentId, "tasks/pushNotificationConfig/set", body, authorization, sessionId, httpRequest);
    }

    /** {@code POST /a2a/{agentId}/pushConfig:get} — governed {@code tasks/pushNotificationConfig/get}. */
    @PostMapping(value = "/{agentId}/pushConfig:get",
            consumes = {MediaType.APPLICATION_JSON_VALUE, A2aMediaTypes.A2A_JSON_VALUE})
    public ResponseEntity<Map<String, Object>> pushConfigGet(
            @PathVariable String agentId, @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            HttpServletRequest httpRequest) {
        return taskUnary(agentId, "tasks/pushNotificationConfig/get", body, authorization, sessionId, httpRequest);
    }

    /** {@code POST /a2a/{agentId}/pushConfig:list} — governed {@code tasks/pushNotificationConfig/list}. */
    @PostMapping(value = "/{agentId}/pushConfig:list",
            consumes = {MediaType.APPLICATION_JSON_VALUE, A2aMediaTypes.A2A_JSON_VALUE})
    public ResponseEntity<Map<String, Object>> pushConfigList(
            @PathVariable String agentId, @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            HttpServletRequest httpRequest) {
        return taskUnary(agentId, "tasks/pushNotificationConfig/list", body, authorization, sessionId, httpRequest);
    }

    /** {@code POST /a2a/{agentId}/pushConfig:delete} — governed {@code tasks/pushNotificationConfig/delete}. */
    @PostMapping(value = "/{agentId}/pushConfig:delete",
            consumes = {MediaType.APPLICATION_JSON_VALUE, A2aMediaTypes.A2A_JSON_VALUE})
    public ResponseEntity<Map<String, Object>> pushConfigDelete(
            @PathVariable String agentId, @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            HttpServletRequest httpRequest) {
        return taskUnary(agentId, "tasks/pushNotificationConfig/delete", body, authorization, sessionId, httpRequest);
    }

    private ResponseEntity<Map<String, Object>> taskUnary(
            String agentId, String operation, Map<String, Object> body,
            String authorization, String sessionId, HttpServletRequest httpRequest) {
        if (businessAgent(agentId)) {
            return businessOperationRefusal(httpRequest, body);
        }
        String traceId = (String) httpRequest.getAttribute(A2aTraceIdFilter.ATTR);
        String apiKey = extractBearerToken(authorization);
        String delegatedToken = delegatedBearer(httpRequest);
        Object jsonRpcId = body != null ? body.get("id") : null;

        Map<String, Object> params;
        com.dvarahq.gateway.core.attribution.CallerAttribution attribution;
        try {
            params = internalParams(operation, rawParams(body), httpRequest);
            attribution = attribution(params, httpRequest);   // A task's later calls carry theirs too
        } catch (com.dvarahq.a2a.core.wire.A2aWireException e) {
            return wireRefusal(httpRequest, jsonRpcId, operation, e);
        }

        A2aRequest request = A2aRequest.builder()
                .targetAgentId(agentId).principal(apiKey).operation(operation).params(params)
                .skill(skillOf(params)).skillResolution(A2aSkillResolution.NOT_APPLICABLE)   // No skill is invoked
                .traceId(traceId).sessionId(RequestIds.checked(sessionId)).delegatedToken(delegatedToken)
                .agentCallHeader(agentCallHeader(httpRequest))
                .delegationChainHeader(delegationChain(httpRequest))
                .protocolVersion(A2aVersionFilter.version(httpRequest))
                .protocolVersionSource(A2aVersionFilter.source(httpRequest))
                .callerMethod(callerMethod(httpRequest))
                .requestedExtensions(requestedExtensions(httpRequest))
                .attribution(attribution).build();
        httpRequest.setAttribute(A2aAccessLogFilter.ATTR_REQUEST, request);

        A2aResponse response = a2aTaskService.execute(request);
        noteErrorCode(httpRequest, response);
        removeEchoedToken(request, response);
        Map<String, Object> envelope = toJsonRpc(jsonRpcId, response, traceId, request, httpRequest);
        return ResponseEntity.status(answerStatus(response, envelope, httpRequest))
                .header(A2aTraceIdFilter.HEADER, traceId)
                .headers(activatedExtensions(request))
                .body(envelope);
    }

    /** The extensions the caller asked to activate, from every {@code A2A-Extensions} header line. */
    private static List<String> requestedExtensions(HttpServletRequest httpRequest) {
        return com.dvarahq.a2a.core.extension.A2aExtensions.parseHeader(
                httpRequest.getHeaders(com.dvarahq.a2a.core.extension.A2aExtensions.HEADER));
    }

    /**
     * The {@code A2A-Extensions} answer to the caller: the extensions the peer said it activated, of those the
     * gateway sent. None when the peer said none, so the caller is never told of one that was not in use. A stream's
     * headers are sent before the hop is decided, so a stream carries none; its summary event records them.
     */
    private static org.springframework.http.HttpHeaders activatedExtensions(A2aRequest request) {
        org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
        String value = com.dvarahq.a2a.core.extension.A2aExtensions.headerValue(request.getPeerActivatedExtensions());
        if (value != null) {
            headers.set(com.dvarahq.a2a.core.extension.A2aExtensions.HEADER, value);
        }
        return headers;
    }

    /**
     * {@code POST /a2a/{agentId}/tasks:resubscribe} — re-attach to a task's live SSE stream
     * (JSON-RPC {@code tasks/resubscribe}), governed + PII-enforced like {@code message:stream}.
     */
    @PostMapping(value = "/{agentId}/tasks:resubscribe",
            consumes = {MediaType.APPLICATION_JSON_VALUE, A2aMediaTypes.A2A_JSON_VALUE})
    public Object tasksResubscribe(
            @PathVariable String agentId, @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            HttpServletRequest httpRequest) {
        String traceId = (String) httpRequest.getAttribute(A2aTraceIdFilter.ATTR);
        String apiKey = extractBearerToken(authorization);
        String delegatedToken = delegatedBearer(httpRequest);

        Map<String, Object> params;
        com.dvarahq.gateway.core.attribution.CallerAttribution attribution;
        try {
            params = internalParams("tasks/resubscribe", rawParams(body), httpRequest);
            attribution = attribution(params, httpRequest);   // A task's later calls carry theirs too
        } catch (com.dvarahq.a2a.core.wire.A2aWireException e) {
            return wireRefusal(httpRequest, body != null ? body.get("id") : null, "tasks/resubscribe", e);
        }

        A2aRequest request = A2aRequest.builder()
                .targetAgentId(agentId).principal(apiKey).operation("tasks/resubscribe").params(params)
                .businessAuthorization(uniqueHeader(httpRequest, "Authorization"))
                .businessProof(uniqueHeader(httpRequest, "DPoP"))
                .businessRequestUri(httpRequest.getRequestURL().toString())
                .businessSessionPresent(sessionId != null || httpRequest.getHeader("Last-Event-ID") != null)
                .skill(skillOf(params)).skillResolution(A2aSkillResolution.NOT_APPLICABLE)   // No skill is invoked
                .traceId(traceId).sessionId(RequestIds.checked(sessionId)).delegatedToken(delegatedToken)
                .agentCallHeader(agentCallHeader(httpRequest))
                .delegationChainHeader(delegationChain(httpRequest))
                .protocolVersion(A2aVersionFilter.version(httpRequest))
                .protocolVersionSource(A2aVersionFilter.source(httpRequest))
                .callerMethod(callerMethod(httpRequest))
                .requestedExtensions(requestedExtensions(httpRequest))
                .attribution(attribution).build();
        httpRequest.setAttribute(A2aAccessLogFilter.ATTR_REQUEST, request);

        return driveGovernedStream(traceId, agentId, request, body != null ? body.get("id") : null,
                () -> a2aTaskService.resubscribe(request), httpRequest);
    }

    /**
     * A client that hangs up mid-stream is normal, not a failure, so it is one INFO line naming the task. The
     * stream's guard still records it: its close writes the summary and hop row as {@code A2A_STREAM_INTERRUPTED}.
     */
    private static void clientDisconnected(String agentId, A2aRequest request, String lastEvent, String traceId) {
        log.info("A2A stream client disconnected before the stream ended: agentId={} task_id={} trace_id={}",
                agentId, streamTaskId(request, lastEvent), traceId);
    }

    /** The task a stream belongs to: named by the request, or by the last event the peer sent; null if neither. */
    @SuppressWarnings("unchecked")
    static String streamTaskId(A2aRequest request, String lastEvent) {
        Map<String, Object> params = request != null ? request.getParams() : null;
        if (params != null) {
            if (params.get("id") instanceof String id && !id.isBlank()) {
                return id;
            }
            if (params.get("message") instanceof Map<?, ?> m
                    && ((Map<String, Object>) m).get("taskId") instanceof String id && !id.isBlank()) {
                return id;
            }
        }
        return observedStreamTaskId(lastEvent);
    }

    @SuppressWarnings("unchecked")
    private static String observedStreamTaskId(String lastEvent) {
        if (lastEvent == null || lastEvent.isBlank()) {
            return null;
        }
        try {
            Map<String, Object> tree = com.dvarahq.core.util.JsonMapper.instance().readValue(lastEvent,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
            Map<String, Object> result = tree.get("result") instanceof Map<?, ?> r ? (Map<String, Object>) r : tree;
            if (result.get("taskId") instanceof String id && !id.isBlank()) {
                return id;
            }
            if ("task".equals(result.get("kind")) && result.get("id") instanceof String id && !id.isBlank()) {
                return id;
            }
        } catch (Exception e) {
            // an event that is not JSON names no task
        }
        return null;
    }

    private static void emitError(SseEmitter emitter, AtomicBoolean completed, A2aRequest request, Object rpcId,
                                  String code, String message, String traceId) {
        emitError(emitter, completed, request, rpcId, code, message, traceId, null);
    }

    /** With the refusal's detail (a delegation chain's {@code reason}) in the error event's {@code data}. */
    private static void emitError(SseEmitter emitter, AtomicBoolean completed, A2aRequest request, Object rpcId,
                                  String code, String message, String traceId, Map<String, ?> detail) {
        if (completed.get()) {
            return;
        }
        try {
            emitter.send(SseEmitter.event().data(gatewayEvent(request, rpcId, code != null ? code : "a2a_error",
                    message != null ? message : "A2A stream error", traceId, detail), MediaType.APPLICATION_JSON));
            emitter.complete();
        } catch (Exception sendEx) {
            emitter.completeWithError(sendEx);
        }
    }

    /**
     * Governed Agent Card discovery: {@code GET /a2a/{agentId}/.well-known/agent-card.json}.
     * Authenticates the caller, resolves the workspace-scoped agent, serves the peer's cached card
     * (lazily fetching/refreshing per the TTL, or on {@code ?refresh=true}), and filters advertised
     * skills by the workspace's per-agent allow-list. Returns the card JSON directly (not JSON-RPC). Its
     * interfaces are the gateway's ({@link com.dvarahq.a2a.core.A2aServedCard}).
     *
     * <p>HTTP caching (A2A v1.0.1 §8.6.1). The answer carries {@code Cache-Control: private, max-age} (the card
     * is built for one caller: the key picks the workspace and its skills allow-list, the delegated token can pick
     * the extended card), {@code Vary} on those headers and on {@code A2A-Version}, and a strong {@code ETag} that is
     * a SHA-256 of the exact bytes sent. A matching {@code If-None-Match} gets 304 with no body. The 304 is decided
     * after the caller is authenticated and the card is governed, so it never skips a check: a revoked key gets 401,
     * and a card whose allow-list changed gets a new {@code ETag}.
     *
     * <p>The card is written in the version the caller names in {@code A2A-Version}: 1.0 when it names none,
     * and refused with {@code VersionNotSupportedError} (400, {@code -32009}) when it names one the gateway does not
     * serve. The two versions' cards differ in bytes, so in {@code ETag}; {@code Vary} names {@code A2A-Version}.
     */
    @GetMapping("/{agentId}/.well-known/agent-card.json")
    public ResponseEntity<byte[]> agentCard(
            @PathVariable String agentId,
            @RequestParam(value = "refresh", defaultValue = "false") boolean refresh,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = DELEGATED_HEADER, required = false) String delegatedToken,
            @RequestHeader(value = "If-None-Match", required = false) String ifNoneMatch,
            HttpServletRequest httpRequest) {

        String traceId = (String) httpRequest.getAttribute(A2aTraceIdFilter.ATTR);
        String apiKey = extractBearerToken(authorization);

        // The card is served in the version the caller names in A2A-Version, else the newest served (1.0). An
        // unserved version is refused as any A2A request is (§3.6.2), before the caller is authenticated.
        com.dvarahq.a2a.core.A2aProtocolVersions policy = protocolVersions != null
                ? protocolVersions : com.dvarahq.a2a.core.A2aProtocolVersions.defaults();
        com.dvarahq.a2a.core.A2aProtocolVersions.Resolution cardVersion =
                policy.resolveCard(httpRequest.getHeader(com.dvarahq.a2a.core.A2aProtocolVersions.HEADER));
        if (!cardVersion.supported()) {
            httpRequest.setAttribute(A2aAccessLogFilter.ATTR_ERROR_CODE,
                    com.dvarahq.a2a.core.A2aProtocolVersions.REFUSED_CODE);
            byte[] refusal;
            try {
                refusal = com.dvarahq.core.util.JsonMapper.instance().writeValueAsBytes(
                        A2aVersionFilter.refusal(cardVersion, policy, traceId));
            } catch (Exception e) {
                throw new IllegalStateException("The version refusal could not be written", e);
            }
            return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON)
                    .header(A2aTraceIdFilter.HEADER, traceId)
                    .header(org.springframework.http.HttpHeaders.CACHE_CONTROL, "no-store")
                    .header(org.springframework.http.HttpHeaders.VARY, A2aCardHttpCaching.VARY)
                    .body(refusal);
        }

        // A DELEGATED agent's extended Agent Card is fetched with the caller's own token.
        // A verifiable delegation chain (DvaraDeleg) is never a bearer token: not sent as the caller's token.
        String obo = com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck.isChain(delegatedToken)
                ? null : extractBearerToken(delegatedToken);
        Map<String, Object> card = obo == null || obo.isBlank()
                ? a2aDiscoveryService.discoverCard(agentId, apiKey, refresh)
                : a2aDiscoveryService.discoverCard(agentId, apiKey, refresh, obo);
        // The card's interfaces describe the gateway, not the peer: its URL for the agent, JSON-RPC, and only
        // the versions it serves.
        String agentUrl = org.springframework.web.servlet.support.ServletUriComponentsBuilder.fromCurrentContextPath()
                .path("/a2a/{agentId}").buildAndExpand(agentId).encode().toUriString();
        card = com.dvarahq.a2a.core.A2aServedCard.rewrite(card, agentUrl, policy.served(), cardVersion.version());
        // Signed in the version it is served in, with the gateway's active key; unsigned when there is none.
        if (cardSigning != null) {
            card = cardSigning.sign(card, cardVersion.version(),
                    org.springframework.web.servlet.support.ServletUriComponentsBuilder.fromCurrentContextPath()
                            .path(com.dvarahq.gateway.core.a2a.card.A2aCardSigner.JWKS_PATH).toUriString());
        }
        byte[] bytes;
        try {
            bytes = com.dvarahq.core.util.JsonMapper.instance().writeValueAsBytes(card);
        } catch (Exception e) {
            throw new IllegalStateException("The Agent Card could not be written", e);
        }
        String etag = A2aCardHttpCaching.etag(bytes);
        long maxAge = discoveryProperties != null ? discoveryProperties.getServedCardMaxAgeSeconds()
                : new com.dvarahq.a2a.core.A2aDiscoveryProperties().getServedCardMaxAgeSeconds();
        boolean notModified = A2aCardHttpCaching.matches(ifNoneMatch, etag);
        ResponseEntity.BodyBuilder answer = notModified
                ? ResponseEntity.status(org.springframework.http.HttpStatus.NOT_MODIFIED)
                : ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON);
        answer.header(A2aTraceIdFilter.HEADER, traceId)
                .eTag(etag)
                .header(org.springframework.http.HttpHeaders.CACHE_CONTROL, A2aCardHttpCaching.cacheControl(maxAge))
                .header(org.springframework.http.HttpHeaders.VARY, A2aCardHttpCaching.VARY);
        return notModified ? answer.build() : answer.body(bytes);
    }

    /**
     * The public keys the gateway signs its served Agent Cards with, as a JWK Set (RFC 7517): the active key
     * and keys retired less than 30 days ago. Public, like any key set: no API key is needed to verify a card. Not an
     * A2A operation, so no version is read. {@code Cache-Control: public, max-age=300}: a rotation shows within five
     * minutes, and the old key stays published for 30 days.
     */
    @GetMapping("/.well-known/jwks.json")
    public ResponseEntity<Map<String, Object>> cardKeySet() {
        Map<String, Object> jwks = cardSigning != null ? cardSigning.jwks() : Map.of("keys", List.of());
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/jwk-set+json"))
                .header(org.springframework.http.HttpHeaders.CACHE_CONTROL, "public, max-age=300")
                .body(jwks);
    }

    @PostMapping(value = "/{agentId}/message:send",
            consumes = {MediaType.APPLICATION_JSON_VALUE, A2aMediaTypes.A2A_JSON_VALUE})
    public ResponseEntity<Map<String, Object>> messageSend(
            @PathVariable String agentId,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {

        String traceId = (String) httpRequest.getAttribute(A2aTraceIdFilter.ATTR);
        String apiKey = extractBearerToken(authorization);
        String delegatedToken = delegatedBearer(httpRequest);
        Object jsonRpcId = body != null ? body.get("id") : null;

        Map<String, Object> params;
        com.dvarahq.gateway.core.attribution.CallerAttribution attribution;
        try {
            params = internalParams("message/send", rawParams(body), httpRequest);
            attribution = attribution(params, httpRequest);
        } catch (com.dvarahq.a2a.core.wire.A2aWireException e) {
            return wireRefusal(httpRequest, jsonRpcId, "message/send", e);
        }

        A2aRequest request = A2aRequest.builder()
                .targetAgentId(agentId)
                .principal(apiKey)
                .businessAuthorization(uniqueHeader(httpRequest, "Authorization"))
                .businessProof(uniqueHeader(httpRequest, "DPoP"))
                .businessRequestUri(httpRequest.getRequestURL().toString())
                .businessSessionPresent(sessionId != null || httpRequest.getHeader("Last-Event-ID") != null)
                .operation("message/send")
                .params(params)
                .attribution(attribution)
                .skill(skillOf(params)).skillResolution(A2aSkills.resolve(params).resolution())
                .messageParts(extractMessageParts(params))
                .traceId(traceId)
                .protocolVersion(A2aVersionFilter.version(httpRequest))
                .protocolVersionSource(A2aVersionFilter.source(httpRequest))
                .callerMethod(callerMethod(httpRequest))
                .requestedExtensions(requestedExtensions(httpRequest))
                .delegatedToken(delegatedToken).delegationChainHeader(delegationChain(httpRequest))
                .agentCallHeader(agentCallHeader(httpRequest))
                .build();
        assignSessionId(request, sessionId, httpRequest, httpResponse);

        httpRequest.setAttribute(A2aAccessLogFilter.ATTR_REQUEST, request);

        Observation obs = Observation.createNotStarted("dvara.a2a.request", observationRegistry)
                .lowCardinalityKeyValue("target_agent_id", agentId)
                .lowCardinalityKeyValue("operation", "message/send");
        obs.highCardinalityKeyValue("session_id", request.getSessionId());
        obs.start();

        A2aResponse response;
        try {
            response = a2aGatewayService.execute(request);
            obs.highCardinalityKeyValue("latency_ms", String.valueOf(response.getLatencyMs()));
        } catch (Exception e) {
            obs.error(e);
            throw e;
        } finally {
            obs.stop();
        }

        noteErrorCode(httpRequest, response);
        removeEchoedToken(request, response);
        Map<String, Object> envelope = toJsonRpc(jsonRpcId, response, traceId, request, httpRequest);
        // Replaces, never adds: the session was already set on the response before the hop ran.
        httpResponse.setHeader(A2aTraceIdFilter.SESSION_HEADER, request.getSessionId());
        return ResponseEntity.status(answerStatus(response, envelope, httpRequest))
                .header(A2aTraceIdFilter.HEADER, traceId)
                .headers(activatedExtensions(request))
                .body(envelope);
    }

    /**
     * The HTTP status of a hop's answer. A JSON-RPC error is answered with 200 by default (the reference SDK's
     * server does, and its client reads no body behind another status); {@code a2a.protocol.json-rpc-error-status=refusal}
     * restores the refusal's status. The refusal's class stays on the request for the access log and the metric, and
     * the hop row and audit keep the refusal's status from the hop itself.
     */
    private int answerStatus(A2aResponse response, Map<String, Object> envelope, HttpServletRequest httpRequest) {
        if (!(envelope.get("error") instanceof Map<?, ?>)) {
            return response.getHttpStatus();
        }
        A2aAccessLogFilter.noteRpcError(httpRequest::setAttribute, envelope);
        // An error written for a hop that itself succeeded (its answer could not be carried at the caller's version)
        // has the status of that code in the plane's table.
        int refusal = response.getHttpStatus() >= 400 ? response.getHttpStatus()
                : A2aRpcErrors.httpStatus(A2aAccessLogFilter.errorCode(httpRequest));
        return rpcErrorStatus.status(refusal);
    }

    /** The code a refused or failed hop ended with, for the plane's access log and request metric. */
    private static void noteErrorCode(HttpServletRequest httpRequest, A2aResponse response) {
        if (response.getErrorCode() != null) {
            httpRequest.setAttribute(A2aAccessLogFilter.ATTR_ERROR_CODE, response.getErrorCode());
        } else if (response.getHttpStatus() >= 400) {
            httpRequest.setAttribute(A2aAccessLogFilter.ATTR_ERROR_CODE, "a2a_error");
        }
    }

    /**
     * Every delegation hop gets a session id: the caller's {@code X-Session-Id}, else {@code ctx:<contextId>},
     * else a minted one (see {@link A2aSessionIds}). It is forwarded to the peer as today, and returned to the caller
     * in the {@code X-Session-Id} response header so it can reuse it. Set on the response before the hop runs, so a
     * refusal carries it too.
     */
    private static void assignSessionId(A2aRequest request, String header,
                                        HttpServletRequest httpRequest, HttpServletResponse httpResponse) {
        // The chain the caller returned, from the header or the message metadata. Unverified here: the chain
        // filter verifies it, for the session chosen below.
        request.setDelegationToken(com.dvarahq.a2a.core.delegation.A2aDelegation.inboundToken(
                httpRequest.getHeader(com.dvarahq.a2a.core.delegation.A2aDelegation.HEADER), request.getParams()));
        String sessionId = A2aSessionIds.resolve(header,
                com.dvarahq.a2a.core.delegation.A2aDelegation.unverifiedSessionId(request.getDelegationToken()),
                request.messageContextId());
        request.setSessionId(sessionId);
        httpRequest.setAttribute(A2aTraceIdFilter.SESSION_ATTR, sessionId);
        httpResponse.setHeader(A2aTraceIdFilter.SESSION_HEADER, sessionId);
        // Not written to the MDC: the trace filter owns that key and clears only what it set, so a value written
        // here outlived the request on its thread. The access-log line and the hop line carry the session instead.
    }

    /**
     * The skill the caller names for the target agent — what skill-scoped policy rules and
     * {@code approval.required-skills} match against — or {@code null} when it names none or names several
     * ({@link A2aSkills} reads the hints and says which). Documented alongside {@code approval.required-skills} in
     * {@code docs/claude/config/agentic-mcp-a2a.md}.
     */
    private static String skillOf(Map<String, Object> params) {
        return A2aSkills.resolve(params).skill();
    }

    /**
     * The message's parts as typed parts (from the internal form, so a v0.3 and a v1.0 part are the same
     * here). Every part was checked on the way in; there is no "best effort" left: an unknown part was refused.
     */
    private static List<A2aMessagePart> extractMessageParts(Map<String, Object> params) {
        List<A2aMessagePart> result = new ArrayList<>();
        for (Map<String, Object> part : com.dvarahq.a2a.core.wire.A2aWire.messageParts(params)) {
            String kind = com.dvarahq.a2a.core.wire.A2aWire.kindOf(part);
            if (A2aMessagePart.KIND_TEXT.equals(kind)) {
                result.add(A2aMessagePart.text((String) part.get("text")));
            } else {
                result.add(new A2aMessagePart(kind, null, part));
            }
        }
        return result;
    }

    /**
     * Map the hop result to a JSON-RPC 2.0 response envelope. A refusal is the error {@link A2aRpcErrors} gives it,
     * and carries the request's trace id, the value of its {@code X-Trace-ID}, in its {@code data}, as every
     * other refusal on the plane does: without it a chain refusal such as {@code a2a_workspace_suspended} could not be
     * matched to its audit row from the body alone.
     */
    private static Map<String, Object> toJsonRpc(Object id, A2aResponse response, String traceId,
                                                 A2aRequest request, HttpServletRequest httpRequest) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("jsonrpc", "2.0");
        envelope.put("id", id);
        String version = com.dvarahq.a2a.core.wire.A2aWire.callerVersion(request);
        if (response.getErrorCode() != null || response.getHttpStatus() >= 400) {
            // A numeric JSON-RPC code and the detail in data, at the caller's version. The plane's own code
            // (lower case since Q3-03-1) is data.code at 0.3 and the ErrorInfo's metadata.code at 1.0.
            String code = response.getErrorCode() != null ? response.getErrorCode() : "a2a_error";
            String message = response.getErrorMessage() != null ? response.getErrorMessage() : "A2A hop failed";
            return A2aRpcErrors.response(id, response.getUpstreamError() != null
                    ? A2aRpcErrors.peerError(version, response.getUpstreamError(), code, message, traceId)
                    : A2aRpcErrors.error(version, code, request.getOperation(), message, traceId,
                            response.getErrorDetail()));
        } else {
            // The gateway put the delegation token in the forwarded message's metadata. A peer's result can
            // echo that message (a task's history usually does), so the token is taken out before the caller sees it:
            // it names the chain's last agent, and belongs to that agent only.
            Map<String, Object> body = response.getBody() != null
                    ? com.dvarahq.a2a.core.delegation.A2aDelegation.withoutToken(response.getBody()) : Map.of();
            // Written at the caller's version, out of the one form governance read. The connector already
            // checked that it can be; a failure here is still an error, never an answer in the wrong shape.
            try {
                envelope.put("result", callerResult(request, body));
            } catch (com.dvarahq.a2a.core.wire.A2aWireException e) {
                log.warn("A2A answer could not be written at the caller's version: trace_id={}: {}", traceId,
                        e.getMessage());
                httpRequest.setAttribute(A2aAccessLogFilter.ATTR_ERROR_CODE, "a2a_upstream_untranslatable");
                return A2aRpcErrors.response(id, A2aRpcErrors.error(version, "A2A_UPSTREAM_UNTRANSLATABLE",
                        request.getOperation(), "Upstream agent's answer cannot be carried at the caller's A2A "
                                + "version: " + e.getMessage(), traceId));
            }
        }
        return envelope;
    }

    /** A unary answer in the caller's version; a request with no known method keeps the body as it is. */
    private static Object callerResult(A2aRequest request, Map<String, Object> body) {
        A2aMethods.Method method = com.dvarahq.a2a.core.wire.A2aWire.method(request, "message/send");
        if (method == null) {
            return body;
        }
        return com.dvarahq.a2a.core.wire.A2aWire.encodeResult(method,
                com.dvarahq.a2a.core.wire.A2aWire.callerVersion(request),
                com.dvarahq.a2a.core.wire.A2aWire.peerVersion(request), body);
    }

    /**
     * One stream event in the caller's version. The gateway's and the peer's error events pass as they are.
     * An event that cannot be written (the stream checked it could) becomes an error event, never the wrong shape.
     */
    static String callerEvent(A2aRequest request, String data) {
        return callerEvent(request, null, null, data);
    }

    /**
     * The gateway's own error event, as a JSON-RPC error response at the caller's version: each event of an
     * A2A stream is one (v0.3.0 § 7; v1.0.1 § 9.4.2). The same error a unary refusal gets, from {@link A2aRpcErrors}.
     */
    static String gatewayEvent(A2aRequest request, Object rpcId, String code, String message, String traceId) {
        return gatewayEvent(request, rpcId, code, message, traceId, null);
    }

    /** {@link #gatewayEvent(A2aRequest, Object, String, String, String)} with detail for {@code data}. */
    static String gatewayEvent(A2aRequest request, Object rpcId, String code, String message, String traceId,
                               Map<String, ?> detail) {
        String version = request != null ? com.dvarahq.a2a.core.wire.A2aWire.callerVersion(request) : null;
        String operation = request != null ? request.getOperation() : null;
        try {
            return com.dvarahq.core.util.JsonMapper.instance().writeValueAsString(A2aRpcErrors.response(rpcId,
                    A2aRpcErrors.error(version, code, operation, message, traceId, detail)));
        } catch (Exception e) {
            return A2aRpcErrors.INTERNAL_ERROR_EVENT;
        }
    }

    /**
     * One stream event in the caller's version. An error event the gateway's own stream guards wrote (an object
     * with an {@code error} whose {@code code} is the plane's text code, and no {@code jsonrpc}) is rewritten as the
     * JSON-RPC error {@link #gatewayEvent} gives; a peer's error event is already JSON-RPC and passes as it is.
     */
    @SuppressWarnings("unchecked")
    static String callerEvent(A2aRequest request, Object rpcId, String traceId, String data) {
        Map<String, Object> event;
        try {
            event = com.dvarahq.core.util.JsonMapper.instance().readValue(data,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        } catch (Exception notJson) {
            return data;
        }
        if (!event.containsKey("jsonrpc") && event.get("error") instanceof Map<?, ?> own
                && own.get("code") instanceof String code) {
            if (own.get("upstream") instanceof Map<?, ?> upstream) {
                // A REST peer's google.rpc.Status: its A2A reason reaches the caller as a unary hop's does.
                return upstreamEvent(request, rpcId, code, upstream,
                        own.get("message") instanceof String m ? m : "A2A stream error", traceId);
            }
            return gatewayEvent(request, rpcId, code,
                    own.get("message") instanceof String m ? m : "A2A stream error",
                    own.get("trace_id") instanceof String t && !t.isBlank() ? t : traceId);
        }
        try {
            Map<String, Object> out = com.dvarahq.a2a.core.wire.A2aWire.encodeEvent(
                    com.dvarahq.a2a.core.wire.A2aWire.callerVersion(request),
                    com.dvarahq.a2a.core.wire.A2aWire.peerVersion(request), event);
            // Each event is a response to the caller's request, so it carries the caller's JSON-RPC id
            // (JSON-RPC 2.0 § 5), not the id the gateway sent the peer, which is the hop's trace id.
            if (rpcId != null && out.containsKey("jsonrpc") && !java.util.Objects.equals(out.get("id"), rpcId)) {
                out = new java.util.LinkedHashMap<>(out);
                out.put("id", rpcId);
            }
            return out == event ? data : com.dvarahq.core.util.JsonMapper.instance().writeValueAsString(out);
        } catch (Exception e) {
            // Fail closed: an event that cannot be written in the caller's version is never sent in another shape.
            log.warn("A2A stream event could not be written at the caller's version: {}", e.getMessage());
            return gatewayEvent(request, rpcId, "A2A_UPSTREAM_UNTRANSLATABLE",
                    "An upstream event cannot be carried at the caller's A2A version", traceId);
        }
    }

    /** The error event of a stream the peer refused with an A2A error, as {@link A2aRpcErrors#peerError} gives it. */
    private static String upstreamEvent(A2aRequest request, Object rpcId, String code, Map<?, ?> upstream,
                                        String message, String traceId) {
        String version = request != null ? com.dvarahq.a2a.core.wire.A2aWire.callerVersion(request) : null;
        try {
            return com.dvarahq.core.util.JsonMapper.instance().writeValueAsString(A2aRpcErrors.response(rpcId,
                    A2aRpcErrors.peerError(version, upstream, code, message, traceId)));
        } catch (Exception e) {
            return A2aRpcErrors.INTERNAL_ERROR_EVENT;
        }
    }

    /**
     * The caller's on-behalf-of bearer token from {@link #DELEGATED_HEADER}, or null. A value in the
     * {@code DvaraDeleg} scheme is a verifiable delegation chain, never a bearer token, so it is not returned here and
     * never presented to a {@code DELEGATED} peer as its credential.
     */
    private static String delegatedBearer(HttpServletRequest httpRequest) {
        String value = httpRequest.getHeader(DELEGATED_HEADER);
        return com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck.isChain(value) ? null : extractBearerToken(value);
    }

    /** The calling runtime's signed agent-call field, as sent, or null. */
    private static String agentCallHeader(HttpServletRequest httpRequest) {
        String value = httpRequest.getHeader(com.dvarahq.gateway.core.a2a.A2aAgentCall.HEADER);
        return value == null || value.isBlank() ? null : value.trim();
    }

    /** The caller's verifiable delegation chain: the whole {@code DvaraDeleg} header value, or null. */
    private static String delegationChain(HttpServletRequest httpRequest) {
        String value = httpRequest.getHeader(DELEGATED_HEADER);
        return com.dvarahq.a2a.core.delegation.A2aVerifiedDelegationCheck.isChain(value) ? value : null;
    }

    private static String extractBearerToken(String authorization) {
        if (authorization != null && authorization.startsWith("Bearer ")) {
            return authorization.substring(7);
        }
        return authorization;
    }
}

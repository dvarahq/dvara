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
package com.dvarahq.server.v1;

import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.cache.ResponseCache;
import com.dvarahq.core.cost.CostCalculationService;
import com.dvarahq.core.cost.CostEstimator;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.filter.FilterContext;
import com.dvarahq.core.filter.RequestPipeline;
import com.dvarahq.core.guardrail.StreamingResponseEnforcer;
import com.dvarahq.core.guardrail.TokenEstimator;
import com.dvarahq.core.metering.TokenUsageRepository;
import com.dvarahq.core.metering.CallOutcomeListener;
import com.dvarahq.core.metering.WorkspaceUsageListener;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.ToolDefinition;
import com.dvarahq.core.model.ResponseFormat;
import com.dvarahq.core.model.SseChunk;
import com.dvarahq.core.model.ToolCallDelta;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.policy.PolicyDecision;
import com.dvarahq.core.ratelimit.RateLimiter;
import com.dvarahq.core.routing.PriorityAdmissionController;
import com.dvarahq.server.metrics.GatewayMetrics;
import com.dvarahq.server.service.ChatExecutionService;
import com.dvarahq.server.service.ProviderDispatcher;
import com.dvarahq.server.v1.dto.ChatCompletionChunkResponse;
import com.dvarahq.server.v1.dto.ChatCompletionRequest;
import com.dvarahq.server.v1.dto.ChatCompletionResponse;
import com.dvarahq.server.v1.dto.Message;
import com.dvarahq.server.v1.dto.ToolCall;
import com.dvarahq.server.web.AccessLogFilter;
import com.dvarahq.server.web.TraceIdFilter;
import com.dvarahq.core.util.JsonMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/v1")
@Tag(name = "Chat", description = "OpenAI-compatible chat completions")
public class ChatCompletionController {

    private static final Logger log = LoggerFactory.getLogger(ChatCompletionController.class);
    /**
     * The stream's lifetime, from the global {@code resilience.timeout.streaming-timeout-ms}. The
     * resilience layer bounds opening the stream with the same property, or a provider's own
     * override of it; the emitter is created before a provider is chosen, so an override reaches
     * only the open wait.
     */
    private final long streamingTimeoutMs;

    private static final String CACHE_HEADER = "X-Cache";

    // The shared governance + dispatch + metering body lives in ChatExecutionService so this
    // controller and the other doorways cannot drift. Built from the injected deps rather than
    // injected as a bean so the @WebMvcTest slice stays wired to the same mocks.
    private final ChatExecutionService executionService;
    /** Asked between chunks whether a running stream may go on; usually none are registered. */
    private final com.dvarahq.server.service.StreamStops streamStops;
    /** How many streams a workspace may have open, and how long one write to the client may take. */
    private final com.dvarahq.server.service.StreamSlots streamSlots;

    public ChatCompletionController(ProviderDispatcher dispatcher,
                                    RequestPipeline requestPipeline,
                                    org.springframework.beans.factory.ObjectProvider<ResponseCache> responseCache,
                                    TokenUsageRepository tokenUsageRepository,
                                    org.springframework.beans.factory.ObjectProvider<WorkspaceUsageListener> usageListeners,
                                    org.springframework.beans.factory.ObjectProvider<CostCalculationService> costCalculationService,
                                    org.springframework.beans.factory.ObjectProvider<CostEstimator> costEstimator,
                                    PiiEnforcer piiEnforcer,
                                    RateLimiter rateLimiter,
                                    StreamingResponseEnforcer streamingResponseEnforcer,
                                    AuditWriter auditWriter,
                                    org.springframework.beans.factory.ObjectProvider<PriorityAdmissionController> priorityAdmissionController,
                                    GatewayMetrics metrics,
                                    TokenEstimator tokenEstimator,
                                    org.springframework.beans.factory.ObjectProvider<CallOutcomeListener> outcomeListeners,
                                    org.springframework.beans.factory.ObjectProvider<com.dvarahq.core.filter.StreamStopCheck> streamStopChecks,
                                    org.springframework.beans.factory.ObjectProvider<com.dvarahq.server.service.StreamSlots> streamSlots,
                                    @org.springframework.beans.factory.annotation.Value(
                                            "${dvara.llm-gateway.resilience.timeout.streaming-timeout-ms:120000}")
                                    long streamingTimeoutMs) {
        this.streamingTimeoutMs = streamingTimeoutMs;
        this.streamStops = com.dvarahq.server.service.StreamStops.of(streamStopChecks);
        this.streamSlots = com.dvarahq.server.service.StreamSlots.of(streamSlots);
        this.executionService = new ChatExecutionService(dispatcher, requestPipeline, responseCache,
                tokenUsageRepository, usageListeners, costCalculationService, costEstimator,
                piiEnforcer, rateLimiter,
                streamingResponseEnforcer, auditWriter, priorityAdmissionController, metrics, tokenEstimator,
                outcomeListeners);
    }

    @PostMapping("/chat/completions")
    @Operation(summary = "Create chat completion", description = "Sends a chat completion request to the selected provider. Supports streaming via SSE when stream=true.")
    @ApiResponse(responseCode = "200", description = "Chat completion response or SSE stream")
    @ApiResponse(responseCode = "400", description = "Invalid request or no provider available")
    @ApiResponse(responseCode = "502", description = "Upstream provider error")
    public Object chatCompletions(
            @Valid @RequestBody ChatCompletionRequest request,
            HttpServletRequest httpRequest,
            HttpServletResponse httpResponse) {

        String traceId = (String) httpRequest.getAttribute(TraceIdFilter.ATTR);

        // Enrich access log context
        httpRequest.setAttribute(AccessLogFilter.ATTR_MODEL, request.getModel());
        httpRequest.setAttribute(AccessLogFilter.ATTR_STREAM, String.valueOf(Boolean.TRUE.equals(request.getStream())));

        boolean includeUsage = request.getStreamOptions() != null
                && Boolean.TRUE.equals(request.getStreamOptions().get("include_usage"));
        return serve(toInternal(request), Boolean.TRUE.equals(request.getStream()), includeUsage,
                httpRequest, httpResponse);
    }

    /**
     * Serves the gateway's request and answers in the Chat Completions shape, whole or streamed. Another doorway
     * that answers in this shape (Cursor's, whatever shape its request came in) serves through here.
     */
    Object serve(ChatRequest internal, boolean stream, boolean includeUsage,
                 HttpServletRequest httpRequest, HttpServletResponse httpResponse) {
        String traceId = (String) httpRequest.getAttribute(TraceIdFilter.ATTR);
        if (stream) {
            // Taken first, so a workspace at its limit is refused before anything else is done for the stream.
            com.dvarahq.server.service.StreamSlots.Slot slot = streamSlots.open(httpRequest);
            try {
                return handleStreaming(slot, internal, includeUsage, traceId, httpRequest, httpResponse);
            } finally {
                slot.closeIfNotStarted();
            }
        }

        // Governance preamble (template → budget → policy → PII → guardrail → priority → downgrade → context window)
        ChatExecutionService.Prepared prep =
                executionService.prepare(internal, httpRequest, httpResponse, traceId);
        FilterContext ctx = prep.ctx();
        PolicyDecision policyDecision = ctx.getPolicyDecision();

        try {
            ChatExecutionService.SyncResult result = executionService.executeSync(prep.request(), ctx, httpRequest);
            ChatResponse response = result.response();

            ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                    .header(TraceIdFilter.HEADER, traceId)
                    .header(CACHE_HEADER, result.cacheHit() ? "HIT" : "MISS");
            if (!result.cacheHit()) {
                addGatewayHeaders(builder, response);
            }
            ContextResponseHeaders.apply(builder, ctx, policyDecision);
            return builder.body(toExternal(response, customTools(prep.request())));
        } finally {
            executionService.releasePriority(ctx);
        }
    }

    private SseEmitter handleStreaming(com.dvarahq.server.service.StreamSlots.Slot slot,
                                       ChatRequest internal, boolean includeUsage, String traceId,
                                       HttpServletRequest httpRequest,
                                       HttpServletResponse httpResponse) {
        ChatExecutionService.Prepared prep =
                executionService.prepare(internal, httpRequest, httpResponse, traceId);
        ChatRequest streamRequest = prep.request();
        FilterContext ctx = prep.ctx();
        String workspaceId = (String) httpRequest.getAttribute("workspaceId");
        PolicyDecision policyDecision = ctx.getPolicyDecision();

        // Set budget headers on servlet response before SSE stream starts
        ContextResponseHeaders.apply(httpResponse, ctx, policyDecision);

        // Set once the stream is open, so the container's timeout can release a read parked on it.
        java.util.concurrent.atomic.AtomicReference<Iterator<SseChunk>> upstream = new java.util.concurrent.atomic.AtomicReference<>();
        SseEmitter emitter = slot.emitter(streamingTimeoutMs, upstream::get);
        AtomicBoolean completed = new AtomicBoolean(false);

        emitter.onCompletion(() -> completed.set(true));
        emitter.onTimeout(() -> {
            completed.set(true);
            // The emit thread may be parked in hasNext() on a stalled provider, and reads the flag only
            // after that returns. Releasing the transport — never closing the iterator, whose
            // finalization is the emit thread's — is what returns it.
            if (upstream.get() instanceof com.dvarahq.core.model.ReleasableUpstream r) {
                r.releaseTransport();
            }
        });
        emitter.onError(e -> completed.set(true));

        // Accumulates output text so the streaming tail can persist an estimated TokenUsageRecord
        // when the upstream reports no usage, mirroring the non-streaming path.
        StringBuilder outputAccumulator = new StringBuilder();
        // Holds the upstream's own usage block if the stream reports one. AtomicReference
        // because the emit loop runs on a virtual thread and the tail reads it.
        java.util.concurrent.atomic.AtomicReference<com.dvarahq.core.model.ChatResponse.Usage>
                reportedUsage = new java.util.concurrent.atomic.AtomicReference<>();

        // The streaming tail reports the call's outcome, which needs a latency and an error verdict.
        AtomicBoolean streamFailed = new AtomicBoolean();

        // Captured before the emit loop starts, off a request that is certainly live. The
        // tail runs before emitter.complete(), but a client disconnect or timeout can
        // complete the emitter first, and the container may then recycle the request.
        ChatExecutionService.TokenSettlement settlement =
                ChatExecutionService.TokenSettlement.capture(httpRequest);
        // The row's attribution too: key and workspace now; provider and credential are
        // stamped while the stream is opened, so they are taken right after openStream, below.
        ChatExecutionService.Attribution attribution = ChatExecutionService.Attribution.capture(httpRequest);
        com.dvarahq.server.service.StreamStops.Probe stopProbe = streamStops.probe(httpRequest, streamRequest.getModel());

        Thread.startVirtualThread(slot.run(ChatExecutionService.withRequestContext(() -> {
            long streamStart = System.nanoTime();
            Iterator<SseChunk> chunks = null;
            Exception failure = null;
            ChatExecutionService.Attribution who = attribution;
            boolean recorded = false;
            try {
                chunks = executionService.openStream(streamRequest, workspaceId);
                upstream.set(chunks);
                who = who.withUpstreamFrom(httpRequest);   // provider + credential, now known
                boolean firstChunk = true;
                CustomCalls customCalls = new CustomCalls(customTools(streamRequest));
                boolean sawDone = false;
                String streamId = null;

                // cancellation first: an abandoned request must not read another frame,
                // which can block, and can end the stream in a way that reads as an upstream
                // failure against a caller who has already left.
                while (!completed.get() && chunks.hasNext()) {
                    SseChunk chunk = chunks.next();
                    AccessLogFilter.noteProviderAnswer(httpRequest, chunk);
                    // Before the chunk is written: a stream that must end does not send it.
                    stopProbe.checkpoint(chunk);
                    if (chunk.getId() != null) {
                        streamId = chunk.getId();
                    }
                    // the exact usage arrives on the final chunk. Hold the last non-null
                    // rather than only checking `done`: the usage-bearing chunk follows the one
                    // carrying finish_reason, so keying off done would miss it.
                    if (chunk.getUsage() != null) {
                        reportedUsage.set(chunk.getUsage());
                    }
                    if (chunk.getDelta() != null) {
                        outputAccumulator.append(chunk.getDelta());
                    }
                    // A tool call is output too: its name and arguments are what the model
                    // produced, so they count in the estimate when the upstream reports no usage,
                    // and a stream that returns only a call is still a stream that served something.
                    if (chunk.getToolCalls() != null) {
                        for (ToolCallDelta call : chunk.getToolCalls()) {
                            if (call.name() != null) {
                                outputAccumulator.append(call.name());
                            }
                            if (call.argumentsFragment() != null) {
                                outputAccumulator.append(call.argumentsFragment());
                            }
                        }
                    }
                    // The last chunk can carry fragments of a held custom call (an upstream closes the call's
                    // arguments on its finish): its content goes first, so the hold has every fragment, then each
                    // held call's whole input, then the finish.
                    boolean flush = chunk.isDone();
                    SseChunk content = flush ? chunk.toBuilder().finishReason(null).done(false).build() : chunk;
                    ChatCompletionChunkResponse chunkResponse = toChunkResponse(content, firstChunk, customCalls);
                    if (flush && customCalls.holding()) {
                        if (chunkResponse != null) {
                            emitter.send(SseEmitter.event().data(JsonMapper.instance().writeValueAsString(chunkResponse),
                                    MediaType.APPLICATION_JSON));
                            firstChunk = false;
                        }
                        emitter.send(SseEmitter.event().data(JsonMapper.instance().writeValueAsString(
                                customCalls.inputs(chunk, firstChunk)), MediaType.APPLICATION_JSON));
                        firstChunk = false;
                        chunkResponse = toChunkResponse(chunk.toBuilder().delta(null).toolCalls(null).build(),
                                firstChunk, customCalls);
                    } else if (flush) {
                        chunkResponse = toChunkResponse(chunk, firstChunk, customCalls);
                    }
                    if (chunkResponse != null) {
                        String json = JsonMapper.instance().writeValueAsString(chunkResponse);
                        emitter.send(SseEmitter.event().data(json, MediaType.APPLICATION_JSON));
                        firstChunk = false;
                    }

                    if (chunk.isDone()) {
                        sawDone = true;
                        break;
                    }
                }

                // The provider decoders raise a stream that ends before its finish; this is the backstop for
                // an iterator that does not. Half an answer followed by [DONE] reads as a whole one. The
                // streaming guard ends its own output with a terminal chunk, so behind the guard it is the
                // decoder's check that counts.
                if (!sawDone && !completed.get()) {
                    throw new GatewayException("PROVIDER_ERROR",
                            "The upstream stream ended before it finished; the answer is incomplete");
                }
                // The usage row and the cost record are saved before the usage chunk and [DONE], so a client
                // that has the whole answer has a call whose cost is kept. A save that fails ends the stream
                // with an error event instead, below.
                if (!completed.get()) {
                    recorded = true;
                    executionService.recordStreamBeforeLastEvent(httpRequest, streamRequest,
                            outputAccumulator.toString(), ctx, (System.nanoTime() - streamStart) / 1_000_000L,
                            reportedUsage.get(), settlement, who);
                }
                // stream_options.include_usage: a last chunk with empty choices and the usage block, as
                // OpenAI sends it. Only a usage block the upstream reported is sent; an estimate is not
                // presented as the provider's count.
                if (includeUsage && reportedUsage.get() != null && !completed.get()) {
                    com.dvarahq.core.model.ChatResponse.Usage u = reportedUsage.get();
                    ChatCompletionChunkResponse usageChunk = ChatCompletionChunkResponse.builder()
                            .id(streamId)
                            .object("chat.completion.chunk")
                            .created(Instant.now().getEpochSecond())
                            .model(streamRequest.getModel())
                            .choices(List.of())
                            .usage(ChatCompletionResponse.Usage.from(u))
                            .build();
                    emitter.send(SseEmitter.event().data(
                            JsonMapper.instance().writeValueAsString(usageChunk), MediaType.APPLICATION_JSON));
                }
                emitter.send(SseEmitter.event().data("[DONE]"));
            } catch (Exception e) {
                if (completed.get()) {
                    // Cancellation raced an in-flight read; the caller is gone, and what the read
                    // threw is not an upstream failure to record against them.
                    log.debug("Stream for trace {} ended after the client left: {}", traceId, e.getMessage());
                } else {
                    failure = e;
                    streamFailed.set(true);
                }
            }

            // the guard learns about a client cancellation only through close(). It
            // releases the provider connection first and then, under Immediate delivery,
            // finalizes the audit of what was delivered off this thread; under Deferred it
            // discards what it held. Without this call the cancellation contract is dead code.
            if (chunks instanceof AutoCloseable guard) {
                try {
                    guard.close();
                } catch (Exception closeEx) {
                    log.warn("Failed to close the streaming guard for trace {}: {}",
                            traceId, closeEx.getMessage());
                }
            }
            // The tail runs before the emitter completes. Completing it triggers the async
            // dispatch on which the access log, metrics and audit filters record this request, so
            // the tokens this persists and the error code below have to be on the request first.
            // A stream that ended whole was recorded before its last event; one that failed, was
            // stopped or was left by its client is recorded here, as far as it was sent.
            if (!recorded) {
                try {
                    executionService.persistStreamingUsage(httpRequest, streamRequest,
                            outputAccumulator.toString(), ctx,
                            (System.nanoTime() - streamStart) / 1_000_000L, streamFailed.get(),
                            reportedUsage.get(), settlement, who);
                } catch (Exception persistEx) {
                    // The stream has already ended in an error or without its client; there is no
                    // answer left to withhold.
                    log.warn("Failed to persist streaming token usage for trace {}: {}",
                            traceId, persistEx.getMessage());
                }
            }
            executionService.releasePriority(ctx);

            if (failure == null) {
                if (!completed.get()) {
                    emitter.complete();
                }
            } else {
                try {
                    com.dvarahq.server.web.CallFailures.recordStream(httpRequest, failure);
                } catch (RuntimeException recycled) {
                    // A client that disconnected mid-stream completed the emitter before this tail
                    // ran, and the container may have recycled the request since.
                    log.debug("Could not record the stream error for trace {}: {}", traceId, recycled.getMessage());
                }
                if (!completed.get() && failure instanceof com.dvarahq.server.service.StreamStops.StreamStoppedException stopped) {
                    log.info("Stream for trace {} stopped: {}", traceId, stopped.getCode());
                    try {
                        emitter.send(SseEmitter.event().data(stopEvent(stopped.stop(), traceId), MediaType.APPLICATION_JSON));
                        emitter.complete();
                    } catch (Exception ignored) {
                        // emitter already completed
                    }
                } else if (!completed.get() && notRecorded(failure)) {
                    log.error("Stream for trace {} ended without [DONE]: {}", traceId, failure.getMessage());
                    try {
                        emitter.send(SseEmitter.event().data(notRecordedEvent(failure, traceId),
                                MediaType.APPLICATION_JSON));
                        emitter.complete();
                    } catch (Exception ignored) {
                        // emitter already completed
                    }
                } else if (!completed.get()) {
                    log.warn("Streaming error for trace {}: {}", traceId, failure.getMessage());
                    try {
                        emitter.completeWithError(failure);
                    } catch (Exception ignored) {
                        // emitter already completed
                    }
                }
            }
        })));

        return emitter;
    }

    /**
     * Custom tool calls in a stream. A custom call's input travels as the JSON arguments {@code {"input": "..."}},
     * which cannot be cut into input text as it streams, so its opener is sent at once and its whole input in one
     * fragment just before the finish.
     */
    static final class CustomCalls {
        private final java.util.Set<String> names;
        private final Map<Integer, StringBuilder> held = new java.util.LinkedHashMap<>();

        CustomCalls(java.util.Set<String> names) {
            this.names = names;
        }

        boolean holding() {
            return !held.isEmpty();
        }

        /** The fragment in the wire shape, or null when it is held. */
        ChatCompletionChunkResponse.ToolCallDelta wire(ToolCallDelta call) {
            boolean opener = call.id() != null || call.name() != null;
            if (opener && names.contains(call.name())) {
                held.put(call.index(), new StringBuilder(call.argumentsFragment() == null ? "" : call.argumentsFragment()));
                return ChatCompletionChunkResponse.ToolCallDelta.builder().index(call.index()).id(call.id()).type("custom")
                        .custom(new ChatCompletionChunkResponse.CustomDelta(call.name(), "")).build();
            }
            if (!opener && held.containsKey(call.index())) {
                if (call.argumentsFragment() != null) {
                    held.get(call.index()).append(call.argumentsFragment());
                }
                return null;
            }
            return ChatCompletionChunkResponse.ToolCallDelta.builder()
                    .index(call.index())
                    .id(call.id())
                    .type(opener ? "function" : null)
                    .function(ChatCompletionChunkResponse.FunctionDelta.builder()
                            .name(call.name())
                            .arguments(call.argumentsFragment() != null ? call.argumentsFragment() : opener ? "" : null)
                            .build())
                    .build();
        }

        /** A chunk carrying each held call's whole input; the calls are then no longer held. */
        ChatCompletionChunkResponse inputs(SseChunk like, boolean firstChunk) {
            List<ChatCompletionChunkResponse.ToolCallDelta> out = new java.util.ArrayList<>();
            held.forEach((index, args) -> out.add(ChatCompletionChunkResponse.ToolCallDelta.builder().index(index)
                    .custom(new ChatCompletionChunkResponse.CustomDelta(null, ToolDefinition.customInput(args.toString())))
                    .build()));
            held.clear();
            return ChatCompletionChunkResponse.builder()
                    .id(like.getId()).object("chat.completion.chunk").created(Instant.now().getEpochSecond())
                    .model(like.getModel())
                    .choices(List.of(ChatCompletionChunkResponse.Choice.builder().index(0)
                            .delta(ChatCompletionChunkResponse.Delta.builder().role(firstChunk ? "assistant" : null)
                                    .toolCalls(out).build())
                            .build()))
                    .build();
        }
    }

    private ChatCompletionChunkResponse toChunkResponse(SseChunk chunk, boolean firstChunk) {
        return toChunkResponse(chunk, firstChunk, new CustomCalls(java.util.Set.of()));
    }

    /** The chunk in OpenAI's shape, or null when everything it carried is held. */
    private ChatCompletionChunkResponse toChunkResponse(SseChunk chunk, boolean firstChunk, CustomCalls customCalls) {
        List<ChatCompletionChunkResponse.ToolCallDelta> calls = null;
        if (chunk.getToolCalls() != null && !chunk.getToolCalls().isEmpty()) {
            calls = new java.util.ArrayList<>();
            for (ToolCallDelta call : chunk.getToolCalls()) {
                ChatCompletionChunkResponse.ToolCallDelta wire = customCalls.wire(call);
                if (wire != null) calls.add(wire);
            }
            if (calls.isEmpty()) {
                calls = null;
                if ((chunk.getDelta() == null || chunk.getDelta().isEmpty()) && chunk.getFinishReason() == null
                        && !chunk.isDone()) {
                    return null;
                }
            }
        }
        ChatCompletionChunkResponse.Delta delta = ChatCompletionChunkResponse.Delta.builder()
                .role(firstChunk ? "assistant" : null)
                .content(chunk.getDelta())
                .toolCalls(calls)
                .build();

        return ChatCompletionChunkResponse.builder()
                .id(chunk.getId())
                .object("chat.completion.chunk")
                .created(Instant.now().getEpochSecond())
                .model(chunk.getModel())
                .choices(List.of(
                        ChatCompletionChunkResponse.Choice.builder()
                                .index(0)
                                .delta(delta)
                                .finishReason(chunk.getFinishReason())
                                .build()
                ))
                .build();
    }

    // -------------------------------------------------------------------------
    // Mapping: external DTO ↔ internal model
    // -------------------------------------------------------------------------

    /** Tool search tools: OpenAI's (Responses API) and Anthropic's (Messages API). */
    private static final java.util.Set<String> TOOL_SEARCH_TYPES = java.util.Set.of("tool_search",
            "tool_search_tool_regex_20251119", "tool_search_tool_bm25_20251119");
    private static final String SEARCH_ELSEWHERE_LOWER = "use /v1/responses on a route to OpenAI or Azure OpenAI, "
            + "or /v1/messages on a route to Anthropic, which serve tool search and deferred tools.";
    private static final String SEARCH_ELSEWHERE = "Use" + SEARCH_ELSEWHERE_LOWER.substring(3);

    static ChatRequest toInternal(ChatCompletionRequest req) {
        // The gateway returns one choice. Answering one when several were asked would be a
        // silent lie, so anything but n=1 is refused, as /v1/completions does. `user` is a
        // caller-side tracking id and is accepted and ignored: the gateway attributes by API key.
        if (req.getN() != null && req.getN() != 1) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY",
                    "n must be 1 on /v1/chat/completions; one choice is returned");
        }
        // Fields the gateway cannot honour are refused rather than dropped with a 200. The harmless
        // values (logprobs false, top_logprobs 0) ask for nothing extra.
        if (Boolean.TRUE.equals(req.getLogprobs())
                || (req.getTopLogprobs() != null && req.getTopLogprobs() > 0)) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY",
                    "logprobs are not supported on /v1/chat/completions; the response carries none");
        }
        Integer maxTokens = tokenLimit(req);
        List<MultimodalMessage> messages = req.getMessages().stream()
                .map(m -> MultimodalMessage.builder()
                        .role(m.getRole())
                        .content(toContentBlocks(m.getContent()))
                        .toolCalls(toInternalToolCalls(m.getToolCalls()))
                        .toolCallId(m.getToolCallId())
                        .name(m.getName())
                        .build())
                .toList();
        return ChatRequest.builder()
                .model(req.getModel())
                .messages(messages)
                .stream(Boolean.TRUE.equals(req.getStream()))
                .maxTokens(maxTokens)
                .temperature(req.getTemperature())
                .topP(req.getTopP())
                .frequencyPenalty(req.getFrequencyPenalty())
                .presencePenalty(req.getPresencePenalty())
                .stop(ChatInputs.stopSequences(req.getStop()))
                .seed(req.getSeed())
                .user(req.getUser() == null || req.getUser().isBlank() ? null : req.getUser())
                .responseFormat(parseResponseFormat(req.getResponseFormat()))
                .tools(toToolDefinitions(req.getTools()))
                .toolChoice(req.getToolChoice())
                // Sent to a provider that can honour it; left out, and logged, for one that cannot.
                .parallelToolCalls(req.getParallelToolCalls())
                .reasoningEffort(req.getReasoningEffort() == null || req.getReasoningEffort().isBlank()
                        ? null : req.getReasoningEffort())
                .promptCacheKey(req.getPromptCacheKey() == null || req.getPromptCacheKey().isBlank()
                        ? null : req.getPromptCacheKey())
                .metadata(req.getMetadata())
                .build();
    }

    /**
     * The request's token limit, under either of OpenAI's names. It is held as one limit, so a policy on
     * {@code max_tokens} and the default response cap apply to both, and each provider is sent the field
     * its model takes. Two different values are refused: the gateway cannot tell which one was meant.
     */
    static Integer tokenLimit(ChatCompletionRequest req) {
        Integer maxTokens = req.getMaxTokens();
        Integer maxCompletionTokens = req.getMaxCompletionTokens();
        if (maxTokens != null && maxCompletionTokens != null && !maxTokens.equals(maxCompletionTokens)) {
            throw new GatewayException("INVALID_REQUEST",
                    "max_tokens and max_completion_tokens set different limits; send one of them");
        }
        return maxCompletionTokens != null ? maxCompletionTokens : maxTokens;
    }

    /**
     * Maps OpenAI-style {@code tools[]} to the internal {@link ToolDefinition}: a function
     * ({@code {type:"function", function:{name, description, parameters, strict}}}), or a custom tool
     * ({@code {type:"custom", custom:{name, description, format}}}), whose input is free text. OpenAI takes a
     * custom tool as it is; another provider is given a function with one string argument, {@code input}. Any
     * other entry is refused: a tool is never dropped without a word.
     *
     * <p>A tool search tool, and a tool with {@code defer_loading: true}, are refused on every route. Chat
     * Completions has no item for a search and its results, so the request cannot be served as sent: OpenAI's
     * Chat Completions has no tool search, and Anthropic needs the search's blocks sent back on the next turn.
     * The error names the field and the endpoint that serves it.</p>
     */
    @SuppressWarnings("unchecked")
    private static List<ToolDefinition> toToolDefinitions(List<Object> tools) {
        if (tools == null || tools.isEmpty()) return null;
        List<ToolDefinition> out = new java.util.ArrayList<>();
        for (int i = 0; i < tools.size(); i++) {
            Object t = tools.get(i);
            if (!(t instanceof Map<?, ?> map)) {
                throw new GatewayException("INVALID_REQUEST", "each entry of tools must be an object");
            }
            Object type = map.get("type");
            if (TOOL_SEARCH_TYPES.contains(type)) {
                throw new GatewayException("UNSUPPORTED_CAPABILITY", "tools." + i + ": tool search (" + type
                        + ") is not served on /v1/chat/completions, which cannot carry the search and its results. "
                        + SEARCH_ELSEWHERE);
            }
            String field = deferredField(map, "tools." + i);
            if (field != null) {
                throw new GatewayException("UNSUPPORTED_CAPABILITY", field + " is not served on "
                        + "/v1/chat/completions: no provider can be sent a deferred tool there, and sending it up "
                        + "front would be a different request. Send the tool without it, or " + SEARCH_ELSEWHERE_LOWER);
            }
            if ("custom".equals(type)) {
                out.add(customTool(map.get("custom")));
                continue;
            }
            Object fn = map.get("function");
            if (type != null && !"function".equals(type)) {
                throw new GatewayException("UNSUPPORTED_CAPABILITY", "the tool type " + type
                        + " is not supported on /v1/chat/completions; use function or custom tools.");
            }
            if (!(fn instanceof Map<?, ?>)) {
                throw new GatewayException("INVALID_REQUEST", "a function tool needs a function object");
            }
            if (fn instanceof Map<?, ?> function) {
                Object name = function.get("name");
                Object desc = function.get("description");
                Object params = function.get("parameters");
                Object strict = function.get("strict");
                out.add(ToolDefinition.builder()
                        .name(name != null ? name.toString() : null)
                        .description(desc != null ? desc.toString() : null)
                        .parameters(params instanceof Map ? (Map<String, Object>) params : null)
                        // Sent to OpenAI, which holds the arguments to the schema; other providers have no such switch.
                        .strict(strict instanceof Boolean b ? b : null)
                        .build());
            }
        }
        return out.isEmpty() ? null : out;
    }

    /** Where the tool sets {@code defer_loading: true}: on the entry, or on its function or custom object. Null if nowhere. */
    private static String deferredField(Map<?, ?> tool, String at) {
        if (Boolean.TRUE.equals(tool.get("defer_loading"))) {
            return at + ".defer_loading";
        }
        for (String inner : List.of("function", "custom")) {
            if (tool.get(inner) instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("defer_loading"))) {
                return at + "." + inner + ".defer_loading";
            }
        }
        return null;
    }

    /**
     * A custom tool in Chat Completions' shape, read into the Responses API's shape the gateway carries:
     * {@code format: {type: grammar, grammar: {syntax, definition}}} becomes {@code {type: grammar, syntax,
     * definition}}.
     */
    @SuppressWarnings("unchecked")
    private static ToolDefinition customTool(Object custom) {
        if (!(custom instanceof Map<?, ?> c) || c.get("name") == null || c.get("name").toString().isBlank()) {
            throw new GatewayException("INVALID_REQUEST", "a custom tool needs a custom object with a name");
        }
        Map<String, Object> format = null;
        if (c.get("format") instanceof Map<?, ?> f) {
            String formatType = String.valueOf(f.get("type"));
            if ("grammar".equals(formatType) && f.get("grammar") instanceof Map<?, ?> g
                    && g.get("syntax") != null && g.get("definition") != null) {
                format = Map.of("type", "grammar", "syntax", g.get("syntax").toString(),
                        "definition", g.get("definition").toString());
            } else if ("text".equals(formatType)) {
                format = Map.of("type", "text");
            } else {
                throw new GatewayException("INVALID_REQUEST", "the format of custom tool " + c.get("name")
                        + " must be text or a grammar with syntax and definition");
            }
        } else if (c.get("format") != null) {
            throw new GatewayException("INVALID_REQUEST", "the format of custom tool " + c.get("name") + " must be an object");
        }
        return ToolDefinition.builder().name(c.get("name").toString())
                .description(c.get("description") == null ? null : c.get("description").toString())
                .custom(true).format(format).build();
    }

    /**
     * DTO {@code tool_calls} → internal {@link com.dvarahq.core.model.ToolCall}. A custom call's input travels as
     * the arguments {@code {"input": "..."}}, the form every provider can be given.
     */
    private static List<com.dvarahq.core.model.ToolCall> toInternalToolCalls(List<ToolCall> dtoCalls) {
        if (dtoCalls == null || dtoCalls.isEmpty()) return null;
        return dtoCalls.stream()
                .map(tc -> tc.getCustom() != null || "custom".equals(tc.getType())
                        ? com.dvarahq.core.model.ToolCall.builder()
                                .id(tc.getId())
                                .name(tc.getCustom() != null ? tc.getCustom().getName() : null)
                                .arguments(ToolDefinition.customArguments(tc.getCustom() != null ? tc.getCustom().getInput() : ""))
                                .build()
                        : com.dvarahq.core.model.ToolCall.builder()
                        .id(tc.getId())
                        .name(tc.getFunction() != null ? tc.getFunction().getName() : null)
                        .arguments(tc.getFunction() != null ? tc.getFunction().getArguments() : null)
                        .build())
                .toList();
    }

    /**
     * Overwrites {@code metadata.workspace_id} with the server-resolved workspace ID. Delegates to
     * {@link ChatExecutionService#injectResolvedWorkspace} — kept here as the tested entry point
     * (if the call site were dropped, the canary workspace-scope check would go blind).
     */
    static void injectResolvedWorkspace(ChatRequest request, String workspaceId) {
        ChatExecutionService.injectResolvedWorkspace(request, workspaceId);
    }

    static ResponseFormat parseResponseFormat(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) return null;

        Object typeObj = raw.get("type");
        if (typeObj == null) {
            throw new GatewayException("INVALID_REQUEST", "response_format.type is required");
        }
        String type = typeObj.toString();

        return switch (type) {
            case "text" -> new ResponseFormat.Text();
            case "json_object" -> new ResponseFormat.JsonObject();
            case "json_schema" -> parseJsonSchema(raw);
            default -> throw new GatewayException("INVALID_REQUEST",
                    "Unknown response_format type: " + type);
        };
    }

    @SuppressWarnings("unchecked")
    private static ResponseFormat.JsonSchema parseJsonSchema(Map<String, Object> raw) {
        Object jsonSchemaObj = raw.get("json_schema");
        if (jsonSchemaObj == null) {
            throw new GatewayException("INVALID_REQUEST",
                    "response_format.json_schema is required when type is json_schema");
        }
        if (!(jsonSchemaObj instanceof Map<?, ?> schemaMap)) {
            throw new GatewayException("INVALID_REQUEST",
                    "response_format.json_schema must be an object");
        }
        Map<String, Object> jsonSchema = (Map<String, Object>) schemaMap;

        String name = jsonSchema.get("name") != null ? jsonSchema.get("name").toString() : "response";
        Object schemaObj = jsonSchema.get("schema");
        if (schemaObj == null) {
            throw new GatewayException("INVALID_REQUEST",
                    "response_format.json_schema.schema is required");
        }
        if (!(schemaObj instanceof Map<?, ?>)) {
            throw new GatewayException("INVALID_REQUEST",
                    "response_format.json_schema.schema must be an object");
        }
        Map<String, Object> schema = (Map<String, Object>) schemaObj;
        boolean strict = Boolean.TRUE.equals(jsonSchema.get("strict"));

        return new ResponseFormat.JsonSchema(name, schema, strict);
    }

    /**
     * A message's content: a string, or OpenAI's array of {@code text} and {@code image_url} parts,
     * each parsed into its own content block rather than relayed as the array's Java rendering.
     */
    private static List<ContentBlock> toContentBlocks(Object content) {
        if (content instanceof String text) {
            return List.of(new ContentBlock.TextBlock(text));
        }
        if (content == null) {
            return List.of(new ContentBlock.TextBlock(""));
        }
        if (content instanceof List<?> parts) {
            List<ContentBlock> blocks = new java.util.ArrayList<>(parts.size());
            for (Object part : parts) {
                if (!(part instanceof java.util.Map<?, ?> p)) {
                    throw new GatewayException("INVALID_REQUEST", "content parts must be objects");
                }
                blocks.add(ChatInputs.chatPart(p));
            }
            return blocks;
        }
        throw new GatewayException("INVALID_REQUEST", "content must be a string or an array of content parts");
    }

    /** The names of the request's custom tools: their calls go back as custom calls. */
    static java.util.Set<String> customTools(ChatRequest request) {
        return request.getTools() == null ? java.util.Set.of() : request.getTools().stream()
                .filter(ToolDefinition::isCustom).map(ToolDefinition::getName)
                .collect(Collectors.toUnmodifiableSet());
    }

    private ChatCompletionResponse toExternal(ChatResponse resp, java.util.Set<String> customTools) {
        List<ChatCompletionResponse.Choice> choices = resp.getChoices().stream()
                .map(c -> ChatCompletionResponse.Choice.builder()
                        .index(c.getIndex())
                        .message(toExternalMessage(c.getMessage(), customTools))
                        .finishReason(c.getFinishReason())
                        .build())
                .toList();

        ChatCompletionResponse.Usage usage = ChatCompletionResponse.Usage.from(resp.getUsage());

        return ChatCompletionResponse.builder()
                .id(resp.getId())
                .object("chat.completion")
                .created(resp.getCreated())
                .model(resp.getModel())
                .choices(choices)
                .usage(usage)
                .build();
    }

    private Message toExternalMessage(MultimodalMessage msg, java.util.Set<String> customTools) {
        String text = msg.getContent() == null ? "" : msg.getContent().stream()
                .filter(b -> b instanceof ContentBlock.TextBlock)
                .map(b -> ((ContentBlock.TextBlock) b).text())
                .collect(Collectors.joining("\n"));
        Message.MessageBuilder builder = Message.builder().role(msg.getRole()).content(text);
        // relay the model's tool calls back to the client (OpenAI shape).
        if (msg.getToolCalls() != null && !msg.getToolCalls().isEmpty()) {
            builder.toolCalls(msg.getToolCalls().stream()
                    .map(tc -> customTools.contains(tc.getName())
                            ? ToolCall.builder().id(tc.getId()).type("custom")
                                    .custom(new ToolCall.CustomCall(tc.getName(), ToolDefinition.customInput(tc.getArguments())))
                                    .build()
                            : ToolCall.builder()
                                    .id(tc.getId())
                                    .type("function")
                                    .function(ToolCall.FunctionCall.builder()
                                            .name(tc.getName())
                                            .arguments(tc.getArguments())
                                            .build())
                                    .build())
                    .toList());
        }
        return builder.build();
    }

    private void addGatewayHeaders(ResponseEntity.BodyBuilder builder, ChatResponse response) {
        if (response.getGatewayHeaders() != null) {
            response.getGatewayHeaders().forEach(builder::header);
        }
    }


    /**
     * The last event of a stream a {@link com.dvarahq.core.filter.StreamStopCheck} ended: an error object
     * as OpenAI sends one mid-stream, {@code {"error":{"message","type","code","trace_id"}}}, with no
     * {@code [DONE]} after it, so a client does not take the partial answer for a whole one.
     */
    static String stopEvent(com.dvarahq.core.filter.StreamStopCheck.Stop stop, String traceId) throws Exception {
        return JsonMapper.instance().writeValueAsString(com.dvarahq.core.exception.ErrorEnvelope.body(
                "/v1/chat/completions", stop.status(), stop.message(), stop.code(), stop.type(), traceId, null));
    }

    /** Whether a stream failed because its usage could not be saved before its last event. */
    static boolean notRecorded(Exception failure) {
        return failure instanceof GatewayException ge
                && ChatExecutionService.USAGE_NOT_RECORDED.equals(ge.getCode());
    }

    /**
     * The last event of a stream whose usage could not be saved: an error object, as a stop sends one, with no
     * {@code [DONE]} after it.
     */
    static String notRecordedEvent(Exception failure, String traceId) throws Exception {
        return JsonMapper.instance().writeValueAsString(com.dvarahq.core.exception.ErrorEnvelope.body(
                "/v1/chat/completions", 500, failure.getMessage(), "usage_not_recorded", "gateway_error",
                traceId, null));
    }
}

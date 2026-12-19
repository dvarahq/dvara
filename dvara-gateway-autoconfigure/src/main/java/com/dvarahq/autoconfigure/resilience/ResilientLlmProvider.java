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
package com.dvarahq.autoconfigure.resilience;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.EmbeddingRequest;
import com.dvarahq.core.model.EmbeddingResponse;
import com.dvarahq.core.model.SseChunk;
import com.dvarahq.core.provider.LlmProvider;
import com.dvarahq.core.provider.ProviderCapabilities;
import com.dvarahq.providers.support.WorkspaceScope;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.timelimiter.TimeLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.util.Iterator;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;

public class ResilientLlmProvider implements LlmProvider {

    private static final Logger log = LoggerFactory.getLogger(ResilientLlmProvider.class);

    /**
     * Upstream provider calls are blocking HTTP that can run for seconds, so they must not run on
     * {@link java.util.concurrent.ForkJoinPool#commonPool()}, which is sized for CPU-bound work and
     * does not compensate for blocked workers: concurrent upstream calls on a small pod would
     * serialise through one thread. A virtual thread per call is the right shape for pure blocking
     * I/O, and the gateway already runs on them ({@code spring.threads.virtual.enabled=true}).
     *
     * <p>A call is submitted rather than run through {@code CompletableFuture.supplyAsync}: when the
     * time limiter gives up it cancels the future with interruption, and only a future from
     * {@code submit} passes that interrupt to the thread. A {@code CompletableFuture} ignores it, and
     * a timed-out call would go on retrying upstream after its caller had been told it failed.
     */
    private static final ExecutorService CALL_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    /**
     * The four policies a call runs under, swapped together. A call reads them once when it starts, so it keeps the
     * settings it started with; {@link #reconfigure} changes them for the calls after it.
     *
     * @param circuitBreakerSettings the resolved settings the breaker was built from, so a reconfiguration that does
     *                               not change them can keep the breaker and its state; null when unknown
     */
    public record Policies(CircuitBreaker circuitBreaker, Retry retry, TimeLimiter chatTimeLimiter,
                           TimeLimiter streamingTimeLimiter, Object circuitBreakerSettings) {
    }

    private final LlmProvider delegate;
    private volatile Policies policies;
    /** Run when a retried attempt is actually sent; null counts nothing. */
    private final Runnable retrySent;

    public ResilientLlmProvider(LlmProvider delegate,
                                CircuitBreaker circuitBreaker,
                                Retry retry,
                                TimeLimiter chatTimeLimiter,
                                TimeLimiter streamingTimeLimiter) {
        this(delegate, circuitBreaker, retry, chatTimeLimiter, streamingTimeLimiter, null);
    }

    public ResilientLlmProvider(LlmProvider delegate,
                                CircuitBreaker circuitBreaker,
                                Retry retry,
                                TimeLimiter chatTimeLimiter,
                                TimeLimiter streamingTimeLimiter,
                                Runnable retrySent) {
        this(delegate, new Policies(circuitBreaker, retry, chatTimeLimiter, streamingTimeLimiter, null), retrySent);
    }

    public ResilientLlmProvider(LlmProvider delegate, Policies policies, Runnable retrySent) {
        this.retrySent = retrySent;
        this.delegate = delegate;
        this.policies = policies;
    }

    /** The policies calls start under now. */
    public Policies policies() {
        return policies;
    }

    /**
     * Calls that start after this run under {@code next}; a call already running keeps the policies it started with.
     */
    public void reconfigure(Policies next) {
        this.policies = java.util.Objects.requireNonNull(next, "policies");
    }

    @Override
    public String name() {
        return delegate.name();
    }

    @Override
    public boolean supports(ChatRequest request) {
        return delegate.supports(request);
    }

    @Override
    public boolean supportsEmbedding(String model) {
        return delegate.supportsEmbedding(model);
    }

    @Override
    public boolean supportsModeration(String model) {
        return delegate.supportsModeration(model);
    }

    @Override
    public boolean supportsImageGeneration(String model) {
        return delegate.supportsImageGeneration(model);
    }

    @Override
    public boolean supportsImageEdit(String model) {
        return delegate.supportsImageEdit(model);
    }

    @Override
    public boolean supportsImageVariation(String model) {
        return delegate.supportsImageVariation(model);
    }

    @Override
    public boolean supportsRerank(String model) {
        return delegate.supportsRerank(model);
    }

    @Override
    public boolean supportsSpeech(String model) {
        return delegate.supportsSpeech(model);
    }

    @Override
    public com.dvarahq.core.model.SpeechResponse speech(com.dvarahq.core.model.SpeechRequest request) {
        // Retry covers opening the call; the audio stream itself is read once, by the caller, and never retried.
        // Billed per character, so it is only repeated when the first attempt never reached the provider.
        return executeWithResilience(() -> delegate.speech(request), false, true);
    }

    @Override
    public boolean supportsSearch(String model) {
        return delegate.supportsSearch(model);
    }

    @Override
    public com.dvarahq.core.model.SearchResponse search(com.dvarahq.core.model.SearchRequest request) {
        return executeWithResilience(() -> delegate.search(request), false);
    }

    @Override
    public boolean supportsVideoGeneration(String model) {
        return delegate.supportsVideoGeneration(model);
    }

    @Override
    public ProviderCapabilities capabilities() {
        return delegate.capabilities();
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        return executeWithResilience(() -> delegate.chat(request), false);
    }

    @Override
    public EmbeddingResponse embed(EmbeddingRequest request) {
        return executeWithResilience(() -> delegate.embed(request), false);
    }

    /** Not retried: a second start would make, and bill, a second video. */
    @Override
    public com.dvarahq.core.model.VideoJob createVideo(com.dvarahq.core.model.VideoRequest request) {
        return delegate.createVideo(request);
    }

    @Override
    public com.dvarahq.core.model.VideoJob getVideo(String model, String jobId) {
        return executeWithResilience(() -> delegate.getVideo(model, jobId), false);
    }

    /** Not retried: bytes may already have reached the caller. */
    @Override
    public void downloadVideo(String model, String jobId, String variant,
                              com.dvarahq.core.model.VideoContentSink sink) {
        delegate.downloadVideo(model, jobId, variant, sink);
    }

    @Override
    public com.dvarahq.core.model.VideoJob deleteVideo(String model, String jobId) {
        return executeWithResilience(() -> delegate.deleteVideo(model, jobId), false);
    }

    @Override
    public com.dvarahq.core.model.ModerationResponse moderate(com.dvarahq.core.model.ModerationRequest request) {
        return executeWithResilience(() -> delegate.moderate(request), false);
    }

    @Override
    public com.dvarahq.core.model.ImageResponse generateImages(com.dvarahq.core.model.ImageRequest request) {
        return executeWithResilience(() -> delegate.generateImages(request), false, true);
    }

    @Override
    public com.dvarahq.core.model.ImageResponse editImages(com.dvarahq.core.model.ImageRequest request) {
        return executeWithResilience(() -> delegate.editImages(request), false, true);
    }

    @Override
    public com.dvarahq.core.model.ImageResponse createImageVariations(com.dvarahq.core.model.ImageRequest request) {
        return executeWithResilience(() -> delegate.createImageVariations(request), false, true);
    }

    @Override
    public com.dvarahq.core.model.RerankResponse rerank(com.dvarahq.core.model.RerankRequest request) {
        return executeWithResilience(() -> delegate.rerank(request), false);
    }

    @Override
    public boolean supportsTranscription(String model) {
        return delegate.supportsTranscription(model);
    }

    @Override
    public com.dvarahq.core.model.TranscriptionResponse transcribe(com.dvarahq.core.model.TranscriptionRequest request) {
        return executeWithResilience(() -> delegate.transcribe(request), false, true);
    }

    @Override
    public boolean supportsDecisions(String model) {
        return delegate.supportsDecisions(model);
    }

    @Override
    public com.dvarahq.core.model.DecisionShape decisionShape(String model) {
        return delegate.decisionShape(model);
    }

    /** Billed in input tokens, as a chat call is, so retried as a chat call is. */
    @Override
    public com.dvarahq.core.model.DecisionResponse decide(com.dvarahq.core.model.DecisionRequest request) {
        return executeWithResilience(() -> delegate.decide(request), false);
    }

    @Override
    public boolean supportsOcr(String model) {
        return delegate.supportsOcr(model);
    }

    /** Billed per page, so retried only when the call never reached the provider, as an image is. */
    @Override
    public com.dvarahq.core.model.OcrResponse ocr(com.dvarahq.core.model.OcrRequest request) {
        return executeWithResilience(() -> delegate.ocr(request), false, true);
    }

    @Override
    public Iterator<SseChunk> streamChat(ChatRequest request) {
        // Retry wraps only the connection call, NOT iterator consumption
        return executeWithResilience(() -> delegate.streamChat(request), true);
    }

    @Override
    public boolean speaksAnthropicMessages() {
        return delegate.speaksAnthropicMessages();
    }

    @Override
    public boolean takesOpenAiTuning() {
        return delegate.takesOpenAiTuning();
    }

    @Override
    public boolean takesCustomTools() {
        return delegate.takesCustomTools();
    }

    @Override
    public boolean takesImagesInToolResults() {
        return delegate.takesImagesInToolResults();
    }

    @Override
    public boolean takesReasoningEffort() {
        return delegate.takesReasoningEffort();
    }

    @Override
    public boolean takesResponsesApi() {
        return delegate.takesResponsesApi();
    }

    @Override
    public boolean canDisableParallelToolCalls() {
        return delegate.canDisableParallelToolCalls();
    }

    @Override
    public int takesCacheMarkers(ChatRequest request) {
        return delegate.takesCacheMarkers(request);
    }

    /** A count calls no model, but it is still a call to the provider, so it is held to the same limits. */
    @Override
    public java.util.OptionalInt countInputTokens(ChatRequest request) {
        return executeWithResilience(() -> delegate.countInputTokens(request), false);
    }

    @Override
    public java.util.List<com.dvarahq.core.provider.ModelInfo> listModels() {
        return delegate.listModels();
    }

    // -------------------------------------------------------------------------
    // Batch API: delegated plainly, with no retry, no circuit breaker and no time limiter.
    //
    // The overrides are needed because this wrapper wraps every provider bean but the mock, and
    // the dispatcher picks a batch provider on capabilities().supportsBatch(), which this class
    // delegates. Without them the gate would say yes and the call would reach LlmProvider's
    // default, which throws.
    //
    // Plainly, because the chat policies are wrong here: uploadFile and createBatch are not
    // idempotent, so a retry submits the work twice and the provider bills it twice; and a batch is
    // asynchronous by construction, polled for minutes or hours, so a seconds-long time limiter
    // would refuse calls that are behaving as intended.
    // -------------------------------------------------------------------------

    @Override
    public String uploadFile(byte[] content, String filename, String purpose) {
        return delegate.uploadFile(content, filename, purpose);
    }

    @Override
    public String createBatch(String requestJson) {
        return delegate.createBatch(requestJson);
    }

    @Override
    public String getBatch(String batchId) {
        return delegate.getBatch(batchId);
    }

    @Override
    public String cancelBatch(String batchId) {
        return delegate.cancelBatch(batchId);
    }

    @Override
    public byte[] getFileContent(String fileId) {
        return delegate.getFileContent(fileId);
    }

    // Gemini context caches, plainly as well: creating one is not idempotent (a retry makes a second cache,
    // stored and billed by the hour), and the gateway records each cache it creates.

    @Override
    public boolean servesGeminiCachedContent() {
        return delegate.servesGeminiCachedContent();
    }

    @Override
    public String createCachedContent(String bodyJson) {
        return delegate.createCachedContent(bodyJson);
    }

    @Override
    public String getCachedContent(String name) {
        return delegate.getCachedContent(name);
    }

    @Override
    public String updateCachedContent(String name, String bodyJson, String updateMask) {
        return delegate.updateCachedContent(name, bodyJson, updateMask);
    }

    @Override
    public void deleteCachedContent(String name) {
        delegate.deleteCachedContent(name);
    }

    public LlmProvider getDelegate() {
        return delegate;
    }

    private <T> T executeWithResilience(Callable<T> callable, boolean streaming) {
        return executeWithResilience(callable, streaming, false);
    }

    /**
     * A failure of a call billed per job (an image, a transcription, speech, OCR) that must not be sent again: the
     * first attempt may have reached the provider, which then did, and billed, the work. Thrown inside the
     * retry, so the retry stops on it, and unwrapped before the caller sees the failure. The circuit breaker
     * sits inside it and still records the original failure.
     */
    static final class NotRepeated extends RuntimeException {
        NotRepeated(Throwable cause) {
            super(cause);
        }
    }

    /**
     * @param billedPerJob whether a repeat would make, and bill, the work again. Such a call is retried only
     *                     when the first attempt never reached the provider ({@link
     *                     ResilienceAutoConfiguration#neverReachedProvider}): its connection failed, or the
     *                     provider refused it with a 429 before doing anything.
     */
    private <T> T executeWithResilience(Callable<T> callable, boolean streaming, boolean billedPerJob) {
        // Read once: the whole call runs under the policies in force when it started.
        Policies p = policies;
        CircuitBreaker circuitBreaker = p.circuitBreaker();
        Retry retry = p.retry();
        TimeLimiter timeLimiter = streaming ? p.streamingTimeLimiter() : p.chatTimeLimiter();
        try {
            Callable<T> withCircuitBreaker = CircuitBreaker.decorateCallable(circuitBreaker, callable);
            // Checked before every attempt, outside the breaker: a call whose caller timed out must not
            // start another upstream request, and its cancellation is not a provider failure.
            int[] attempts = {0};
            Callable<T> attempt = () -> {
                if (Thread.currentThread().isInterrupted()) {
                    throw new CancellationException("Provider " + delegate.name() + " call was cancelled");
                }
                // A retry is counted when it is sent. Counting when one was scheduled also counted the
                // retry a timeout cancelled during its backoff, which never reached the provider.
                if (attempts[0]++ > 0 && retrySent != null) {
                    retrySent.run();
                }
                try {
                    return withCircuitBreaker.call();
                } catch (Exception e) {
                    if (billedPerJob && ResilienceAutoConfiguration.isRetryable(e)
                            && !ResilienceAutoConfiguration.neverReachedProvider(e)) {
                        throw new NotRepeated(e);
                    }
                    throw e;
                }
            };
            Callable<T> withRetry = Retry.decorateCallable(retry, attempt);

            // The upstream call runs on CALL_EXECUTOR, a different thread from the request thread.
            // RequestContextHolder is a ThreadLocal, so without an explicit copy the call would see
            // no request attributes, CredentialInterceptor.resolveWorkspaceId() would return null,
            // and workspace-scoped credential resolution would silently fall through to the
            // installation-wide credential. The attributes are captured here and restored inside
            // the task, with a reset in finally so they do not leak into the thread's next task.
            final RequestAttributes capturedAttrs = RequestContextHolder.getRequestAttributes();

            // The workspace has to be carried separately, and this is why. The attributes above are
            // a reference: on a streamed call the request they point at has already finished by the
            // time this task runs, so credential selection could no longer ask it who the caller
            // was. The workspace itself is a plain value and survives the trip, so it is read here —
            // on the thread that still knows — and put back on the thread doing the work.
            final String capturedWorkspace = WorkspaceScope.current();

            // TimeLimiter wraps a Future-based call; see CALL_EXECUTOR for why it is submitted
            var future = CALL_EXECUTOR.submit(() -> {
                final boolean attrsInjected = capturedAttrs != null;
                if (attrsInjected) {
                    RequestContextHolder.setRequestAttributes(capturedAttrs);
                }
                try {
                    return WorkspaceScope.callWith(capturedWorkspace, withRetry);
                } finally {
                    if (attrsInjected) {
                        RequestContextHolder.resetRequestAttributes();
                    }
                }
            });

            return timeLimiter.executeFutureSupplier(() -> future);
        } catch (NotRepeated e) {
            Throwable cause = e.getCause();
            if (cause instanceof GatewayException ge) {
                throw ge;
            }
            throw new GatewayException("PROVIDER_ERROR", failed(cause), cause);
        } catch (CallNotPermittedException e) {
            log.warn("Circuit breaker OPEN for provider [{}]: too many recent failures, "
                    + "requests are blocked until the provider recovers. {}", delegate.name(), e.getMessage());
            throw new GatewayException("PROVIDER_CIRCUIT_OPEN",
                    "Provider " + delegate.name() + " is temporarily unavailable — "
                    + "too many recent requests failed, so new requests are paused. "
                    + "This usually resolves automatically after a short cooldown. "
                    + "If it persists, check your provider API key and account status.");
        } catch (GatewayException e) {
            throw e;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() instanceof NotRepeated nr ? nr.getCause() : e.getCause();
            if (cause instanceof GatewayException ge) {
                throw ge;
            }
            throw new GatewayException("PROVIDER_ERROR", failed(cause), cause);
        } catch (TimeoutException e) {
            throw new GatewayException("PROVIDER_ERROR",
                    "Provider " + delegate.name() + " call timed out", e);
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new GatewayException("PROVIDER_ERROR", failed(e), e);
        }
    }

    /**
     * The caller's sentence for a failure the provider adapter did not describe itself. The library's
     * own text is logged, never returned: it can name an internal upstream address, or be a
     * null-pointer message that says nothing to the caller.
     */
    private String failed(Throwable cause) {
        log.warn("Provider [{}] call failed: {}: {}", delegate.name(),
                cause == null ? "unknown" : cause.getClass().getSimpleName(),
                cause == null ? "" : cause.getMessage());
        for (Throwable t = cause; t != null; t = t.getCause()) {
            if (t instanceof java.io.IOException
                    || t instanceof org.springframework.web.client.ResourceAccessException) {
                return "Provider " + delegate.name() + " could not be reached";
            }
        }
        return "Provider " + delegate.name() + " call failed unexpectedly";
    }
}
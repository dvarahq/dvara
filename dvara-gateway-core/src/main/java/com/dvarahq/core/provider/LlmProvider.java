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
package com.dvarahq.core.provider;

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.EmbeddingRequest;
import com.dvarahq.core.model.EmbeddingResponse;
import com.dvarahq.core.model.ImageRequest;
import com.dvarahq.core.model.ImageResponse;
import com.dvarahq.core.model.ModerationRequest;
import com.dvarahq.core.model.ModerationResponse;
import com.dvarahq.core.model.RerankRequest;
import com.dvarahq.core.model.RerankResponse;
import com.dvarahq.core.model.SearchRequest;
import com.dvarahq.core.model.SearchResponse;
import com.dvarahq.core.model.SpeechRequest;
import com.dvarahq.core.model.SpeechResponse;
import com.dvarahq.core.model.SseChunk;
import com.dvarahq.core.model.TranscriptionRequest;
import com.dvarahq.core.model.TranscriptionResponse;
import com.dvarahq.core.model.VideoContentSink;
import com.dvarahq.core.model.VideoJob;
import com.dvarahq.core.model.VideoRequest;

import java.util.Iterator;
import java.util.List;

/**
 * A provider adapter: one per provider, with its own client and its own mapping to and from the provider's API.
 *
 * <h2>Calls besides chat</h2>
 * Embeddings, moderation, images, rerank, speech, transcription, search, video, OCR and decisions ({@link ProviderOperation}) all
 * follow one contract.
 * <ul>
 *   <li><b>Declaration.</b> Each has a {@code supports...(String model)} method, false by default, and an
 *       operation method that by default throws {@link UnsupportedOperationException}. An adapter overrides both or
 *       neither. The declaration is per model, because a provider serves only some of its models for each call; the
 *       dispatcher sends the call to the first provider that says yes, and {@code /v1/models} shows the answer.
 *       {@link ProviderCapabilities} describes chat only.</li>
 *   <li><b>Types.</b> The request and response types are in {@code com.dvarahq.core.model}. A field a model does
 *       not take is null, and the adapter sends only the fields that are set.</li>
 *   <li><b>Errors.</b> An error from the provider becomes a {@code GatewayException} carrying the provider's HTTP
 *       status. A field the provider cannot honour is refused with {@code UNSUPPORTED_CAPABILITY}, and a value it
 *       does not take with {@code INVALID_REQUEST}; neither is dropped without a word. A job the provider no longer
 *       holds is {@code VIDEO_NOT_FOUND}.</li>
 *   <li><b>No fallback.</b> Only embeddings fall back to another provider. For the others, another provider's
 *       answer is a different answer at a different price, not a retry of the same call.</li>
 *   <li><b>Usage.</b> The adapter puts on the response what the provider reported: tokens, images and their size
 *       and quality, seconds of audio, search units, seconds and resolution of video. It never builds a usage record
 *       itself. The endpoint turns these into {@code UsageUnits}, and measures what the provider did not report,
 *       such as the characters a speech call spoke.</li>
 *   <li><b>Streamed audio.</b> {@link #speech} returns the audio still open, as {@link SpeechResponse}; the caller
 *       reads it as it arrives and closes it. Only opening the call may be retried.</li>
 *   <li><b>Jobs.</b> A call that runs on the provider for minutes is a job: {@link #createVideo} starts it and
 *       answers with the provider's job id, {@link #getVideo} reads its status, {@link #downloadVideo} writes its
 *       content and {@link #deleteVideo} removes it. The gateway remembers which provider holds a job, never the
 *       content. Starting a job and reading its content are never retried. A new kind of job follows the same four
 *       calls.</li>
 * </ul>
 */
public interface LlmProvider {

    String name();

    boolean supports(ChatRequest request);

    ChatResponse chat(ChatRequest request);

    default boolean supportsEmbedding(String model) {
        return false;
    }

    default EmbeddingResponse embed(EmbeddingRequest request) {
        throw new UnsupportedOperationException("Embedding not supported by provider: " + name());
    }

    /** Whether this provider serves {@code model} on its moderation endpoint. */
    default boolean supportsModeration(String model) {
        return false;
    }

    default ModerationResponse moderate(ModerationRequest request) {
        throw new UnsupportedOperationException("Moderation not supported by provider: " + name());
    }

    /** Whether this provider generates images with {@code model}. */
    default boolean supportsImageGeneration(String model) {
        return false;
    }

    default ImageResponse generateImages(ImageRequest request) {
        throw new UnsupportedOperationException("Image generation not supported by provider: " + name());
    }

    /** Whether this provider edits images with {@code model}. */
    default boolean supportsImageEdit(String model) {
        return false;
    }

    default ImageResponse editImages(ImageRequest request) {
        throw new UnsupportedOperationException("Image edits not supported by provider: " + name());
    }

    /** Whether this provider makes variations of an image with {@code model}. */
    default boolean supportsImageVariation(String model) {
        return false;
    }

    default ImageResponse createImageVariations(ImageRequest request) {
        throw new UnsupportedOperationException("Image variations not supported by provider: " + name());
    }

    /** Whether this provider serves {@code model} on its rerank endpoint. */
    default boolean supportsRerank(String model) {
        return false;
    }

    default RerankResponse rerank(RerankRequest request) {
        throw new UnsupportedOperationException("Rerank not supported by provider: " + name());
    }

    /** Whether this provider speaks text with {@code model}. */
    default boolean supportsSpeech(String model) {
        return false;
    }

    /** Speech for {@code request}, as a stream the caller reads and then closes. */
    default SpeechResponse speech(SpeechRequest request) {
        throw new UnsupportedOperationException("Speech not supported by provider: " + name());
    }

    /** Whether this provider transcribes speech with {@code model}. */
    default boolean supportsTranscription(String model) {
        return false;
    }

    default TranscriptionResponse transcribe(TranscriptionRequest request) {
        throw new UnsupportedOperationException("Transcription not supported by provider: " + name());
    }

    /** Whether this provider searches the web with {@code model}. */
    default boolean supportsSearch(String model) {
        return false;
    }

    /** The results of a web search for {@code request}. */
    default SearchResponse search(SearchRequest request) {
        throw new UnsupportedOperationException("Search not supported by provider: " + name());
    }

    /** Whether this provider reads documents and images with {@code model}. */
    default boolean supportsOcr(String model) {
        return false;
    }

    /** The text of a document or an image, page by page, as {@code model} read it. */
    default com.dvarahq.core.model.OcrResponse ocr(com.dvarahq.core.model.OcrRequest request) {
        throw new UnsupportedOperationException("OCR not supported by provider: " + name());
    }

    /** Whether this provider answers questions about a state with the decision model {@code model}. */
    default boolean supportsDecisions(String model) {
        return false;
    }

    /**
     * The shape of body the decision model {@code model} takes: System One's {@code state} and {@code questions}, or
     * OpenAI's {@code input} and list of {@code questions}. A call in the other shape is refused before it is sent.
     */
    default com.dvarahq.core.model.DecisionShape decisionShape(String model) {
        return com.dvarahq.core.model.DecisionShape.SYSTEM_ONE;
    }

    /** The answers {@code model} gives to the request's questions about its state, with the tokens it counted. */
    default com.dvarahq.core.model.DecisionResponse decide(com.dvarahq.core.model.DecisionRequest request) {
        throw new UnsupportedOperationException("Decisions not supported by provider: " + name());
    }

    /** Whether this provider makes videos with {@code model}. */
    default boolean supportsVideoGeneration(String model) {
        return false;
    }

    /** Starts a video job; the answer carries the provider's job id and its first status. */
    default VideoJob createVideo(VideoRequest request) {
        throw new UnsupportedOperationException("Video generation not supported by provider: " + name());
    }

    /** The job as it stands now. {@code model} is the one the job was started with. */
    default VideoJob getVideo(String model, String jobId) {
        throw new UnsupportedOperationException("Video generation not supported by provider: " + name());
    }

    /**
     * Writes a finished job's content to {@code sink}. {@code variant} is {@code video}, {@code thumbnail} or
     * {@code spritesheet}; null means the video.
     */
    default void downloadVideo(String model, String jobId, String variant, VideoContentSink sink) {
        throw new UnsupportedOperationException("Video generation not supported by provider: " + name());
    }

    /** Deletes the job and its content on the provider. */
    default VideoJob deleteVideo(String model, String jobId) {
        throw new UnsupportedOperationException("Video generation not supported by provider: " + name());
    }

    default Iterator<SseChunk> streamChat(ChatRequest request) {
        throw new UnsupportedOperationException("Streaming not supported by provider: " + name());
    }

    // -------------------------------------------------------------------------
    // Batch API — OpenAI-style /files + /batches. Providers that expose a batch
    // surface override these; the defaults throw so a non-batch provider selected
    // in error fails loudly. The routing gate is ProviderDispatcher's
    // capabilities().supportsBatch() filter. OpenAI and Azure relay the bodies
    // verbatim; a provider with another batch API (Anthropic, Gemini) translates
    // to and from OpenAI's shapes, so the surface always sees OpenAI's file and
    // batch objects and OpenAI's output lines, which is what it meters from.
    // -------------------------------------------------------------------------

    /**
     * Uploads a (JSONL) input file to the provider's Files API. Returns the raw provider response
     * JSON (carrying the file {@code id} a subsequent batch references).
     */
    default String uploadFile(byte[] content, String filename, String purpose) {
        throw new UnsupportedOperationException("File upload not supported by provider: " + name());
    }

    /** Submits a batch job. {@code requestJson} + the returned body are relayed verbatim. */
    default String createBatch(String requestJson) {
        throw new UnsupportedOperationException("Batch API not supported by provider: " + name());
    }

    /** Retrieves a batch job's status/object as raw provider JSON (poll path). */
    default String getBatch(String batchId) {
        throw new UnsupportedOperationException("Batch API not supported by provider: " + name());
    }

    /**
     * Asks the provider to stop an in-progress batch and returns its batch object, verbatim.
     *
     * <p>Cancelling does not undo what already ran: the provider bills the requests that completed
     * and leaves them in the output file, so a cancelled batch can still owe money. The caller
     * settles it the same way it settles any other terminal status.
     */
    default String cancelBatch(String batchId) {
        throw new UnsupportedOperationException("Batch cancel not supported by provider: " + name());
    }

    /** Downloads a file's raw content, such as a completed batch's output/error JSONL. */
    default byte[] getFileContent(String fileId) {
        throw new UnsupportedOperationException("File download not supported by provider: " + name());
    }

    // -------------------------------------------------------------------------
    // Gemini context caches: Google's cachedContents API. Only a provider for Gemini's own API (Google AI)
    // serves them; the defaults throw. The bodies and the returned objects are Google's JSON, relayed as they
    // are. A name is Google's, such as cachedContents/abc123.
    // -------------------------------------------------------------------------

    /** Whether this provider serves Gemini's context caches ({@code cachedContents}). */
    default boolean servesGeminiCachedContent() {
        return false;
    }

    /** Creates a context cache from {@code bodyJson} and returns Google's {@code CachedContent} object. */
    default String createCachedContent(String bodyJson) {
        throw new UnsupportedOperationException("Context caches not supported by provider: " + name());
    }

    /** Google's {@code CachedContent} object for the cache with this name. */
    default String getCachedContent(String name) {
        throw new UnsupportedOperationException("Context caches not supported by provider: " + name());
    }

    /**
     * Changes a cache's expiry ({@code ttl} or {@code expireTime} in {@code bodyJson}) and returns Google's
     * {@code CachedContent} object.
     *
     * @param updateMask the fields to change, such as {@code ttl}
     */
    default String updateCachedContent(String name, String bodyJson, String updateMask) {
        throw new UnsupportedOperationException("Context caches not supported by provider: " + name());
    }

    /** Deletes the cache with this name. */
    default void deleteCachedContent(String name) {
        throw new UnsupportedOperationException("Context caches not supported by provider: " + name());
    }

    ProviderCapabilities capabilities();

    /**
     * Whether this provider speaks Anthropic's Messages API, so that what only that API has (extended
     * thinking and its signed blocks, the {@code anthropic-beta} header, fields the gateway does not model)
     * can be sent on unchanged. A provider that does not is never given a request that needs it.
     */
    default boolean speaksAnthropicMessages() {
        return false;
    }

    /**
     * How many of the caller's prompt cache markers ({@link ChatRequest#cacheMarkers()}) this provider puts in the
     * body it sends for this request: its own marker at each place, as many as the model allows, the last ones
     * kept. Zero when the model has no prompt cache this provider can mark, and the markers are left out.
     */
    default int takesCacheMarkers(ChatRequest request) {
        return 0;
    }

    /**
     * Whether this provider takes OpenAI's tuning fields: reasoning effort, verbosity, the prompt cache key and
     * a function tool's {@code strict}. A provider that does not is not sent them.
     */
    default boolean takesOpenAiTuning() {
        return false;
    }

    /**
     * Whether this provider takes custom tools as they are. A provider that does not is given each one as a
     * function with one string argument ({@link com.dvarahq.core.model.ToolDefinition#asFunction()}).
     */
    default boolean takesCustomTools() {
        return false;
    }

    /**
     * Whether this provider takes images inside a tool result. A provider that does not is given them in a
     * user message after the tool results.
     */
    default boolean takesImagesInToolResults() {
        return false;
    }

    /**
     * Whether this provider takes OpenAI's {@code reasoning_effort}. A provider that does not is not sent it, and
     * that is logged.
     */
    default boolean takesReasoningEffort() {
        return takesOpenAiTuning();
    }

    /** Whether this provider has OpenAI's Responses API, so a Responses API request can be sent to it as it came. */
    default boolean takesResponsesApi() {
        return false;
    }

    /** Whether this provider can be asked for at most one tool call per turn. */
    default boolean canDisableParallelToolCalls() {
        return false;
    }

    /**
     * The request's input tokens as this provider counts them, without calling a model, or empty when the
     * provider has no way to count; the caller then estimates.
     */
    default java.util.OptionalInt countInputTokens(ChatRequest request) {
        return java.util.OptionalInt.empty();
    }

    /**
     * Lists models available from this provider by querying the provider's API.
     * Returns an empty list by default (providers that don't support model listing).
     */
    default List<ModelInfo> listModels() {
        return List.of();
    }
}
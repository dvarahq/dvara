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

/**
 * The calls a provider may serve besides chat, each named once: the endpoint that takes it, the operation name its
 * telemetry carries, and the {@link LlmProvider} method that says whether a provider serves a given model for it.
 *
 * <p>A provider declares each one per model, not per provider, because one provider serves only some of its models
 * for each. {@link #servedBy} is that declaration; the dispatcher picks a provider with it and {@code /v1/models}
 * shows it. See {@link LlmProvider} for the rest of the contract each operation follows.
 */
public enum ProviderOperation {

    /** {@code /v1/embeddings}, metered in tokens. The only one with a fallback to another provider. */
    EMBEDDINGS("/v1/embeddings", "embeddings"),
    /** {@code /v1/moderations}. The provider reports no usage, so nothing is metered. */
    MODERATION("/v1/moderations", "moderations"),
    /** {@code /v1/images/generations}, metered in images, with their size and quality. */
    IMAGE_GENERATION("/v1/images/generations", "image_generation"),
    /** {@code /v1/images/edits}, metered in images and the input tokens that encoded the caller's images. */
    IMAGE_EDIT("/v1/images/edits", "image_edit"),
    /** {@code /v1/images/variations}, metered in images. */
    IMAGE_VARIATION("/v1/images/variations", "image_variation"),
    /** {@code /v1/rerank}, metered in searches. */
    RERANK("/v1/rerank", "rerank"),
    /** {@code /v1/audio/speech}, a stream of audio, metered in characters spoken. */
    SPEECH("/v1/audio/speech", "text_to_speech"),
    /** {@code /v1/audio/transcriptions}, metered in seconds of input audio. */
    TRANSCRIPTION("/v1/audio/transcriptions", "transcription"),
    /** {@code /v1/search}, metered in searches. */
    SEARCH("/v1/search", "search"),
    /** {@code /v1/videos}, a job on the provider, metered once in seconds of video when it completes. */
    VIDEO_GENERATION("/v1/videos", "video_generation"),
    /** {@code /v1/ocr}, a document or an image read as markdown, metered in pages. */
    OCR("/v1/ocr", "ocr"),
    /**
     * {@code /v1/decisions} (also served at {@code /v1/systemone}), a decision model's answers to questions about a
     * state, metered in input tokens.
     */
    DECISIONS("/v1/decisions", "decisions");

    private final String endpoint;
    private final String operationName;

    ProviderOperation(String endpoint, String operationName) {
        this.endpoint = endpoint;
        this.operationName = operationName;
    }

    /** The gateway endpoint that takes this call. */
    public String endpoint() {
        return endpoint;
    }

    /** The operation name the call's telemetry carries, such as {@code text_to_speech}. */
    public String operationName() {
        return operationName;
    }

    /** Whether {@code provider} serves {@code model} for this call, as its own {@code supports...} method says. */
    public boolean servedBy(LlmProvider provider, String model) {
        return switch (this) {
            case EMBEDDINGS -> provider.supportsEmbedding(model);
            case MODERATION -> provider.supportsModeration(model);
            case IMAGE_GENERATION -> provider.supportsImageGeneration(model);
            case IMAGE_EDIT -> provider.supportsImageEdit(model);
            case IMAGE_VARIATION -> provider.supportsImageVariation(model);
            case RERANK -> provider.supportsRerank(model);
            case SPEECH -> provider.supportsSpeech(model);
            case TRANSCRIPTION -> provider.supportsTranscription(model);
            case SEARCH -> provider.supportsSearch(model);
            case VIDEO_GENERATION -> provider.supportsVideoGeneration(model);
            case OCR -> provider.supportsOcr(model);
            case DECISIONS -> provider.supportsDecisions(model);
        };
    }
}

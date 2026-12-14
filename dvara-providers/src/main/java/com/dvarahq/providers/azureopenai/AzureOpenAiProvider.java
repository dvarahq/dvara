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
package com.dvarahq.providers.azureopenai;

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ImageRequest;
import com.dvarahq.core.model.ImageResponse;
import com.dvarahq.core.model.SpeechRequest;
import com.dvarahq.core.model.SpeechResponse;
import com.dvarahq.core.provider.ProviderCapabilities;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.providers.openai.AbstractOpenAiCompatibleProvider;
import com.dvarahq.providers.openai.OpenAiTokenLimit;
import com.dvarahq.providers.support.CredentialInterceptor;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.function.Function;

/**
 * Azure OpenAI provider. Same wire format as OpenAI but two distinct shape
 * differences:
 *
 * <ul>
 *   <li>The chat endpoint embeds the deployment name and API version in the
 *       URL: {@code /deployments/{deployment}/chat/completions?api-version=...}.
 *       The {@code model} field is the deployment name and lives in the URL,
 *       not in the body.</li>
 *   <li>Auth uses a custom {@code api-key} header instead of
 *       {@code Authorization: Bearer}, unless the provider signs in with Microsoft Entra ID
 *       ({@link EntraIdTokens}), which sends a Bearer token and no key.</li>
 * </ul>
 *
 * <p>Both differences are encoded as overrides on
 * {@link AbstractOpenAiCompatibleProvider}: the URL via {@link #chatUri()} +
 * {@link #chatUriVars(ChatRequest)}, the model-in-body suppression via
 * {@link #includeModelInBody()}, and the auth header via the
 * {@link CredentialInterceptor} configured on the {@link RestClient}.
 *
 * <p>Embeddings are not supported. {@code listModels} calls Azure's catalogue endpoint with the
 * API version and prefixes each ID with {@code azure/} so it matches the routing prefix.
 */
public class AzureOpenAiProvider extends AbstractOpenAiCompatibleProvider {

    private static final String API_VERSION = "2024-10-21";
    private static final String MODEL_PREFIX = "azure/";
    /**
     * The Images API takes a newer version than chat: gpt-image deployments are served from 2025-04-01-preview
     * (https://learn.microsoft.com/en-us/azure/ai-foundry/openai/how-to/dall-e).
     */
    private static final String IMAGES_API_VERSION = "2025-04-01-preview";
    /**
     * The speech API takes a newer version than chat: gpt-4o-mini-tts deployments are served from
     * 2025-03-01-preview (https://learn.microsoft.com/en-us/azure/ai-foundry/openai/text-to-speech-quickstart).
     */
    private static final String SPEECH_API_VERSION = "2025-03-01-preview";

    public AzureOpenAiProvider(SecretProvider secretProvider, String baseUrl, RestClient.Builder builder) {
        super("azure-openai", builder
                .baseUrl(baseUrl)
                .requestInterceptor(new CredentialInterceptor(
                        secretProvider, "provider.azure-openai.api-key",
                        "api-key", Function.identity()))
                .build());
    }

    public AzureOpenAiProvider(SecretProvider secretProvider, String baseUrl) {
        this(secretProvider, baseUrl, RestClient.builder());
    }

    /**
     * Azure OpenAI signed in with Microsoft Entra ID instead of an {@code api-key}: each request carries
     * {@code Authorization: Bearer} with a token from {@code tokens}.
     */
    public AzureOpenAiProvider(EntraIdTokens tokens, String baseUrl, RestClient.Builder builder) {
        super("azure-openai", builder
                .baseUrl(baseUrl)
                .requestInterceptor(new EntraIdInterceptor(tokens))
                .build());
    }

    /** Package-private constructor for unit tests. Accepts a pre-configured {@link RestClient}. */
    AzureOpenAiProvider(RestClient restClient) {
        super("azure-openai", restClient);
    }

    /**
     * The {@code api-version} sent with a Responses API call, or null for none. Azure's v1 path,
     * {@code /openai/v1/responses}, takes the deployment as the body's {@code model} and needs no version
     * (https://learn.microsoft.com/en-us/azure/ai-foundry/openai/how-to/responses); a version such as
     * {@code preview} turns on features Azure has not made general yet.
     */
    private String responsesApiVersion;

    public AzureOpenAiProvider responsesApiVersion(String version) {
        this.responsesApiVersion = version == null || version.isBlank() ? null : version.trim();
        return this;
    }

    /** Relative to the configured base URL, which ends in {@code /openai}. */
    @Override
    protected String responsesUri() {
        return responsesApiVersion == null ? "/v1/responses" : "/v1/responses?api-version={apiVersion}";
    }

    @Override
    protected Object[] responsesUriVars(ChatRequest request) {
        return responsesApiVersion == null ? new Object[0] : new Object[] { responsesApiVersion };
    }

    /**
     * Sent as the client sent it; where the deployment or API version does not take it, Azure's own refusal
     * reaches the client.
     */
    @Override
    public boolean takesReasoningEffort() {
        return true;
    }

    /** On Azure the body's model is the deployment. */
    @Override
    protected String responsesModel(ChatRequest request) {
        return extractDeployment(request.getModel());
    }

    // -------------------------------------------------------------------------
    // Override points — Azure-shaped URI + model-in-URL behaviour
    // -------------------------------------------------------------------------

    @Override
    protected String upstreamLabel() {
        return "Azure OpenAI";
    }

    @Override
    protected String chatUri() {
        return "/deployments/{deployment}/chat/completions?api-version={apiVersion}";
    }

    @Override
    protected Object[] chatUriVars(ChatRequest request) {
        return new Object[] { extractDeployment(request.getModel()), API_VERSION };
    }

    @Override
    protected boolean includeModelInBody() {
        // Azure expects the deployment in the URL path; including a `model`
        // field in the body is rejected by the upstream as a validation error.
        return false;
    }

    @Override
    protected String maxTokensField(ChatRequest request) {
        // Azure's reasoning deployments refuse max_tokens as OpenAI's do. The model here is the
        // deployment name, so the rule holds when a deployment is named after its model.
        return OpenAiTokenLimit.fieldFor(request.getModel());
    }

    // Batch API: Azure's Files + Batches endpoints are resource-scoped
    // (not deployment-scoped like chat) and carry the api-version query.

    @Override
    protected String filesUri() {
        return "/files?api-version=" + API_VERSION;
    }

    @Override
    protected String batchesUri() {
        return "/batches?api-version=" + API_VERSION;
    }

    @Override
    protected String batchUri() {
        return "/batches/{batchId}?api-version=" + API_VERSION;
    }

    @Override
    protected String fileContentUri() {
        return "/files/{fileId}/content?api-version=" + API_VERSION;
    }

    // -------------------------------------------------------------------------
    // Images: a deployment named after an OpenAI image model, as azure/<deployment>
    // -------------------------------------------------------------------------

    /**
     * An {@code azure/} model whose deployment is named after a gpt-image or DALL·E model. Azure names deployments
     * freely, so this holds only when a deployment is named after its model, as the token limit rule assumes.
     */
    @Override
    public boolean supportsImageGeneration(String model) {
        return model != null && model.startsWith(MODEL_PREFIX) && isOpenAiImageModel(extractDeployment(model));
    }

    @Override
    public ImageResponse generateImages(ImageRequest request) {
        return openAiImageGeneration(request);
    }

    /** Azure edits with gpt-image deployments. It serves no variations, so those stay refused. */
    @Override
    public boolean supportsImageEdit(String model) {
        return model != null && model.startsWith(MODEL_PREFIX) && extractDeployment(model).startsWith("gpt-image");
    }

    @Override
    public ImageResponse editImages(ImageRequest request) {
        return openAiImageEdit(request);
    }

    @Override
    protected String imagesUri(String operation) {
        return "/deployments/{deployment}/images/" + operation + "?api-version={apiVersion}";
    }

    @Override
    protected Object[] imagesUriVars(String model) {
        return new Object[] { extractDeployment(model), IMAGES_API_VERSION };
    }

    // -------------------------------------------------------------------------
    // Speech: a deployment named after an OpenAI speech model, as azure/<deployment>
    // -------------------------------------------------------------------------

    /**
     * An {@code azure/} model whose deployment is named after tts-1, tts-1-hd or a gpt-*-tts model. Azure names
     * deployments freely, so this holds only when a deployment is named after its model.
     */
    @Override
    public boolean supportsSpeech(String model) {
        return model != null && model.startsWith(MODEL_PREFIX) && isOpenAiSpeechModel(extractDeployment(model));
    }

    @Override
    public SpeechResponse speech(SpeechRequest request) {
        return openAiSpeech(request);
    }

    @Override
    protected String speechUri() {
        return "/deployments/{deployment}/audio/speech?api-version={apiVersion}";
    }

    @Override
    protected Object[] speechUriVars(String model) {
        return new Object[] { extractDeployment(model), SPEECH_API_VERSION };
    }

    // -------------------------------------------------------------------------
    // Videos: a deployment named after a Sora model, as azure/<deployment>, on Azure's v1 API
    // -------------------------------------------------------------------------

    /**
     * An {@code azure/} model whose deployment is named after a Sora model. Azure serves video on its v1 API, at
     * {@code /openai/v1/videos} with the deployment as the body's model, as for the Responses API.
     */
    @Override
    public boolean supportsVideoGeneration(String model) {
        return model != null && model.startsWith(MODEL_PREFIX) && isOpenAiVideoModel(extractDeployment(model));
    }

    @Override
    public com.dvarahq.core.model.VideoJob createVideo(com.dvarahq.core.model.VideoRequest request) {
        return openAiCreateVideo(request);
    }

    @Override
    public com.dvarahq.core.model.VideoJob getVideo(String model, String jobId) {
        return openAiGetVideo(jobId);
    }

    @Override
    public void downloadVideo(String model, String jobId, String variant,
                              com.dvarahq.core.model.VideoContentSink sink) {
        openAiDownloadVideo(jobId, variant, sink);
    }

    @Override
    public com.dvarahq.core.model.VideoJob deleteVideo(String model, String jobId) {
        return openAiDeleteVideo(jobId);
    }

    /** Relative to the configured base URL, which ends in {@code /openai}. */
    @Override
    protected String videosUri() {
        return "/v1/videos";
    }

    @Override
    protected String videosModel(String model) {
        return extractDeployment(model);
    }

    // -------------------------------------------------------------------------
    // Capabilities / routing
    // -------------------------------------------------------------------------

    @Override
    public ProviderCapabilities capabilities() {
        // Full form: supportsBatch=true — Azure OpenAI exposes /files + /batches — and streamed tool calls.
        return new ProviderCapabilities(true, true, true, true, true, true, true, 128_000);
    }

    @Override
    protected List<String> modelPrefixes() {
        return List.of(MODEL_PREFIX);
    }

    @Override
    public java.util.List<com.dvarahq.core.provider.ModelInfo> listModels() {
        OaiCompatModelList response = restClient.get()
                .uri("/models?api-version={apiVersion}", API_VERSION)
                .retrieve()
                .body(OaiCompatModelList.class);
        if (response == null || response.data == null) return List.of();
        return response.data.stream()
                .map(m -> new com.dvarahq.core.provider.ModelInfo(
                        MODEL_PREFIX + m.id, m.ownedBy != null ? m.ownedBy : "azure", m.created))
                .toList();
    }

    // -------------------------------------------------------------------------
    // Speech to text: a deployment named after an OpenAI speech model, as azure/<deployment>
    // -------------------------------------------------------------------------

    /**
     * The Audio API version: the gpt-4o transcription deployments are served from 2025-03-01-preview
     * (https://learn.microsoft.com/en-us/azure/ai-foundry/openai/whisper-quickstart).
     */
    private static final String AUDIO_API_VERSION = "2025-03-01-preview";

    /**
     * An {@code azure/} model whose deployment is named after whisper or a gpt-4o transcription model. Azure names
     * deployments freely, so this holds only when a deployment is named after its model.
     */
    @Override
    public boolean supportsTranscription(String model) {
        return model != null && model.startsWith(MODEL_PREFIX) && isOpenAiTranscriptionModel(extractDeployment(model));
    }

    @Override
    public com.dvarahq.core.model.TranscriptionResponse transcribe(com.dvarahq.core.model.TranscriptionRequest request) {
        return openAiTranscription(request);
    }

    @Override
    protected String transcriptionsUri() {
        return "/deployments/{deployment}/audio/transcriptions?api-version={apiVersion}";
    }

    @Override
    protected Object[] transcriptionsUriVars(String model) {
        return new Object[] { extractDeployment(model), AUDIO_API_VERSION };
    }

    @Override
    protected String transcriptionModel(String model) {
        return extractDeployment(model);
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private String extractDeployment(String model) {
        if (model != null && model.startsWith(MODEL_PREFIX)) {
            return model.substring(MODEL_PREFIX.length());
        }
        return model;
    }

    // -------------------------------------------------------------------------
    // Azure-specific DTOs (model catalogue only — chat / streaming DTOs are
    // shared via the abstract base)
    // -------------------------------------------------------------------------

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    private static class OaiCompatModelList {
        private List<OaiCompatModel> data;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    private static class OaiCompatModel {
        private String id;
        @JsonProperty("owned_by") private String ownedBy;
        private long created;
    }
}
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
package com.dvarahq.core.model;

import lombok.Builder;
import lombok.Data;

import java.util.List;
import java.util.Map;

@Data
@Builder(toBuilder = true)   // every rewrite copies through toBuilder(), so a new field survives them all
public class ChatRequest {

    private String model;
    private List<MultimodalMessage> messages;
    private boolean stream;
    private Integer maxTokens;
    private Double temperature;
    private Double topP;

    /**
     * OpenAI's {@code frequency_penalty} and {@code presence_penalty}, relayed to providers
     * that speak that wire shape and ignored by the rest, the same way {@code topP} is. Null
     * when the client did not set them.
     */
    private Double frequencyPenalty;
    private Double presencePenalty;

    /**
     * Sequences at which the model stops generating, relayed under each provider's own name
     * ({@code stop}, {@code stop_sequences}, {@code stopSequences}). Null when the client set none.
     */
    private List<String> stop;

    /**
     * A sampling seed for repeatable output, relayed to providers that accept one. A provider with no
     * seed parameter refuses the request rather than ignoring it. Null when the client set none.
     */
    private Long seed;

    /**
     * The caller's end-user id (OpenAI's {@code user}), relayed to providers that take one: OpenAI's
     * {@code user}, Anthropic's {@code metadata.user_id}. It changes nothing about the answer, so a
     * provider with no such field ignores it. A cost ledger can record it, so cost can be attributed to an
     * end user. Null when the client set none.
     */
    private String user;
    /**
     * OpenAI's reasoning effort ({@code minimal}, {@code low}, {@code medium}, {@code high} and newer values):
     * how long a reasoning model thinks before it answers. Sent to OpenAI as {@code reasoning_effort}. Other
     * providers have no such setting and are not sent it. Null when the client set none.
     */
    private String reasoningEffort;
    /**
     * OpenAI's verbosity ({@code low}, {@code medium}, {@code high}): how long an answer a model that takes it
     * writes. Sent to OpenAI as {@code verbosity}; other providers are not sent it. Null when the client set none.
     */
    private String verbosity;
    /**
     * OpenAI's {@code prompt_cache_key}: a hint that sends calls sharing a long prompt prefix to the same prompt
     * cache. It changes no answer, only how much of the prompt is read from cache. Sent to OpenAI; other
     * providers are not sent it. Null when the client set none.
     */
    private String promptCacheKey;
    /**
     * Whether to mark the stable start of the prompt (system prompt and tools) for the provider's prompt cache, on a
     * body the gateway builds itself: Anthropic's {@code cache_control}, Bedrock's {@code cachePoint}. It changes no
     * text and no order, only what the provider caches and bills. Set by the gateway, never by a caller: no request
     * body maps it, and it is never written to JSON. Null or false means no marker unless the provider's own
     * {@code prompt-cache-marker} setting is on. A caller's own Anthropic body is never changed.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Boolean promptCacheMarker;
    /**
     * OpenAI's {@code parallel_tool_calls}: false asks for at most one tool call per turn. Sent to a provider that
     * can honour it (OpenAI's field, Anthropic's {@code disable_parallel_tool_use}); left out elsewhere. Null when
     * the client did not say.
     */
    private Boolean parallelToolCalls;
    /**
     * What in this request only a provider with OpenAI's Responses API can serve, in plain words, for example a
     * tool type the gateway cannot translate. Empty for every other request; a provider without that API is
     * refused it.
     */
    @Builder.Default
    private java.util.List<String> responsesApiOnly = java.util.List.of();
    private ResponseFormat responseFormat;
    private Map<String, Object> metadata;

    /**
     * Function-calling tool definitions relayed to the provider. The
     * gateway is a faithful pipe — it relays these to the model and relays the
     * model's {@code toolCalls} back to the client; it runs no agent loop and
     * executes no tool. Null/empty when the request carries no tools.
     */
    private List<ToolDefinition> tools;

    /**
     * The client's {@code tool_choice} directive, relayed verbatim. May be a
     * string ({@code "auto"}/{@code "none"}/{@code "required"}) or a
     * provider-native object selecting a specific tool. Kept as {@code Object}
     * so the gateway passes it through without imposing a shape.
     */
    private Object toolChoice;

    /**
     * What a caller of the Anthropic Messages API sent that only an Anthropic provider can take: extended
     * thinking, request fields the gateway does not model, and the {@code anthropic-beta} header. Null for
     * every other doorway. The dispatcher refuses a request that asks for thinking or tool search on any other
     * provider.
     */
    private AnthropicPassthrough anthropic;
    /**
     * A Responses API request body kept as it came, for an OpenAI or Azure OpenAI provider to send to its own
     * {@code /responses} with only the governed edits. Null for every other doorway. Any other provider is sent
     * the gateway's translation, {@link #messages}.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private OpenAiResponsesBody openAiResponses;

    /**
     * The body a caller of Gemini's {@code generateContent} API sent, kept so a Gemini provider can send it
     * on as it came, with only the governed edits. Null for every other doorway.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private GeminiGenerateContentBody gemini;

    /**
     * The caller's prompt cache markers (Anthropic's {@code cache_control}), each placed in this request's tools
     * and {@link #messages}: see {@link AnthropicMessagesBody#cacheMarkers()}. Empty when the caller set none, and
     * when a gateway control changed the number of messages or tools, since the places no longer line up.
     */
    public java.util.List<AnthropicMessagesBody.CacheMarker> cacheMarkers() {
        if (anthropic == null || anthropic.body() == null) {
            return java.util.List.of();
        }
        AnthropicMessagesBody body = anthropic.body();
        java.util.List<AnthropicMessagesBody.CacheMarker> markers = body.cacheMarkers();
        if (markers.isEmpty() || messages == null || messages.size() != body.messages().size()) {
            return java.util.List.of();
        }
        int toolCount = tools == null ? 0 : tools.size();
        for (AnthropicMessagesBody.CacheMarker m : markers) {
            if (m.onTool() ? m.tool() >= toolCount : m.message() >= messages.size()) {
                return java.util.List.of();
            }
        }
        return markers;
    }

    /**
     * Whether this request names a Gemini context cache ({@code cachedContent}). Only a provider that serves
     * Gemini's context caches can serve it: the cache holds part of the request, at Google.
     */
    public boolean namesGeminiCache() {
        return gemini != null && gemini.cachedContent() != null;
    }

    /**
     * Whether only an Anthropic provider can serve this request: see {@link #anthropicOnly()}.
     */
    public boolean needsAnthropic() {
        return !anthropicOnly().isEmpty();
    }

    /**
     * What in this request only an Anthropic provider can serve, in plain words: extended thinking, tool search
     * and deferred tools, and thinking blocks in the history (only Anthropic can read them back). Empty when any provider can serve it.
     */
    public java.util.List<String> anthropicOnly() {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (anthropic != null) {
            out.addAll(anthropic.anthropicOnly());
        }
        boolean thinkingBlocks = messages != null && messages.stream()
                .filter(m -> m != null && m.getContent() != null)
                .flatMap(m -> m.getContent().stream())
                .anyMatch(b -> b instanceof ContentBlock.ThinkingBlock || b instanceof ContentBlock.RedactedThinkingBlock);
        if (thinkingBlocks) {
            out.add("thinking blocks in the conversation");
        }
        return out;
    }
}
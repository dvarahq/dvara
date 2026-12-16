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

import com.dvarahq.autoconfigure.gemini.InMemoryGeminiCacheRegistry;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.cache.ResponseCache;
import com.dvarahq.core.cost.CostCalculationService;
import com.dvarahq.core.cost.CostEstimator;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.filter.FilterContext;
import com.dvarahq.core.filter.RequestPipeline;
import com.dvarahq.core.gemini.GeminiCacheRegistry;
import com.dvarahq.core.gemini.GeminiCacheRegistry.CacheEntry;
import com.dvarahq.core.guardrail.StreamingResponseEnforcer;
import com.dvarahq.core.metering.TokenUsageRecord;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.provider.LlmProvider;
import com.dvarahq.core.ratelimit.RateLimiter;
import com.dvarahq.core.routing.PriorityAdmissionController;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.server.TestApiKey;
import com.dvarahq.server.config.TestMetricsConfig;
import com.dvarahq.server.service.ProviderDispatcher;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Gemini's explicit context caches through the gateway: a cache is created only after its content passes the
 * request checks, and only the API key that created it may name, see, change or delete it.
 */
@WebMvcTest(GeminiController.class)
@Import({TestMetricsConfig.class, GeminiCachedContentsTest.Registry.class})
class GeminiCachedContentsTest {

    private static final String CACHES = "/v1/gemini/v1beta/cachedContents";
    private static final String GENERATE = "/v1/gemini/v1beta/models/gemini-2.5-flash:generateContent";
    private static final String CREATE = """
            {"model": "models/gemini-2.5-flash",
             "systemInstruction": {"parts": [{"text": "Answer from the handbook."}]},
             "contents": [{"role": "user", "parts": [{"text": "The handbook. Call Ana on 555-0100."}]}],
             "ttl": "600s", "displayName": "handbook"}
            """;
    private static final String CREATED = """
            {"name": "cachedContents/abc123", "model": "models/gemini-2.5-flash", "displayName": "handbook",
             "createTime": "2026-12-16T10:00:00Z", "expireTime": "2099-12-16T10:10:00Z",
             "usageMetadata": {"totalTokenCount": 5000}}
            """;

    @TestConfiguration
    static class Registry {
        @Bean
        GeminiCacheRegistry geminiCacheRegistry() {
            return new InMemoryGeminiCacheRegistry(100);
        }
    }

    @Autowired MockMvc mockMvc;
    @Autowired GeminiCacheRegistry registry;

    @MockitoBean ProviderDispatcher dispatcher;
    @MockitoBean RequestPipeline requestPipeline;
    @MockitoBean ResponseCache responseCache;
    @MockitoBean com.dvarahq.core.metering.TokenUsageRepository tokenUsageRepository;
    @MockitoBean CostCalculationService costCalculationService;
    @MockitoBean CostEstimator costEstimator;
    @MockitoBean PiiEnforcer piiEnforcer;
    @MockitoBean RateLimiter rateLimiter;
    @MockitoBean StreamingResponseEnforcer streamingResponseEnforcer;
    @MockitoBean AuditWriter auditWriter;
    @MockitoBean PriorityAdmissionController priorityAdmissionController;
    @MockitoBean com.dvarahq.core.metering.WorkspaceUsageListener usageListener;
    @MockitoBean com.dvarahq.core.metering.CallOutcomeListener outcomeListener;

    private final LlmProvider gemini = mock(LlmProvider.class);

    @BeforeEach
    void setUp() {
        // The registry lives as long as the test context, so each test starts without the caches others made.
        registry.delete("cachedContents/abc123");
        registry.delete("cachedContents/old");
        registry.delete("cachedContents/theirs");
        when(responseCache.get(any())).thenReturn(Optional.empty());
        when(requestPipeline.preDispatch(any(ChatRequest.class), any(FilterContext.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        when(requestPipeline.preDispatchTokenCount(any(ChatRequest.class), any(FilterContext.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        when(requestPipeline.postDispatch(any(ChatRequest.class), any(ChatResponse.class), any(FilterContext.class)))
                .thenAnswer(inv -> inv.getArgument(1));
        when(piiEnforcer.stripForCache(any(ChatRequest.class), any())).thenAnswer(i -> i.getArgument(0));
        when(piiEnforcer.detokenizeResponse(any(ChatResponse.class), any(ChatRequest.class), any()))
                .thenAnswer(i -> i.getArgument(0));

        when(gemini.name()).thenReturn("gemini");
        when(gemini.servesGeminiCachedContent()).thenReturn(true);
        when(gemini.createCachedContent(anyString())).thenReturn(CREATED);
        when(gemini.getCachedContent(anyString())).thenReturn(CREATED);
        when(dispatcher.geminiCacheTarget(any())).thenAnswer(inv ->
                new ProviderDispatcher.GeminiCacheTarget(gemini, ((ChatRequest) inv.getArgument(0)).getModel()));
        when(dispatcher.geminiCacheProvider("gemini")).thenReturn(gemini);
        when(dispatcher.chat(any())).thenReturn(ChatResponse.builder().id("r-1").model("gemini-2.5-flash")
                .choices(List.of(ChatResponse.Choice.builder().index(0).finishReason("stop")
                        .message(MultimodalMessage.builder().role("assistant")
                                .content(List.of(new ContentBlock.TextBlock("From the handbook."))).build())
                        .build()))
                .usage(ChatResponse.Usage.builder().promptTokens(5010).completionTokens(5).totalTokens(5015)
                        .cachedInputTokens(5000).build())
                .build());
    }

    /** The slice's one API key ({@link TestApiKey}) makes every request. */
    private static MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request) {
        return request.contentType(MediaType.APPLICATION_JSON);
    }

    private void create() throws Exception {
        mockMvc.perform(json(post(CACHES)).content(CREATE)).andExpect(status().isOk());
    }

    /** A cache another key created. */
    private void theirs() {
        registry.put(new CacheEntry("cachedContents/theirs", TestApiKey.WORKSPACE, "other-key", "gemini-2.5-flash",
                "gemini", Instant.now().plusSeconds(600)));
    }

    private static String generate(String cache) {
        return "{\"contents\": [{\"role\": \"user\", \"parts\": [{\"text\": \"Who do I call?\"}]}],"
                + " \"cachedContent\": \"" + cache + "\"}";
    }

    // -------- create --------

    @Test
    void aCacheIsCreatedAfterItsContentPassesTheChecks_andTheKeyIsRemembered() throws Exception {
        mockMvc.perform(json(post(CACHES)).content(CREATE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("cachedContents/abc123"))
                .andExpect(jsonPath("$.expireTime").value("2099-12-16T10:10:00Z"))
                .andExpect(jsonPath("$.usageMetadata.totalTokenCount").value(5000));

        ArgumentCaptor<ChatRequest> checked = ArgumentCaptor.forClass(ChatRequest.class);
        verify(requestPipeline).preDispatchTokenCount(checked.capture(), any(FilterContext.class));
        assertThat(checked.getValue().getMessages()).extracting(MultimodalMessage::getRole)
                .containsExactly("system", "user");

        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(gemini).createCachedContent(sent.capture());
        JsonNode body = JsonMapper.instance().readTree(sent.getValue());
        assertThat(body.path("model").asText()).isEqualTo("models/gemini-2.5-flash");
        assertThat(body.path("ttl").asText()).isEqualTo("600s");
        assertThat(body.path("displayName").asText()).isEqualTo("handbook");
        assertThat(body.path("systemInstruction").path("parts").path(0).path("text").asText())
                .isEqualTo("Answer from the handbook.");

        CacheEntry entry = registry.get("cachedContents/abc123").orElseThrow();
        assertThat(entry.apiKeyId()).isEqualTo(TestApiKey.ID);
        assertThat(entry.workspaceId()).isEqualTo(TestApiKey.WORKSPACE);
        assertThat(entry.model()).isEqualTo("gemini-2.5-flash");
        assertThat(entry.expiresAt()).isEqualTo(Instant.parse("2099-12-16T10:10:00Z"));

        // What Google says the cache holds is metered as input tokens of the cache's model.
        ArgumentCaptor<TokenUsageRecord> row = ArgumentCaptor.forClass(TokenUsageRecord.class);
        verify(tokenUsageRepository).save(row.capture());
        assertThat(row.getValue().getInputTokens()).isEqualTo(5000);
    }

    @Test
    void contentAChecksChanges_isCachedAsChanged() throws Exception {
        when(requestPipeline.preDispatchTokenCount(any(ChatRequest.class), any(FilterContext.class)))
                .thenAnswer(inv -> {
                    ChatRequest in = inv.getArgument(0);
                    return in.toBuilder().messages(List.of(in.getMessages().get(0),
                            MultimodalMessage.user("The handbook. Call Ana on [PHONE]."))).build();
                });

        create();

        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        verify(gemini).createCachedContent(sent.capture());
        assertThat(sent.getValue()).contains("[PHONE]").doesNotContain("555-0100");
    }

    @Test
    void contentACheckRefuses_getsTheErrorAGenerateRequestGets_andNoCacheIsMade() throws Exception {
        when(requestPipeline.preDispatchTokenCount(any(ChatRequest.class), any(FilterContext.class)))
                .thenThrow(new GatewayException("GUARDRAIL_BLOCKED", "Prompt injection detected"));
        when(requestPipeline.preDispatch(any(ChatRequest.class), any(FilterContext.class)))
                .thenThrow(new GatewayException("GUARDRAIL_BLOCKED", "Prompt injection detected"));

        MvcResult onCreate = mockMvc.perform(json(post(CACHES)).content(CREATE))
                .andExpect(status().isForbidden()).andReturn();
        MvcResult onGenerate = mockMvc.perform(json(post(GENERATE)).content("""
                        {"contents": [{"role": "user", "parts": [{"text": "The handbook."}]}]}
                        """))
                .andExpect(status().isForbidden()).andReturn();

        JsonNode created = JsonMapper.instance().readTree(onCreate.getResponse().getContentAsString()).path("error");
        JsonNode generated = JsonMapper.instance().readTree(onGenerate.getResponse().getContentAsString()).path("error");
        assertThat(created.path("status")).isEqualTo(generated.path("status"));
        assertThat(created.path("message")).isEqualTo(generated.path("message"));
        verify(gemini, never()).createCachedContent(anyString());
        assertThat(registry.get("cachedContents/abc123")).isEmpty();
    }

    @Test
    void googlesOwnToolsAreRefusedInACache_asInARequest() throws Exception {
        mockMvc.perform(json(post(CACHES)).content("""
                        {"model": "models/gemini-2.5-flash",
                         "contents": [{"role": "user", "parts": [{"text": "x"}]}],
                         "tools": [{"googleSearch": {}}]}
                        """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("googleSearch")));
        verify(gemini, never()).createCachedContent(anyString());
    }

    @Test
    void aModelThatDoesNotRouteToGeminisApiIsRefused() throws Exception {
        org.mockito.Mockito.doThrow(new GatewayException("UNSUPPORTED_CAPABILITY", "Model vertex/gemini-2.5-flash "
                        + "routes to provider vertex-ai, which does not serve Gemini's context caches."))
                .when(dispatcher).geminiCacheTarget(any());

        mockMvc.perform(json(post(CACHES)).content(CREATE.replace("models/gemini-2.5-flash",
                        "models/vertex/gemini-2.5-flash")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("vertex-ai")));
        verify(gemini, never()).createCachedContent(anyString());
    }

    @Test
    void aCacheTheGatewayCannotRememberIsDeletedAtGoogle() throws Exception {
        // The test registry holds 100.
        for (int i = 0; i < 100; i++) {
            registry.put(new CacheEntry("cachedContents/fill" + i, null, "k", "m", "gemini",
                    Instant.now().plusSeconds(600)));
        }
        try {
            mockMvc.perform(json(post(CACHES)).content(CREATE)).andExpect(status().isTooManyRequests());
            verify(gemini).deleteCachedContent("cachedContents/abc123");
        } finally {
            for (int i = 0; i < 100; i++) {
                registry.delete("cachedContents/fill" + i);
            }
        }
    }

    // -------- a request that names a cache --------

    @Test
    void aRequestNamingItsOwnCacheGoesToGemini_andTheCachedInputShows() throws Exception {
        create();

        mockMvc.perform(json(post(GENERATE)).content(generate("cachedContents/abc123")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.usageMetadata.cachedContentTokenCount").value(5000));

        ArgumentCaptor<ChatRequest> sent = ArgumentCaptor.forClass(ChatRequest.class);
        verify(dispatcher).chat(sent.capture());
        assertThat(sent.getValue().getGemini().cachedContent()).isEqualTo("cachedContents/abc123");
        assertThat(sent.getValue().namesGeminiCache()).isTrue();
    }

    @Test
    void anotherKeysCache_anUnknownOne_andOneForAnotherModelAreRefused() throws Exception {
        create();
        theirs();

        mockMvc.perform(json(post(GENERATE)).content(generate("cachedContents/theirs")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("cachedContent")));
        mockMvc.perform(json(post(GENERATE)).content(generate("cachedContents/never-made")))
                .andExpect(status().isBadRequest());
        mockMvc.perform(json(post("/v1/gemini/v1beta/models/gemini-2.5-pro:generateContent"))
                        .content(generate("cachedContents/abc123")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.message").value(org.hamcrest.Matchers.containsString("gemini-2.5-flash")));
        verify(dispatcher, never()).chat(any());
    }

    @Test
    void anExpiredCacheIsRefused() throws Exception {
        registry.put(new CacheEntry("cachedContents/old", TestApiKey.WORKSPACE, TestApiKey.ID, "gemini-2.5-flash", "gemini",
                Instant.now().minusSeconds(1)));

        mockMvc.perform(json(post(GENERATE)).content(generate("cachedContents/old")))
                .andExpect(status().isBadRequest());
        verify(dispatcher, never()).chat(any());
    }

    @Test
    void aTokenCountNamingAnotherKeysCacheIsRefused() throws Exception {
        theirs();

        mockMvc.perform(json(post("/v1/gemini/v1beta/models/gemini-2.5-flash:countTokens"))
                        .content("{\"generateContentRequest\": " + generate("cachedContents/theirs") + "}"))
                .andExpect(status().isBadRequest());
        verify(dispatcher, never()).countInputTokens(any());
    }

    // -------- get, list, update, delete --------

    @Test
    void aKeySeesOnlyItsOwnCaches() throws Exception {
        create();
        theirs();

        mockMvc.perform(get(CACHES + "/abc123"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("cachedContents/abc123"));
        mockMvc.perform(get(CACHES + "/theirs"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.status").value("NOT_FOUND"));
        mockMvc.perform(get(CACHES))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cachedContents.length()").value(1))
                .andExpect(jsonPath("$.cachedContents[0].name").value("cachedContents/abc123"));
        verify(gemini, never()).getCachedContent("cachedContents/theirs");
    }

    @Test
    void theOwnerChangesTheExpiry_andTheGatewayKeepsTheNewOne() throws Exception {
        create();
        theirs();
        when(gemini.updateCachedContent(eq("cachedContents/abc123"), anyString(), eq("ttl")))
                .thenReturn(CREATED.replace("2099-12-16T10:10:00Z", "2099-12-17T10:00:00Z"));

        mockMvc.perform(json(patch(CACHES + "/theirs")).content("{\"ttl\": \"86400s\"}"))
                .andExpect(status().isNotFound());
        mockMvc.perform(json(patch(CACHES + "/abc123")).content("{\"contents\": []}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(json(patch(CACHES + "/abc123")).queryParam("updateMask", "contents")
                        .content("{\"ttl\": \"86400s\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(json(patch(CACHES + "/abc123")).queryParam("updateMask", "ttl")
                        .content("{\"ttl\": \"86400s\", \"contents\": []}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.expireTime").value("2099-12-17T10:00:00Z"));

        verify(gemini).updateCachedContent("cachedContents/abc123", "{\"ttl\":\"86400s\"}", "ttl");
        assertThat(registry.get("cachedContents/abc123").orElseThrow().expiresAt())
                .isEqualTo(Instant.parse("2099-12-17T10:00:00Z"));
    }

    @Test
    void theOwnerDeletesTheCache_andItCanNoLongerBeNamed() throws Exception {
        create();
        theirs();

        mockMvc.perform(delete(CACHES + "/theirs")).andExpect(status().isNotFound());
        verify(gemini, never()).deleteCachedContent(anyString());
        assertThat(registry.get("cachedContents/theirs")).isPresent();

        mockMvc.perform(delete(CACHES + "/abc123")).andExpect(status().isOk());
        verify(gemini).deleteCachedContent("cachedContents/abc123");
        assertThat(registry.get("cachedContents/abc123")).isEmpty();
        mockMvc.perform(json(post(GENERATE)).content(generate("cachedContents/abc123")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void aCallWithNoApiKeyCannotCreateOrNameACache() {
        GeminiCachedContents caches = new GeminiCachedContents(null, dispatcher, () -> registry,
                java.time.Clock.systemUTC());
        org.springframework.mock.web.MockHttpServletRequest anonymous = new org.springframework.mock.web.MockHttpServletRequest();
        registry.put(new CacheEntry("cachedContents/abc123", null, TestApiKey.ID, "gemini-2.5-flash", "gemini",
                Instant.now().plusSeconds(600)));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> caches.create(CREATE.getBytes(), anonymous))
                .isInstanceOf(GatewayException.class).hasMessageContaining("API key");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> caches.checkNamedCache(
                        com.dvarahq.core.model.GeminiGenerateContentBody.parse(
                                generate("cachedContents/abc123").getBytes()), "gemini-2.5-flash", anonymous))
                .isInstanceOf(GatewayException.class);
        verify(gemini, never()).createCachedContent(anyString());
    }
}

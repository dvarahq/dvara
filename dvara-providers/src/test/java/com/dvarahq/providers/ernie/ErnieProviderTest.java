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
package com.dvarahq.providers.ernie;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.EmbeddingRequest;
import com.dvarahq.core.model.EmbeddingResponse;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.SseChunk;
import com.dvarahq.core.model.ToolDefinition;
import com.dvarahq.core.provider.ProviderCapabilities;
import com.dvarahq.core.secret.SecretProvider;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.queryParam;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Both ways into ERNIE: Qianfan's OpenAI-compatible API with an API Key, and the older API with an access token. */
class ErnieProviderTest {

    private static final SecretProvider SECRETS = key -> "provider.ernie.api-key".equals(key)
            ? Optional.of("qf-key") : Optional.empty();
    private static final String TOKEN = "{\"access_token\":\"tok-1\",\"expires_in\":2592000}";

    private static ChatRequest chat(String model, MultimodalMessage... messages) {
        return ChatRequest.builder().model(model).messages(List.of(messages)).build();
    }

    // ---------- api-key mode: Qianfan v2 ----------

    @Test
    void apiKey_chat_postsToChatCompletions_withBearerKeyAndAppId() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        ErnieProvider provider = new ErnieProvider(SECRETS, "https://qianfan.baidubce.com/v2", "app-1", builder);

        server.expect(requestTo("https://qianfan.baidubce.com/v2/chat/completions"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer qf-key"))
                .andExpect(header("appid", "app-1"))
                .andExpect(jsonPath("$.model").value("ernie-4.5-turbo-128k"))
                .andRespond(withSuccess("""
                        {"id":"as-1","object":"chat.completion","created":1765700000,"model":"ernie-4.5-turbo-128k",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"你好"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}
                        """, MediaType.APPLICATION_JSON));

        ChatResponse response = provider.chat(chat("ernie-4.5-turbo-128k", MultimodalMessage.user("Hi")));

        assertThat(response.getChoices().get(0).getMessage().textContent()).isEqualTo("你好");
        assertThat(response.getUsage().getTotalTokens()).isEqualTo(5);
        assertThat(provider.auth()).isEqualTo(ErnieProvider.Auth.API_KEY);
        server.verify();
    }

    @Test
    void apiKey_embeddings_postToEmbeddings() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://qianfan.baidubce.com/v2");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        ErnieProvider provider = new ErnieProvider(builder.build());

        server.expect(requestTo("https://qianfan.baidubce.com/v2/embeddings"))
                .andExpect(jsonPath("$.model").value("embedding-v1"))
                .andRespond(withSuccess("""
                        {"object":"list","model":"embedding-v1",
                         "data":[{"object":"embedding","index":0,"embedding":[0.1,0.2]}],
                         "usage":{"prompt_tokens":4,"total_tokens":4}}
                        """, MediaType.APPLICATION_JSON));

        assertThat(provider.supportsEmbedding("embedding-v1")).isTrue();
        assertThat(provider.supportsEmbedding("bge-large-zh")).isTrue();
        assertThat(provider.supportsEmbedding("ernie-4.5-turbo-128k")).isFalse();
        EmbeddingResponse response = provider.embed(EmbeddingRequest.builder()
                .model("embedding-v1").input(List.of("text")).build());

        assertThat(response.getData()).hasSize(1);
        assertThat(response.getData().get(0).getEmbedding()).containsExactly(0.1, 0.2);
        assertThat(response.getUsage().getPromptTokens()).isEqualTo(4);
        server.verify();
    }

    @Test
    void apiKey_routesErnieModels_andDeclaresTools() {
        ErnieProvider provider = new ErnieProvider(RestClient.builder().build());
        assertThat(provider.name()).isEqualTo("ernie");
        assertThat(provider.supports(chat("ernie-4.5-turbo-128k"))).isTrue();
        assertThat(provider.supports(chat("gpt-4o"))).isFalse();
        ProviderCapabilities caps = provider.capabilities();
        assertThat(caps.supportsToolCalls()).isTrue();
        assertThat(caps.supportsStreaming()).isTrue();
    }

    // ---------- access-token mode: the older API ----------

    private static ErnieProvider tokenProvider(RestClient.Builder builder) {
        RestClient client = builder.baseUrl("https://aip.baidubce.com").build();
        return new ErnieProvider(client, new ErnieAccessTokens(client, "client-1", () -> "secret-1"));
    }

    @Test
    void accessToken_chat_fetchesATokenAndCallsTheEndpoint() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        ErnieProvider provider = tokenProvider(builder);

        server.expect(requestTo(containsString("/oauth/2.0/token")))
                .andRespond(withSuccess(TOKEN, MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("/rpc/2.0/ai_custom/v1/wenxinworkshop/chat/completions_pro")))
                .andExpect(method(HttpMethod.POST))
                .andExpect(queryParam("access_token", "tok-1"))
                .andExpect(jsonPath("$.system").value("Be brief."))
                .andExpect(jsonPath("$.messages[0].role").value("user"))
                .andExpect(jsonPath("$.max_output_tokens").value(64))
                .andRespond(withSuccess("""
                        {"id":"as-2","object":"chat.completion","created":1765700000,"result":"Hello.",
                         "is_truncated":false,"finish_reason":"normal",
                         "usage":{"prompt_tokens":5,"completion_tokens":2,"total_tokens":7}}
                        """, MediaType.APPLICATION_JSON));

        ChatRequest request = ChatRequest.builder().model("ernie-4.0-8k").maxTokens(64)
                .messages(List.of(MultimodalMessage.builder().role("system")
                                .content(List.of(new com.dvarahq.core.model.ContentBlock.TextBlock("Be brief."))).build(),
                        MultimodalMessage.user("Hi")))
                .build();
        ChatResponse response = provider.chat(request);

        assertThat(response.getChoices().get(0).getMessage().textContent()).isEqualTo("Hello.");
        assertThat(response.getChoices().get(0).getFinishReason()).isEqualTo("stop");
        assertThat(response.getUsage().getPromptTokens()).isEqualTo(5);
        assertThat(response.getModel()).isEqualTo("ernie-4.0-8k");
        server.verify();
    }

    @Test
    void accessToken_anExpiredToken_isFetchedAgainAndTheCallRetriedOnce() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        ErnieProvider provider = tokenProvider(builder);

        server.expect(requestTo(containsString("/oauth/2.0/token")))
                .andRespond(withSuccess(TOKEN, MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("/chat/ernie-speed-128k")))
                .andExpect(queryParam("access_token", "tok-1"))
                .andRespond(withSuccess("{\"error_code\":111,\"error_msg\":\"Access token expired\"}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("/oauth/2.0/token")))
                .andRespond(withSuccess("{\"access_token\":\"tok-2\",\"expires_in\":2592000}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("/chat/ernie-speed-128k")))
                .andExpect(queryParam("access_token", "tok-2"))
                .andRespond(withSuccess("{\"result\":\"ok\",\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1}}",
                        MediaType.APPLICATION_JSON));

        ChatResponse response = provider.chat(chat("ernie-speed-128k", MultimodalMessage.user("Hi")));

        assertThat(response.getChoices().get(0).getMessage().textContent()).isEqualTo("ok");
        assertThat(response.getUsage().getTotalTokens()).isEqualTo(2);
        server.verify();
    }

    @Test
    void accessToken_anErrorInA200Body_isTheCallersRejectedRequest() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        ErnieProvider provider = tokenProvider(builder);

        server.expect(requestTo(containsString("/oauth/2.0/token")))
                .andRespond(withSuccess(TOKEN, MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("/chat/")))
                .andRespond(withSuccess("{\"error_code\":336003,\"error_msg\":\"the length of messages must be an odd number\"}",
                        MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> provider.chat(chat("ernie-lite-8k", MultimodalMessage.user("Hi"))))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("336003")
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("PROVIDER_REJECTED_REQUEST"));
    }

    @Test
    void accessToken_refusesTools_beforeAnyCall() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        ErnieProvider provider = tokenProvider(builder);
        ChatRequest request = ChatRequest.builder().model("ernie-4.0-8k")
                .messages(List.of(MultimodalMessage.user("Hi")))
                .tools(List.of(ToolDefinition.builder().name("lookup").parameters(Map.of("type", "object")).build()))
                .build();

        assertThatThrownBy(() -> provider.chat(request))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("takes no tools");
        assertThat(provider.capabilities().supportsToolCalls()).isFalse();
        assertThat(provider.supportsEmbedding("embedding-v1")).isFalse();
        server.verify();
    }

    @Test
    void accessToken_stream_readsResultFragments_andTheEndWithUsage() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        ErnieProvider provider = tokenProvider(builder);

        server.expect(requestTo(containsString("/oauth/2.0/token")))
                .andRespond(withSuccess(TOKEN, MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("/chat/completions")))
                .andExpect(jsonPath("$.stream").value(true))
                .andRespond(withSuccess("""
                        data: {"id":"as-3","result":"Hel","is_end":false}

                        data: {"id":"as-3","result":"lo","is_end":false}

                        data: {"id":"as-3","result":"","is_end":true,"usage":{"prompt_tokens":2,"completion_tokens":2,"total_tokens":4}}

                        """, MediaType.TEXT_EVENT_STREAM));

        Iterator<SseChunk> it = provider.streamChat(chat("ernie-3.5-8k", MultimodalMessage.user("Hi")));
        List<SseChunk> chunks = new ArrayList<>();
        while (it.hasNext()) chunks.add(it.next());

        assertThat(chunks).hasSize(3);
        assertThat(chunks.get(0).getDelta()).isEqualTo("Hel");
        assertThat(chunks.get(1).getDelta()).isEqualTo("lo");
        assertThat(chunks.get(2).isDone()).isTrue();
        assertThat(chunks.get(2).getFinishReason()).isEqualTo("stop");
        assertThat(chunks.get(2).getUsage().getTotalTokens()).isEqualTo(4);
        server.verify();
    }

    @Test
    void accessToken_streamError_isRaised() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        ErnieProvider provider = tokenProvider(builder);

        server.expect(requestTo(containsString("/oauth/2.0/token")))
                .andRespond(withSuccess(TOKEN, MediaType.APPLICATION_JSON));
        server.expect(requestTo(containsString("/chat/")))
                .andRespond(withSuccess("{\"error_code\":18,\"error_msg\":\"Open api qps request limit reached\"}\n",
                        MediaType.APPLICATION_JSON));

        Iterator<SseChunk> it = provider.streamChat(chat("ernie-lite-8k", MultimodalMessage.user("Hi")));
        assertThatThrownBy(it::hasNext)
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("qps");
    }

    @Test
    void authParse_acceptsBothModes_andRefusesOthers() {
        assertThat(ErnieProvider.Auth.parse(null)).isEqualTo(ErnieProvider.Auth.API_KEY);
        assertThat(ErnieProvider.Auth.parse("access-token")).isEqualTo(ErnieProvider.Auth.ACCESS_TOKEN);
        assertThatThrownBy(() -> ErnieProvider.Auth.parse("oauth")).isInstanceOf(IllegalArgumentException.class);
    }
}

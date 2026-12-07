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
package com.dvarahq.providers.compatible;

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.secret.SecretProvider;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** One named instance of an OpenAI-compatible host: its own name, base URL, key and models. */
class OpenAiCompatibleInstanceProviderTest {

    private static final String ANSWER = """
            {"id":"c1","object":"chat.completion","created":1,"model":"llama-3",
             "choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
            """;

    @Test
    void claimsOnlyItsModels() {
        OpenAiCompatibleInstanceProvider p = new OpenAiCompatibleInstanceProvider("together",
                List.of("llama-3", "mixtral-*"), RestClient.create("https://a/v1"));

        assertThat(p.supports(chat("llama-3"))).isTrue();
        assertThat(p.supports(chat("mixtral-8x7b"))).isTrue();
        assertThat(p.supports(chat("llama-3-70b"))).isFalse();
        assertThat(p.supports(chat("gpt-4o"))).isFalse();
        assertThat(p.supports(chat(null))).isFalse();
    }

    @Test
    void theInstanceNameIsTheProvidersName() {
        assertThat(new OpenAiCompatibleInstanceProvider("local-vllm", List.of("m"), RestClient.create("https://a/v1"))
                .name()).isEqualTo("local-vllm");
    }

    @Test
    void declaresOnlyWhatEveryCompatibleHostHas() {
        var caps = new OpenAiCompatibleInstanceProvider("x", List.of("m"), RestClient.create("https://a/v1"))
                .capabilities();
        assertThat(caps.supportsStreaming()).isTrue();
        assertThat(caps.supportsToolCalls()).isTrue();
        assertThat(caps.supportsJsonMode()).isTrue();
        assertThat(caps.supportsVision()).isFalse();
        assertThat(caps.supportsStructuredOutputs()).isFalse();
        assertThat(caps.supportsBatch()).isFalse();
    }

    /** Two instances on one type call their own hosts with their own keys. */
    @Test
    void eachInstanceCallsItsOwnHostWithItsOwnKey() {
        SecretProvider secrets = new MapSecrets(Map.of(
                "provider.together.api-key", "key-t", "provider.fireworks.api-key", "key-f"));
        RestClient.Builder togetherBuilder = RestClient.builder();
        MockRestServiceServer togetherServer = MockRestServiceServer.bindTo(togetherBuilder).build();
        RestClient.Builder fireworksBuilder = RestClient.builder();
        MockRestServiceServer fireworksServer = MockRestServiceServer.bindTo(fireworksBuilder).build();
        var together = new OpenAiCompatibleInstanceProvider("together", List.of("llama-3"), secrets,
                "https://api.together.example/v1", togetherBuilder);
        var fireworks = new OpenAiCompatibleInstanceProvider("fireworks", List.of("llama-3"), secrets,
                "https://api.fireworks.example/v1", fireworksBuilder);

        togetherServer.expect(requestTo("https://api.together.example/v1/chat/completions"))
                .andExpect(header("Authorization", "Bearer key-t"))
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));
        fireworksServer.expect(requestTo("https://api.fireworks.example/v1/chat/completions"))
                .andExpect(header("Authorization", "Bearer key-f"))
                .andRespond(withSuccess(ANSWER, MediaType.APPLICATION_JSON));

        together.chat(chat("llama-3"));
        fireworks.chat(chat("llama-3"));

        togetherServer.verify();
        fireworksServer.verify();
    }

    private static ChatRequest chat(String model) {
        return ChatRequest.builder().model(model).messages(List.of(MultimodalMessage.user("hi"))).build();
    }

    private record MapSecrets(Map<String, String> values) implements SecretProvider {
        @Override
        public Optional<String> getSecret(String key) {
            return Optional.ofNullable(values.get(key));
        }
    }
}

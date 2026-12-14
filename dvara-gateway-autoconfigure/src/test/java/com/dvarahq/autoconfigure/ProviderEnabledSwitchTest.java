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
package com.dvarahq.autoconfigure;

import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.providers.anthropic.AnthropicProvider;
import com.dvarahq.providers.azureopenai.AzureOpenAiProvider;
import com.dvarahq.providers.openai.OpenAiProvider;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * A key-based provider is switched on by {@code enabled}, so its key can live only in a secret store. An install that
 * sets only the key keeps working, and a provider with neither is not registered.
 */
class ProviderEnabledSwitchTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ProviderAutoConfiguration.class))
            .withBean(RestClient.Builder.class, RestClient::builder)
            .withBean(SecretProvider.class, () -> mock(SecretProvider.class));

    @Test
    void enabledWithNoKeyRegistersTheProvider() {
        runner.withPropertyValues("dvara.llm-gateway.providers.openai.enabled=true",
                        "dvara.llm-gateway.providers.anthropic.enabled=true")
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(OpenAiProvider.class);
                    assertThat(ctx).hasSingleBean(AnthropicProvider.class);
                });
    }

    @Test
    void aKeyAloneStillRegistersTheProvider() {
        runner.withPropertyValues("dvara.llm-gateway.providers.openai.api-key=sk-test")
                .run(ctx -> assertThat(ctx).hasSingleBean(OpenAiProvider.class));
    }

    @Test
    void neitherKeyNorSwitchRegistersNothing() {
        runner.withPropertyValues("dvara.llm-gateway.providers.openai.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).doesNotHaveBean(OpenAiProvider.class);
                    assertThat(ctx).doesNotHaveBean(AnthropicProvider.class);
                });
    }

    @Test
    void azureAiNeedsItsBaseUrl_andRegistersOnEntraWithNoKey() {
        runner.withPropertyValues("dvara.llm-gateway.providers.azure-ai.enabled=true")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(com.dvarahq.providers.azureai.AzureAiProvider.class));
        runner.withPropertyValues("dvara.llm-gateway.providers.azure-ai.enabled=true",
                        "dvara.llm-gateway.providers.azure-ai.base-url=https://example.services.ai.azure.com/models")
                .run(ctx -> assertThat(ctx).hasSingleBean(com.dvarahq.providers.azureai.AzureAiProvider.class));
        runner.withPropertyValues("dvara.llm-gateway.providers.azure-ai.auth=entra",
                        "dvara.llm-gateway.providers.azure-ai.base-url=https://example.services.ai.azure.com/models")
                .run(ctx -> assertThat(ctx).hasSingleBean(com.dvarahq.providers.azureai.AzureAiProvider.class));
    }

    @Test
    void azureStillNeedsItsBaseUrl() {
        runner.withPropertyValues("dvara.llm-gateway.providers.azure-openai.enabled=true")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(AzureOpenAiProvider.class));
        runner.withPropertyValues("dvara.llm-gateway.providers.azure-openai.enabled=true",
                        "dvara.llm-gateway.providers.azure-openai.base-url=https://example.openai.azure.com")
                .run(ctx -> assertThat(ctx).hasSingleBean(AzureOpenAiProvider.class));
    }

    /** Vertex AI registers on enabled, has no API key, and will not start without a project. */
    @Test
    void vertexAiRegistersOnEnabled_inItsLocation_andRefusesToStartWithoutAProject() {
        runner.withPropertyValues("dvara.llm-gateway.providers.vertex-ai.enabled=true",
                        "dvara.llm-gateway.providers.vertex-ai.project=my-project",
                        "dvara.llm-gateway.providers.vertex-ai.location=europe-west4")
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(com.dvarahq.providers.vertexai.VertexAiProvider.class);
                    var vertex = ctx.getBean(com.dvarahq.providers.vertexai.VertexAiProvider.class);
                    assertThat(vertex.project()).isEqualTo("my-project");
                    assertThat(vertex.location()).isEqualTo("europe-west4");
                });
        runner.withPropertyValues("dvara.llm-gateway.providers.vertex-ai.project=my-project")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(com.dvarahq.providers.vertexai.VertexAiProvider.class));
        runner.withPropertyValues("dvara.llm-gateway.providers.vertex-ai.enabled=true")
                .run(ctx -> assertThat(ctx).getFailure().rootCause()
                        .hasMessageContaining("Vertex AI is enabled but has no project"));
    }

    /** Anthropic on Vertex AI registers on its own enabled, apart from Gemini on Vertex AI, and needs a project. */
    @Test
    void vertexAnthropicRegistersOnItsOwnEnabled_andRefusesToStartWithoutAProject() {
        runner.withPropertyValues("dvara.llm-gateway.providers.vertex-anthropic.enabled=true",
                        "dvara.llm-gateway.providers.vertex-anthropic.project=my-project",
                        "dvara.llm-gateway.providers.vertex-anthropic.location=us-east5")
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(com.dvarahq.providers.vertexai.VertexAnthropicProvider.class);
                    assertThat(ctx).doesNotHaveBean(com.dvarahq.providers.vertexai.VertexAiProvider.class);
                    var vertex = ctx.getBean(com.dvarahq.providers.vertexai.VertexAnthropicProvider.class);
                    assertThat(vertex.name()).isEqualTo("vertex-anthropic");
                    assertThat(vertex.project()).isEqualTo("my-project");
                    assertThat(vertex.location()).isEqualTo("us-east5");
                });
        runner.withPropertyValues("dvara.llm-gateway.providers.vertex-ai.enabled=true",
                        "dvara.llm-gateway.providers.vertex-ai.project=my-project")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(com.dvarahq.providers.vertexai.VertexAnthropicProvider.class));
        runner.withPropertyValues("dvara.llm-gateway.providers.vertex-anthropic.enabled=true")
                .run(ctx -> assertThat(ctx).getFailure().rootCause()
                        .hasMessageContaining("Anthropic on Vertex AI is enabled but has no project"));
    }
}

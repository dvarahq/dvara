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

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.provider.LlmProvider;
import com.dvarahq.core.provider.ProviderRegistry;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.providers.compatible.OpenAiCompatibleInstanceProvider;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.client.RestClient;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Named instances become provider beans under their own names, next to the type's single provider. */
class ProviderInstanceRegistrarTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ProviderAutoConfiguration.class))
            .withBean(RestClient.Builder.class, RestClient::builder)
            .withBean(SecretProvider.class, () -> mock(SecretProvider.class));

    @Test
    void twoInstancesOfOneTypeServeDifferentModels() {
        runner.withPropertyValues(
                "dvara.llm-gateway.providers.instances.together.base-url=https://api.together.example/v1",
                "dvara.llm-gateway.providers.instances.together.api-key=key-t",
                "dvara.llm-gateway.providers.instances.together.models[0]=llama-3",
                "dvara.llm-gateway.providers.instances.local-vllm.base-url=http://vllm:8000/v1",
                "dvara.llm-gateway.providers.instances.local-vllm.api-key=none",
                "dvara.llm-gateway.providers.instances.local-vllm.models[0]=qwen-*",
                "dvara.llm-gateway.providers.openai.api-key=sk-openai").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            List<LlmProvider> providers = ctx.getBean(ProviderRegistry.class).current();
            assertThat(providers).extracting(LlmProvider::name).contains("openai", "together", "local-vllm");
            assertThat(ctx.getBean(ProviderInstanceRegistrar.beanName("together")))
                    .isInstanceOf(OpenAiCompatibleInstanceProvider.class);
            LlmProvider together = byName(providers, "together");
            LlmProvider vllm = byName(providers, "local-vllm");
            assertThat(together.supports(chat("llama-3"))).isTrue();
            assertThat(together.supports(chat("qwen-2.5"))).isFalse();
            assertThat(vllm.supports(chat("qwen-2.5"))).isTrue();
        });
    }

    @Test
    void noInstancesRegistersNothingExtra() {
        runner.withPropertyValues("dvara.llm-gateway.providers.openai.api-key=sk-openai").run(ctx ->
                assertThat(ctx.getBeansOfType(OpenAiCompatibleInstanceProvider.class)).isEmpty());
    }

    @Test
    void anInstanceWithoutModelsStopsTheStartAndNamesIt() {
        runner.withPropertyValues(
                "dvara.llm-gateway.providers.instances.together.base-url=https://api.together.example/v1").run(ctx ->
                assertThat(ctx).getFailure()
                        .hasMessageContaining("dvara.llm-gateway.providers.instances.together.models"));
    }

    @Test
    void anInstanceNamedAfterATypeIsRefused() {
        runner.withPropertyValues(
                "dvara.llm-gateway.providers.instances.openai.base-url=https://a/v1",
                "dvara.llm-gateway.providers.instances.openai.models[0]=m").run(ctx ->
                assertThat(ctx).getFailure().hasMessageContaining("'openai' is a provider type"));
    }

    @Test
    void dropFieldsReachTheInstance() {
        runner.withPropertyValues(
                "dvara.llm-gateway.providers.instances.lab.base-url= http://lab.internal:8000/v1 ",
                "dvara.llm-gateway.providers.instances.lab.api-key=key-l",
                "dvara.llm-gateway.providers.instances.lab.models[0]=llama-3",
                "dvara.llm-gateway.providers.instances.lab.drop-fields[0]=parallel_tool_calls").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            GatewayProperties.InstanceConfig config = ctx.getBean(GatewayProperties.class).getProviders()
                    .getInstances().get("lab");
            assertThat(ProviderInstanceRegistrar.baseUrl(config)).isEqualTo("http://lab.internal:8000/v1");
            OpenAiCompatibleInstanceProvider provider = (OpenAiCompatibleInstanceProvider)
                    ctx.getBean(ProviderInstanceRegistrar.beanName("lab"));
            assertThat(provider.dropFields()).containsExactly("parallel_tool_calls");
        });
    }

    @Test
    void aRemovedPresetWithoutABaseUrlStopsTheStartNamingItsProvider() {
        runner.withPropertyValues(
                "dvara.llm-gateway.providers.instances.lab.preset=together",
                "dvara.llm-gateway.providers.instances.lab.models[0]=llama-3").run(ctx ->
                assertThat(ctx).getFailure().hasMessageContaining(
                        "instances.lab.preset: presets were removed. together is now a provider of its own: set "
                                + "TOGETHER_API_KEY (or TOGETHER_ENABLED=true)"));
    }

    @Test
    void aRemovedPresetBesideABaseUrlStillStarts() {
        runner.withPropertyValues(
                "dvara.llm-gateway.providers.instances.lab.preset=vllm",
                "dvara.llm-gateway.providers.instances.lab.base-url=http://lab.internal:8000/v1",
                "dvara.llm-gateway.providers.instances.lab.api-key=k",
                "dvara.llm-gateway.providers.instances.lab.models[0]=llama-3").run(ctx ->
                assertThat(ctx).hasNotFailed());
    }

    @Test
    void anInstanceWithoutABaseUrlStopsTheStart() {
        runner.withPropertyValues(
                "dvara.llm-gateway.providers.instances.local.models[0]=qwen-*").run(ctx ->
                assertThat(ctx).getFailure().hasMessageContaining(
                        "instances.local.base-url: required, the host's API root"));
    }

    @Test
    void droppingAFieldEveryRequestNeedsStopsTheStart() {
        runner.withPropertyValues(
                "dvara.llm-gateway.providers.instances.x.base-url=https://a/v1",
                "dvara.llm-gateway.providers.instances.x.models[0]=m",
                "dvara.llm-gateway.providers.instances.x.drop-fields[0]=messages").run(ctx ->
                assertThat(ctx).getFailure().hasMessageContaining("instances.x.drop-fields: 'messages' cannot be "
                        + "dropped"));
    }

    private static LlmProvider byName(List<LlmProvider> providers, String name) {
        return providers.stream().filter(p -> p.name().equals(name)).findFirst().orElseThrow();
    }

    private static ChatRequest chat(String model) {
        return ChatRequest.builder().model(model).messages(List.of()).build();
    }
}

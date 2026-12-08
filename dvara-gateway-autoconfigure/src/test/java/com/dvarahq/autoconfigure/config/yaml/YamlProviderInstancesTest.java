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
package com.dvarahq.autoconfigure.config.yaml;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Named instances in gateway.yaml: several OpenAI-compatible hosts side by side, and old files unchanged. */
class YamlProviderInstancesTest {

    @Test
    void twoInstancesOfOneTypeAreValid() {
        GatewayYamlConfig config = new GatewayYamlConfig();
        config.setProviders(List.of(
                instance("together", "https://api.together.xyz/v1", List.of("meta-llama/Llama-3.3-70B")),
                instance("local-vllm", "http://vllm:8000/v1", List.of("qwen-*"))));

        assertThat(GatewayYamlLoader.validate(config)).isEmpty();
    }

    @Test
    void anEntryWithoutModelsIsTheTypesSingleProviderAsBefore() {
        GatewayYamlConfig.ProviderEntry entry = new GatewayYamlConfig.ProviderEntry();
        entry.setName("my-openai");
        entry.setType("openai");
        entry.setApiKey("sk-test");

        assertThat(YamlProviderInstances.isInstance(entry)).isFalse();
        Map<String, Object> props = new HashMap<>();
        YamlProviderType.OPENAI.mapTo(entry, props);
        assertThat(props).containsEntry("dvara.llm-gateway.providers.openai.api-key", "sk-test");
    }

    @Test
    void anInstanceMapsUnderItsName() {
        Map<String, Object> props = new HashMap<>();
        YamlProviderInstances.mapTo(instance("together", " https://api.together.xyz/v1 ",
                List.of("llama-3", "mixtral-*")), props);

        assertThat(props)
                .containsEntry("dvara.llm-gateway.providers.instances.together.type", "openai-compatible")
                .containsEntry("dvara.llm-gateway.providers.instances.together.base-url", "https://api.together.xyz/v1")
                .containsEntry("dvara.llm-gateway.providers.instances.together.api-key", "key-together")
                .containsEntry("dvara.llm-gateway.providers.instances.together.models[0]", "llama-3")
                .containsEntry("dvara.llm-gateway.providers.instances.together.models[1]", "mixtral-*")
                .doesNotContainKey("dvara.llm-gateway.providers.openai.api-key");
    }

    @Test
    void twoInstancesMayNotShareAName() {
        List<String> problems = YamlProviderInstances.problems(List.of(
                instance("together", "https://a/v1", List.of("m1")),
                instance("together", "https://b/v1", List.of("m2"))));

        assertThat(problems).containsExactly("providers[1].name: 'together' is already the name of providers[0]; "
                + "each instance needs its own name");
    }

    @Test
    void anInstanceNeedsANameABaseUrlAKeyAndModels() {
        GatewayYamlConfig.ProviderEntry entry = new GatewayYamlConfig.ProviderEntry();
        entry.setType("openai-compatible");
        entry.setModels(List.of());

        assertThat(YamlProviderInstances.problems(List.of(entry)))
                .anyMatch(p -> p.startsWith("providers[0].name: required"))
                .anyMatch(p -> p.startsWith("providers[0].base_url: required"))
                .anyMatch(p -> p.startsWith("providers[0].api_key: required"))
                .anyMatch(p -> p.startsWith("providers[0].models: list the models"));
    }

    @Test
    void anInstanceMayNotTakeATypesName() {
        assertThat(YamlProviderInstances.problems(List.of(instance("openai", "https://a/v1", List.of("m")))))
                .anyMatch(p -> p.contains("'openai' is a provider type"));
    }

    @Test
    void onlyOpenAiCompatibleHasInstances() {
        GatewayYamlConfig.ProviderEntry entry = instance("eu-claude", "https://a/v1", List.of("claude-*"));
        entry.setType("anthropic");

        assertThat(YamlProviderInstances.problems(List.of(entry)))
                .anyMatch(p -> p.startsWith("providers[0].type: a provider that lists models is a named instance"));
    }

    @Test
    void aStarOnlyAtTheEnd() {
        assertThat(YamlProviderInstances.problems(List.of(instance("x", "https://a/v1", List.of("a*b")))))
                .containsExactly("providers[0].models[0]: a '*' may appear only at the end");
    }

    @Test
    void openaiCompatibleWithoutModelsIsStillCheckedAsAnInstance() {
        GatewayYamlConfig.ProviderEntry entry = new GatewayYamlConfig.ProviderEntry();
        entry.setName("together");
        entry.setType("openai-compatible");
        entry.setBaseUrl("https://a/v1");
        entry.setApiKey("k");
        GatewayYamlConfig config = new GatewayYamlConfig();
        config.setProviders(List.of(entry));

        assertThat(GatewayYamlLoader.validate(config))
                .containsExactly("providers[0].models: list the models this instance serves");
    }

    @Test
    void aRemovedPresetIsNamedWithTheProviderThatReplacedIt() {
        GatewayYamlConfig.ProviderEntry entry = instance("fw", null, List.of("accounts/fireworks/models/*"));
        entry.setPreset("fireworks");

        assertThat(YamlProviderInstances.problems(List.of(entry))).containsExactly(
                "providers[0].preset: presets were removed. fireworks is now a provider of its own: set "
                        + "FIREWORKS_API_KEY (or FIREWORKS_ENABLED=true) and route models as fireworks/<model>, or "
                        + "give this instance its own base URL.");
    }

    @Test
    void aRemovedPresetBesideABaseUrlStillMaps() {
        GatewayYamlConfig.ProviderEntry entry = instance("fw", "https://llm.lab.example/v1", List.of("m"));
        entry.setPreset("fireworks");

        assertThat(YamlProviderInstances.problems(List.of(entry))).isEmpty();
        Map<String, Object> props = new HashMap<>();
        YamlProviderInstances.mapTo(entry, props);
        assertThat(props).containsEntry("dvara.llm-gateway.providers.instances.fw.base-url",
                "https://llm.lab.example/v1").doesNotContainKey("dvara.llm-gateway.providers.instances.fw.preset");
    }

    @Test
    void aNamedInstanceNeedsABaseUrl() {
        assertThat(YamlProviderInstances.problems(List.of(instance("together", null, List.of("m")))))
                .containsExactly("providers[0].base_url: required for a named instance, the host's API root");
    }

    @Test
    void dropFieldsMapUnderTheInstance() {
        GatewayYamlConfig.ProviderEntry entry = instance("together", "https://a/v1", List.of("m"));
        entry.setDropFields(List.of(" parallel_tool_calls ", "seed"));
        Map<String, Object> props = new HashMap<>();
        YamlProviderInstances.mapTo(entry, props);

        assertThat(YamlProviderInstances.problems(List.of(entry))).isEmpty();
        assertThat(props)
                .containsEntry("dvara.llm-gateway.providers.instances.together.drop-fields[0]", "parallel_tool_calls")
                .containsEntry("dvara.llm-gateway.providers.instances.together.drop-fields[1]", "seed");
    }

    @Test
    void theFieldsEveryRequestNeedsCannotBeDropped() {
        GatewayYamlConfig.ProviderEntry entry = instance("together", "https://a/v1", List.of("m"));
        entry.setDropFields(List.of("messages", "model", "stream", ""));

        assertThat(YamlProviderInstances.problems(List.of(entry))).containsExactly(
                "providers[0].drop_fields[0]: 'messages' cannot be dropped, every request needs it",
                "providers[0].drop_fields[1]: 'model' cannot be dropped, every request needs it",
                "providers[0].drop_fields[2]: 'stream' cannot be dropped, every request needs it",
                "providers[0].drop_fields[3]: must not be empty");
    }

    private static GatewayYamlConfig.ProviderEntry instance(String name, String baseUrl, List<String> models) {
        GatewayYamlConfig.ProviderEntry entry = new GatewayYamlConfig.ProviderEntry();
        entry.setName(name);
        entry.setType("openai-compatible");
        entry.setBaseUrl(baseUrl);
        entry.setApiKey("key-" + name);
        entry.setModels(models);
        return entry;
    }
}

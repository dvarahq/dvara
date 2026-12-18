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

import static org.assertj.core.api.Assertions.assertThat;

import com.dvarahq.autoconfigure.ProviderAutoConfiguration;
import com.dvarahq.core.provider.LlmProvider;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * The table in {@link YamlProviderType} is compared against the auto-configuration it stands for,
 * in both directions and for the switch each condition reads.
 */
class YamlProviderTypeTest {

    private static final Pattern CONDITION =
            Pattern.compile("dvara\\.llm-gateway\\.providers\\.([a-z-]+)\\.(api-key|enabled)");

    /** type -> the switch its bean condition reads, taken from ProviderAutoConfiguration itself. */
    private static Map<String, YamlProviderType.Switch> registeredProviders() {
        Map<String, YamlProviderType.Switch> found = new TreeMap<>();
        for (Method m : ProviderAutoConfiguration.class.getDeclaredMethods()) {
            if (!m.isAnnotationPresent(Bean.class) || !LlmProvider.class.isAssignableFrom(m.getReturnType())) continue;
            String condition = "";
            ConditionalOnExpression expr = m.getAnnotation(ConditionalOnExpression.class);
            if (expr != null) condition = expr.value();
            ConditionalOnProperty prop = m.getAnnotation(ConditionalOnProperty.class);
            if (prop != null) condition = String.join(" ", prop.name()) + " " + String.join(" ", prop.value());
            Matcher matcher = CONDITION.matcher(condition);
            java.util.Set<String> types = new java.util.TreeSet<>();
            YamlProviderType.Switch sw = null;
            while (matcher.find()) {
                types.add(matcher.group(1));
                // A key-based provider also reads an enabled switch; reading its api-key at all makes it key-based.
                if (sw != YamlProviderType.Switch.API_KEY) {
                    sw = matcher.group(2).equals("api-key") ? YamlProviderType.Switch.API_KEY : YamlProviderType.Switch.ENABLED;
                }
            }
            assertThat(types).as("%s gates on exactly one providers.<type>.api-key or .enabled property", m.getName()).hasSize(1);
            String type = types.iterator().next();
            assertThat(found).as("%s is gated by one bean method only", type).doesNotContainKey(type);
            found.put(type, sw);
        }
        return found;
    }

    /** type -> whether its bean method passes a base-url, read from the auto-configuration's source. */
    private static Map<String, Boolean> beanMethodsReadingBaseUrl() throws java.io.IOException {
        java.nio.file.Path src = java.nio.file.Path.of("src/main/java/com/dvarahq/autoconfigure/ProviderAutoConfiguration.java");
        assertThat(src).exists();
        Map<String, Boolean> reads = new TreeMap<>();
        for (String block : java.nio.file.Files.readString(src).split("\n    @Bean\n")) {
            Matcher name = Pattern.compile("public \\w+Provider \\w+\\(").matcher(block);
            Matcher cond = CONDITION.matcher(block);
            if (!name.find() || !cond.find()) continue;
            reads.put(cond.group(1), block.contains("getBaseUrl()"));
        }
        return reads;
    }

    @Test
    void everyRegisteredProviderIsAccepted_andNothingElse() {
        Map<String, YamlProviderType.Switch> registered = registeredProviders();
        Map<String, YamlProviderType.Switch> table = new TreeMap<>();
        for (YamlProviderType t : YamlProviderType.values()) table.put(t.type(), t.switchedOn());
        assertThat(table).as("the file accepts exactly the providers the auto-configuration registers, switched the way each condition reads")
                .isEqualTo(registered);
        assertThat(registered).hasSize(38);
    }

    /** Three providers have a fixed endpoint; the table must say so, or a file base_url maps into nothing. */
    @Test
    void readsBaseUrl_matchesWhatEachBeanMethodPasses() throws java.io.IOException {
        Map<String, Boolean> fromSource = beanMethodsReadingBaseUrl();
        Map<String, Boolean> table = new TreeMap<>();
        for (YamlProviderType t : YamlProviderType.values()) table.put(t.type(), t.readsBaseUrl());
        assertThat(table).isEqualTo(fromSource);
        assertThat(fromSource).containsEntry("anthropic", true).containsEntry("bedrock", false).containsEntry("mock", false)
                .containsEntry("sagemaker", false);
        assertThat(fromSource.values().stream().filter(b -> !b).count()).isEqualTo(3);
    }

    /**
     * Azure's condition needs base-url as well as the key, and so does a self-hosted server's, which has no
     * default address; the table says so, and only for those.
     */
    @Test
    void onlyAzureSelfHostedAndAccountScopedProvidersNeedABaseUrlToRegister() {
        for (Method m : ProviderAutoConfiguration.class.getDeclaredMethods()) {
            ConditionalOnExpression expr = m.getAnnotation(ConditionalOnExpression.class);
            if (expr == null) continue;
            boolean needsUrl = expr.value().contains(".base-url");
            Matcher matcher = CONDITION.matcher(expr.value());
            assertThat(matcher.find()).isTrue();
            assertThat(YamlProviderType.of(matcher.group(1)).orElseThrow().baseUrlRequiredToRegister())
                    .as(matcher.group(1)).isEqualTo(needsUrl);
        }
        assertThat(java.util.Arrays.stream(YamlProviderType.values()).filter(YamlProviderType::baseUrlRequiredToRegister))
                .containsExactly(YamlProviderType.AZURE_OPENAI, YamlProviderType.AZURE_AI, YamlProviderType.VLLM,
                        YamlProviderType.DATABRICKS, YamlProviderType.CLOUDFLARE);
    }

    /** The file is judged only on what it alone can decide: a base_url a fixed-endpoint provider would never read. */
    @Test
    void aBaseUrlOnAFixedEndpointProvider_isAProblem_andAzureWithoutOneIsNot() {
        GatewayYamlConfig.ProviderEntry bedrock = new GatewayYamlConfig.ProviderEntry();
        bedrock.setType("bedrock");
        bedrock.setBaseUrl("https://proxy.example");
        assertThat(YamlProviderType.BEDROCK.problems(bedrock))
                .containsExactly("base_url: not read by bedrock, whose endpoint is fixed");
        Map<String, Object> props = new HashMap<>();
        YamlProviderType.BEDROCK.mapTo(bedrock, props);
        assertThat(props).containsOnlyKeys("dvara.llm-gateway.providers.bedrock.enabled");
        GatewayYamlConfig.ProviderEntry anthropic = new GatewayYamlConfig.ProviderEntry();
        anthropic.setType("anthropic");
        anthropic.setApiKey("k");
        anthropic.setBaseUrl("https://proxy.example");
        assertThat(YamlProviderType.ANTHROPIC.problems(anthropic)).as("Anthropic's endpoint can be set").isEmpty();
        Map<String, Object> anthropicProps = new HashMap<>();
        YamlProviderType.ANTHROPIC.mapTo(anthropic, anthropicProps);
        assertThat(anthropicProps).containsEntry("dvara.llm-gateway.providers.anthropic.base-url", "https://proxy.example");
        GatewayYamlConfig.ProviderEntry azure = new GatewayYamlConfig.ProviderEntry();
        azure.setType("azure-openai");
        azure.setApiKey("k");
        assertThat(YamlProviderType.AZURE_OPENAI.problems(azure)).as("the URL may come from the environment").isEmpty();
    }

    @Test
    void anApiKeyProviderMapsToWhatItsConditionReads() {
        GatewayYamlConfig.ProviderEntry e = new GatewayYamlConfig.ProviderEntry();
        e.setType("Mistral");
        e.setApiKey("sk-m");
        Map<String, Object> props = new HashMap<>();
        YamlProviderType.of("Mistral").orElseThrow().mapTo(e, props);
        assertThat(props).containsOnly(Map.entry("dvara.llm-gateway.providers.mistral.api-key", "sk-m"));
        e.setBaseUrl("https://proxy.example/v1");
        props.clear();
        YamlProviderType.MISTRAL.mapTo(e, props);
        assertThat(props).containsEntry("dvara.llm-gateway.providers.mistral.base-url", "https://proxy.example/v1");
    }

    @Test
    void azureOpenAiCarriesItsEntraIdSignIn_andNoOtherTypeTakesIt() {
        GatewayYamlConfig.ProviderEntry azure = new GatewayYamlConfig.ProviderEntry();
        azure.setType("azure-openai");
        azure.setBaseUrl("https://my-resource.openai.azure.com/openai");
        azure.setAuth("Entra");
        GatewayYamlConfig.EntraEntry entra = new GatewayYamlConfig.EntraEntry();
        entra.setMode("workload-identity");
        entra.setClientId("22222222-2222-2222-2222-222222222222");
        entra.setTenantId("11111111-1111-1111-1111-111111111111");
        azure.setEntra(entra);
        Map<String, Object> props = new HashMap<>();

        assertThat(YamlProviderType.AZURE_OPENAI.problems(azure)).isEmpty();
        YamlProviderType.AZURE_OPENAI.mapTo(azure, props);

        String p = "dvara.llm-gateway.providers.azure-openai.";
        assertThat(props).containsEntry(p + "auth", "entra")
                .containsEntry(p + "entra.mode", "workload-identity")
                .containsEntry(p + "entra.client-id", "22222222-2222-2222-2222-222222222222")
                .containsEntry(p + "entra.tenant-id", "11111111-1111-1111-1111-111111111111")
                .doesNotContainKey(p + "entra.client-secret")
                .doesNotContainKey(p + "api-key");

        entra.setMode("client-secret");
        entra.setClientSecret("ENC(abc)");
        Map<String, Object> withSecret = new HashMap<>();
        YamlProviderType.AZURE_OPENAI.mapTo(azure, withSecret);
        assertThat(withSecret).containsEntry(p + "entra.client-secret", "ENC(abc)");

        azure.setAuth("password");
        assertThat(YamlProviderType.AZURE_OPENAI.problems(azure)).containsExactly("auth: api-key or entra");

        GatewayYamlConfig.ProviderEntry openai = new GatewayYamlConfig.ProviderEntry();
        openai.setAuth("entra");
        assertThat(YamlProviderType.OPENAI.problems(openai)).containsExactly("auth: read only by azure-openai and azure-ai");
    }

    @Test
    void azureAiCarriesItsEntraIdSignIn_underItsOwnPrefix() {
        GatewayYamlConfig.ProviderEntry foundry = new GatewayYamlConfig.ProviderEntry();
        foundry.setType("azure-ai");
        foundry.setBaseUrl("https://my-resource.services.ai.azure.com/models");
        foundry.setAuth("entra");
        GatewayYamlConfig.EntraEntry entra = new GatewayYamlConfig.EntraEntry();
        entra.setMode("managed-identity");
        foundry.setEntra(entra);
        Map<String, Object> props = new HashMap<>();

        assertThat(YamlProviderType.AZURE_AI.problems(foundry)).isEmpty();
        YamlProviderType.AZURE_AI.mapTo(foundry, props);

        String p = "dvara.llm-gateway.providers.azure-ai.";
        assertThat(props).containsEntry(p + "base-url", "https://my-resource.services.ai.azure.com/models")
                .containsEntry(p + "auth", "entra")
                .containsEntry(p + "entra.mode", "managed-identity")
                .doesNotContainKey(p + "api-key");
        assertThat(YamlProviderType.AZURE_AI.signsInWithEntra()).isTrue();
        assertThat(YamlProviderType.MISTRAL.signsInWithEntra()).isFalse();
    }

    @Test
    void enabledProvidersMapTheirOwnFields() {
        GatewayYamlConfig.ProviderEntry b = new GatewayYamlConfig.ProviderEntry();
        b.setType("bedrock");
        b.setAccessKey("ak");
        b.setSecretKey("sk");
        b.setRegion("eu-west-1");
        Map<String, Object> props = new HashMap<>();
        YamlProviderType.BEDROCK.mapTo(b, props);
        assertThat(props).containsOnly(
                Map.entry("dvara.llm-gateway.providers.bedrock.enabled", "true"),
                Map.entry("dvara.llm-gateway.providers.bedrock.access-key", "ak"),
                Map.entry("dvara.llm-gateway.providers.bedrock.secret-key", "sk"),
                Map.entry("dvara.llm-gateway.providers.bedrock.region", "eu-west-1"));
        GatewayYamlConfig.ProviderEntry o = new GatewayYamlConfig.ProviderEntry();
        o.setType("ollama");
        o.setBaseUrl("http://ollama:11434");
        props.clear();
        YamlProviderType.OLLAMA.mapTo(o, props);
        assertThat(props).containsOnly(
                Map.entry("dvara.llm-gateway.providers.ollama.enabled", "true"),
                Map.entry("dvara.llm-gateway.providers.ollama.base-url", "http://ollama:11434"));
        props.clear();
        YamlProviderType.MOCK.mapTo(new GatewayYamlConfig.ProviderEntry(), props);
        assertThat(props).containsOnly(Map.entry("dvara.llm-gateway.providers.mock.enabled", "true"));
    }

    /** Vertex AI is switched on by enabled, takes its location from region, and needs a project. */
    @Test
    void vertexAiMapsItsProjectLocationAndCredentialsFile_andNeedsAProject() {
        GatewayYamlConfig.ProviderEntry v = new GatewayYamlConfig.ProviderEntry();
        v.setType("vertex-ai");
        assertThat(YamlProviderType.VERTEX_AI.problems(v))
                .containsExactly("project: required for vertex-ai, the Google Cloud project to call");
        v.setProject("my-project");
        v.setRegion("europe-west4");
        v.setCredentialsFile("/etc/dvara/vertex-key.json");
        v.setBaseUrl("https://psc.example");
        assertThat(YamlProviderType.VERTEX_AI.problems(v)).isEmpty();
        Map<String, Object> props = new HashMap<>();
        YamlProviderType.VERTEX_AI.mapTo(v, props);
        assertThat(props).containsOnly(
                Map.entry("dvara.llm-gateway.providers.vertex-ai.enabled", "true"),
                Map.entry("dvara.llm-gateway.providers.vertex-ai.project", "my-project"),
                Map.entry("dvara.llm-gateway.providers.vertex-ai.location", "europe-west4"),
                Map.entry("dvara.llm-gateway.providers.vertex-ai.credentials-file", "/etc/dvara/vertex-key.json"),
                Map.entry("dvara.llm-gateway.providers.vertex-ai.base-url", "https://psc.example"));
    }

    /** Anthropic on Vertex AI takes the same fields as Vertex AI, under its own properties. */
    @Test
    void vertexAnthropicMapsTheSameFields_underItsOwnProperties() {
        GatewayYamlConfig.ProviderEntry v = new GatewayYamlConfig.ProviderEntry();
        v.setType("vertex-anthropic");
        assertThat(YamlProviderType.VERTEX_ANTHROPIC.problems(v))
                .containsExactly("project: required for vertex-anthropic, the Google Cloud project to call");
        v.setProject("my-project");
        v.setRegion("us-east5");
        v.setCredentialsFile("/etc/dvara/vertex-key.json");
        assertThat(YamlProviderType.VERTEX_ANTHROPIC.problems(v)).isEmpty();
        Map<String, Object> props = new HashMap<>();
        YamlProviderType.VERTEX_ANTHROPIC.mapTo(v, props);
        assertThat(props).containsOnly(
                Map.entry("dvara.llm-gateway.providers.vertex-anthropic.enabled", "true"),
                Map.entry("dvara.llm-gateway.providers.vertex-anthropic.project", "my-project"),
                Map.entry("dvara.llm-gateway.providers.vertex-anthropic.location", "us-east5"),
                Map.entry("dvara.llm-gateway.providers.vertex-anthropic.credentials-file", "/etc/dvara/vertex-key.json"));
    }

    @Test
    void unknownTypeIsNotFound_andTheMessageListsTheTable() {
        assertThat(YamlProviderType.of("mistrl")).isEmpty();
        assertThat(YamlProviderType.of(null)).isEmpty();
        assertThat(YamlProviderType.namesForMessage()).startsWith("openai, anthropic").contains("mistral").endsWith("mock");
    }
}

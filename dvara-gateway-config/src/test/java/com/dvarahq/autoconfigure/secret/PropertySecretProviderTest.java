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
package com.dvarahq.autoconfigure.secret;

import com.dvarahq.autoconfigure.GatewayProperties;
import com.dvarahq.core.secret.AesEncryptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PropertySecretProviderTest {

    private GatewayProperties properties;

    @BeforeEach
    void setUp() {
        properties = new GatewayProperties();
    }

    @Test
    void getSecret_openaiApiKey_returnsPlainValue() {
        properties.getProviders().getOpenai().setApiKey("sk-openai-test");

        PropertySecretProvider provider = new PropertySecretProvider(properties, new com.dvarahq.autoconfigure.GatewayEncryptionProperties());

        assertThat(provider.getSecret("provider.openai.api-key")).hasValue("sk-openai-test");
    }

    /** A named instance's key is read under its own name, and an unknown name has none. */
    @Test
    void getSecret_namedInstanceApiKey_isReadUnderItsName() {
        GatewayProperties.InstanceConfig lab = new GatewayProperties.InstanceConfig();
        lab.setApiKey("key-lab");
        properties.getProviders().getInstances().put("lab-host", lab);

        PropertySecretProvider provider = new PropertySecretProvider(properties, new com.dvarahq.autoconfigure.GatewayEncryptionProperties());

        assertThat(provider.getSecret("provider.lab-host.api-key")).hasValue("key-lab");
        assertThat(provider.getSecret("provider.other-host.api-key")).isEmpty();
        assertThat(provider.getSecret("provider.lab-host.secret")).isEmpty();
    }

    @Test
    void getSecret_anthropicApiKey_returnsPlainValue() {
        properties.getProviders().getAnthropic().setApiKey("sk-ant-test");

        PropertySecretProvider provider = new PropertySecretProvider(properties, new com.dvarahq.autoconfigure.GatewayEncryptionProperties());

        assertThat(provider.getSecret("provider.anthropic.api-key")).hasValue("sk-ant-test");
    }

    @Test
    void getSecret_geminiApiKey_returnsPlainValue() {
        properties.getProviders().getGemini().setApiKey("AIza-gemini-test");

        PropertySecretProvider provider = new PropertySecretProvider(properties, new com.dvarahq.autoconfigure.GatewayEncryptionProperties());

        assertThat(provider.getSecret("provider.gemini.api-key")).hasValue("AIza-gemini-test");
    }

    @Test
    void getSecret_bedrockKeys_returnsPlainValues() {
        properties.getProviders().getBedrock().setAccessKey("AKIA-test");
        properties.getProviders().getBedrock().setSecretKey("secret-test");

        PropertySecretProvider provider = new PropertySecretProvider(properties, new com.dvarahq.autoconfigure.GatewayEncryptionProperties());

        assertThat(provider.getSecret("provider.bedrock.access-key")).hasValue("AKIA-test");
        assertThat(provider.getSecret("provider.bedrock.secret-key")).hasValue("secret-test");
    }

    @Test
    void getSecret_vertexAiCredentials_returnsTheJson() {
        properties.getProviders().getVertexAi().setCredentials("{\"type\":\"service_account\"}");

        PropertySecretProvider provider = new PropertySecretProvider(properties, new com.dvarahq.autoconfigure.GatewayEncryptionProperties());

        assertThat(provider.getSecret("provider.vertex-ai.credentials")).hasValue("{\"type\":\"service_account\"}");
    }

    @Test
    void getSecret_vertexAnthropicCredentials_isItsOwn() {
        properties.getProviders().getVertexAi().setCredentials("{\"type\":\"gemini\"}");
        properties.getProviders().getVertexAnthropic().setCredentials("{\"type\":\"service_account\"}");

        PropertySecretProvider provider = new PropertySecretProvider(properties, new com.dvarahq.autoconfigure.GatewayEncryptionProperties());

        assertThat(provider.getSecret("provider.vertex-anthropic.credentials")).hasValue("{\"type\":\"service_account\"}");
    }

    @Test
    void everyKeyedProviderResolvesItsOwnApiKey() {
        // Every provider whose bean registers on its api-key property must resolve here, or the
        // first request fails asking for a secret nothing can answer.
        GatewayProperties.Providers p = properties.getProviders();
        java.util.Map<String, GatewayProperties.ProviderConfig> keyed = new java.util.LinkedHashMap<>();
        keyed.put("openai", p.getOpenai());
        keyed.put("anthropic", p.getAnthropic());
        keyed.put("gemini", p.getGemini());
        keyed.put("azure-openai", p.getAzureOpenai());
        keyed.put("azure-ai", p.getAzureAi());
        keyed.put("mistral", p.getMistral());
        keyed.put("cohere", p.getCohere());
        keyed.put("groq", p.getGroq());
        keyed.put("qwen", p.getQwen());
        keyed.put("deepseek", p.getDeepseek());
        keyed.put("moonshot", p.getMoonshot());
        keyed.put("chatglm", p.getChatglm());
        keyed.put("grok", p.getGrok());
        keyed.put("perplexity", p.getPerplexity());
        keyed.put("typesafe", p.getTypesafe());
        keyed.put("cloudflare", p.getCloudflare());
        keyed.put("elevenlabs", p.getElevenlabs());
        keyed.put("deepgram", p.getDeepgram());
        keyed.put("tavily", p.getTavily());
        keyed.put("voyage", p.getVoyage());
        keyed.put("jina", p.getJina());
        keyed.put("nomic", p.getNomic());
        keyed.put("sambanova", p.getSambanova());
        keyed.put("cerebras", p.getCerebras());
        keyed.put("deepinfra", p.getDeepinfra());
        keyed.put("openrouter", p.getOpenrouter());
        keyed.put("fireworks", p.getFireworks());
        keyed.put("together", p.getTogether());
        keyed.put("nvidia-nim", p.getNvidiaNim());
        keyed.put("vllm", p.getVllm());
        keyed.forEach((name, config) -> config.setApiKey("key-for-" + name));
        PropertySecretProvider provider = new PropertySecretProvider(properties, new com.dvarahq.autoconfigure.GatewayEncryptionProperties());

        keyed.keySet().forEach(name ->
                assertThat(provider.getSecret("provider." + name + ".api-key"))
                        .as(name).hasValue("key-for-" + name));
    }

    @Test
    void ernieResolvesItsApiKeyAndClientSecret() {
        GatewayProperties.ErnieConfig ernie = properties.getProviders().getErnie();
        ernie.setApiKey("qianfan-key");
        ernie.setClientSecret("ernie-secret");
        PropertySecretProvider provider = new PropertySecretProvider(properties, new com.dvarahq.autoconfigure.GatewayEncryptionProperties());

        assertThat(provider.getSecret("provider.ernie.api-key")).hasValue("qianfan-key");
        assertThat(provider.getSecret("provider.ernie.client-secret")).hasValue("ernie-secret");
    }

    @Test
    void azureEntraClientSecrets_resolveFromTheirOwnSettings() {
        properties.getProviders().getAzureOpenai().getEntra().setClientSecret("openai-app-secret");
        properties.getProviders().getAzureAi().getEntra().setClientSecret("foundry-app-secret");
        PropertySecretProvider provider = new PropertySecretProvider(properties, new com.dvarahq.autoconfigure.GatewayEncryptionProperties());

        assertThat(provider.getSecret("provider.azure-openai.client-secret")).hasValue("openai-app-secret");
        assertThat(provider.getSecret("provider.azure-ai.client-secret")).hasValue("foundry-app-secret");
        assertThat(provider.hasSecret("provider.azure-openai.client-secret")).isTrue();
    }

    @Test
    void azureEntraClientSecret_unsetIsEmpty() {
        PropertySecretProvider provider = new PropertySecretProvider(properties, new com.dvarahq.autoconfigure.GatewayEncryptionProperties());

        assertThat(provider.getSecret("provider.azure-openai.client-secret")).isEmpty();
        assertThat(provider.getSecret("provider.azure-ai.client-secret")).isEmpty();
    }

    @Test
    void getSecret_missingKey_returnsEmpty() {
        PropertySecretProvider provider = new PropertySecretProvider(properties, new com.dvarahq.autoconfigure.GatewayEncryptionProperties());

        assertThat(provider.getSecret("provider.openai.api-key")).isEmpty();
    }

    @Test
    void getSecret_unknownKey_returnsEmpty() {
        PropertySecretProvider provider = new PropertySecretProvider(properties, new com.dvarahq.autoconfigure.GatewayEncryptionProperties());

        assertThat(provider.getSecret("provider.unknown.api-key")).isEmpty();
    }

    @Test
    void getSecret_encPrefix_decryptsValue() {
        String masterPassword = "my-master-password";
        String encrypted = AesEncryptor.encrypt("sk-real-secret", masterPassword);

        properties.getProviders().getOpenai().setApiKey("ENC:" + encrypted);
        com.dvarahq.autoconfigure.GatewayEncryptionProperties encryption =
                new com.dvarahq.autoconfigure.GatewayEncryptionProperties();
        encryption.setMasterPassword(masterPassword);

        PropertySecretProvider provider = new PropertySecretProvider(properties, encryption);

        assertThat(provider.getSecret("provider.openai.api-key")).hasValue("sk-real-secret");
    }

    @Test
    void getSecret_encPrefix_noMasterPassword_throws() {
        String encrypted = AesEncryptor.encrypt("secret", "some-password");
        properties.getProviders().getOpenai().setApiKey("ENC:" + encrypted);
        // master password not set

        PropertySecretProvider provider = new PropertySecretProvider(properties, new com.dvarahq.autoconfigure.GatewayEncryptionProperties());

        assertThatThrownBy(() -> provider.getSecret("provider.openai.api-key"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("master-password is not set");
    }

    @Test
    void getSecret_blankValue_returnsEmpty() {
        properties.getProviders().getOpenai().setApiKey("   ");

        PropertySecretProvider provider = new PropertySecretProvider(properties, new com.dvarahq.autoconfigure.GatewayEncryptionProperties());

        assertThat(provider.getSecret("provider.openai.api-key")).isEmpty();
    }
}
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
import com.dvarahq.providers.ProviderTypes;
import com.dvarahq.providers.compatible.CompatiblePreset;
import com.dvarahq.providers.compatible.OpenAiCompatibleInstanceProvider;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.BeanFactoryAware;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.web.client.RestClient;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * Registers one provider bean per named instance under {@code dvara.llm-gateway.providers.instances}.
 *
 * <p>The number of instances is known only from the configuration, so they cannot be {@code @Bean} methods. Each one
 * becomes an ordinary {@link com.dvarahq.core.provider.LlmProvider} bean, built by
 * {@link ProviderAutoConfiguration#instanceProvider} with the same client as every other provider (response limits,
 * TLS, the upstream rate-limit tracker), so the registry, health, resilience and usage see it like any other.
 *
 * <p>A misconfigured instance stops the start with a message that names it, rather than registering a provider that
 * would fail on its first call.
 */
class ProviderInstanceRegistrar implements BeanDefinitionRegistryPostProcessor, BeanFactoryAware {

    static final String PROPERTY = "dvara.llm-gateway.providers.instances";

    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,62}");

    private final Environment environment;
    private BeanFactory beanFactory;

    ProviderInstanceRegistrar(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void setBeanFactory(BeanFactory beanFactory) {
        this.beanFactory = beanFactory;
    }

    @Override
    public void postProcessBeanDefinitionRegistry(BeanDefinitionRegistry registry) throws BeansException {
        Map<String, GatewayProperties.InstanceConfig> instances = Binder.get(environment)
                .bind(PROPERTY, Bindable.mapOf(String.class, GatewayProperties.InstanceConfig.class))
                .orElse(Map.of());
        for (Map.Entry<String, GatewayProperties.InstanceConfig> e : instances.entrySet()) {
            String name = e.getKey();
            check(name, e.getValue());
            RootBeanDefinition definition = new RootBeanDefinition(OpenAiCompatibleInstanceProvider.class,
                    () -> build(name));
            registry.registerBeanDefinition(beanName(name), definition);
        }
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
        // Nothing to do: the definitions are complete when registered.
    }

    static String beanName(String instance) {
        return "providerInstance." + instance;
    }

    private OpenAiCompatibleInstanceProvider build(String name) {
        GatewayProperties props = beanFactory.getBean(GatewayProperties.class);
        return beanFactory.getBean(ProviderAutoConfiguration.class).instanceProvider(name,
                props.getProviders().getInstances().get(name), beanFactory.getBean(SecretProvider.class),
                beanFactory.getBean(RestClient.Builder.class));
    }

    /**
     * The instance's API root: its own {@code base-url} when set, otherwise its preset's hosted address, otherwise
     * null.
     */
    static String baseUrl(GatewayProperties.InstanceConfig config) {
        return baseUrl(config, CompatiblePreset.of(config.getPreset()).orElse(null));
    }

    private static String baseUrl(GatewayProperties.InstanceConfig config, CompatiblePreset preset) {
        if (config.getBaseUrl() != null && !config.getBaseUrl().isBlank()) {
            return config.getBaseUrl().strip();
        }
        return preset == null ? null : preset.defaultBaseUrl().orElse(null);
    }

    static void check(String name, GatewayProperties.InstanceConfig config) {
        String where = PROPERTY + "." + name;
        if (!NAME.matcher(name).matches()) {
            throw new IllegalStateException(where + ": the instance name must be lower-case letters, digits and "
                    + "dashes, starting with a letter");
        }
        if (ProviderTypes.ALL.contains(name) || "mock".equals(name) || "openai-compatible".equals(name)) {
            throw new IllegalStateException(where + ": '" + name + "' is a provider type; give the instance a name "
                    + "of its own");
        }
        if (config == null || !"openai-compatible".equals(config.getType())) {
            throw new IllegalStateException(where + ".type: only openai-compatible has named instances");
        }
        CompatiblePreset preset = null;
        if (config.getPreset() != null && !config.getPreset().isBlank()) {
            preset = CompatiblePreset.of(config.getPreset()).orElseThrow(() -> new IllegalStateException(
                    where + ".preset: '" + config.getPreset().strip() + "' is not a known host (valid: "
                            + String.join(", ", CompatiblePreset.ids()) + ")"));
        }
        if (baseUrl(config, preset) == null) {
            throw new IllegalStateException(where + ".base-url: required, the host's API root"
                    + (preset == null ? "" : " (the " + preset.id() + " preset is self-hosted, so it has none)"));
        }
        for (String field : config.getDropFields() == null ? java.util.List.<String>of() : config.getDropFields()) {
            if (field != null && OpenAiCompatibleInstanceProvider.NEVER_DROPPED.contains(field.strip())) {
                throw new IllegalStateException(where + ".drop-fields: '" + field.strip()
                        + "' cannot be dropped, every request needs it");
            }
        }
        if (config.getModels() == null || config.getModels().isEmpty()
                || config.getModels().stream().anyMatch(m -> m == null || m.isBlank())) {
            throw new IllegalStateException(where + ".models: list the models this instance serves");
        }
    }
}

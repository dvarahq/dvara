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
package com.dvarahq.autoconfigure.gemini;

import com.dvarahq.core.gemini.GeminiCacheRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigureOrder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;

/**
 * Registers {@link InMemoryGeminiCacheRegistry} unless the application or another module registered a
 * {@link GeminiCacheRegistry}.
 *
 * <p>Runs last ({@link AutoConfigureOrder} at lowest precedence), so a registry another auto-configuration
 * registers, one shared by several instances say, is seen and this one stands down.
 *
 * <p>Only where Gemini's API is served: an application that embeds the engines without the request path has no
 * context cache routes, so nothing would put an entry here.
 *
 * <p>The size: {@code dvara.llm-gateway.gemini.cached-contents.max-entries} (100000).
 */
@AutoConfiguration
@AutoConfigureOrder(Ordered.LOWEST_PRECEDENCE)
@ConditionalOnClass(name = "com.dvarahq.server.v1.GeminiController")
public class GeminiCacheRegistryAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(GeminiCacheRegistry.class)
    public GeminiCacheRegistry inMemoryGeminiCacheRegistry(
            @Value("${dvara.llm-gateway.gemini.cached-contents.max-entries:100000}") int maxEntries) {
        return new InMemoryGeminiCacheRegistry(maxEntries);
    }
}

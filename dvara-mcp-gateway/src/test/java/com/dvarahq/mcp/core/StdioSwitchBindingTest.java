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
package com.dvarahq.mcp.core;

import org.junit.jupiter.api.Tag;
import com.dvarahq.mcp.core.upstream.NativeMcpUpstreamConnector;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.web.client.RestClient;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code DVARA_MCP_STDIO_ENABLED} in the process environment reaches the connector the shipped
 * configuration builds, the way Spring Boot reads the environment. A bogus value stops the start; a misspelt name
 * binds nothing and leaves the default, on.
 */
@Tag("integration")
class StdioSwitchBindingTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(McpToolSyncAutoConfiguration.class))
            .withBean(RestClient.Builder.class, RestClient::builder)
            // As a Spring Boot application does, so the configuration's other values (a Duration, a date) convert.
            .withInitializer(context -> context.getBeanFactory().setConversionService(
                    org.springframework.boot.convert.ApplicationConversionService.getSharedInstance()));

    private ApplicationContextRunner withEnv(Map<String, Object> env) {
        return runner.withInitializer(context -> {
            var sources = context.getEnvironment().getPropertySources();
            sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
            sources.addLast(new SystemEnvironmentPropertySource(
                    StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, env));
        });
    }

    @Test
    void onByDefault() {
        withEnv(Map.of()).run(context -> assertThat(context.getBean(NativeMcpUpstreamConnector.class)
                .stdioDisabled()).isFalse());
    }

    @Test
    void theEnvVarTurnsItOff() {
        withEnv(Map.of("DVARA_MCP_STDIO_ENABLED", "false")).run(context ->
                assertThat(context.getBean(NativeMcpUpstreamConnector.class).stdioDisabled()).isTrue());
    }

    @Test
    void theEnvVarTurnsItOn() {
        withEnv(Map.of("DVARA_MCP_STDIO_ENABLED", "true")).run(context ->
                assertThat(context.getBean(NativeMcpUpstreamConnector.class).stdioDisabled()).isFalse());
    }

    @Test
    void aBogusValueStopsTheStart() {
        withEnv(Map.of("DVARA_MCP_STDIO_ENABLED", "bogus")).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("bogus");
        });
    }

    @Test
    void aMisspeltNameBindsNothing() {
        withEnv(Map.of("DVARA_MCP_STDIO_ENABLE", "false")).run(context ->
                assertThat(context.getBean(NativeMcpUpstreamConnector.class).stdioDisabled()).isFalse());
    }
}

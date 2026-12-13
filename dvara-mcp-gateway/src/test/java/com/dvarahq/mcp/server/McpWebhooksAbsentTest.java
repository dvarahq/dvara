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
package com.dvarahq.mcp.server;

import com.dvarahq.mcp.core.McpGatewayAutoConfiguration;
import com.dvarahq.mcp.server.config.NativeMcpServerConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The open side of the webhooks add-on: without mcp-gateway-webhooks, the MCP plane receives no webhook
 * decision and sends no webhook. It maps no approval endpoint, checks no signed link, and none of its beans needs a
 * webhook type to start. The paid side, the module present, is {@code McpWebhooksAddOnTest} in mcp-gateway-webhooks.
 */
class McpWebhooksAbsentTest {

    private static final String WEBHOOK_PACKAGE = ".webhook.";

    @Test
    void thePlaneMapsNoWebhookApprovalEndpoint() {
        assertThat(Arrays.stream(McpPlaneAutoConfiguration.class.getAnnotation(Import.class).value())
                .map(Class::getSimpleName))
                .doesNotContain("WebhookApprovalController");
        assertThatThrownBy(() -> Class.forName("com.dvarahq.mcp.server.web.WebhookApprovalController"))
                .as("the endpoint is the add-on's, not on the plane's class path")
                .isInstanceOf(ClassNotFoundException.class);
    }

    @Test
    void thePlaneChecksNoSignedLink() {
        assertThat(Arrays.stream(McpGatewayAutoConfiguration.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(Bean.class))
                .map(m -> m.getReturnType().getName()))
                .noneMatch(n -> n.contains(WEBHOOK_PACKAGE));
        assertThatThrownBy(() -> Class.forName("com.dvarahq.gateway.audit.webhook.HmacApprovalTokenValidator"))
                .isInstanceOf(ClassNotFoundException.class);
    }

    /** Nothing fails at startup without the add-on: no plane bean needs a webhook type. */
    @Test
    void noPlaneBeanNeedsAWebhookTypeToStart() {
        List<String> needed = new ArrayList<>();
        for (Class<?> config : List.of(McpGatewayAutoConfiguration.class, NativeMcpServerConfiguration.class,
                McpPlaneAutoConfiguration.class)) {
            for (Method method : config.getDeclaredMethods()) {
                if (!method.isAnnotationPresent(Bean.class)) {
                    continue;
                }
                for (Parameter parameter : method.getParameters()) {
                    if (parameter.getType().getName().contains(WEBHOOK_PACKAGE)) {
                        needed.add(config.getSimpleName() + "#" + method.getName() + "(" + parameter.getType() + ")");
                    }
                }
            }
        }
        assertThat(needed).as("a bean that needs a webhook type is the add-on's").isEmpty();
    }

    /** The plane's webhook use sites name no paid webhook type, so they can move to an open module. */
    @Test
    void thePlanesWebhookUseSitesNameNoPaidWebhookType() throws Exception {
        Path main = Path.of("src", "main", "java", "com", "dvarahq", "mcp");
        for (Path site : List.of(main.resolve("core/McpGatewayAutoConfiguration.java"),
                main.resolve("server/McpPlaneAutoConfiguration.java"))) {
            assertThat(site).as("run from the mcp-gateway-core module").exists();
            assertThat(Files.readString(site)).as(site + " names a paid webhook type")
                    .doesNotContain("com.dvarahq.gateway.core.webhook.")
                    .doesNotContain("com.dvarahq.gateway.audit.webhook.")
                    .doesNotContainPattern("\\bWebhookDispatcher\\b")
                    .doesNotContainPattern("\\bWebhookApprovalController\\.class\\b");
        }
    }
}

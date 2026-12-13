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
import com.dvarahq.gateway.core.mcp.McpServerCache;
import com.dvarahq.mcp.server.config.NativeMcpServerConfiguration;
import com.dvarahq.mcp.server.metrics.McpMetrics;
import com.dvarahq.mcp.server.web.McpAccessLogFilter;
import com.dvarahq.mcp.server.web.McpExceptionHandler;
import com.dvarahq.mcp.server.web.McpGatewayExceptionAdvice;
import com.dvarahq.mcp.server.web.McpMetricsFilter;
import com.dvarahq.mcp.server.web.McpGatewayController;
import com.dvarahq.mcp.server.web.McpTraceIdFilter;
import com.dvarahq.core.plane.GatewayPlane;
import com.dvarahq.gateway.core.plane.PlaneExceptionResolver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.web.servlet.HandlerExceptionResolver;

/**
 * Registers the MCP plane's web layer inside the merged gateway process.
 *
 * <p><b>Why anything is needed.</b> When the MCP gateway was its own application, {@code
 * McpGatewayApplication} sat at {@code com.dvarahq.mcp.server} and component-scanned the controllers
 * and filters beneath it. The merge moved them under a main class at {@code com.dvarahq.server},
 * which does not reach them — so they were registered by nothing and every {@code /mcp/} path 404'd
 * in a process that was otherwise correctly configured and wired.
 *
 * <p><b>Why this NAMES each class instead of scanning.</b> Three scanning approaches were measured
 * and every one made things worse — see {@code GatewayServerApplication}'s javadoc for the numbers.
 * The reason is the same each time: a component scan registers what it finds unconditionally, and
 * wrapping it in a conditional auto-configuration only gates whether the SCAN runs, not whether each
 * bean it finds belongs. Wherever the condition held, the entire package arrived at once, including
 * beans whose own conditions would have excluded them.
 *
 * <p>{@code @Import} has no such reach: the set is exactly the classes listed, so a class added
 * to these packages later does NOT silently appear in every context — someone has to decide it
 * belongs and name it here. That is the property the scan could not offer, and it is worth the
 * annual cost of adding a line when a genuinely new plane component is written.
 *
 * <p>It is {@code @Import} rather than eight {@code @Bean} methods for one reason: a {@code @Bean}
 * method restates its target's constructor, so every constructor change needs a matching edit here
 * or the build breaks in a file nobody was working in. {@code @Import} keeps constructor injection
 * where it already is. The explicitness being bought — one line per component, no wildcard — is
 * identical.
 *
 * <p><b>The condition is the plane's own cache</b>, not a licence check and not a property. {@code
 * McpServerCache} comes from {@code McpGatewayAutoConfiguration}, so this follows the plane wherever
 * the plane goes and cannot drift from it the way an independently-written second condition would.
 * The plane needs no licence, so on a data-plane web application the surface is always
 * there.
 */
/*
 * `after` is load-bearing, not tidiness. @ConditionalOnBean only sees what earlier
 * auto-configurations have already registered, so without this the condition is evaluated before
 * McpGatewayAutoConfiguration has contributed McpServerCache, silently matches nothing, and the whole
 * @Import is skipped — the native transport then 404s at its own path. McpConfigRefresherAutoConfiguration
 * carries the same `after` for the same reason.
 */
@AutoConfiguration(after = McpGatewayAutoConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBean(McpServerCache.class)
@Import({
        McpMetrics.class,
        McpGatewayController.class,
        com.dvarahq.mcp.server.web.McpBusinessStreamController.class,
        McpExceptionHandler.class,
        // The GatewayException mapping lives in its own package-scoped advice so it stops
        // losing to the unscoped LLM handler. It must be named here: this plane is wired by
        // @Import, not a scan, so a new class in the package is registered only when someone adds
        // the line. That property is the point of @Import — and it is exactly what the first cut
        // of this fix missed, shipping a bean Spring never constructed.
        McpGatewayExceptionAdvice.class,
        McpTraceIdFilter.class,
        // RFC 9728 protected-resource metadata; 404 unless dvara.mcp-gateway.oauth.enabled.
        com.dvarahq.mcp.server.web.ProtectedResourceMetadataController.class,
        // The MCP Registry read API (GET /mcp/v0.1/servers...); 404 unless dvara.mcp-gateway.discovery.enabled.
        com.dvarahq.mcp.server.web.McpRegistryApiController.class,
        McpAccessLogFilter.class,
        McpMetricsFilter.class,
        // Names the MCP server on the LLM plane's record of a sampling model call the gateway made.
        com.dvarahq.mcp.server.web.McpSamplingOriginFilter.class,
        // The approval endpoint, /v1/webhooks/actions/{action}, is registered by a webhooks add-on,
        // not here. Without the add-on the plane receives no webhook decision.
        // The native-MCP servlet transport, its handler and its guard filter. A @Configuration
        // rather than stereotyped components, and equally unreachable from the merged main class.
        NativeMcpServerConfiguration.class,
})
@org.springframework.boot.context.properties.EnableConfigurationProperties(
        com.dvarahq.mcp.server.web.McpRegistryApiProperties.class)
public class McpPlaneAutoConfiguration {

    /**
     * An exception on an {@code /mcp/} path is answered by this plane's advices, in the MCP envelope,
     * rather than by whichever catch-all advice comes first. See {@link PlaneExceptionResolver}.
     */
    @Bean
    public PlaneExceptionResolver mcpPlaneExceptionResolver(
            @Qualifier("handlerExceptionResolver") ObjectProvider<HandlerExceptionResolver> mvc) {
        return new PlaneExceptionResolver(GatewayPlane.MCP, "com.dvarahq.mcp.server", mvc.getIfAvailable());
    }
}

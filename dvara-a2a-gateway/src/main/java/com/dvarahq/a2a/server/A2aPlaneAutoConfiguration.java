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
package com.dvarahq.a2a.server;

import com.dvarahq.a2a.server.web.A2aController;
import com.dvarahq.a2a.server.web.A2aExceptionHandler;
import com.dvarahq.a2a.server.web.A2aGatewayExceptionAdvice;
import com.dvarahq.a2a.server.web.A2aAccessLogFilter;
import com.dvarahq.a2a.server.web.A2aMetricsFilter;
import com.dvarahq.a2a.server.web.A2aTraceIdFilter;
import com.dvarahq.a2a.core.A2aGatewayAutoConfiguration;
import com.dvarahq.gateway.core.a2a.A2aPolicyEngine;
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
 * Registers the A2A plane's web layer inside the merged gateway process. The MCP sibling,
 * {@code McpPlaneAutoConfiguration}, carries the full reasoning — why the set is NAMED rather than
 * scanned, and why the condition is one of the plane's own beans.
 *
 * <p>The condition here is {@code A2aPolicyEngine} rather than a cache, matching what {@code
 * A2aConfigRefresherAutoConfiguration} already keys on: the A2A plane has no registry cache, so its
 * policy engine is the bean whose presence means the plane is wired.
 */
@AutoConfiguration(after = A2aGatewayAutoConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBean(A2aPolicyEngine.class)
@Import({
        A2aController.class,
        com.dvarahq.a2a.server.web.A2aPushNotificationController.class,   // Where peers post push notifications
        // GET /a2a/.well-known/ard.json, the caller's agents as an ARD manifest; 404 unless a2a.discovery.ard.enabled.
        com.dvarahq.a2a.server.web.A2aArdController.class,
        A2aExceptionHandler.class,
        A2aGatewayExceptionAdvice.class,   // See McpPlaneAutoConfiguration

        A2aTraceIdFilter.class,
        // An access-log line and a request metric for every /a2a/** request, refused ones included,
        // as McpPlaneAutoConfiguration registers for /mcp/**. The open runtime's filters own only LLM paths.
        A2aAccessLogFilter.class,
        A2aMetricsFilter.class,
        // Reads each request's A2A-Version and refuses a version the gateway does not serve.
        com.dvarahq.a2a.server.web.A2aVersionFilter.class,
})
public class A2aPlaneAutoConfiguration {

    /** An exception on an {@code /a2a/} path is answered by this plane's advices. See the MCP sibling. */
    @Bean
    public PlaneExceptionResolver a2aPlaneExceptionResolver(
            @Qualifier("handlerExceptionResolver") ObjectProvider<HandlerExceptionResolver> mvc) {
        return new PlaneExceptionResolver(GatewayPlane.A2A, "com.dvarahq.a2a.server", mvc.getIfAvailable());
    }
}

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
package com.dvarahq.a2a.core.push;

import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aEndpointTransport;
import com.dvarahq.gateway.core.a2a.A2aHopRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The beans of governed A2A push notifications. Imported by {@code A2aGatewayAutoConfiguration}. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(A2aPushProperties.class)
public class A2aPushConfiguration {

    private static final Logger log = LoggerFactory.getLogger(A2aPushConfiguration.class);

    @Bean
    public A2aPushConfigs a2aPushConfigs(A2aPushProperties properties,
                                         @Value("${dvara.audit.hmac-secret:}") String auditSecret,
                                         ObjectProvider<WorkspaceRepository> workspaces) {
        A2aPushConfigs configs = new A2aPushConfigs(A2aPushCallbacks.fromAuditSecret(auditSecret), properties,
                workspaces.getIfAvailable());
        if (configs.available()) {
            log.info("A2A push notifications are governed: peers post to {}/a2a/{{agentId}}/push:notify/…",
                    properties.getCallbackBaseUrl());
        } else {
            log.warn("A2A push notifications cannot be governed: {}. A push config is refused unless its workspace "
                    + "sets {}=direct.", configs.unavailableReason(), A2aPushConfigs.DELIVERY_KEY);
        }
        return configs;
    }

    /** A push config inside a message: checked and rewritten on message/send (a chain filter) and message/stream. */
    @Bean
    public A2aInlinePushConfig a2aInlinePushConfig(A2aPushConfigs configs, A2aEndpointTransport transport) {
        return new A2aInlinePushConfig(configs, transport);
    }

    @Bean
    @ConditionalOnMissingBean
    public A2aPushDelivery a2aPushDelivery(A2aPushProperties properties, A2aEndpointTransport transport,
                                           ObjectProvider<com.dvarahq.a2a.core.A2aHopTracing> tracing) {
        // A notification is delivered in the trace of the peer's post that carried it.
        org.springframework.web.client.RestClient client = A2aPushDelivery.defaultClient(properties).mutate()
                .requestInterceptor(com.dvarahq.a2a.core.A2aHopTracing.orNone(tracing.getIfAvailable()).interceptor())
                .build();
        return new A2aPushDelivery(client, properties, transport);
    }

    @Bean
    public A2aPushReceiver a2aPushReceiver(A2aPushProperties properties,
                                           @Value("${dvara.audit.hmac-secret:}") String auditSecret,
                                           A2aAgentRepository agents, PiiEnforcer piiEnforcer,
                                           A2aAuditWriter auditWriter, A2aHopRepository hops,
                                           A2aPushDelivery delivery,
                                           ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meters) {
        A2aPushReceiver receiver = new A2aPushReceiver(A2aPushCallbacks.fromAuditSecret(auditSecret), properties,
                agents, piiEnforcer, auditWriter, hops, delivery);
        receiver.setMeterRegistry(meters.getIfAvailable());
        return receiver;
    }
}

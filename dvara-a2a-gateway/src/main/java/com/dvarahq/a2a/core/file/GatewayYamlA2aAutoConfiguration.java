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
package com.dvarahq.a2a.core.file;

import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aApiKeyBindingRepository;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aHopRepository;
import com.dvarahq.gateway.core.a2a.A2aPolicyRepository;
import com.dvarahq.gateway.core.a2a.card.A2aCardSigningKeyRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * The A2A plane of a gateway that runs alone, with no control plane: its agents, policies, API-key bindings
 * and Agent Card signing keys from {@code gateway.yaml} ({@link GatewayYamlA2a}), and its hop records and audit events
 * in the gateway's own audit record, the file audit chain on an open build.
 *
 * <p>Off on a gateway serving from the config bundle, which has its own stores, and in the control plane. Each store
 * steps aside for another already there. A session kill counts on this gateway only: the session tracker keeps it in
 * memory, so no kill store is added here. A change to the {@code a2a} section takes effect at the next start.
 */
@AutoConfiguration(beforeName = "com.dvarahq.a2a.core.A2aGatewayAutoConfiguration")
@Conditional(GatewayYamlA2aAutoConfiguration.NotControlPlane.class)
@ConditionalOnProperty(name = "dvara.data-plane.serve-from-bundle", havingValue = "false", matchIfMissing = true)
public class GatewayYamlA2aAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(GatewayYamlA2aAutoConfiguration.class);

    @Bean
    GatewayYamlA2a gatewayYamlA2a(Environment environment) {
        GatewayYamlA2a a2a = GatewayYamlA2a.load(environment::getProperty);
        log.info("The A2A plane reads gateway.yaml: {} agent(s), {} policy(ies), {} key binding(s), "
                        + "{} card signing key(s).", a2a.agents().size(), a2a.policies().size(),
                a2a.keyBindings().size(), a2a.cardSigningKeys().size());
        return a2a;
    }

    @Bean
    @ConditionalOnMissingBean(A2aAgentRepository.class)
    public FileA2aAgentRepository fileA2aAgentRepository(GatewayYamlA2a a2a) {
        return new FileA2aAgentRepository(a2a.agents());
    }

    @Bean
    @ConditionalOnMissingBean(A2aPolicyRepository.class)
    public FileA2aPolicyRepository fileA2aPolicyRepository(GatewayYamlA2a a2a) {
        return new FileA2aPolicyRepository(a2a.policies());
    }

    @Bean
    @ConditionalOnMissingBean(A2aApiKeyBindingRepository.class)
    public FileA2aApiKeyBindingRepository fileA2aApiKeyBindingRepository(GatewayYamlA2a a2a) {
        return new FileA2aApiKeyBindingRepository(a2a.keyBindings());
    }

    @Bean
    @ConditionalOnMissingBean(A2aCardSigningKeyRepository.class)
    public FileA2aCardSigningKeyRepository fileA2aCardSigningKeyRepository(GatewayYamlA2a a2a) {
        return new FileA2aCardSigningKeyRepository(a2a.cardSigningKeys());
    }

    @Bean
    @ConditionalOnMissingBean(A2aHopRepository.class)
    public AuditChainA2aHopRepository auditChainA2aHopRepository(ObjectProvider<AuditWriter> auditWriter) {
        return new AuditChainA2aHopRepository(writeThrough(auditWriter));
    }

    /**
     * The plane's audit events go to the gateway's audit record. {@code @Primary}, because a do-nothing writer is
     * always registered; off when a local store spools the A2A chain instead.
     */
    @Bean
    @Primary
    @ConditionalOnExpression("'${dvara.llm-gateway.local-store.path:}' == ''")
    public A2aAuditWriter auditChainA2aAuditWriter(ObjectProvider<AuditWriter> auditWriter) {
        return new AuditChainA2aAuditWriter(writeThrough(auditWriter));
    }

    /**
     * Not in the control plane. The control plane ships {@code META-INF/dvara/control-plane.marker}; the MCP plane's
     * {@code ConditionalOnMcpDataPlane} reads the same marker.
     */
    static class NotControlPlane implements Condition {

        static final String CONTROL_PLANE_MARKER = "META-INF/dvara/control-plane.marker";

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            ClassLoader loader = context.getClassLoader() != null
                    ? context.getClassLoader() : getClass().getClassLoader();
            return loader.getResource(CONTROL_PLANE_MARKER) == null;
        }
    }

    /**
     * The application's audit writer, looked up when an event is written. An application that runs this plane
     * always has one: the open build registers its own. One that has none, such as a test slice that loads the
     * class path's auto-configurations, still starts, and its A2A events are dropped.
     *
     * <p>Not a {@code @ConditionalOnBean}: the open audit writer is registered by the configuration that runs last,
     * and this one must run before the A2A plane's, so the condition would be judged before that writer exists.
     */
    private static AuditWriter writeThrough(ObjectProvider<AuditWriter> auditWriter) {
        return event -> {
            AuditWriter writer = auditWriter.getIfAvailable();
            if (writer != null) {
                writer.write(event);
            }
        };
    }
}

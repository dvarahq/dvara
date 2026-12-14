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

import static org.assertj.core.api.Assertions.assertThat;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aApiKeyBindingRepository;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aHopRepository;
import com.dvarahq.gateway.core.a2a.A2aPolicyRepository;
import com.dvarahq.gateway.core.a2a.card.A2aCardSigningKeyRepository;
import com.dvarahq.gateway.core.defaults.NoOpA2aAuditWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** Where the gateway.yaml A2A stores start, and where they step aside. */
@Tag("integration")
class GatewayYamlA2aAutoConfigurationTest {

    @TempDir
    Path dir;

    private ApplicationContextRunner runner() throws Exception {
        Path file = dir.resolve("gateway.yaml");
        Files.writeString(file, """
                a2a:
                  agents:
                    - agent_id: billing
                      endpoint_url: https://billing.example.com/a2a
                """);
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(GatewayYamlA2aAutoConfiguration.class))
                .withBean(AuditWriter.class, () -> event -> { })
                .withBean("noOpA2aAuditWriter", A2aAuditWriter.class, NoOpA2aAuditWriter::new)
                .withPropertyValues("DVARA_CONFIG_FILE=" + file);
    }

    @Test
    void aGatewayThatRunsAloneReadsItsA2aSettingsFromTheFile() throws Exception {
        runner().run(context -> {
            assertThat(context.getBean(A2aAgentRepository.class).findByAgentIdAndWorkspaceId("billing", "default"))
                    .isPresent();
            assertThat(context).hasSingleBean(A2aPolicyRepository.class)
                    .hasSingleBean(A2aApiKeyBindingRepository.class)
                    .hasSingleBean(A2aCardSigningKeyRepository.class);
            assertThat(context.getBean(A2aHopRepository.class)).isInstanceOf(AuditChainA2aHopRepository.class);
            assertThat(context.getBean(A2aAuditWriter.class)).isInstanceOf(AuditChainA2aAuditWriter.class);
        });
    }

    @Test
    void aGatewayServingFromTheBundleStartsNoneOfIt() throws Exception {
        runner().withPropertyValues("dvara.data-plane.serve-from-bundle=true").run(context -> {
            assertThat(context).doesNotHaveBean(GatewayYamlA2a.class)
                    .doesNotHaveBean(A2aAgentRepository.class)
                    .doesNotHaveBean(A2aHopRepository.class);
            assertThat(context.getBean(A2aAuditWriter.class)).isInstanceOf(NoOpA2aAuditWriter.class);
        });
    }

    @Test
    void aLocalStoreKeepsTheA2aChain() throws Exception {
        runner().withPropertyValues("dvara.llm-gateway.local-store.path=/tmp/spool").run(context ->
                assertThat(context.getBean(A2aAuditWriter.class)).isInstanceOf(NoOpA2aAuditWriter.class));
    }

    @Test
    void anotherSourceWins() throws Exception {
        A2aAgentRepository other = Mockito.mock(A2aAgentRepository.class);
        runner().withBean("otherAgents", A2aAgentRepository.class, () -> other).run(context -> {
            assertThat(context.getBean(A2aAgentRepository.class)).isSameAs(other);
            assertThat(context).hasSingleBean(A2aPolicyRepository.class);
        });
    }

    @Test
    void aMistakeInTheSectionStopsTheStart() throws Exception {
        ApplicationContextRunner runner = runner();
        Files.writeString(dir.resolve("gateway.yaml"), "a2a:\n  agents:\n    - endpoint_url: https://x\n");
        runner.run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause()
                    .hasMessageContaining("a2a.agents[0].agent_id: required field is missing");
        });
    }

    @Test
    void anApplicationWithNoAuditWriterStillStarts() throws Exception {
        Path file = dir.resolve("gateway.yaml");
        Files.writeString(file, "a2a:\n  agents: []\n");
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(GatewayYamlA2aAutoConfiguration.class))
                .withBean("noOpA2aAuditWriter", A2aAuditWriter.class, NoOpA2aAuditWriter::new)
                .withPropertyValues("DVARA_CONFIG_FILE=" + file)
                .run(context -> {
                    assertThat(context).hasNotFailed().doesNotHaveBean(AuditWriter.class);
                    assertThat(context.getBean(A2aHopRepository.class)).isInstanceOf(AuditChainA2aHopRepository.class);
                    assertThat(context.getBean(A2aAuditWriter.class)).isInstanceOf(AuditChainA2aAuditWriter.class);
                    context.getBean(A2aAuditWriter.class).write(new AuditEvent(
                            "e1", Instant.now(), "default", "A2A_TEST", Map.of()));
                });
    }

    @Test
    void theAuditWriterGetsTheEvents() throws Exception {
        List<AuditEvent> seen = new CopyOnWriteArrayList<>();
        Path file = dir.resolve("gateway.yaml");
        Files.writeString(file, "a2a:\n  agents: []\n");
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(GatewayYamlA2aAutoConfiguration.class))
                .withBean(AuditWriter.class, () -> seen::add)
                .withBean("noOpA2aAuditWriter", A2aAuditWriter.class, NoOpA2aAuditWriter::new)
                .withPropertyValues("DVARA_CONFIG_FILE=" + file)
                .run(context -> {
                    context.getBean(A2aAuditWriter.class).write(new AuditEvent(
                            "e1", Instant.now(), "default", "A2A_TEST", Map.of()));
                    assertThat(seen).extracting(AuditEvent::eventType).containsExactly("A2A_TEST");
                });
    }
}

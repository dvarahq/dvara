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
import com.dvarahq.gateway.core.a2a.A2aApiKeyBinding;
import com.dvarahq.gateway.core.a2a.A2aHopRecord;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The stores a gateway that runs alone keeps its A2A settings and records in. */
class GatewayYamlA2aStoresTest {

    private static final GatewayYamlA2a A2A = GatewayYamlA2a.parse("""
            a2a:
              agents:
                - agent_id: billing
                  workspace: acme
                  endpoint_url: https://billing.example.com/a2a
                - agent_id: notes
                  endpoint_url: https://notes.example.com/a2a
              policies:
                - name: live
                  workspace: acme
                  dsl: "rules: []"
                - name: paused
                  workspace: acme
                  dsl: "rules: []"
                  status: draft
              key_bindings:
                - api_key_id: key-1
                  workspace: acme
                  agent_id: billing
            """, "gateway.yaml", null);

    @Test
    void agentsAreFoundByWorkspaceAndId() {
        FileA2aAgentRepository agents = new FileA2aAgentRepository(A2A.agents());
        assertThat(agents.findByAgentIdAndWorkspaceId("billing", "acme")).isPresent();
        assertThat(agents.findByAgentIdAndWorkspaceId("billing", "default")).isEmpty();
        assertThat(agents.findByWorkspaceId("default")).extracting("agentId").containsExactly("notes");
        assertThat(agents.findById("acme:billing")).isPresent();
        assertThat(agents.findPage("acme", 10, 0)).hasSize(1);
    }

    @Test
    void onlyAnActivePolicyIsEnforced_andItsHistoryIsTheOneVersion() {
        FileA2aPolicyRepository policies = new FileA2aPolicyRepository(A2A.policies());
        assertThat(policies.findActiveForWorkspace("acme")).extracting("name").containsExactly("live");
        assertThat(policies.findByWorkspaceId("acme")).hasSize(2);
        assertThat(policies.getVersionHistory("acme:live")).singleElement()
                .satisfies(v -> assertThat(v.version()).isEqualTo(1));
        assertThat(policies.getVersion("acme:live", 1)).isPresent();
        assertThat(policies.getVersion("acme:live", 2)).isEmpty();
    }

    @Test
    void aKeyIsBoundToItsAgent() {
        FileA2aApiKeyBindingRepository bindings = new FileA2aApiKeyBindingRepository(A2A.keyBindings());
        assertThat(bindings.findByApiKeyId("key-1")).map(A2aApiKeyBinding::agentId).contains("billing");
        assertThat(bindings.findByWorkspaceId("acme")).hasSize(1);
        assertThat(bindings.findByApiKeyId("key-2")).isEmpty();
    }

    @Test
    void aHopIsWrittenToTheAuditRecord() {
        List<AuditEvent> written = new ArrayList<>();
        AuditChainA2aHopRepository hops = new AuditChainA2aHopRepository(written::add);
        Instant at = Instant.parse("2026-12-13T10:00:00Z");
        hops.save(A2aHopRecord.builder().id("hop-1").workspaceId("acme").sessionId("s-1").sourceAgentId("planner")
                .targetAgentId("billing").skill("refund").httpStatus(200).latencyMs(12).timestamp(at)
                .tags(Map.of("team", "finance")).build());

        assertThat(written).singleElement().satisfies(e -> {
            assertThat(e.eventType()).isEqualTo("A2A_HOP");
            assertThat(e.workspaceId()).isEqualTo("acme");
            assertThat(e.timestamp()).isEqualTo(at);
            assertThat(e.payload()).containsEntry("hop_id", "hop-1").containsEntry("target_agent_id", "billing")
                    .containsEntry("skill", "refund").containsEntry("http_status", 200)
                    .containsEntry("tags", Map.of("team", "finance"))
                    .doesNotContainKey("error_code");
        });
        assertThat(hops.findAll()).isEmpty();
    }

    @Test
    void thePlanesAuditEventsGoToTheAuditRecord() {
        List<AuditEvent> written = new ArrayList<>();
        AuditEvent event = new AuditEvent("e-1", Instant.now(), "acme", "A2A_HOP_INTENT", Map.of());
        new AuditChainA2aAuditWriter(written::add).write(event);
        assertThat(written).containsExactly(event);
    }
}

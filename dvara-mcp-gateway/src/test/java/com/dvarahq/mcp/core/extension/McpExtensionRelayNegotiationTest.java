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
package com.dvarahq.mcp.core.extension;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * An extension the gateway relays is granted when the workspace allows it, on a 2026-07-28 request, and on an
 * answer for the workspace ({@code server/discover}) only when one of its servers declares it. Without a relay it is
 * refused {@code not_supported}, as before.
 */
class McpExtensionRelayNegotiationTest {

    private static final String CHARTS = "com.example/charts";
    private static final McpExtensionRelays RELAYS = new McpExtensionRelays(List.of(
            new McpExtensionRelay(CHARTS, Set.of(CHARTS), Set.of())));

    private AuditWriter audit;
    private McpExtensionGovernor governor;

    @BeforeEach
    void setUp() {
        audit = mock(AuditWriter.class);
        governor = new McpExtensionGovernor(McpExtensionAllowList.parse("com.example/*"), null, audit, Set.of(),
                Clock.fixed(Instant.parse("2026-10-07T10:00:00Z"), ZoneOffset.UTC));
        governor.setRelays(RELAYS);
    }

    private static McpExtensionGovernor.Caller caller(String usage) {
        return new McpExtensionGovernor.Caller("ws-1", "client", "1", "2026-07-28", usage, "trace-1");
    }

    @Test
    void aRelayedExtensionIsGrantedOnARequestWithItsSettings() {
        assertThat(governor.negotiate(Map.of(CHARTS, Map.of("version", "2")), caller("request_meta")))
                .isEqualTo(Map.of(CHARTS, Map.of("version", "2")));
        verify(audit, never()).write(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void withoutARelayTheExtensionIsNotSupported() {
        governor.setRelays(McpExtensionRelays.NONE);

        assertThat(governor.negotiate(Map.of(CHARTS, Map.of()), caller("request_meta"))).isEmpty();
        assertThat(reason()).isEqualTo(McpExtensionGovernor.NOT_SUPPORTED);
    }

    @Test
    void theAllowListStillDecidesFirst() {
        governor = new McpExtensionGovernor(McpExtensionAllowList.NONE, null, audit, Set.of(), Clock.systemUTC());
        governor.setRelays(RELAYS);

        assertThat(governor.negotiate(Map.of(CHARTS, Map.of()), caller("request_meta"))).isEmpty();
        assertThat(reason()).isEqualTo("not_allowed");
    }

    @Test
    void serverDiscoverGrantsItOnlyWhenAServerOfTheWorkspaceDeclaresIt() {
        assertThat(governor.negotiate(Map.of(CHARTS, Map.of()), caller("server/discover"), Set.of(CHARTS)))
                .containsOnlyKeys(CHARTS);

        assertThat(governor.negotiate(Map.of(CHARTS, Map.of()), caller("server/discover"),
                Set.of("com.example/other"))).isEmpty();
        assertThat(reason()).isEqualTo(McpExtensionGovernor.NOT_OFFERED);
    }

    /** A handshake caller cannot declare it on each request, so the gateway could not relay it on a call. */
    @Test
    void initializeDoesNotGrantARelayedExtension() {
        assertThat(governor.negotiate(Map.of(CHARTS, Map.of()), caller("initialize"), Set.of(CHARTS))).isEmpty();
        assertThat(reason()).isEqualTo(McpExtensionGovernor.REQUIRES_STATELESS);
    }

    @Test
    void anExtensionTheGatewayServesItselfIsStillGrantedEverywhere() {
        governor = new McpExtensionGovernor(McpExtensionAllowList.parse("com.example/*"), null, audit,
                Set.of("com.example/own"), Clock.systemUTC());

        assertThat(governor.negotiate(Map.of("com.example/own", Map.of()), caller("initialize"), Set.of()))
                .containsOnlyKeys("com.example/own");
    }

    @Test
    void relaysRefuseTwoClaimsOnOneKeyAndCoreKeys() {
        assertThatThrownBy(() -> new McpExtensionRelays(List.of(
                new McpExtensionRelay("a.b/one", Set.of("a.b/key"), Set.of()),
                new McpExtensionRelay("a.b/two", Set.of("a.b/key"), Set.of()))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("a.b/key");
        assertThatThrownBy(() -> new McpExtensionRelays(List.of(
                new McpExtensionRelay("a.b/one", Set.of("io.modelcontextprotocol/serverInfo"), Set.of()))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("core");
    }

    private String reason() {
        ArgumentCaptor<AuditEvent> event = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, org.mockito.Mockito.atLeastOnce()).write(event.capture());
        AuditEvent last = event.getAllValues().getLast();
        assertThat(last.eventType()).isEqualTo(McpExtensionGovernor.DENIED_EVENT);
        return String.valueOf(last.payload().get("reason"));
    }
}

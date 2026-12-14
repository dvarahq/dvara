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
package com.dvarahq.a2a.core;

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The A2A version policy: what a request is read as, and what is refused. */
class A2aProtocolVersionsTest {

    private final A2aProtocolVersions defaults = A2aProtocolVersions.defaults();

    @Test
    void aRequestThatNamesNoVersionIsRead_as03() {
        for (String blank : new String[] {null, "", "  "}) {
            var r = defaults.resolve(blank, blank);
            assertThat(r.supported()).isTrue();
            assertThat(r.version()).isEqualTo("0.3");
            assertThat(r.source()).isEqualTo(A2aProtocolVersions.Source.NONE);
            assertThat(r.requested()).isNull();
        }
    }

    @Test
    void theHeaderWinsOverTheParameter() {
        var r = defaults.resolve("0.3", "9.9");
        assertThat(r.version()).isEqualTo("0.3");
        assertThat(r.source()).isEqualTo(A2aProtocolVersions.Source.HEADER);
    }

    @Test
    void theParameterIsReadWhenThereIsNoHeader() {
        var r = defaults.resolve(null, "0.3");
        assertThat(r.version()).isEqualTo("0.3");
        assertThat(r.source()).isEqualTo(A2aProtocolVersions.Source.PARAMETER);
        assertThat(defaults.resolve(null, "0.5").supported()).isFalse();
    }

    /** §3.6: versions match on Major.Minor; a patch is not considered. */
    @Test
    void aPatchIsIgnored() {
        assertThat(defaults.resolve("0.3.1", null).version()).isEqualTo("0.3");
        assertThat(defaults.resolve(" 0.3 ", null).version()).isEqualTo("0.3");
        assertThat(A2aProtocolVersions.majorMinor("1.0.1")).isEqualTo("1.0");
        assertThat(A2aProtocolVersions.majorMinor("01.0")).isEqualTo("1.0");
    }

    /** 1.0 is served by default; with the switch off it is refused rather than read with 0.3 rules. */
    @Test
    void version10IsServedByDefault_andRefusedWhenSwitchedOff() {
        assertThat(defaults.served()).containsExactly("0.3", "1.0");
        assertThat(defaults.resolve("1.0", null).version()).isEqualTo("1.0");
        assertThat(defaults.resolve("1.0.1", null).version()).isEqualTo("1.0");

        var off = new A2aProtocolVersions(false);
        var refused = off.resolve("1.0", null);
        assertThat(refused.supported()).isFalse();
        assertThat(refused.requested()).isEqualTo("1.0");
        assertThat(off.served()).containsExactly("0.3");
    }

    @Test
    void anythingElseIsRefused_andTheCallersTextIsMadeSafe() {
        for (String bad : List.of("0.5", "2.0", "1", "v1.0", "latest", "0.3;1.0")) {
            assertThat(defaults.resolve(bad, null).supported()).as(bad).isFalse();
        }
        var r = defaults.resolve("x\u0001".repeat(40), null);
        assertThat(r.requested()).hasSize(32).doesNotContain("\u0001");
    }

    @Test
    void everyPeerIsSent03UntilTheCardChoosesIt() {
        assertThat(A2aProtocolVersions.peerVersion(A2aAgent.builder().agentId("b").build())).isEqualTo("0.3");
    }

    @Test
    void theHopsVersionsAreStampedOnItsAuditPayload() {
        Map<String, Object> p = new LinkedHashMap<>();
        A2aProtocolVersions.stamp(p, A2aRequest.builder().protocolVersion("0.3").protocolVersionSource("none")
                .resolvedAgent(A2aAgent.builder().agentId("b").build()).build());
        assertThat(p).containsEntry("a2a_version", "0.3").containsEntry("a2a_version_source", "none")
                .containsEntry("peer_a2a_version", "0.3");

        Map<String, Object> none = new LinkedHashMap<>();
        A2aProtocolVersions.stamp(none, A2aRequest.builder().build());
        assertThat(none).isEmpty();
    }

    /**
     * The audit payload names the method on the wire beside the version-neutral operation: the caller's name
     * (only when it named one, on the JSON-RPC endpoint) and the name sent to the peer at the peer's version.
     */
    @Test
    void theHopsMethodNamesAreStampedOnItsAuditPayload() {
        A2aAgent v1Peer = A2aAgent.builder().agentId("b").build();
        v1Peer.setPeerProtocol(new com.dvarahq.gateway.core.a2a.A2aPeerProtocol("1.0", "JSONRPC", null,
                com.dvarahq.gateway.core.a2a.A2aPeerProtocol.Source.INTERFACES, null));
        Map<String, Object> p = new LinkedHashMap<>();
        A2aProtocolVersions.stamp(p, A2aRequest.builder().protocolVersion("0.3").operation("tasks/get")
                .callerMethod("tasks/get").resolvedAgent(v1Peer).build());
        assertThat(p).containsEntry("a2a_method", "tasks/get").containsEntry("peer_a2a_method", "GetTask");

        Map<String, Object> route = new LinkedHashMap<>();
        A2aProtocolVersions.stamp(route, A2aRequest.builder().protocolVersion("0.3").operation("message/send")
                .resolvedAgent(A2aAgent.builder().agentId("c").build()).build());
        assertThat(route).as("a route doorway names no method").doesNotContainKey("a2a_method")
                .containsEntry("peer_a2a_method", "message/send");
    }

    @Test
    void aPeersVersionRefusalIsRecognisedInEitherBinding() {
        assertThat(A2aProtocolVersions.isVersionNotSupported(Map.of("error", Map.of("code", -32009)))).isTrue();
        assertThat(A2aProtocolVersions.isVersionNotSupported(
                Map.of("type", "https://a2a-protocol.org/errors/version-not-supported"))).isTrue();
        assertThat(A2aProtocolVersions.isVersionNotSupported(Map.of("error", Map.of("code", -32602)))).isFalse();
        assertThat(A2aProtocolVersions.isVersionNotSupported(Map.of("error", Map.of("code", "a2a_x")))).isFalse();
        assertThat(A2aProtocolVersions.isVersionNotSupported(null)).isFalse();
    }

    /**
     * The card's version: the header, else the newest served (1.0 by default, 0.3 with 1.0 off); an unserved
     * or malformed one is unsupported. Never the request rule's 0.3 default.
     */
    @Test
    void aCardIsServedInTheHeadersVersion_elseTheNewestServed() {
        A2aProtocolVersions both = A2aProtocolVersions.defaults();
        assertThat(both.resolveCard(null).version()).isEqualTo("1.0");
        assertThat(both.resolveCard(" ").source()).isEqualTo(A2aProtocolVersions.Source.NONE);
        assertThat(both.resolveCard("0.3.0").version()).isEqualTo("0.3");
        assertThat(both.resolveCard("1.0").source()).isEqualTo(A2aProtocolVersions.Source.HEADER);
        assertThat(both.resolveCard("0.5").supported()).isFalse();
        assertThat(both.resolveCard("latest").supported()).isFalse();

        A2aProtocolVersions only03 = new A2aProtocolVersions(false);
        assertThat(only03.resolveCard(null).version()).isEqualTo("0.3");
        assertThat(only03.resolveCard("1.0").supported()).isFalse();
    }
}

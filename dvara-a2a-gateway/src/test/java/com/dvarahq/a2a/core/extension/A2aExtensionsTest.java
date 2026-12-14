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
package com.dvarahq.a2a.core.extension;

import com.dvarahq.gateway.core.a2a.A2aRequest;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** Reading the {@code A2A-Extensions} header and a card's {@code capabilities.extensions}. */
class A2aExtensionsTest {

    private static final String TS = "https://a2a-protocol.org/extensions/timestamp/v1";
    private static final String TRACE = "https://ext.example.com/trace/v1";

    @Test
    void theHeaderIsCommaSeparatedOverEveryLineWithDuplicatesDropped() {
        assertThat(A2aExtensions.parseHeader(Collections.enumeration(List.of(TS + " , " + TRACE, TS, " "))))
                .containsExactly(TS, TRACE);
        assertThat(A2aExtensions.parseHeader(Collections.enumeration(List.<String>of()))).isNull();
        assertThat(A2aExtensions.parseHeader((List<String>) null)).isNull();
    }

    @Test
    void theHeaderIsReadUpToALimit() {
        String many = String.join(",", IntStream.range(0, 100).mapToObj(i -> "https://e.example/" + i).toList());
        assertThat(A2aExtensions.parseHeader(List.of(many))).hasSize(A2aExtensions.MAX_REQUESTED);
    }

    @Test
    void aCardDeclaresItsExtensionsUnderCapabilities() {
        Map<String, Object> card = Map.of("capabilities", Map.of("extensions", List.of(
                Map.of("uri", TS, "required", true, "params", Map.of("x", 1)),
                Map.of("uri", TRACE, "description", "traces"),
                Map.of("uri", "not a uri"),
                Map.of("description", "no uri"),
                Map.of("uri", TS, "required", false))));

        assertThat(A2aExtensions.declared(card)).containsExactly(
                new A2aExtensions.Declared(TS, true), new A2aExtensions.Declared(TRACE, false));
        assertThat(A2aExtensions.declared(Map.of("name", "no capabilities"))).isEmpty();
        assertThat(A2aExtensions.declared(null)).isEmpty();
    }

    @Test
    void aPeerCannotSayItActivatedAnExtensionTheGatewayDidNotSend() {
        assertThat(A2aExtensions.peerActivated(List.of(TS + ", " + TRACE), List.of(TS))).containsExactly(TS);
        assertThat(A2aExtensions.peerActivated(null, List.of(TS))).isNull();
    }

    @Test
    void aHopEventCarriesTheExtensionsAskedForSentAndActivated() {
        A2aRequest r = new A2aRequest();
        r.setRequestedExtensions(List.of(TS, "https://bad.example/\u0007"));
        r.setActiveExtensions(List.of(TS));
        r.setPeerActivatedExtensions(List.of(TS));
        Map<String, Object> payload = new LinkedHashMap<>();

        A2aExtensions.stamp(payload, r);

        assertThat(payload).containsEntry("extensions_requested", List.of(TS, "https://bad.example/?"))
                .containsEntry("extensions_active", List.of(TS))
                .containsEntry("extensions_peer_activated", List.of(TS));
        Map<String, Object> none = new LinkedHashMap<>();
        A2aExtensions.stamp(none, new A2aRequest());
        assertThat(none).isEmpty();
    }
}

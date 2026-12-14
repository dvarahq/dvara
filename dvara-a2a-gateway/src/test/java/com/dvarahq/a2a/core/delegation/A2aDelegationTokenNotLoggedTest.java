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
package com.dvarahq.a2a.core.delegation;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.dvarahq.a2a.core.chain.DefaultA2aFilterChain;
import com.dvarahq.a2a.core.filter.A2aDelegationChainFilter;
import com.dvarahq.a2a.core.filter.A2aDelegationFilter;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aDelegationChain;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * The delegation token is never written to a log, even with DEBUG on for {@code com.dvarahq.a2a}.
 * {@code A2aRequest} left the header copy out of {@code toString()}, but the token has a second copy in {@code params}:
 * the caller's, in {@code message.metadata["dvara.delegation"]}, and the one the gateway forwards, written there by
 * {@code forward}. One logged request published a valid, signed token.
 */
@ExtendWith(OutputCaptureExtension.class)
class A2aDelegationTokenNotLoggedTest {

    private static final String WS = "acme-travel";
    private static final String SESSION = "trip-42";

    private final A2aDelegationSigner signer = A2aDelegationSigner.fromSecrets("delegation-key-for-logging-tests", null);
    private final A2aDelegation delegation = new A2aDelegation(signer, new A2aDelegationProperties(),
            mock(A2aAuditWriter.class));
    private final Logger a2aLogger = (Logger) LoggerFactory.getLogger("com.dvarahq.a2a");
    private Level before;

    @BeforeEach
    void debugOn() {
        before = a2aLogger.getLevel();
        a2aLogger.setLevel(Level.DEBUG);
    }

    @AfterEach
    void debugBack() {
        a2aLogger.setLevel(before);
    }

    private String chain(String... entries) {
        long now = java.time.Instant.now().getEpochSecond();
        return signer.sign(new A2aDelegationChain(2, WS, SESSION, java.util.Arrays.stream(entries).map(A2aDelegationChain.Hop::fromV1).toList(), now, now + 900));
    }

    /** A hop that carries the chain twice, as an SDK copying headers and metadata sends it. */
    private static A2aRequest hop(String token) {
        Map<String, Object> metadata = new LinkedHashMap<>(Map.of("skill", "itinerary", "dvara.delegation", token));
        Map<String, Object> message = new LinkedHashMap<>(Map.of("role", "user", "metadata", metadata,
                "parts", List.of(Map.of("kind", "text", "text", "plan it"))));
        Map<String, Object> params = new LinkedHashMap<>(Map.of("message", message));
        return A2aRequest.builder().workspaceId(WS).apiKeyId("k-app").principal("acme-app").sessionId(SESSION)
                .traceId("tr-3013").targetAgentId("planner").skill("itinerary").operation("message/send")
                .params(params).delegationToken(token).build();
    }

    /**
     * The issue's example: a developer turns DEBUG on to trace a hop, and code on the hop logs the request, as any
     * {@code log.debug("… {}", request)} would. Neither the inbound token nor the one forwarded appears; the depth and
     * the agents do.
     */
    @Test
    void aHopWithTheTokenInTheHeaderAndTheMetadataLogsNoToken(CapturedOutput output) {
        String inbound = chain("planner::plan", "budget::price");
        List<A2aRequest> forwarded = new ArrayList<>();
        org.slf4j.Logger hopLog = LoggerFactory.getLogger("com.dvarahq.a2a.core.test.Hop");
        A2aFilter terminal = new A2aFilter() {
            @Override
            public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
                hopLog.debug("forwarding {}", request);
                forwarded.add(request);
                return A2aResponse.builder().httpStatus(200).body(Map.of("history", List.of(request.getParams())))
                        .build();
            }

            @Override
            public int order() {
                return 1000;
            }
        };
        A2aRequest request = hop(inbound);

        A2aResponse response = new DefaultA2aFilterChain(List.of(new A2aDelegationChainFilter(delegation),
                new A2aDelegationFilter(delegation), terminal)).doFilter(request);
        hopLog.debug("answered {}", response);

        String outbound = forwarded.get(0).getOutboundDelegation();
        assertThat(outbound).isNotBlank();
        assertThat(output.getAll())
                .contains("forwarding A2aRequest(")
                .contains("A2A delegation chain forwarded: depth=3 agents=[planner, budget, planner]")
                .contains("[redacted]")
                .doesNotContain(inbound)
                .doesNotContain(outbound);
    }

    /** After forward the request's params hold the newly signed token; its toString() does not. */
    @Test
    void toStringAfterForwardHoldsNoToken() {
        A2aRequest request = hop(chain("planner::plan"));
        assertThat(delegation.admit(request)).isEmpty();
        delegation.forward(request);
        String outbound = request.getOutboundDelegation();

        assertThat(((Map<?, ?>) ((Map<?, ?>) request.getParams().get("message")).get("metadata"))
                .get("dvara.delegation")).as("the peer still gets it").isEqualTo(outbound);
        assertThat(request.toString()).doesNotContain(outbound).doesNotContain(request.getDelegationToken())
                .contains("dvara.delegation=[redacted]").contains("skill=itinerary");
    }

    // ---------------------------------------------------------------- the source rule

    private static final Pattern LOG_CALL = Pattern.compile("\\b(log|LOG|logger)\\.(trace|debug|info|warn|error)\\(");
    /** A log call's arguments that pass the params, or a body that can echo them, whole. */
    private static final Pattern RAW_ARGUMENT = Pattern.compile(
            "getParams\\(\\)\\s*[,)]|[,(]\\s*params\\s*[,)]|getBody\\(\\)\\s*[,)]|[,(]\\s*body\\s*[,)]");

    /**
     * No log call in the A2A plane passes {@code params} (or a reply body) whole. A request or response may be logged,
     * because their {@code toString()} redacts the token; a raw map is not.
     */
    @Test
    void noLogCallInTheA2aPlanePassesParamsWhole() throws IOException {
        List<String> offences = new ArrayList<>();
        for (Path root : List.of(Path.of("src/main/java"),
                Path.of("../dvara-contract/src/main/java/com/dvarahq/gateway/core/a2a"))) {
            assertThat(root).as("source root %s", root).isDirectory();
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                    List<String> lines = Files.readAllLines(file);
                    for (int i = 0; i < lines.size(); i++) {
                        if (!LOG_CALL.matcher(lines.get(i)).find()) {
                            continue;
                        }
                        // A call can run over a few lines; read up to its end.
                        StringBuilder call = new StringBuilder(lines.get(i));
                        for (int j = i + 1; j < lines.size() && !call.toString().contains(");") && j < i + 6; j++) {
                            call.append(' ').append(lines.get(j).trim());
                        }
                        if (RAW_ARGUMENT.matcher(call).find()) {
                            offences.add(file + ":" + (i + 1) + ": " + call.toString().trim());
                        }
                    }
                }
            }
        }
        assertThat(offences).as("log calls that pass params or a body whole; log the request, or pick fields")
                .isEmpty();
    }
}

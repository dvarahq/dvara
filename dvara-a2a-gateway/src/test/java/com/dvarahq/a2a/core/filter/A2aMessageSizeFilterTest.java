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
package com.dvarahq.a2a.core.filter;

import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * The A2A plane had no message-size limit, and the PII scan's cost grows faster than the message:
 * 64 KB took 82 s and 512 KB did not finish. The size filter refuses an oversized message before any scan.
 */
class A2aMessageSizeFilterTest {

    private final AtomicInteger downstream = new AtomicInteger();
    private final A2aFilterChain chain = request -> {
        downstream.incrementAndGet();
        return A2aResponse.builder().httpStatus(200).body(Map.of("result", Map.of())).build();
    };

    private static A2aRequest message(String... texts) {
        List<Map<String, Object>> parts = new ArrayList<>();
        for (String t : texts) {
            Map<String, Object> part = new LinkedHashMap<>();
            part.put("kind", "text");
            part.put("text", t);
            parts.add(part);
        }
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", "user");
        msg.put("parts", parts);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("message", msg);
        return A2aRequest.builder().workspaceId("t1").operation("message/send").params(params).build();
    }

    @Test
    void anOversizedMessageIsRefusedWith413AndNothingDownstreamRuns() {
        A2aResponse r = new A2aMessageSizeFilter(100).filter(message("x".repeat(101)), chain);

        assertThat(r.getHttpStatus()).isEqualTo(413);
        assertThat(r.getErrorCode()).isEqualTo("A2A_MESSAGE_TOO_LARGE");
        assertThat(r.getErrorMessage()).isEqualTo("Message exceeds maximum length: 101 > 100");
        assertThat(downstream).hasValue(0);
    }

    @Test
    void theLimitIsOnTheWholeMessage_notEachPart() {
        A2aResponse r = new A2aMessageSizeFilter(100).filter(message("x".repeat(60), "y".repeat(60)), chain);

        assertThat(r.getErrorCode()).isEqualTo("A2A_MESSAGE_TOO_LARGE");
        assertThat(downstream).hasValue(0);
    }

    @Test
    void aMessageAtTheLimitPasses() {
        A2aResponse r = new A2aMessageSizeFilter(100).filter(message("x".repeat(50), "y".repeat(50)), chain);

        assertThat(r.getHttpStatus()).isEqualTo(200);
        assertThat(downstream).hasValue(1);
    }

    @Test
    void zeroTurnsTheLimitOff() {
        new A2aMessageSizeFilter(0).filter(message("x".repeat(200_000)), chain);

        assertThat(downstream).hasValue(1);
    }

    /** The issue's 8 MB case never returned; refusing it must not read its text more than once. */
    @Test
    void aVeryLargeMessageIsRefusedQuickly() {
        A2aRequest huge = message("a".repeat(8 * 1024 * 1024));
        A2aResponse r = assertTimeoutPreemptively(Duration.ofSeconds(2),
                () -> new A2aMessageSizeFilter(50_000).filter(huge, chain));

        assertThat(r.getHttpStatus()).isEqualTo(413);
    }

    @Test
    void runsAfterAuditAndBeforePolicyAndThePiiScan() {
        int order = new A2aMessageSizeFilter(1).order();
        assertThat(order).isGreaterThan(new A2aAuditFilter(null, null).order())
                .isLessThan(new A2aPolicyFilter(null).order())
                .isLessThan(new A2aPiiFilter(null, null).order());
    }
}

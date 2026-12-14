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

import com.dvarahq.a2a.core.governance.DefaultA2aLoopDetector;
import com.dvarahq.gateway.core.a2a.A2aLoopDetectionResult;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.trace.RequestIds;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Every delegation hop gets a session id. */
class A2aSessionIdsTest {

    @Test
    void aCallersSessionIdAlwaysWinsOverTheContextId() {
        assertThat(A2aSessionIds.resolve("trip-42", "conv-7")).isEqualTo("trip-42");
    }

    @Test
    void withNoHeaderTheContextIdIsTheSession() {
        assertThat(A2aSessionIds.resolve(null, "conv-7")).isEqualTo("ctx:conv-7");
        assertThat(A2aSessionIds.resolve("  ", "conv-7")).isEqualTo("ctx:conv-7");
    }

    @Test
    void aHeaderTheIdCheckRefusesIsTreatedAsAbsent() {
        assertThat(A2aSessionIds.resolve("bad id\nwith newline", "conv-7")).isEqualTo("ctx:conv-7");
    }

    @Test
    void withNoHeaderAndNoContextIdASessionIsMinted() {
        String first = A2aSessionIds.resolve(null, null);
        String second = A2aSessionIds.resolve(null, "");
        assertThat(first).isNotBlank().isNotEqualTo(second);
        assertThat(RequestIds.isSafe(first)).isTrue();
        assertThat(RequestIds.isSafe(second)).isTrue();
    }

    /** A contextId the id check refuses is hashed, not dropped, so the same conversation keeps one session. */
    @Test
    void anUnsafeContextIdIsHashedToAStableSafeSession() {
        String contextId = "conv with spaces/and/slashes " + "x".repeat(200);
        String first = A2aSessionIds.resolve(null, contextId);
        assertThat(first).startsWith("ctx:").isEqualTo(A2aSessionIds.resolve(null, contextId));
        assertThat(RequestIds.isSafe(first)).isTrue();
        assertThat(first).isNotEqualTo(A2aSessionIds.resolve(null, contextId + "-other"));
    }

    /**
     * The issue's example: Planner and Budget bounce with no X-Session-Id at all, but keep the A2A contextId. Linked
     * by the contextId alone, the loop detector sees one session and refuses the cycle.
     */
    @Test
    void aPingPongLinkedOnlyByContextIdIsCaughtByTheLoopDetector() {
        DefaultA2aLoopDetector detector = new DefaultA2aLoopDetector();
        A2aLoopDetectionResult result = A2aLoopDetectionResult.NO_LOOP;
        int hops = 0;
        String[][] bounce = {{"planner", "itinerary"}, {"budget", "price"}};
        while (!result.loopDetected() && hops < 20) {
            String[] next = bounce[hops % 2];
            A2aRequest hop = hop(next[0], next[1], "conv-lisbon");
            hop.setSessionId(A2aSessionIds.resolve(null, hop.messageContextId()));
            result = detector.evaluate(hop);
            hops++;
        }
        assertThat(result.loopDetected()).isTrue();
        assertThat(result.loopType()).isEqualTo("cycle");
        assertThat(hops).isEqualTo(6);
    }

    private static A2aRequest hop(String agent, String skill, String contextId) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("contextId", contextId);
        return A2aRequest.builder().workspaceId("acme-travel").targetAgentId(agent).skill(skill)
                .operation("message/send").params(Map.of("message", message)).build();
    }
}

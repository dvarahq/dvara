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
package com.dvarahq.a2a.core.governance;

import com.dvarahq.gateway.core.a2a.A2aLoopDetectionResult;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DefaultA2aLoopDetectorTest {

    private final DefaultA2aLoopDetector detector = new DefaultA2aLoopDetector();

    private static A2aRequest hop(String session, String agent) {
        return A2aRequest.builder().sessionId(session).targetAgentId(agent).skill("s").build();
    }

    @Test
    void noSession_neverLoops() {
        assertThat(detector.evaluate(hop(null, "a")).loopDetected()).isFalse();
    }

    @Test
    void repetition_sameHopFiveTimes_detected() {
        A2aLoopDetectionResult result = A2aLoopDetectionResult.NO_LOOP;
        for (int i = 0; i < 5; i++) {
            result = detector.evaluate(hop("s1", "agentA"));
        }
        assertThat(result.loopDetected()).isTrue();
        assertThat(result.loopType()).isEqualTo("repetition");
    }

    @Test
    void cycle_alternatingAbabab_detected() {
        A2aLoopDetectionResult result = A2aLoopDetectionResult.NO_LOOP;
        String[] chain = {"A", "B", "A", "B", "A", "B"};
        for (String agent : chain) {
            result = detector.evaluate(hop("s2", agent));
        }
        assertThat(result.loopDetected()).isTrue();
        assertThat(result.loopType()).isEqualTo("cycle");
    }

    @Test
    void distinctHops_noLoop() {
        assertThat(detector.evaluate(hop("s3", "a")).loopDetected()).isFalse();
        assertThat(detector.evaluate(hop("s3", "b")).loopDetected()).isFalse();
        assertThat(detector.evaluate(hop("s3", "c")).loopDetected()).isFalse();
    }

    /** Idle histories are dropped and the number held is capped. */
    @Test
    void idleSessionHistoriesAreRemovedAndTheCountIsCapped() {
        long[] now = {0};
        var d = new DefaultA2aLoopDetector(() -> now[0], 60_000, 10);
        for (int i = 0; i < 50; i++) {
            d.evaluate(hop("s" + i, "a"));
        }
        assertThat(d.sessionCount()).isLessThanOrEqualTo(11);

        now[0] = 200_000;
        d.evaluate(hop("late", "a"));
        assertThat(d.sessionCount()).isEqualTo(1);
    }

    /**
     * A hop refused as a repetition stays in the pattern, so retrying it goes on being refused; it never counts
     * toward the rate, so the retries do not extend a block once the caller moves on.
     */
    @Test
    void aRefusedRepetitionStaysInThePatternButIsNotLoad() {
        for (int i = 0; i < 5; i++) {
            detector.evaluate(hop("r1", "agentA"));
        }
        for (int i = 0; i < 10; i++) {
            assertThat(detector.evaluate(hop("r1", "agentA")).loopType()).isEqualTo("repetition");
        }
        assertThat(detector.historySize(null, "r1")).isEqualTo(15);
        assertThat(detector.evaluate(hop("r1", "agentB")).loopDetected()).as("a different hop is served").isFalse();
    }

    @Test
    void reset_clearsSessionHistory() {
        for (int i = 0; i < 4; i++) detector.evaluate(hop("s4", "agentA"));
        detector.reset(null, "s4");
        // After reset, one more call is only the 1st in a fresh history — no repetition.
        assertThat(detector.evaluate(hop("s4", "agentA")).loopDetected()).isFalse();
    }

    /** Q3-06-21 — another workspace reusing a session id does not share its history. */
    @Test
    void theSameSessionIdInAnotherWorkspaceIsASeparateHistory() {
        A2aLoopDetectionResult result = A2aLoopDetectionResult.NO_LOOP;
        for (int i = 0; i < 5; i++) {
            result = detector.evaluate(A2aRequest.builder().workspaceId("ws-a").sessionId("shared").targetAgentId("peer").skill("s").build());
        }
        assertThat(result.loopDetected()).as("ws-a looped in its session").isTrue();

        A2aLoopDetectionResult other = detector.evaluate(
                A2aRequest.builder().workspaceId("ws-b").sessionId("shared").targetAgentId("peer").skill("s").build());
        assertThat(other.loopDetected()).as("ws-b's first hop in a session id ws-a also used").isFalse();
    }

    private static A2aRequest hop(String workspace, String session, String agent, String skill) {
        return A2aRequest.builder().workspaceId(workspace).sessionId(session).targetAgentId(agent).skill(skill).build();
    }

    /**
     * Acme hops to planner::plan and globex to budget::price, one after the other, both under
     * {@code session-1}. Keyed by session alone this read as planner, budget, planner, budget, ... and fired the cycle
     * rule. Keyed by workspace and session, each workspace sees only its own hops.
     */
    @Test
    void interleavedHopsOfTwoWorkspacesWithOneSessionIdDoNotMakeACycle() {
        for (int i = 0; i < 4; i++) {
            assertThat(detector.evaluate(hop("acme", "session-1", "planner", "plan")).loopDetected()).isFalse();
            assertThat(detector.evaluate(hop("globex", "session-1", "budget", "price")).loopDetected()).isFalse();
        }
        assertThat(detector.historySize("acme", "session-1")).isEqualTo(4);
        assertThat(detector.historySize("globex", "session-1")).isEqualTo(4);
    }

    /** The same interleaving inside one workspace is still a cycle: no behavior change for a single workspace. */
    @Test
    void theSameInterleavingInOneWorkspaceIsStillACycle() {
        A2aLoopDetectionResult result = A2aLoopDetectionResult.NO_LOOP;
        for (int i = 0; i < 3 && !result.loopDetected(); i++) {
            result = detector.evaluate(hop("acme", "session-1", "planner", "plan"));
            if (!result.loopDetected()) {
                result = detector.evaluate(hop("acme", "session-1", "budget", "price"));
            }
        }
        assertThat(result.loopDetected()).isTrue();
        assertThat(result.loopType()).isEqualTo("cycle");
    }

    /** Resetting a session in one workspace leaves another workspace's history with that session id. */
    @Test
    void resetForOneWorkspaceLeavesTheOtherWorkspacesHistory() {
        for (int i = 0; i < 4; i++) {
            detector.evaluate(hop("acme", "session-1", "planner", "plan"));
            detector.evaluate(hop("globex", "session-1", "planner", "plan"));
        }
        detector.reset("acme", "session-1");

        assertThat(detector.historySize("acme", "session-1")).isZero();
        assertThat(detector.historySize("globex", "session-1")).isEqualTo(4);
        assertThat(detector.evaluate(hop("globex", "session-1", "planner", "plan")).loopType())
                .as("globex's 5th repeat still counts its first four").isEqualTo("repetition");
    }

    // --- the loop-guard settings MCP uses ---

    /** Settings that answer per key: "tight" has a threshold of 2 and no auto-kill; workspace "off" has the guard off. */
    private static com.dvarahq.gateway.core.session.LoopSettings settings() {
        return new com.dvarahq.gateway.core.session.LoopSettings() {
            @Override
            public com.dvarahq.gateway.core.session.LoopRules rulesFor(String workspaceId, String apiKeyId) {
                if ("off".equals(workspaceId)) {
                    return null;
                }
                int threshold = "tight".equals(apiKeyId) ? 2 : 5;
                return new com.dvarahq.gateway.core.session.LoopRules(threshold, 4, 3, 60, 100);
            }

            @Override
            public boolean autoKill(String workspaceId, String apiKeyId) {
                return !"tight".equals(apiKeyId);
            }
        };
    }

    private static A2aRequest keyHop(String workspace, String key, String session) {
        A2aRequest request = hop(workspace, session, "planner", "plan");
        request.setApiKeyId(key);
        return request;
    }

    @Test
    void aHopIsJudgedByItsKeysThreshold() {
        detector.setSettings(settings());

        assertThat(detector.evaluate(keyHop("acme", "tight", "s-1")).loopDetected()).isFalse();
        A2aLoopDetectionResult second = detector.evaluate(keyHop("acme", "tight", "s-1"));
        assertThat(second.loopType()).as("the key's own 2").isEqualTo("repetition");
        assertThat(second.message()).contains("repeated 2 times");

        A2aLoopDetectionResult plain = A2aLoopDetectionResult.NO_LOOP;
        int n = 0;
        while (!plain.loopDetected() && n < 10) {
            plain = detector.evaluate(keyHop("acme", "plain", "s-2"));
            n++;
        }
        assertThat(n).as("another key: 5").isEqualTo(5);
    }

    @Test
    void autoKillFollowsTheKeysSettingAndNeverTheRate() {
        detector.setSettings(settings());
        A2aLoopDetectionResult loop = A2aLoopDetectionResult.detected("repetition", "m", "s");

        assertThat(detector.killsSession(keyHop("acme", "tight", "s"), loop)).isFalse();
        assertThat(detector.killsSession(keyHop("acme", "plain", "s"), loop)).isTrue();
        assertThat(detector.killsSession(keyHop("acme", "plain", "s"),
                A2aLoopDetectionResult.detected("rate", "m", "s"))).isFalse();
    }

    @Test
    void aWorkspaceWithTheGuardOffIsNotJudged() {
        detector.setSettings(settings());
        for (int i = 0; i < 20; i++) {
            assertThat(detector.evaluate(keyHop("off", "plain", "s-3")).loopDetected()).isFalse();
        }
    }

    @Test
    void withNoSettingsTheFixedValuesApplyAndEveryLoopKills() {
        A2aLoopDetectionResult loop = A2aLoopDetectionResult.detected("cycle", "m", "s");
        assertThat(detector.killsSession(keyHop("acme", "any", "s"), loop)).isTrue();
    }
}

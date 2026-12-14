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

import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aSession;
import com.dvarahq.gateway.core.a2a.A2aSessionKillStore;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class DefaultA2aSessionTrackerTest {

    private final DefaultA2aSessionTracker tracker = new DefaultA2aSessionTracker();

    private static A2aRequest hop(String session, String workspace, String agent) {
        return A2aRequest.builder().sessionId(session).workspaceId(workspace).targetAgentId(agent).skill("s").build();
    }

    private static A2aResponse ok() {
        return A2aResponse.builder().httpStatus(200).latencyMs(10).build();
    }

    @Test
    void recordHop_accumulatesSessionMetrics() {
        tracker.recordHop(hop("s1", "t1", "agentA"), ok());
        tracker.recordHop(hop("s1", "t1", "agentB"), ok());

        A2aSession s = tracker.getSession("t1", "s1").orElseThrow();
        assertThat(s.getHopCount()).isEqualTo(2);
        assertThat(s.getTotalLatencyMs()).isEqualTo(20);
        assertThat(s.getDistinctAgents()).containsExactlyInAnyOrder("agentA", "agentB");
    }

    @Test
    void recordHop_countsErrors() {
        tracker.recordHop(hop("s2", "t1", "a"),
                A2aResponse.builder().httpStatus(502).errorCode("A2A_UPSTREAM_UNREACHABLE").build());
        assertThat(tracker.getSession("t1", "s2").orElseThrow().getErrorCount()).isEqualTo(1);
    }

    @Test
    void killSession_flagsKilledAndInactive() {
        tracker.recordHop(hop("s3", "t1", "a"), ok());
        tracker.killSession("t1", "s3");
        assertThat(tracker.isKilled("t1", "s3")).isTrue();
        assertThat(tracker.getSession("t1", "s3").orElseThrow().isActive()).isFalse();
        assertThat(tracker.getActiveSessions()).noneMatch(s -> s.getSessionId().equals("s3"));
    }

    /** A kill made on the A2A plane also stops the session's model calls and tool calls here. */
    @Test
    void killSession_holdsTheKillForEveryPlane() {
        var index = new com.dvarahq.gateway.core.session.SessionKillIndex(null, java.time.Duration.ofHours(24));
        tracker.setKillIndex(index);

        tracker.killSession("t1", "s-2251");

        assertThat(index.isKilled("t1", "s-2251")).isTrue();
        assertThat(index.isKilled("t2", "s-2251")).isFalse();
    }

    @Test
    void getSessionsByWorkspaceId_isolatesWorkspaces() {
        tracker.recordHop(hop("sa", "workspaceA", "a"), ok());
        tracker.recordHop(hop("sb", "workspaceB", "b"), ok());
        assertThat(tracker.getSessionsByWorkspaceId("workspaceA")).extracting(A2aSession::getSessionId)
                .containsExactly("sa");
    }

    /** A session id is the client's choice, so the same id in another workspace is another session. */
    @Test
    void sameSessionIdInTwoWorkspaces_isTwoSessions_andAKillReachesOnlyOne() {
        tracker.recordHop(hop("shared", "workspaceA", "a"), ok());
        tracker.recordHop(hop("shared", "workspaceB", "b"), ok());

        tracker.killSession("workspaceA", "shared");

        assertThat(tracker.isKilled("workspaceA", "shared")).isTrue();
        assertThat(tracker.isKilled("workspaceB", "shared")).isFalse();
        assertThat(tracker.getSession("workspaceA", "shared").orElseThrow().getHopCount()).isEqualTo(1);
        assertThat(tracker.getSession("workspaceB", "shared").orElseThrow().isActive()).isTrue();
    }

    /** Idle sessions and kills nobody tries are swept; a kill that is still being tried stays. */
    @Test
    void idleSessionsAndUntriedKillsAreSweptButATriedKillStays() {
        long[] now = {0};
        var t = new DefaultA2aSessionTracker(() -> now[0], 60_000, 10_000);
        t.recordHop(hop("idle", "t1", "a"), ok());
        t.killSession("t1", "untried");
        t.killSession("t1", "retried");

        now[0] = 50_000;
        assertThat(t.isKilled("t1", "retried")).isTrue();

        now[0] = 100_000;
        t.recordHop(hop("fresh", "t1", "a"), ok());

        assertThat(t.getSession("t1", "idle")).isEmpty();
        assertThat(t.killedCount()).as("the untried kill is swept, the retried one kept").isEqualTo(1);
        assertThat(t.isKilled("t1", "retried")).isTrue();
    }

    /** The session map is held at its capacity. */
    @Test
    void theSessionMapIsCapped() {
        var t = new DefaultA2aSessionTracker(() -> 0L, 3_600_000, 10);
        for (int i = 0; i < 50; i++) {
            t.recordHop(hop("s" + i, "t1", "a"), ok());
        }
        assertThat(t.getAllSessions()).hasSizeLessThanOrEqualTo(11);
    }

    @Test
    void noSessionId_recordsNothing() {
        tracker.recordHop(A2aRequest.builder().workspaceId("t1").targetAgentId("a").build(), ok());
        assertThat(tracker.getAllSessions()).isEmpty();
    }

    /** Stands in for the database the gateway pods share. */
    private static final class SharedStore implements A2aSessionKillStore {
        final Set<String> kills = java.util.concurrent.ConcurrentHashMap.newKeySet();
        boolean failing;

        @Override
        public void kill(String workspaceId, String sessionId) {
            if (failing) throw new IllegalStateException("database down");
            kills.add(workspaceId + "/" + sessionId);
        }

        @Override
        public boolean isKilled(String workspaceId, String sessionId) {
            if (failing) throw new IllegalStateException("database down");
            return kills.contains(workspaceId + "/" + sessionId);
        }
    }

    /** A kill is saved, so it does not live and die with this pod. */
    @Test
    void aKillIsSavedToTheStore() {
        var store = new SharedStore();
        new DefaultA2aSessionTracker(store).killSession("t1", "loop");
        assertThat(store.kills).containsExactly("t1/loop");
    }

    /** A kill made on another pod, or before a restart, is refused here too, in its own workspace only. */
    @Test
    void aKillSavedByAnotherPodIsRefusedHere_inItsWorkspaceOnly() {
        var store = new SharedStore();
        new DefaultA2aSessionTracker(store).killSession("t1", "loop");

        var otherPod = new DefaultA2aSessionTracker(store);
        assertThat(otherPod.isKilled("t1", "loop")).isTrue();
        assertThat(otherPod.isKilled("t2", "loop")).isFalse();
    }

    @Test
    void aStoreThatFailsLeavesTheLocalKillInForce() {
        var store = new SharedStore();
        store.failing = true;
        var t = new DefaultA2aSessionTracker(store);

        t.killSession("t1", "loop");

        assertThat(t.isKilled("t1", "loop")).isTrue();
        assertThat(t.isKilled("t1", "other")).isFalse();
    }

    /**
     * With no paid combiner (no a2a-gateway-paid), the plane's tracker reads no store: a kill counts on this
     * gateway only, and a store's kills are not seen.
     */
    @Test
    void withNoCombiner_aKillCountsOnThisGatewayOnly() {
        var store = new SharedStore();
        store.kills.add("t1/from-console");
        var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        beans.registerSingleton("a2aSessionKillStore", store);

        var planeTracker = new com.dvarahq.a2a.core.A2aGatewayAutoConfiguration()
                .a2aSessionTracker(beans.getBeanProvider(A2aSessionKillStore.class),
                        beans.getBeanProvider(A2aSessionKillStores.class),
                        beans.getBeanProvider(com.dvarahq.gateway.core.session.SessionKillIndex.class));

        assertThat(planeTracker.isKilled("t1", "from-console")).isFalse();
        planeTracker.killSession("t1", "loop");
        assertThat(planeTracker.isKilled("t1", "loop")).isTrue();
        assertThat(store.kills).doesNotContain("t1/loop");
    }
}

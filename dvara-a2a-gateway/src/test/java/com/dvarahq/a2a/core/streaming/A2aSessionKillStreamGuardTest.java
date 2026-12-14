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
package com.dvarahq.a2a.core.streaming;

import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import com.dvarahq.gateway.core.session.SessionKillIndex;
import org.junit.jupiter.api.Test;

import java.io.Closeable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** A stream whose session is killed while it runs ends at the next event, with one error event. */
class A2aSessionKillStreamGuardTest {

    private final SessionKillIndex index = new SessionKillIndex(null, Duration.ofHours(24));

    /** A peer stream of three events that records whether it was closed. */
    static final class Peer implements Iterator<A2aStreamEvent>, Closeable {
        private int left = 3;
        boolean closed;

        @Override
        public boolean hasNext() {
            return !closed && left > 0;
        }

        @Override
        public A2aStreamEvent next() {
            left--;
            return A2aStreamEvent.of("{\"n\":" + left + "}");
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    @Test
    void aKillMidStreamEndsItWithOneErrorEventAndClosesThePeer() {
        Peer peer = new Peer();
        var guarded = (A2aSessionKillStreamGuard) A2aSessionKillStreamGuard.guard(peer, index, null, "ws-1", "s-1");

        List<String> seen = new ArrayList<>();
        seen.add(guarded.next().data());
        index.killLocal("ws-1", "s-1");
        while (guarded.hasNext()) {
            seen.add(guarded.next().data());
        }

        assertThat(seen).hasSize(2);
        assertThat(seen.get(1)).contains("a2a_session_killed").contains("s-1");
        assertThat(peer.closed).isTrue();
        assertThat(guarded.killed()).isTrue();
    }

    @Test
    void aLiveSessionsStreamIsUntouched() {
        Peer peer = new Peer();
        Iterator<A2aStreamEvent> guarded = A2aSessionKillStreamGuard.guard(peer, index, null, "ws-1", "s-1");
        index.killLocal("ws-2", "s-1");

        int count = 0;
        while (guarded.hasNext()) {
            guarded.next();
            count++;
        }

        assertThat(count).isEqualTo(3);
        assertThat(peer.closed).isFalse();
    }

    @Test
    void noSessionOrNoIndexLeavesTheStreamAsItIs() {
        Peer peer = new Peer();
        assertThat(A2aSessionKillStreamGuard.guard(peer, index, null, "ws-1", null)).isSameAs(peer);
        assertThat(A2aSessionKillStreamGuard.guard(peer, null, null, "ws-1", "s-1")).isSameAs(peer);
    }
}

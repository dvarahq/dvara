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

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** The parts of each task's stream this pod has metered. */
class A2aTaskStreamLedgerTest {

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-10-04T00:00:00Z"));
    private final A2aTaskStreamLedger ledger = new A2aTaskStreamLedger(new Clock() {
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
    });

    private static A2aTaskStreamLedger.Part part(String id, int events, long bytes) {
        return new A2aTaskStreamLedger.Part(id, events, bytes, 1, 1, false);
    }

    @Test
    void partsAddUpPerTask_andTasksDoNotJoin() {
        ledger.record("ws", "agent", "t1", part("s1", 2, 100));
        A2aTaskStreamLedger.Totals totals = ledger.record("ws", "agent", "t1", part("s2", 3, 50));
        ledger.record("ws", "agent", "t2", part("other", 9, 900));
        ledger.record("other-ws", "agent", "t1", part("other-ws", 9, 900));

        assertThat(totals.parts()).isEqualTo(2);
        assertThat(totals.summaryEventIds()).containsExactly("s1", "s2");
        assertThat(totals.eventCount()).isEqualTo(5);
        assertThat(totals.responseBytes()).isEqualTo(150);
        assertThat(totals.piiEntityCount()).isEqualTo(2);
    }

    @Test
    void anOpenedTaskIsKnownBeforeItsFirstPartEnds() {
        assertThat(ledger.find("ws", "agent", "t1")).isEmpty();
        ledger.open("ws", "agent", "t1");

        assertThat(ledger.find("ws", "agent", "t1")).get().satisfies(t -> assertThat(t.parts()).isZero());
    }

    @Test
    void aTaskNotTouchedForTheTtlIsForgotten() {
        ledger.record("ws", "agent", "t1", part("s1", 1, 1));
        now.set(now.get().plus(A2aTaskStreamLedger.TTL).plusSeconds(1));

        assertThat(ledger.find("ws", "agent", "t1")).isEmpty();
        assertThat(ledger.record("ws", "agent", "t1", part("s2", 1, 1)).parts()).isEqualTo(1);
    }

    @Test
    void aNullTaskIsNotKept() {
        assertThat(ledger.record("ws", "agent", null, part("s1", 1, 1)).parts()).isEqualTo(1);
        assertThat(ledger.size()).isZero();
    }
}

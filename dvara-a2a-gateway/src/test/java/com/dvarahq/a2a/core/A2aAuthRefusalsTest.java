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

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** One event per caller and reason a minute; the next one counts the refusals in between. */
class A2aAuthRefusalsTest {

    private final AuditWriter audit = mock(AuditWriter.class);
    private final AtomicLong now = new AtomicLong(1_000_000);
    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(now.get());
        }
    };

    @Test
    void theWindowEndsAndTheNextEventCarriesTheRepeats() {
        A2aAuthRefusals refusals = new A2aAuthRefusals(audit, clock);
        for (int i = 0; i < 4; i++) {
            refusals.record(null, "fp", Map.of("reason", "unknown"));
        }
        refusals.record(null, "fp", Map.of("reason", "missing"));   // another reason: its own event
        refusals.record("ws-1", "fp", Map.of("reason", "unknown"));   // another workspace: its own event
        now.addAndGet(A2aAuthRefusals.WINDOW_MILLIS);
        refusals.record(null, "fp", Map.of("reason", "unknown"));

        ArgumentCaptor<AuditEvent> events = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeast(1)).write(events.capture());
        assertThat(events.getAllValues()).hasSize(4);
        assertThat(events.getAllValues().get(0).payload()).doesNotContainKey("repeats");
        assertThat(events.getAllValues().get(3).payload()).containsEntry("repeats", 3);
        assertThat(events.getAllValues()).extracting(AuditEvent::eventType).containsOnly("A2A_AUTH_REFUSED");
    }

    @Test
    void aFailedWriteNeverThrows() {
        doThrow(new IllegalStateException("down")).when(audit).write(any());
        assertThatCode(() -> new A2aAuthRefusals(audit).record(null, "c", Map.of("reason", "x")))
                .doesNotThrowAnyException();
        assertThatCode(() -> new A2aAuthRefusals(null).record(null, "c", Map.of("reason", "x")))
                .doesNotThrowAnyException();
    }
}

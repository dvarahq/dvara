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

import com.dvarahq.core.enforcement.ContinuationGroup;
import com.dvarahq.core.enforcement.ContinuationGroupId;
import com.dvarahq.core.enforcement.ControlFinding;
import com.dvarahq.core.enforcement.Detection;
import com.dvarahq.core.enforcement.Disposition;
import com.dvarahq.core.enforcement.EnforcementResult;
import com.dvarahq.core.enforcement.StreamingEnforcementEngine;
import com.dvarahq.core.enforcement.StreamingPosture;
import com.dvarahq.core.enforcement.TextSpan;
import com.dvarahq.core.guardrail.GuardrailAction;
import com.dvarahq.core.pii.PiiAction;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** The carry a resumed A2A stream is scanned with: what it keeps, for whom, and for how long. */
class A2aStreamCarryTest {

    private static final ContinuationGroupId ANSWER =
            new ContinuationGroupId(ContinuationGroupId.Kind.ARTIFACT, "answer", "task-1");

    @Test
    void keepsTheEndOfEachGroupOnly() {
        A2aStreamCarry carry = new A2aStreamCarry(8);

        carry.put("ws", "agent", "task-1", Map.of(ANSWER, "0123456789abcdef"));

        assertThat(carry.get("ws", "agent", "task-1")).containsEntry(ANSWER, "89abcdef");
    }

    @Test
    void aTaskOfAnotherWorkspaceOrAgentSeesNothing() {
        A2aStreamCarry carry = new A2aStreamCarry();
        carry.put("ws", "agent", "task-1", Map.of(ANSWER, "tail"));

        assertThat(carry.get("other-ws", "agent", "task-1")).isEmpty();
        assertThat(carry.get("ws", "other-agent", "task-1")).isEmpty();
        assertThat(carry.get("ws", "agent", "task-2")).isEmpty();
    }

    @Test
    void anOldCarryIsNotUsed() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-09-30T00:00:00Z"));
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        A2aStreamCarry carry = new A2aStreamCarry(256, clock);
        carry.put("ws", "agent", "task-1", Map.of(ANSWER, "tail"));

        now.set(now.get().plus(A2aStreamCarry.TTL).plus(Duration.ofSeconds(1)));

        assertThat(carry.get("ws", "agent", "task-1")).isEmpty();
    }

    @Test
    void theNumberOfTasksIsBounded() {
        A2aStreamCarry carry = new A2aStreamCarry();
        for (int i = 0; i < A2aStreamCarry.MAX_TASKS + 5; i++) {
            carry.put("ws", "agent", "task-" + i, Map.of(ANSWER, "tail"));
        }

        assertThat(carry.size()).isEqualTo(A2aStreamCarry.MAX_TASKS);
        assertThat(carry.get("ws", "agent", "task-0")).as("the least recently used goes first").isEmpty();
    }

    @Test
    void zeroCharactersKeepsNothing() {
        A2aStreamCarry carry = new A2aStreamCarry(0);
        carry.put("ws", "agent", "task-1", Map.of(ANSWER, "tail"));

        assertThat(carry.get("ws", "agent", "task-1")).isEmpty();
    }

    /**
     * Under LOG nothing is withheld, so a value split at the break was delivered in two halves and recorded by
     * neither stream. The resumed stream now reports the one value, once.
     */
    @Test
    void underLogTheResumedStreamRecordsTheValueThatCrossesTheBreak() {
        A2aStreamCarry carry = new A2aStreamCarry();

        A2aGuardedSseIterator.Outcome first = run(carry, false, "Mail alexander.hamilton@treasury");
        A2aGuardedSseIterator.Outcome resumed = run(carry, true, ".example.com today.");

        assertThat(first.piiEntityCount()).isZero();
        assertThat(resumed.piiEntityCount()).isEqualTo(1);
    }

    @Test
    void aValueWhollyInTheCarriedTextIsNotReportedAgain() {
        A2aStreamCarry carry = new A2aStreamCarry();

        A2aGuardedSseIterator.Outcome first = run(carry, false, "Mail alexander.hamilton@treasury.example.com ");
        A2aGuardedSseIterator.Outcome resumed = run(carry, true, "and nothing else.");

        assertThat(first.piiEntityCount()).isEqualTo(1);
        assertThat(resumed.piiEntityCount()).as("the address was the earlier stream's, and counted there").isZero();
    }

    // ------------------------------------------------------------------ helpers

    private static A2aGuardedSseIterator.Outcome run(A2aStreamCarry carry, boolean resumed, String text) {
        AtomicReference<A2aGuardedSseIterator.Outcome> outcome = new AtomicReference<>();
        var iterator = new A2aGuardedSseIterator(List.of(artifact(text)).iterator(), new EmailEngine(), null,
                logPosture(), "ws", outcome::set)
                .carryAcrossResume(carry, "agent", "task-1", resumed);
        while (iterator.hasNext()) {
            iterator.next();
        }
        iterator.close();
        return outcome.get();
    }

    private static StreamingPosture logPosture() {
        return new StreamingPosture(true, PiiAction.LOG, Map.of(), false, GuardrailAction.LOG, 1.0, false,
                GuardrailAction.LOG, List.of());
    }

    private static A2aStreamEvent artifact(String text) {
        return A2aStreamEvent.of("{\"result\":{\"kind\":\"artifact-update\",\"taskId\":\"task-1\",\"artifact\":"
                + "{\"artifactId\":\"answer\",\"parts\":[{\"kind\":\"text\",\"text\":\"" + text + "\"}]}}}");
    }

    /** Observes whole email addresses per group, with real spans, as a LOG workspace's engine does. */
    private static final class EmailEngine implements StreamingEnforcementEngine {
        private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");

        @Override
        public EnforcementResult enforce(com.dvarahq.core.enforcement.ResponseDocument document,
                                         StreamingPosture posture, String workspaceId) {
            List<Detection> detections = new ArrayList<>();
            for (ContinuationGroup group : document.groups()) {
                var m = EMAIL.matcher(group.text());
                while (m.find()) {
                    detections.add(new Detection("EMAIL", "email",
                            new TextSpan(group.positionAt(m.start()), group.positionAt(m.end())), 1.0));
                }
            }
            if (detections.isEmpty()) {
                return EnforcementResult.allowed(document);
            }
            return new EnforcementResult(document, List.of(),
                    List.of(new ControlFinding(ControlFinding.Control.PII, "LOG",
                            ControlFinding.Outcome.OBSERVED, detections)),
                    Disposition.ALLOWED, List.of());
        }
    }
}

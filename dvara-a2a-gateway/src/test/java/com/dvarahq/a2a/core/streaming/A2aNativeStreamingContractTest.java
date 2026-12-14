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
import com.dvarahq.core.enforcement.AuditIntent;
import com.dvarahq.core.enforcement.ControlFinding;
import com.dvarahq.core.enforcement.Disposition;
import com.dvarahq.core.enforcement.EnforcementResult;
import com.dvarahq.core.enforcement.ResponseDocument;
import com.dvarahq.core.enforcement.StreamingEnforcementEngine;
import com.dvarahq.core.enforcement.StreamingPosture;
import com.dvarahq.core.guardrail.GuardrailAction;
import com.dvarahq.core.pii.PiiAction;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class A2aNativeStreamingContractTest {

    @Test
    void immediateScansOneStructuredDocumentAtEof() {
        AtomicInteger calls = new AtomicInteger();
        List<ResponseDocument> seen = new ArrayList<>();
        StreamingEnforcementEngine engine = (document, posture, workspace) -> {
            calls.incrementAndGet();
            seen.add(document);
            return EnforcementResult.allowed(document);
        };
        var iterator = nativeIterator(List.of(
                message("m1", "alexander.hamilton@"),
                A2aStreamEvent.of("{\"result\":{\"status\":{\"state\":\"working\"}}}"),
                message("m1", "treasury.example.com"),
                message("m2", "unrelated")), engine, immediate());

        List<A2aStreamEvent> delivered = drain(iterator);

        assertThat(delivered).hasSize(4);
        assertThat(calls).hasValue(1);
        assertThat(seen).singleElement().satisfies(document -> {
            assertThat(document.groups()).hasSize(2);
            assertThat(document.groups().get(0).text())
                    .isEqualTo("alexander.hamilton@treasury.example.com");
            assertThat(document.groups().get(1).text()).isEqualTo("unrelated");
        });
    }

    @Test
    void explicitOwnerContinuesAcrossAnInterleavedOwner() {
        AtomicReference<ResponseDocument> seen = new AtomicReference<>();
        StreamingEnforcementEngine engine = (document, posture, workspace) -> {
            seen.set(document);
            return EnforcementResult.allowed(document);
        };
        var iterator = nativeIterator(List.of(
                message("m1", "alice@exa"),
                artifact("a1", "unrelated artifact"),
                message("m1", "mple.com")), engine, immediate());

        assertThat(drain(iterator)).hasSize(3);
        assertThat(seen.get().groups()).hasSize(2);
        assertThat(seen.get().groups().get(0).text()).isEqualTo("alice@example.com");
        assertThat(seen.get().groups().get(1).text()).isEqualTo("unrelated artifact");
    }

    @Test
    void deferredAlsoGroupsAnExplicitOwnerAcrossAnInterleavedOwner() {
        AtomicReference<ResponseDocument> seen = new AtomicReference<>();
        StreamingEnforcementEngine engine = (document, posture, workspace) -> {
            seen.set(document);
            return EnforcementResult.allowed(document);
        };
        var iterator = nativeIterator(List.of(
                message("m1", "alice@exa"),
                artifact("a1", "unrelated artifact"),
                message("m1", "mple.com")), engine, deferred());

        assertThat(drain(iterator)).hasSize(3);
        assertThat(seen.get().groups()).hasSize(2);
        assertThat(seen.get().groups().get(0).text()).isEqualTo("alice@example.com");
        assertThat(seen.get().groups().get(1).text()).isEqualTo("unrelated artifact");
    }

    @Test
    void refusalWritesEverySemanticIntentOnce() {
        List<String> audit = new ArrayList<>();
        StreamingEnforcementEngine engine = (document, posture, workspace) -> new EnforcementResult(
                document, List.of(),
                List.of(new ControlFinding(ControlFinding.Control.PII, "BLOCK",
                        ControlFinding.Outcome.REFUSED, List.of())),
                Disposition.REFUSED,
                List.of(new AuditIntent("PII_BLOCKED_STREAMING", Map.of()),
                        new AuditIntent("SECOND_SEMANTIC_INTENT", Map.of())));
        var iterator = new A2aGuardedSseIterator(List.of(message("m1", "secret")).iterator(),
                engine, event -> audit.add(event.eventType()), deferred(), "t1", outcome -> { });

        List<A2aStreamEvent> delivered = drain(iterator);

        assertThat(delivered).singleElement()
                .extracting(A2aStreamEvent::data).asString().contains("a2a_pii_detected");
        assertThat(audit).containsExactly("PII_BLOCKED_STREAMING", "SECOND_SEMANTIC_INTENT");
    }

    @Test
    void immediateCancellationClosesUpstreamBeforeAsyncEnforcement() throws Exception {
        AtomicBoolean closed = new AtomicBoolean();
        CountDownLatch enforced = new CountDownLatch(1);
        var upstream = new CloseableIterator(List.of(message("m1", "delivered")), closed);
        StreamingEnforcementEngine engine = (document, posture, workspace) -> {
            assertThat(closed).isTrue();
            enforced.countDown();
            return EnforcementResult.allowed(document);
        };
        var iterator = new A2aGuardedSseIterator(upstream, engine, event -> { }, immediate(),
                "t1", outcome -> { });

        assertThat(iterator.next().data()).contains("delivered");
        iterator.close();

        assertThat(enforced.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(closed).isTrue();
    }

    @Test
    void immediateOverflowDeliversTailAndScansPrefixOnce() {
        AtomicInteger calls = new AtomicInteger();
        List<String> scanned = new ArrayList<>();
        AtomicInteger overflows = new AtomicInteger();
        StreamingEnforcementEngine engine = (document, posture, workspace) -> {
            calls.incrementAndGet();
            scanned.add(document.flatten());
            return EnforcementResult.allowed(document);
        };
        var telemetry = new com.dvarahq.core.enforcement.StreamingEnforcementTelemetry() {
            @Override public void overflow(String plane, String mode, String bound) {
                overflows.incrementAndGet();
            }
        };
        var iterator = new A2aGuardedSseIterator(
                List.of(message("m1", "0123456789")).iterator(), engine, event -> { }, immediate(),
                telemetry, "t1", 5, 1_000, 10, outcome -> { });

        String delivered = drain(iterator).stream().map(A2aStreamEvent::data)
                .reduce("", String::concat);

        assertThat(delivered).contains("0123456789");
        assertThat(calls).hasValue(1);
        assertThat(scanned).containsExactly("01234");
        assertThat(overflows).hasValue(1);
    }

    @Test
    void deferredOverflowRefusesWithoutCallingEngine() {
        AtomicInteger calls = new AtomicInteger();
        StreamingEnforcementEngine engine = (document, posture, workspace) -> {
            calls.incrementAndGet();
            return EnforcementResult.allowed(document);
        };
        var iterator = new A2aGuardedSseIterator(
                List.of(message("m1", "0123456789")).iterator(), engine, event -> { }, deferred(),
                com.dvarahq.core.enforcement.StreamingEnforcementTelemetry.NOOP,
                "t1", 5, 1_000, 10, outcome -> { });

        List<A2aStreamEvent> delivered = drain(iterator);

        assertThat(delivered).singleElement()
                .extracting(A2aStreamEvent::data).asString().contains("a2a_stream_unscannable");
        assertThat(calls).hasValue(0);
    }

    @Test
    void immediateDetectorFailureIsReportedAsScanFailedNotIncomplete() {
        AtomicReference<A2aGuardedSseIterator.Outcome> outcome = new AtomicReference<>();
        StreamingEnforcementEngine failing = (document, posture, workspace) -> {
            throw new IllegalStateException("detector unavailable");
        };
        var iterator = new A2aGuardedSseIterator(
                List.of(message("m1", "already delivered")).iterator(), failing, event -> { },
                immediate(), "t1", outcome::set);

        assertThat(drain(iterator)).hasSize(1);
        assertThat(outcome.get().scanFailed()).isTrue();
        assertThat(outcome.get().scanIncomplete()).isFalse();
        assertThat(outcome.get().truncated()).isFalse();
    }

    // ---- item 1: Immediate and Deferred must build the same document ----------------

    @Test
    void immediateAndDeferredGroupTheSameEventsWhenAnExplicitOwnerInterleavesAStructuralRun() {
        List<A2aStreamEvent> events = List.of(
                message("m1", "a"), structural("b"), message("m1", "c"), structural("d"));
        for (StreamingPosture posture : List.of(immediate(), deferred())) {
            AtomicReference<ResponseDocument> seen = new AtomicReference<>();
            drain(nativeIterator(events, (document, p, w) -> {
                seen.set(document);
                return EnforcementResult.allowed(document);
            }, posture));

            assertThat(seen.get().groups()).as("mode " + posture.piiAction())
                    .extracting(g -> g.text()).containsExactly("ac", "b", "d");
            assertThat(seen.get().groups()).extracting(g -> g.id().kind()).containsExactly(
                    com.dvarahq.core.enforcement.ContinuationGroupId.Kind.MESSAGE,
                    com.dvarahq.core.enforcement.ContinuationGroupId.Kind.STRUCTURAL,
                    com.dvarahq.core.enforcement.ContinuationGroupId.Kind.STRUCTURAL);
        }
    }

    // ---- item 2: B/SEPARATED/REDACT — an edit across an interleaved owner --------------

    @Test
    void deferredRedactAcrossAnInterleavedOwnerRedactsTheValueAndKeepsTheArtifactExact() {
        StreamingEnforcementEngine redacting = (document, posture, workspace) -> {
            for (var group : document.groups()) {
                int at = group.text().indexOf("alice@example.com");
                if (at < 0) {
                    continue;
                }
                var span = new com.dvarahq.core.enforcement.TextSpan(
                        positionOf(group, at), positionOf(group, at + "alice@example.com".length()));
                var edit = new com.dvarahq.core.enforcement.TextEdit(span, "[REDACTED_EMAIL]");
                var detection = new com.dvarahq.core.enforcement.Detection("EMAIL", "email", span, 1.0);
                return new EnforcementResult(
                        com.dvarahq.core.enforcement.EditApplication.apply(document, List.of(edit)),
                        List.of(edit),
                        List.of(new ControlFinding(ControlFinding.Control.PII, "REDACT",
                                ControlFinding.Outcome.TRANSFORMED, List.of(detection))),
                        Disposition.TRANSFORMED, List.of());
            }
            return EnforcementResult.allowed(document);
        };
        var iterator = nativeIterator(List.of(
                message("m1", "alice@"), artifact("a1", "KEEP"), message("m1", "example.com")),
                redacting, posture(PiiAction.REDACT));

        List<A2aStreamEvent> delivered = drain(iterator);

        assertThat(delivered).hasSize(3);
        String all = delivered.stream().map(A2aStreamEvent::data).reduce("", String::concat);
        assertThat(all).doesNotContain("alice@").doesNotContain("example.com")
                .contains("[REDACTED_EMAIL]");
        assertThat(delivered.get(1).data()).contains("\"artifactId\":\"a1\"")
                .contains("\"text\":\"KEEP\"");
    }

    // ---- item 3: messageId is the identity; artifactId is task-scoped -----------------

    @Test
    void oneMessageIdWithAndWithoutATaskIdIsOneGroupInBothModes() {
        List<A2aStreamEvent> events = List.of(
                message("m1", "alice@"), messageWithoutTask("m1", "example.com"));
        for (StreamingPosture posture : List.of(immediate(), deferred())) {
            AtomicReference<ResponseDocument> seen = new AtomicReference<>();
            drain(nativeIterator(events, (d, p, w) -> { seen.set(d); return EnforcementResult.allowed(d); }, posture));

            assertThat(seen.get().groups()).as("mode " + posture.piiAction()).hasSize(1);
            assertThat(seen.get().groups().get(0).text()).isEqualTo("alice@example.com");
        }
    }

    @Test
    void theSameArtifactIdUnderDifferentTasksIsTwoGroupsInBothModes() {
        List<A2aStreamEvent> events = List.of(
                artifactIn("task-1", "a1", "first"), artifactIn("task-2", "a1", "second"));
        for (StreamingPosture posture : List.of(immediate(), deferred())) {
            AtomicReference<ResponseDocument> seen = new AtomicReference<>();
            drain(nativeIterator(events, (d, p, w) -> { seen.set(d); return EnforcementResult.allowed(d); }, posture));

            assertThat(seen.get().groups()).as("mode " + posture.piiAction())
                    .extracting(g -> g.text()).containsExactly("first", "second");
        }
    }

    // ---- item 4: the summary counts entities and groups, not controls ------------------

    @Test
    void summaryCountsEveryEntityAndEveryGroupHoldingOne() {
        AtomicReference<A2aGuardedSseIterator.Outcome> outcome = new AtomicReference<>();
        StreamingEnforcementEngine engine = (document, posture, workspace) -> {
            var g0 = document.groups().get(0);
            var g1 = document.groups().get(1);
            List<com.dvarahq.core.enforcement.Detection> detections = List.of(
                    detectionIn(g0, 0), detectionIn(g0, 1), detectionIn(g0, 2), detectionIn(g1, 0));
            return new EnforcementResult(document, List.of(),
                    List.of(new ControlFinding(ControlFinding.Control.PII, "LOG",
                            ControlFinding.Outcome.OBSERVED, detections)),
                    Disposition.ALLOWED, List.of());
        };
        var iterator = new A2aGuardedSseIterator(
                List.of(message("m1", "aaa bbb ccc"), message("m2", "ddd")).iterator(),
                engine, event -> { }, immediate(), "t1", outcome::set);

        drain(iterator);

        assertThat(outcome.get().piiEntityCount()).isEqualTo(4);
        assertThat(outcome.get().enforcedGroupCount()).isEqualTo(2);
    }

    @Test
    void multipleEntitiesInOneGroupCountEachEntityAndOneGroupAlsoOnRefusal() {
        AtomicReference<A2aGuardedSseIterator.Outcome> outcome = new AtomicReference<>();
        StreamingEnforcementEngine engine = (document, posture, workspace) -> {
            var g0 = document.groups().get(0);
            List<com.dvarahq.core.enforcement.Detection> detections = List.of(
                    detectionIn(g0, 0), detectionIn(g0, 1), detectionIn(g0, 2));
            return new EnforcementResult(document, List.of(),
                    List.of(new ControlFinding(ControlFinding.Control.PII, "BLOCK",
                            ControlFinding.Outcome.REFUSED, detections)),
                    Disposition.REFUSED, List.of());
        };
        var iterator = new A2aGuardedSseIterator(
                List.of(message("m1", "aaa bbb ccc")).iterator(),
                engine, event -> { }, deferred(), "t1", outcome::set);

        drain(iterator);

        assertThat(outcome.get().blocked()).isTrue();
        assertThat(outcome.get().piiEntityCount()).isEqualTo(3);
        assertThat(outcome.get().enforcedGroupCount()).isEqualTo(1);
    }

    // ---- item 6: termination semantics, no new event types ---------------------------

    @Test
    void aProviderReadFailureIsReportedAsTruncated() {
        AtomicReference<A2aGuardedSseIterator.Outcome> outcome = new AtomicReference<>();
        String first = "data: " + message("m1", "hello").data() + "\n\n";
        java.io.Reader failing = new java.io.Reader() {
            private int pos;
            @Override public int read(char[] buf, int off, int len) throws java.io.IOException {
                if (pos >= first.length()) {
                    throw new java.io.IOException("connection reset by peer");
                }
                int n = Math.min(len, first.length() - pos);
                first.getChars(pos, pos + n, buf, off);
                pos += n;
                return n;
            }
            @Override public void close() { }
        };
        var upstream = new A2aSseEventReader(new java.io.BufferedReader(failing));
        var iterator = new A2aGuardedSseIterator(upstream,
                (d, p, w) -> EnforcementResult.allowed(d), event -> { }, immediate(), "t1", outcome::set);

        List<A2aStreamEvent> delivered = drain(iterator);

        assertThat(delivered).hasSize(1);
        assertThat(outcome.get().errorCode()).isEqualTo("A2A_UPSTREAM_TRUNCATED");
        assertThat(outcome.get().truncated()).isTrue();
    }

    @Test
    void aClientCancellationIsInterruptedNotTruncated() throws Exception {
        // Immediate: something was delivered, finalization runs off-thread.
        var immediateOutcome = new java.util.concurrent.CompletableFuture<A2aGuardedSseIterator.Outcome>();
        var immediateIterator = new A2aGuardedSseIterator(
                List.of(message("m1", "delivered"), message("m1", "never read")).iterator(),
                (d, p, w) -> EnforcementResult.allowed(d), event -> { }, immediate(), "t1",
                immediateOutcome::complete);
        immediateIterator.next();
        immediateIterator.close();
        var afterImmediate = immediateOutcome.get(5, TimeUnit.SECONDS);
        assertThat(afterImmediate.errorCode()).isEqualTo("A2A_STREAM_INTERRUPTED");
        assertThat(afterImmediate.truncated()).isFalse();

        // Deferred: nothing was delivered, the outcome is recorded synchronously.
        AtomicReference<A2aGuardedSseIterator.Outcome> deferredOutcome = new AtomicReference<>();
        var deferredIterator = new A2aGuardedSseIterator(
                List.of(message("m1", "held")).iterator(),
                (d, p, w) -> EnforcementResult.allowed(d), event -> { }, deferred(), "t1",
                deferredOutcome::set);
        deferredIterator.close();
        assertThat(deferredOutcome.get().errorCode()).isEqualTo("A2A_STREAM_INTERRUPTED");
        assertThat(deferredOutcome.get().truncated()).isFalse();
    }

    // ---- helpers --------------------------------------------------------------------------

    private static com.dvarahq.core.enforcement.SegmentPosition positionOf(
            com.dvarahq.core.enforcement.ContinuationGroup group, int offset) {
        int seen = 0;
        for (var segment : group.segments()) {
            int length = segment.text().length();
            if (offset <= seen + length) {
                return new com.dvarahq.core.enforcement.SegmentPosition(segment.id(), offset - seen);
            }
            seen += length;
        }
        var last = group.segments().get(group.segments().size() - 1);
        return new com.dvarahq.core.enforcement.SegmentPosition(last.id(), last.text().length());
    }

    private static com.dvarahq.core.enforcement.Detection detectionIn(
            com.dvarahq.core.enforcement.ContinuationGroup group, int offset) {
        return new com.dvarahq.core.enforcement.Detection("EMAIL", "email",
                new com.dvarahq.core.enforcement.TextSpan(positionOf(group, offset), positionOf(group, offset + 1)), 1.0);
    }

    /** A text-bearing node with no messageId or artifactId: grouped by structural path. */
    private static A2aStreamEvent structural(String text) {
        return A2aStreamEvent.of("{\"result\":{\"status\":{\"message\":{"
                + "\"parts\":[{\"kind\":\"text\",\"text\":\"" + text + "\"}]}}}}");
    }

    private static A2aStreamEvent messageWithoutTask(String id, String text) {
        return A2aStreamEvent.of("{\"result\":{\"message\":{"
                + "\"messageId\":\"" + id + "\",\"parts\":[{\"kind\":\"text\",\"text\":\""
                + text + "\"}]}}}");
    }

    private static A2aStreamEvent artifactIn(String taskId, String id, String text) {
        return A2aStreamEvent.of("{\"taskId\":\"" + taskId + "\",\"result\":{\"artifact\":{"
                + "\"artifactId\":\"" + id + "\",\"parts\":[{\"kind\":\"text\",\"text\":\""
                + text + "\"}]}}}");
    }

    private static A2aGuardedSseIterator nativeIterator(List<A2aStreamEvent> events,
                                                         StreamingEnforcementEngine engine,
                                                         StreamingPosture posture) {
        return new A2aGuardedSseIterator(events.iterator(), engine, event -> { }, posture,
                "t1", outcome -> { });
    }

    private static StreamingPosture immediate() {
        return posture(PiiAction.LOG);
    }

    private static StreamingPosture deferred() {
        return posture(PiiAction.BLOCK);
    }

    private static StreamingPosture posture(PiiAction action) {
        return new StreamingPosture(true, action, Map.of(), false, GuardrailAction.LOG, 1.0,
                false, GuardrailAction.LOG, List.of());
    }

    private static A2aStreamEvent message(String id, String text) {
        return A2aStreamEvent.of("{\"taskId\":\"t\",\"result\":{\"message\":{"
                + "\"messageId\":\"" + id + "\",\"parts\":[{\"kind\":\"text\",\"text\":\""
                + text + "\"}]}}}");
    }

    private static A2aStreamEvent artifact(String id, String text) {
        return A2aStreamEvent.of("{\"taskId\":\"t\",\"result\":{\"artifact\":{"
                + "\"artifactId\":\"" + id + "\",\"parts\":[{\"kind\":\"text\",\"text\":\""
                + text + "\"}]}}}");
    }

    private static List<A2aStreamEvent> drain(A2aGuardedSseIterator iterator) {
        List<A2aStreamEvent> events = new ArrayList<>();
        while (iterator.hasNext()) {
            events.add(iterator.next());
        }
        return events;
    }

    private static final class CloseableIterator implements java.util.Iterator<A2aStreamEvent>, AutoCloseable {
        private final java.util.Iterator<A2aStreamEvent> delegate;
        private final AtomicBoolean closed;

        private CloseableIterator(List<A2aStreamEvent> events, AtomicBoolean closed) {
            this.delegate = events.iterator();
            this.closed = closed;
        }

        @Override public boolean hasNext() { return delegate.hasNext(); }
        @Override public A2aStreamEvent next() { return delegate.next(); }
        @Override public void close() { closed.set(true); }
    }
}

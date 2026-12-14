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
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.enforcement.AuditIntent;
import com.dvarahq.core.enforcement.ContinuationGroup;
import com.dvarahq.core.enforcement.ControlFinding;
import com.dvarahq.core.enforcement.Detection;
import com.dvarahq.core.enforcement.Disposition;
import com.dvarahq.core.enforcement.EditApplication;
import com.dvarahq.core.enforcement.EnforcementResult;
import com.dvarahq.core.enforcement.ResponseDocument;
import com.dvarahq.core.enforcement.SegmentPosition;
import com.dvarahq.core.enforcement.StreamingEnforcementEngine;
import com.dvarahq.core.enforcement.StreamingEnforcementTelemetry;
import com.dvarahq.core.enforcement.StreamingPosture;
import com.dvarahq.core.enforcement.TextEdit;
import com.dvarahq.core.enforcement.TextSpan;
import com.dvarahq.core.guardrail.GuardrailAction;
import com.dvarahq.core.pii.PiiAction;
import com.dvarahq.core.util.JsonMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The A2A plane's cells of the streaming enforcement contract's test matrix (ADR §11), one JUnit
 * case per cell, named by the cell id: groups A (A2A half), B, C (A2A half), E (A2A half) and G
 * (A2A half). The engine is a regex stand-in — the real one is the open repository's, proved
 * there — so what these cells prove is the guard, the document builder and the edit write-back.
 *
 * <p>The fixture is one sentence holding one email, streamed as deltas of one message. Chunking
 * {@code ONE} is one event, {@code MANY} three events with the address whole in the middle one,
 * {@code SPLIT} three events with the address across a boundary. Termination is {@code EOF},
 * {@code ERROR} (a real {@link A2aSseEventReader} over a reader that throws after the events) or
 * {@code CANCEL} (the client closes after {@value #CANCEL_AT} delivered characters; under a
 * withholding action nothing is delivered before EOF, so that is a close before the first read).</p>
 */
class A2aStreamingContractMatrixTest {

    static final String TEXT = "Contact alice@example.com for the treasury report.";
    static final String EMAIL = "alice@example.com";
    static final String REDACTED = "Contact [REDACTED_EMAIL] for the treasury report.";
    static final int CANCEL_AT = 8;
    static final Pattern EMAIL_PATTERN = Pattern.compile("[a-z]+@[a-z]+\\.[a-z]+");
    static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() { };

    // ------------------------------------------------------------------ A · core cross (36 A2A cells)

    static Stream<Arguments> aCells() {
        List<Arguments> cells = new ArrayList<>();
        for (PiiAction action : List.of(PiiAction.LOG, PiiAction.BLOCK, PiiAction.REDACT, PiiAction.TOKENIZE)) {
            for (String chunking : List.of("ONE", "MANY", "SPLIT")) {
                for (String termination : List.of("EOF", "ERROR", "CANCEL")) {
                    cells.add(Arguments.of("A/A2A/" + action + "/" + chunking + "/" + termination,
                            action, chunking, termination));
                }
            }
        }
        return cells.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("aCells")
    void a(String cell, PiiAction action, String chunking, String termination) throws Exception {
        RegexEngine engine = new RegexEngine(action, EMAIL_PATTERN);
        Run run = run(engine, posture(action), messages("m1", chunks(chunking)), termination);
        boolean withholds = action != PiiAction.LOG;

        if (withholds) {
            assertThat(run.text).as(cell + ": no fragment of a detected value is delivered")
                    .doesNotContain("alice@").doesNotContain("example.com");
        }
        switch (termination) {
            case "EOF", "ERROR" -> assertThat(run.text).as(cell).isEqualTo(switch (action) {
                case LOG -> TEXT;
                case BLOCK -> "";
                case REDACT, TOKENIZE -> REDACTED;
            });
            case "CANCEL" -> {
                if (withholds) {
                    assertThat(run.text).as(cell + ": Deferred cancel discards").isEmpty();
                } else {
                    assertThat(run.text).as(cell + ": identical up to the cancel offset")
                            .startsWith(TEXT.substring(0, CANCEL_AT));
                }
            }
            default -> throw new IllegalStateException(termination);
        }
        if (action == PiiAction.BLOCK && !termination.equals("CANCEL")) {
            assertThat(run.events.getLast().data()).contains("a2a_pii_detected");
            assertThat(run.outcome.blocked()).isTrue();
        }
        List<String> expectedIntents = switch (termination) {
            case "CANCEL" -> withholds ? List.of()
                    : run.text.contains(EMAIL) ? List.of("PII_OUTPUT_LEAK") : List.of();
            default -> action == PiiAction.BLOCK ? List.of("PII_BLOCKED_STREAMING") : List.of("PII_OUTPUT_LEAK");
        };
        assertThat(run.eventTypes()).as(cell + ": one event per semantic intent, no duplicates")
                .containsExactlyInAnyOrderElementsOf(expectedIntents);
        assertThat(run.completions.get()).as(cell + ": exactly one stream-end summary").isEqualTo(1);
        if (termination.equals("ERROR")) {
            // A read failure marks the summary truncated whatever the disposition. A stream that was
            // cut and then refused reports the refusal as its error code and truncated=true beside it.
            assertThat(run.outcome.truncated()).as(cell + ": truncated").isTrue();
            assertThat(run.outcome.errorCode())
                    .isEqualTo(action == PiiAction.BLOCK ? "A2A_PII_DETECTED" : "A2A_UPSTREAM_TRUNCATED");
        }
        if (termination.equals("CANCEL")) {
            assertThat(run.outcome.errorCode()).isEqualTo("A2A_STREAM_INTERRUPTED");
            assertThat(run.outcome.truncated()).isFalse();
        }
        if (action == PiiAction.TOKENIZE && !run.text.isEmpty()) {
            assertThat(run.text).as("invariant 11: nothing recoverable leaves").doesNotContain("{{PII_");
        }
    }

    // ------------------------------------------------------------------ B · multiplicity (10 cells)

    static Stream<Arguments> bCells() {
        return Stream.of("ONE_NODE", "TWO_NODES", "TWO_SPANNING", "SEPARATED", "SENTINEL_CROSSING")
                .flatMap(shape -> Stream.of(PiiAction.REDACT, PiiAction.TOKENIZE)
                        .map(action -> Arguments.of("B/" + shape + "/" + action, shape, action)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("bCells")
    void b(String cell, String shape, PiiAction action) throws Exception {
        List<A2aStreamEvent> events;
        List<String> values;
        List<String> untouched;   // node texts that must come back byte for byte
        Pattern pattern = EMAIL_PATTERN;
        switch (shape) {
            case "ONE_NODE" -> {
                events = List.of(message("m1", "call bob@example.org today"));
                values = List.of("bob@example.org"); untouched = List.of();
            }
            case "TWO_NODES" -> {
                events = List.of(message("m1", "first bob@example.org"), message("m2", "then eve@example.net"));
                values = List.of("bob@example.org", "eve@example.net"); untouched = List.of();
            }
            case "TWO_SPANNING" -> {
                events = List.of(message("m1", "first bob@exa"), message("m1", "mple.org then"),
                        message("m2", "and eve@exam"), message("m2", "ple.net end"));
                values = List.of("bob@example.org", "eve@example.net"); untouched = List.of();
            }
            case "SEPARATED" -> {
                events = List.of(message("m1", "first bob@exa"), artifact("a1", "KEEP"),
                        message("m1", "mple.org then"), status("working"), message("m2", "eve@example.net"));
                values = List.of("bob@example.org", "eve@example.net"); untouched = List.of("KEEP");
            }
            case "SENTINEL_CROSSING" -> {
                // Two owners sharing taskId and contextId, differing in messageId / artifactId. A
                // pattern that crosses ANY separator must still match neither, because the groups
                // are never concatenated at all.
                pattern = Pattern.compile("SECRET:[\\s\\S]*END");
                events = List.of(owned("message", "messageId", "m1", "SECRET:"),
                        owned("artifact", "artifactId", "a1", "END"));
                values = List.of(); untouched = List.of("SECRET:", "END");
            }
            default -> throw new IllegalStateException(shape);
        }
        RegexEngine engine = new RegexEngine(action, pattern);

        Run run = run(engine, posture(action), events, "EOF");

        assertThat(run.events).as(cell + ": event count unchanged").hasSize(events.size());
        for (String value : values) {
            assertThat(run.text).as(cell + ": " + value + " removed whole").doesNotContain(value)
                    .doesNotContain(value.substring(0, value.length() / 2))
                    .doesNotContain(value.substring(value.length() / 2));
        }
        for (String keep : untouched) {
            assertThat(run.nodeTexts()).as(cell + ": unaffected node keeps its exact text").contains(keep);
        }
        assertThat(run.outcome.piiEntityCount()).as(cell + ": one PII finding per value").isEqualTo(values.size());
        if (shape.equals("SENTINEL_CROSSING")) {
            assertThat(run.text).isEqualTo("SECRET:END");
            assertThat(engine.groupsSeen.get()).as("two groups, evaluated independently").isEqualTo(2);
        }
    }

    // ------------------------------------------------------------------ C · failure injection (8 A2A cells)

    static Stream<Arguments> cCells() {
        List<Arguments> cells = new ArrayList<>();
        for (String failure : List.of("DETECTOR", "AUDIT")) {
            for (String mode : List.of("DEFERRED", "IMMEDIATE")) {
                for (String termination : List.of("EOF", "ERROR")) {
                    cells.add(Arguments.of("C/" + failure + "/" + mode + "/A2A/" + termination, failure, mode, termination));
                }
            }
        }
        return cells.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cCells")
    void c(String cell, String failure, String mode, String termination) throws Exception {
        boolean deferred = mode.equals("DEFERRED");
        PiiAction action = deferred ? PiiAction.REDACT : PiiAction.LOG;
        StreamingEnforcementEngine engine = failure.equals("DETECTOR")
                ? (d, p, w) -> { throw new IllegalStateException("detector unavailable"); }
                : new RegexEngine(action, EMAIL_PATTERN);
        AuditWriter writer = failure.equals("AUDIT") ? e -> { throw new IllegalStateException("audit sink down"); } : null;

        Run run = run(engine, posture(action), messages("m1", chunks("SPLIT")), termination, writer);

        if (failure.equals("DETECTOR")) {
            if (deferred) {
                assertThat(run.text).as(cell + ": Deferred + detector failure refuses").isEmpty();
                assertThat(run.events.getLast().data()).contains("a2a_pii_enforcement_failed");
            } else {
                assertThat(run.text).as(cell + ": Immediate cannot retract").isEqualTo(TEXT);
                assertThat(run.outcome.scanFailed()).as(cell + ": scan_failed").isTrue();
            }
        } else {
            assertThat(run.text).as(cell + ": audit failure never changes the decision")
                    .isEqualTo(deferred ? REDACTED : TEXT);
        }
        assertThat(run.completions.get()).as(cell + ": one summary").isEqualTo(1);
    }

    // ------------------------------------------------------------------ E · bounds (13 A2A cells)

    static Stream<Arguments> eCells() {
        return Stream.of(
                Arguments.of("E/A2A/DEFERRED/HELD_CHARS/AT"), Arguments.of("E/A2A/DEFERRED/HELD_CHARS/OVER"),
                Arguments.of("E/A2A/IMMEDIATE/HELD_CHARS/AT"), Arguments.of("E/A2A/IMMEDIATE/HELD_CHARS/OVER"),
                Arguments.of("E/A2A/DEFERRED/HELD_BYTES/AT"), Arguments.of("E/A2A/DEFERRED/HELD_BYTES/OVER"),
                Arguments.of("E/A2A/DEFERRED/HELD_EVENTS/AT"), Arguments.of("E/A2A/DEFERRED/HELD_EVENTS/OVER"),
                Arguments.of("E/A2A/ANY/EVENT_CHARS/AT"), Arguments.of("E/A2A/ANY/EVENT_CHARS/OVER"),
                Arguments.of("E/A2A/ANY/LINE_CHARS/AT"), Arguments.of("E/A2A/ANY/LINE_CHARS/OVER"),
                Arguments.of("E/A2A/ANY/LINE_CHARS/UNTERMINATED"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("eCells")
    void e(String cell) throws Exception {
        String[] parts = cell.split("/");
        String mode = parts[2], bound = parts[3], point = parts[4];
        boolean deferred = mode.equals("DEFERRED");
        PiiAction action = deferred ? PiiAction.REDACT : PiiAction.LOG;

        if (bound.equals("EVENT_CHARS") || bound.equals("LINE_CHARS")) {
            readerCell(cell, bound, point);
            return;
        }
        int limitChars = 40; long limitBytes = Long.MAX_VALUE; int limitEvents = Integer.MAX_VALUE;
        List<A2aStreamEvent> events;
        String text;
        switch (bound) {
            case "HELD_CHARS" -> {
                text = "x".repeat(point.equals("AT") ? limitChars : limitChars + 1);
                events = messages("m1", List.of(text.substring(0, 10), text.substring(10)));
            }
            case "HELD_BYTES" -> {
                text = "x".repeat(20);
                events = messages("m1", List.of(text.substring(0, 10), text.substring(10)));
                long bytes = events.stream().mapToLong(e -> e.data().getBytes(StandardCharsets.UTF_8).length).sum();
                limitChars = 1_000_000; limitBytes = point.equals("AT") ? bytes : bytes - 1;
            }
            case "HELD_EVENTS" -> {
                text = "x".repeat(20);
                events = new ArrayList<>(messages("m1", List.of(text.substring(0, 10), text.substring(10))));
                if (point.equals("OVER")) {
                    events.add(1, status("working")); // metadata-only: text flat, event count grows
                }
                limitChars = 1_000_000; limitEvents = 2;
            }
            default -> throw new IllegalStateException(bound);
        }
        RegexEngine engine = new RegexEngine(action, EMAIL_PATTERN);
        Run run = run(engine, posture(action), events, "EOF", null, limitChars, limitBytes, limitEvents);

        if (point.equals("AT")) {
            assertThat(run.text).as(cell + ": at the bound delivers unchanged").isEqualTo(text);
            assertThat(engine.calls.get()).as(cell + ": one detector invocation").isEqualTo(1);
            assertThat(run.outcome.scanIncomplete()).isFalse();
        } else if (deferred) {
            assertThat(run.text).as(cell + ": Deferred overflow refuses").isEmpty();
            assertThat(run.events.getLast().data()).contains("a2a_stream_unscannable");
            assertThat(engine.calls.get()).as(cell + ": zero detector invocations").isZero();
        } else {
            assertThat(run.text).as(cell + ": Immediate overflow keeps delivering").isEqualTo(text);
            assertThat(engine.calls.get()).as(cell + ": one invocation, no rescan").isEqualTo(1);
            assertThat(run.outcome.scanIncomplete()).as(cell + ": scan_incomplete").isTrue();
            assertThat(engine.charsSeen.get()).as(cell + ": the retained prefix is what was scanned").isEqualTo(limitChars);
        }
    }

    /** The reader bounds are mode-independent and sit below the guard, so they are asserted on the reader. */
    private static void readerCell(String cell, String bound, String point) throws Exception {
        final int max = 1_000_000;
        if (point.equals("UNTERMINATED")) {
            AtomicInteger consumed = new AtomicInteger();
            Reader endless = new Reader() {
                @Override public int read(char[] buf, int off, int len) {
                    java.util.Arrays.fill(buf, off, off + len, 'x');
                    consumed.addAndGet(len);
                    return len;
                }
                @Override public void close() { }
            };
            var reader = new A2aSseEventReader(new BufferedReader(endless, 8192));
            assertThat(reader.hasNext()).as(cell + ": cut while being read").isFalse();
            assertThat(reader.hadReadError()).isTrue();
            assertThat(consumed.get()).as(cell + ": allocation bounded — read stops near the limit")
                    .isLessThan(max + 64 * 1024);
            return;
        }
        // The reader budgets RAW line characters, "data: " prefix included, against what the event
        // already holds; at the bound the line is accepted, one character more cuts it. When it cuts,
        // it flushes what it already held as a truncated event rather than buffering further.
        final int prefix = "data: ".length();
        String payload;
        int fullTotal;
        if (bound.equals("LINE_CHARS")) {
            int body = max - prefix + (point.equals("AT") ? 0 : 1);
            payload = "data: " + "x".repeat(body) + "\n\n";
            fullTotal = body;
        } else {
            int first = 400_000;
            int second = max - first - prefix + (point.equals("AT") ? 0 : 1);
            payload = "data: " + "x".repeat(first) + "\ndata: " + "x".repeat(second) + "\n\n";
            fullTotal = first + 1 + second;
        }
        var reader = new A2aSseEventReader(new BufferedReader(new StringReader(payload)));
        List<A2aStreamEvent> seen = new ArrayList<>();
        while (reader.hasNext()) {
            seen.add(reader.next());
        }
        if (point.equals("AT")) {
            assertThat(reader.hadReadError()).as(cell + ": at the bound the event is accepted").isFalse();
            assertThat(seen).hasSize(1);
            assertThat(seen.get(0).data()).hasSize(fullTotal);
        } else {
            assertThat(reader.hadReadError()).as(cell + ": one character over cuts the stream, marked truncated").isTrue();
            for (A2aStreamEvent e : seen) {
                assertThat(e.data().length()).as(cell + ": what was cut is not buffered further").isLessThan(fullTotal);
            }
        }
    }

    // ------------------------------------------------------------------ G · invocation counts (4 A2A cells)

    static Stream<Arguments> gCells() {
        return Stream.of("DEFERRED", "IMMEDIATE").flatMap(mode -> Stream.of("SINGLE_NODE", "MANY_NODES")
                .map(shape -> Arguments.of("G/A2A/" + mode + "/" + shape, mode, shape)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("gCells")
    void g(String cell, String mode, String shape) throws Exception {
        boolean deferred = mode.equals("DEFERRED");
        PiiAction action = deferred ? PiiAction.REDACT : PiiAction.LOG;
        RegexEngine engine = new RegexEngine(action, EMAIL_PATTERN);
        List<A2aStreamEvent> events = shape.equals("SINGLE_NODE") ? messages("m1", chunks("ONE"))
                : List.of(message("m1", "Contact alice@exa"), artifact("a1", "an artifact"),
                          message("m1", "mple.com for the"), status("working"), message("m2", " treasury report."));

        Run run = run(engine, posture(action), events, "EOF");

        assertThat(engine.calls.get()).as(cell + ": one orchestrator call, one detector invocation").isEqualTo(1);
        assertThat(run.eventTypes()).as(cell + ": one intent").containsExactly("PII_OUTPUT_LEAK");
        assertThat(run.completions.get()).as(cell + ": one summary").isEqualTo(1);
    }

    // ------------------------------------------------------------------ the stand-in engine

    /** Finds every match of one pattern in each continuation group; never joins groups. */
    static final class RegexEngine implements StreamingEnforcementEngine {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger groupsSeen = new AtomicInteger();
        final AtomicInteger charsSeen = new AtomicInteger();
        private final PiiAction action;
        private final Pattern pattern;

        RegexEngine(PiiAction action, Pattern pattern) {
            this.action = action;
            this.pattern = pattern;
        }

        @Override
        public EnforcementResult enforce(ResponseDocument document, StreamingPosture posture, String workspaceId) {
            calls.incrementAndGet();
            groupsSeen.addAndGet(document.groups().size());
            charsSeen.addAndGet(document.groups().stream().mapToInt(g -> g.text().length()).sum());
            List<Detection> detections = new ArrayList<>();
            List<TextEdit> edits = new ArrayList<>();
            for (ContinuationGroup group : document.groups()) {
                Matcher m = pattern.matcher(group.text());
                while (m.find()) {
                    TextSpan span = new TextSpan(positionOf(group, m.start()), positionOf(group, m.end()));
                    detections.add(new Detection("EMAIL", "email", span, 1.0));
                    if (action == PiiAction.REDACT || action == PiiAction.TOKENIZE) {
                        edits.add(new TextEdit(span, "[REDACTED_EMAIL]"));
                    }
                }
            }
            if (detections.isEmpty()) {
                return EnforcementResult.allowed(document);
            }
            boolean block = action == PiiAction.BLOCK;
            ControlFinding.Outcome outcome = block ? ControlFinding.Outcome.REFUSED
                    : edits.isEmpty() ? ControlFinding.Outcome.OBSERVED : ControlFinding.Outcome.TRANSFORMED;
            AuditIntent intent = new AuditIntent(block ? "PII_BLOCKED_STREAMING" : "PII_OUTPUT_LEAK",
                    Map.of("entity_count", detections.size(), "configured_action", action.name()));
            if (block) {
                return new EnforcementResult(document, List.of(),
                        List.of(new ControlFinding(ControlFinding.Control.PII, action.name(), outcome, detections)),
                        Disposition.REFUSED, List.of(intent));
            }
            return new EnforcementResult(edits.isEmpty() ? document : EditApplication.apply(document, edits), edits,
                    List.of(new ControlFinding(ControlFinding.Control.PII, action.name(), outcome, detections)),
                    edits.isEmpty() ? Disposition.ALLOWED : Disposition.TRANSFORMED, List.of(intent));
        }
    }

    static SegmentPosition positionOf(ContinuationGroup group, int offset) {
        int seen = 0;
        for (var segment : group.segments()) {
            int length = segment.text().length();
            if (offset <= seen + length) {
                return new SegmentPosition(segment.id(), offset - seen);
            }
            seen += length;
        }
        var last = group.segments().get(group.segments().size() - 1);
        return new SegmentPosition(last.id(), last.text().length());
    }

    // ------------------------------------------------------------------ fixtures

    static List<String> chunks(String chunking) {
        return switch (chunking) {
            case "ONE" -> List.of(TEXT);
            case "MANY" -> List.of("Contact ", EMAIL, " for the treasury report.");
            case "SPLIT" -> List.of("Contact alice@exa", "mple.com for the", " treasury report.");
            default -> throw new IllegalStateException(chunking);
        };
    }

    static StreamingPosture posture(PiiAction action) {
        return new StreamingPosture(true, action, Map.of(), false, GuardrailAction.LOG, 1.0,
                false, GuardrailAction.LOG, List.of());
    }

    static List<A2aStreamEvent> messages(String id, List<String> deltas) {
        return deltas.stream().map(d -> message(id, d)).toList();
    }

    static A2aStreamEvent message(String id, String text) {
        return owned("message", "messageId", id, text);
    }

    static A2aStreamEvent artifact(String id, String text) {
        return owned("artifact", "artifactId", id, text);
    }

    static A2aStreamEvent owned(String kind, String idKey, String id, String text) {
        return A2aStreamEvent.of("{\"taskId\":\"t\",\"contextId\":\"c\",\"result\":{\"" + kind + "\":{"
                + "\"" + idKey + "\":\"" + id + "\",\"parts\":[{\"kind\":\"text\",\"text\":\"" + text + "\"}]}}}");
    }

    static A2aStreamEvent status(String state) {
        return A2aStreamEvent.of("{\"taskId\":\"t\",\"result\":{\"status\":{\"state\":\"" + state + "\"}}}");
    }

    /** The events as SSE bytes, then an IOException — the shape of a peer connection dropping. */
    static Iterator<A2aStreamEvent> throwingReader(List<A2aStreamEvent> events) {
        StringBuilder sse = new StringBuilder();
        for (A2aStreamEvent e : events) {
            sse.append("data: ").append(e.data()).append("\n\n");
        }
        String bytes = sse.toString();
        Reader failing = new Reader() {
            private int pos;
            @Override public int read(char[] buf, int off, int len) throws IOException {
                if (pos >= bytes.length()) {
                    throw new IOException("connection reset by peer");
                }
                int n = Math.min(len, bytes.length() - pos);
                bytes.getChars(pos, pos + n, buf, off);
                pos += n;
                return n;
            }
            @Override public void close() { }
        };
        return new A2aSseEventReader(new BufferedReader(failing));
    }

    static Iterator<A2aStreamEvent> neverEnding(List<A2aStreamEvent> events) {
        Iterator<A2aStreamEvent> base = events.iterator();
        return new Iterator<>() {
            @Override public boolean hasNext() {
                if (base.hasNext()) {
                    return true;
                }
                throw new AssertionError("the upstream must not be read past the cancel");
            }
            @Override public A2aStreamEvent next() { return base.next(); }
        };
    }

    record Run(List<A2aStreamEvent> events, String text, List<AuditEvent> audit,
               A2aGuardedSseIterator.Outcome outcome, AtomicInteger completions) {
        List<String> eventTypes() { return audit.stream().map(AuditEvent::eventType).toList(); }
        List<String> nodeTexts() {
            List<String> out = new ArrayList<>();
            for (A2aStreamEvent e : events) {
                out.addAll(textsOf(e));
            }
            return out;
        }
    }

    static List<String> textsOf(A2aStreamEvent event) {
        if (event.data() == null || event.data().isBlank()) {
            return List.of();
        }
        try {
            Map<String, Object> tree = JsonMapper.instance().readValue(event.data(), MAP);
            return A2aStreamText.textNodes(tree).stream().map(n -> (String) n.node().get("text")).toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    static Run run(StreamingEnforcementEngine engine, StreamingPosture posture, List<A2aStreamEvent> events,
                   String termination) throws Exception {
        return run(engine, posture, events, termination, null);
    }

    static Run run(StreamingEnforcementEngine engine, StreamingPosture posture, List<A2aStreamEvent> events,
                   String termination, AuditWriter failingWriter) throws Exception {
        return run(engine, posture, events, termination, failingWriter, 1_000_000, 8_000_000L, 20_000);
    }

    static Run run(StreamingEnforcementEngine engine, StreamingPosture posture, List<A2aStreamEvent> events,
                   String termination, AuditWriter failingWriter, int maxChars, long maxBytes, int maxEvents)
            throws Exception {
        List<AuditEvent> audit = new CopyOnWriteArrayList<>();
        AuditWriter writer = failingWriter != null ? failingWriter : audit::add;
        AtomicInteger completions = new AtomicInteger();
        CompletableFuture<A2aGuardedSseIterator.Outcome> outcome = new CompletableFuture<>();
        Iterator<A2aStreamEvent> upstream = switch (termination) {
            case "EOF" -> events.iterator();
            case "ERROR" -> throwingReader(events);
            case "CANCEL" -> neverEnding(events);
            default -> throw new IllegalStateException(termination);
        };
        var guard = new A2aGuardedSseIterator(upstream, engine, writer, posture, StreamingEnforcementTelemetry.NOOP,
                "t1", maxChars, maxBytes, maxEvents, o -> { completions.incrementAndGet(); outcome.complete(o); });

        List<A2aStreamEvent> delivered = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        if (termination.equals("CANCEL")) {
            if (!posture.withholds()) {
                while (text.length() < CANCEL_AT && guard.hasNext()) {
                    A2aStreamEvent e = guard.next();
                    delivered.add(e);
                    textsOf(e).forEach(text::append);
                }
            }
            guard.close();
        } else {
            int safety = 0;
            while (guard.hasNext() && safety++ < 10_000) {
                A2aStreamEvent e = guard.next();
                delivered.add(e);
                textsOf(e).forEach(text::append);
            }
            guard.close();
        }
        A2aGuardedSseIterator.Outcome o = outcome.get(5, TimeUnit.SECONDS);
        return new Run(delivered, text.toString(), List.copyOf(audit), o, completions);
    }

    /**
     * Writes {@code target/streaming-cells/A2aStreamingContractMatrixTest.tsv}: one line per case, {@code method, index, cell id},
     * produced from the same streams surefire iterates. {@code scripts/streaming-cells.py --verify} refuses
     * a manifest whose enumeration disagrees with this file, so a cell renamed or reordered here cannot
     * be reported under the wrong id.
     */
    @AfterAll
    static void writeCellIndex() throws IOException {
        Path out = Path.of("target", "streaming-cells", "A2aStreamingContractMatrixTest.tsv");
        Files.createDirectories(out.getParent());
        StringBuilder sb = new StringBuilder();
        List<Object> sources = List.of(
                "a", aCells(),
                "b", bCells(),
                "c", cCells(),
                "e", eCells(),
                "g", gCells());
        for (int k = 0; k < sources.size(); k += 2) {
            String method = (String) sources.get(k);
            @SuppressWarnings("unchecked")
            List<Arguments> cases = ((Stream<Arguments>) sources.get(k + 1)).toList();
            for (int i = 0; i < cases.size(); i++) {
                sb.append(method).append('\t').append(i + 1).append('\t').append(cases.get(i).get()[0]).append('\n');
            }
        }
        Files.writeString(out, sb.toString());
    }
}

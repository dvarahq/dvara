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
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.pii.PiiAction;
import com.dvarahq.core.pii.PiiEnforcer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A value split across two SSE events must not reach the caller, under any action.
 *
 * <p>The iterator used to emit each event as it arrived. It scanned an overlap tail with the current
 * text, so the combined scan DETECTED a split value — and then rewrote only the current event, so
 * under REDACT and TOKENIZE neither half changed. Under BLOCK the first half had already been
 * emitted by the time the second arrived to trigger the refusal. Detection without transformation
 * reads as protection and is not.</p>
 *
 * <p>Driven by a real email pattern rather than a literal. A fake enforcer that matches "SECRET"
 * matches it whether or not the text is split, so it says nothing about where a boundary falls —
 * which is exactly what the existing tests do, and why they passed against the broken iterator.</p>
 */
class A2aSplitPiiAcrossEventsTest {

    /** Longer than any overlap margin, so only real buffering can catch it split. */
    private static final String EMAIL = "alexander.hamilton@treasury.example.com";
    private static final String HEAD = "alexander.hamilton@treasury";
    private static final String TAIL = ".example.com";

    @Test
    @DisplayName("REDACT removes a split address from both events")
    void redactRemovesASplitAddress() {
        String out = drain(PiiAction.REDACT);

        assertThat(out)
                .as("no fragment of the address may reach the caller")
                .doesNotContain(EMAIL)
                .doesNotContain("alexander")
                .doesNotContain("treasury.example.com");
        assertThat(out).contains("[REDACTED_EMAIL]");
    }

    @Test
    @DisplayName("TOKENIZE also removes it — outbound text is never tokenized")
    void tokenizeAlsoRemovesIt() {
        // A token handed to the caller is one they could trade back, so the response form redacts
        // irreversibly whichever action the workspace configured.
        String out = drain(PiiAction.TOKENIZE);

        assertThat(out).doesNotContain("alexander").doesNotContain("treasury.example.com");
        assertThat(out).contains("[REDACTED_EMAIL]");
    }

    @Test
    @DisplayName("BLOCK refuses before the first half is emitted")
    void blockRefusesBeforeEmittingThePrefix() {
        String out = drain(PiiAction.BLOCK);

        assertThat(out)
                .as("BLOCK is the strictest setting and used to leak the prefix like the others")
                .doesNotContain("alexander");
        assertThat(out).contains("a2a_pii_detected");
    }

    @Test
    @DisplayName("text with no PII is passed through unchanged, in order")
    void ordinaryTextIsUntouched() {
        String out = drainEvents(PiiAction.REDACT, "the first part ", "and the second part");

        assertThat(out).contains("the first part").contains("and the second part");
    }

    // ------------------------------------------------- split further than two events

    @Test
    @DisplayName("a value split across THREE events is still removed")
    void threeFragments() {
        // The lookahead this replaced held exactly one event back, so it compared adjacent PAIRS: it
        // saw "alexander.hamilton" with "@treasury", and "@treasury" with ".example.com", and neither
        // pair is an address. Nothing was ever held long enough to see the whole thing.
        for (PiiAction action : List.of(PiiAction.REDACT, PiiAction.TOKENIZE)) {
            String out = drainEvents(action, "alexander.hamilton", "@treasury", ".example.com");
            assertThat(out).as("%s", action)
                    .doesNotContain("alexander").doesNotContain("treasury.example.com");
            assertThat(out).contains("[REDACTED_EMAIL]");
        }
        assertThat(drainEvents(PiiAction.BLOCK, "alexander.hamilton", "@treasury", ".example.com"))
                .doesNotContain("alexander")
                .contains("a2a_pii_detected");
    }

    @Test
    @DisplayName("metadata events between fragments do not break continuity")
    void metadataInterleaved() {
        // A status or keep-alive event carries no text, so it must hold its place in the sequence
        // without separating the fragments around it. The pairwise version put the fragments into
        // different pairs and compared each against the metadata, which is no comparison at all.
        for (PiiAction action : List.of(PiiAction.REDACT, PiiAction.TOKENIZE)) {
            String out = drainRaw(action,
                    event("alexander.hamilton"), status(), event("@treasury"), keepAlive(),
                    event(".example.com"));
            assertThat(out).as("%s", action)
                    .doesNotContain("alexander").doesNotContain("treasury.example.com");
            assertThat(out).contains("[REDACTED_EMAIL]");
            assertThat(out).as("the metadata itself still reaches the client").contains("working");
        }
    }

    @Test
    @DisplayName("text past the hold bound stops the stream rather than releasing it unscanned")
    void textPastTheBoundIsRefused() {
        // Memory has to be bounded somewhere, and the bound is the one place where releasing might
        // cut a value in half. Generous enough that no real agent reply reaches it; reaching it means
        // a peer that will not stop talking.
        String run = "x".repeat(1_000_050);

        String out = drainEvents(PiiAction.REDACT, run);

        assertThat(out).contains("a2a_stream_unscannable").doesNotContain("xxxx");
    }

    @Test
    @DisplayName("metadata events cannot grow the hold without limit — the text measure stays flat")
    void metadataFloodPastTheEventBoundIsRefused() {
        // The case a text-only bound misses, and it is reachable by a peer rather than
        // hypothetical: send one unbroken text fragment so nothing can be released, then an unlimited
        // number of metadata-only events. They carry no text, so the character count never moves
        // while the held list and its bytes grow for as long as the peer keeps sending.
        List<A2aStreamEvent> events = new ArrayList<>();
        events.add(event("alexander.hamilton@treasury"));
        for (int i = 0; i < 20_001; i++) {
            events.add(status());
        }

        String out = drainRaw(PiiAction.REDACT, events.toArray(new A2aStreamEvent[0]));

        assertThat(out).contains("a2a_stream_unscannable").doesNotContain("alexander");
    }

    // ------------------------------------------------------------------- helpers

    private String drain(PiiAction action) {
        return drainEvents(action, HEAD, TAIL);
    }

    private String drainEvents(PiiAction action, String... texts) {
        List<A2aStreamEvent> events = new ArrayList<>();
        for (String t : texts) {
            events.add(event(t));
        }
        return drainRaw(action, events.toArray(new A2aStreamEvent[0]));
    }

    private String drainRaw(PiiAction action, A2aStreamEvent... raw) {
        List<A2aStreamEvent> events = List.of(raw);

        var iterator = new A2aGuardedSseIterator(
                events.iterator(), new EmailEnforcer(action), "t1", 256, 64, o -> { });
        StringBuilder seen = new StringBuilder();
        try {
            while (iterator.hasNext()) {
                A2aStreamEvent e = iterator.next();
                if (e != null && e.data() != null) {
                    seen.append(e.data());
                }
            }
        } catch (GatewayException e) {
            seen.append("threw:").append(e.getCode());
        }
        return seen.toString();
    }

    /** A structural event carrying no text — a status update the peer sends mid-stream. */
    private static A2aStreamEvent status() {
        return A2aStreamEvent.of("{\"result\":{\"status\":{\"state\":\"working\"}}}");
    }

    /** An SSE comment / heartbeat with no payload at all. */
    private static A2aStreamEvent keepAlive() {
        return A2aStreamEvent.of("");
    }

    private static A2aStreamEvent event(String text) {
        return A2aStreamEvent.of(
                "{\"result\":{\"message\":{\"parts\":[{\"kind\":\"text\",\"text\":\"" + text + "\"}]}}}");
    }

    /**
     * Matches a COMPLETE email address and nothing less, which is the whole point.
     *
     * <p>The existing tests use a fake that matches the literal "SECRET". That matches whether or
     * not the text is split, so it says nothing about where a boundary falls and passed against the
     * broken iterator. A real pattern only fires once both halves are present, so the test can only
     * pass if the iterator actually held the first half back.</p>
     *
     * <p>Local rather than the real RegexPiiDetector because a2a-gateway-core does not depend on the
     * detection module, and adding a dependency to make a test compile is the wrong direction.</p>
     */
    private record EmailEnforcer(PiiAction action) implements PiiEnforcer {

        private static final java.util.regex.Pattern EMAIL_PATTERN = java.util.regex.Pattern.compile(
                "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");

        @Override public ChatRequest enforceRequest(ChatRequest r, String t) { return r; }
        @Override public ChatResponse enforceResponse(ChatResponse r, String t) { return r; }
        @Override public ChatRequest stripForCache(ChatRequest r, String t) { return r; }
        // Stated, not inherited. The guard asks this to decide whether it must hold text back, and
        // the old interface default of LOG meant "release everything as it arrives" — a fake that
        // redacts while reporting LOG describes an enforcer that could not exist.
        @Override public PiiAction resolvedAction(String workspaceId) { return action; }
        @Override
        public java.util.List<com.dvarahq.core.pii.PiiEdit> enforceResponseEdits(
                String content, String workspaceId) {
            // Real spans, so the guard can place each replacement in the node it came from without
            // diffing two whole strings.
            if (content == null || content.isEmpty()) {
                return java.util.List.of();
            }
            var m = EMAIL_PATTERN.matcher(content);
            var edits = new java.util.ArrayList<com.dvarahq.core.pii.PiiEdit>();
            while (m.find()) {
                if (action == PiiAction.BLOCK) {
                    throw new GatewayException("PII_DETECTED", "Response blocked: PII detected");
                }
                if (action != PiiAction.LOG) {
                    edits.add(new com.dvarahq.core.pii.PiiEdit(m.start(), m.end(), "[REDACTED_EMAIL]"));
                }
            }
            return edits;
        }


        @Override
        public String enforceResponseBlob(String content, String workspaceId) {
            if (content == null || content.isEmpty()) {
                return content;
            }
            var m = EMAIL_PATTERN.matcher(content);
            if (!m.find()) {
                return content;
            }
            if (action == PiiAction.BLOCK) {
                throw new GatewayException("PII_DETECTED", "Response blocked: PII detected");
            }
            // REDACT and TOKENIZE are the same on the way out.
            return m.reset().replaceAll("[REDACTED_EMAIL]");
        }
    }
}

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
 * Redacting one value must not move everything else into the first event.
 *
 * <p>The guard held one event, then a whitespace-bounded group, and now the whole reply. Each of
 * those wrote the enforced text into the group's first text-bearing part and blanked the rest,
 * because a replacement spanning two events cannot be cut in half. With the hold running to the end
 * of the stream that turned into: the entire reply lands in event one, and every message, artifact
 * and status update after it is emptied.</p>
 *
 * <p>No existing test could see it. They all concatenate the emitted events and assert on the result,
 * which is identical either way — the text is all still there, in the wrong objects. These assert
 * per event.</p>
 */
class A2aEventOwnershipTest {

    @Test
    @DisplayName("only the event holding the value is rewritten; the others keep their own text")
    void unaffectedEventsKeepTheirText() {
        List<A2aStreamEvent> out = drain(
                event("the report is ready"),
                event("contact alice@example.com now"),
                event("and that is all"));

        assertThat(out).hasSize(3);
        assertThat(out.get(0).data()).contains("the report is ready").doesNotContain("REDACTED");
        assertThat(out.get(1).data()).contains("[REDACTED]").doesNotContain("alice@example.com");
        assertThat(out.get(2).data())
                .as("a later event must not be emptied to make room for an earlier redaction")
                .contains("and that is all");
    }

    @Test
    @DisplayName("text around the value inside the same part survives")
    void surroundingTextInTheSamePartSurvives() {
        List<A2aStreamEvent> out = drain(event("mail alice@example.com today"));

        assertThat(out.get(0).data()).contains("mail ").contains(" today").contains("[REDACTED]");
    }

    @Test
    @DisplayName("PII in a later artifact does not pull the earlier message into it")
    void piiInALaterEventStaysThere() {
        List<A2aStreamEvent> out = drain(
                event("here is the summary"),
                artifact("raw data for alice@example.com"));

        assertThat(out.get(0).data()).contains("here is the summary");
        assertThat(out.get(1).data())
                .as("the redaction belongs to the artifact that carried the value")
                .contains("artifact")
                .contains("[REDACTED]");
        assertThat(out.get(0).data()).doesNotContain("raw data");
    }

    @Test
    @DisplayName("two parts in one event keep their own boundaries")
    void multipleTextPartsKeepTheirBoundaries() {
        List<A2aStreamEvent> out = drain(twoParts("first part ", "second alice@example.com part"));

        assertThat(out.get(0).data()).contains("first part ").contains("[REDACTED]");
    }

    @Test
    @DisplayName("a value split across two events is removed and the tail is not emptied")
    void aSplitValueRemovesOnlyTheValue() {
        List<A2aStreamEvent> out = drain(
                event("write to alice@exa"),
                event("mple.com and then stop"));

        String all = out.get(0).data() + out.get(1).data();
        assertThat(all).doesNotContain("alice@example.com").contains("[REDACTED]");
        assertThat(all).as("text after the value survives").contains("and then stop");
        assertThat(all).as("text before it survives").contains("write to ");
    }

    @Test
    @DisplayName("two values with an untouched event between them leave it untouched")
    void twoValuesDoNotSwallowTheEventBetweenThem() {
        // The single changed region runs from the first difference to the last, so two values
        // with unaffected text between them collapsed into one region: the status text was swallowed
        // into the first event's replacement and its own event emptied. Every ownership test until
        // now carried exactly one value, which is why none of them saw it.
        List<A2aStreamEvent> out = drain(
                event("write to alice@example.com"),
                artifact("important unrelated status"),
                event("and also bob@example.com"));

        assertThat(out).hasSize(3);
        assertThat(out.get(0).data()).contains("write to ").contains("[REDACTED]")
                .doesNotContain("alice@example.com");
        assertThat(out.get(1).data())
                .as("the event between two redactions keeps its own text")
                .contains("important unrelated status")
                .doesNotContain("REDACTED");
        assertThat(out.get(2).data()).contains("and also ").contains("[REDACTED]")
                .doesNotContain("bob@example.com");
    }

    @Test
    @DisplayName("two values in one event both go, and the text between them stays")
    void twoValuesInOnePart() {
        List<A2aStreamEvent> out = drain(event("mail alice@example.com or bob@example.com today"));

        assertThat(out.get(0).data())
                .contains("mail ").contains(" or ").contains(" today")
                .doesNotContain("alice@example.com").doesNotContain("bob@example.com");
    }

    @Test
    @DisplayName("two SPLIT values with an unrelated event between them keep everything else intact")
    void twoSplitValuesDoNotSwallowTheEventBetweenThem() {
        // The reviewer's case. The per-node pass cannot see either value because neither lies
        // inside a node, so the joined scan produced two changes and the prefix/suffix diff reduced
        // them to one region spanning everything in between. Edits carry their own offsets, so the
        // two stay two.
        List<A2aStreamEvent> out = drain(
                event("write to alice@exa"),
                event("mple.com first"),
                artifact("important unrelated status"),
                event("then bob@exa"),
                event("mple.com second"));

        assertThat(out).hasSize(5);
        String messages = out.get(0).data() + out.get(1).data() + out.get(3).data() + out.get(4).data();
        assertThat(messages)
                .doesNotContain("alice@example.com").doesNotContain("bob@example.com")
                .contains("write to ").contains(" first").contains("then ").contains(" second");
        assertThat(out.get(2).data())
                .as("the artifact between two split values keeps every word")
                .contains("important unrelated status");
    }

    @Test
    @DisplayName("the enforcer is consulted once for the whole held body")
    void enforcementRunsOnce() {
        // It enforced the join, then every node, then the join again — so one PII occurrence produced
        // several audit events, and with a remote detector several network calls. The enforcer is not
        // a pure function; treating it as one made its side effects multiply with the node count.
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var counting = new CountingEnforcer(calls);
        var iterator = new A2aGuardedSseIterator(
                List.of(event("mail alice@example.com"), event("and bob@example.com")).iterator(),
                counting, "t1", 256, 64, o -> { });
        while (iterator.hasNext()) {
            iterator.next();
        }

        assertThat(calls.get()).isEqualTo(1);
    }

    private record CountingEnforcer(java.util.concurrent.atomic.AtomicInteger calls) implements PiiEnforcer {
        @Override public ChatRequest enforceRequest(ChatRequest r, String t) { return r; }
        @Override public ChatResponse enforceResponse(ChatResponse r, String t) { return r; }
        @Override public ChatRequest stripForCache(ChatRequest r, String t) { return r; }
        @Override public PiiAction resolvedAction(String workspaceId) { return PiiAction.REDACT; }
        @Override public String enforceResponseBlob(String content, String workspaceId) {
            calls.incrementAndGet();
            return content;
        }
        @Override public java.util.List<com.dvarahq.core.pii.PiiEdit> enforceResponseEdits(
                String content, String workspaceId) {
            calls.incrementAndGet();
            return java.util.List.of();
        }
    }

    // ------------------------------------------------------------------- helpers

    private List<A2aStreamEvent> drain(A2aStreamEvent... raw) {
        var iterator = new A2aGuardedSseIterator(
                List.of(raw).iterator(), new EmailEnforcer(), "t1", 256, 64, o -> { });
        List<A2aStreamEvent> emitted = new ArrayList<>();
        while (iterator.hasNext()) {
            emitted.add(iterator.next());
        }
        return emitted;
    }

    private static A2aStreamEvent event(String text) {
        return A2aStreamEvent.of(
                "{\"result\":{\"message\":{\"parts\":[{\"kind\":\"text\",\"text\":\"" + text + "\"}]}}}");
    }

    private static A2aStreamEvent twoParts(String a, String b) {
        return A2aStreamEvent.of("{\"result\":{\"message\":{\"parts\":["
                + "{\"kind\":\"text\",\"text\":\"" + a + "\"},"
                + "{\"kind\":\"text\",\"text\":\"" + b + "\"}]}}}");
    }

    private static A2aStreamEvent artifact(String text) {
        return A2aStreamEvent.of("{\"result\":{\"artifact\":{\"name\":\"report\",\"parts\":["
                + "{\"kind\":\"text\",\"text\":\"" + text + "\"}]}}}");
    }

    private record EmailEnforcer() implements PiiEnforcer {
        private static final java.util.regex.Pattern EMAIL = java.util.regex.Pattern.compile(
                "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");

        @Override public ChatRequest enforceRequest(ChatRequest r, String t) { return r; }
        @Override public ChatResponse enforceResponse(ChatResponse r, String t) { return r; }
        @Override public ChatRequest stripForCache(ChatRequest r, String t) { return r; }
        @Override public PiiAction resolvedAction(String workspaceId) { return PiiAction.REDACT; }
        @Override
        public java.util.List<com.dvarahq.core.pii.PiiEdit> enforceResponseEdits(
                String content, String workspaceId) {
            if (content == null || content.isEmpty()) {
                return java.util.List.of();
            }
            var m = EMAIL.matcher(content);
            var edits = new java.util.ArrayList<com.dvarahq.core.pii.PiiEdit>();
            while (m.find()) {
                edits.add(new com.dvarahq.core.pii.PiiEdit(m.start(), m.end(), "[REDACTED]"));
            }
            return edits;
        }


        @Override
        public String enforceResponseBlob(String content, String workspaceId) {
            if (content == null || content.isEmpty()) {
                return content;
            }
            return EMAIL.matcher(content).replaceAll("[REDACTED]");
        }
    }
}

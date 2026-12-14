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
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A value that CONTAINS whitespace must not be released around the whitespace inside it.
 *
 * <p>The first rolling buffer released at any event boundary with whitespace on one side, on the
 * reasoning that no single token can straddle a space. That is true of tokens and false of PII.
 * DVARA's own built-in patterns match across whitespace — {@code credit_card} is
 * {@code (?:4\d{3}|…)[\s-]?\d{4}[\s-]?\d{4}[\s-]?\d{1,4}}, and {@code phone_us} and {@code iban} are
 * the same shape — so a card sent as {@code 4111 1111 1111 1111} across four events was released a
 * group at a time, each group matching nothing, and arrived whole and unredacted.</p>
 *
 * <p>Custom workspace patterns, Presidio and Phileas make this worse rather than better: none of them
 * publishes a maximum match span, so there is no delimiter the guard can prove is safe.</p>
 */
class A2aSpacedPiiAcrossEventsTest {

    private static final String CARD = "4111 1111 1111 1111";

    @Test
    @DisplayName("a spaced credit card split at every space is still removed")
    void spacedCreditCardSplitAtEverySpace() {
        for (PiiAction action : List.of(PiiAction.REDACT, PiiAction.TOKENIZE)) {
            String out = drain(action, "card 4111", " 1111", " 1111", " 1111");

            assertThat(out).as("%s", action)
                    .doesNotContain(CARD)
                    .doesNotContain("4111 1111");
            assertThat(out).contains("[REDACTED_CARD]");
        }
    }

    @Test
    @DisplayName("BLOCK refuses a spaced card rather than emitting its leading digits")
    void spacedCreditCardUnderBlock() {
        String out = drain(PiiAction.BLOCK, "card 4111", " 1111", " 1111", " 1111");

        assertThat(out).doesNotContain("4111").contains("a2a_pii_detected");
    }

    @Test
    @DisplayName("a spaced value split mid-group, not on the spaces, is also removed")
    void spacedCreditCardSplitMidGroup() {
        String out = drain(PiiAction.REDACT, "card 41", "11 111", "1 1111 11", "11 done");

        assertThat(out).doesNotContain(CARD).contains("[REDACTED_CARD]");
        assertThat(out).as("text outside the value survives").contains("done");
    }

    @Test
    @DisplayName("LOG streams without withholding — there is nothing to protect")
    void logDoesNotWithhold() {
        String out = drain(PiiAction.LOG, "card 4111", " 1111", " 1111", " 1111");

        assertThat(out).contains("4111");
    }

    @Test
    @DisplayName("LOG still DETECTS a value split across events, having delivered it")
    void logDetectsWhatItDelivered() {
        // The previous LOG test asserted only that the text came back, which it does under
        // any implementation. Each event was scanned alone, so a split card matched nothing and no
        // detection was ever recorded. LOG does not mean "do not look": it means look, record, and
        // deliver anyway, and the record was the half that was missing.
        var seen = new java.util.ArrayList<String>();
        var enforcer = new RecordingCardEnforcer(seen);
        var iterator = new A2aGuardedSseIterator(
                List.of(event("card 4111"), event(" 1111"), event(" 1111"), event(" 1111")).iterator(),
                enforcer, "t1", 256, 64, o -> { });
        while (iterator.hasNext()) {
            iterator.next();
        }

        assertThat(seen)
                .as("some scan must have seen the whole card, or nothing was detected at all")
                .anySatisfy(text -> assertThat(text).contains(CARD));
    }

    private static A2aStreamEvent event(String text) {
        return A2aStreamEvent.of(
                "{\"result\":{\"message\":{\"parts\":[{\"kind\":\"text\",\"text\":\"" + text + "\"}]}}}");
    }

    /** Records every text it is asked to scan, and passes everything through as LOG does. */
    private record RecordingCardEnforcer(List<String> seen) implements PiiEnforcer {
        @Override public ChatRequest enforceRequest(ChatRequest r, String t) { return r; }
        @Override public ChatResponse enforceResponse(ChatResponse r, String t) { return r; }
        @Override public ChatRequest stripForCache(ChatRequest r, String t) { return r; }
        @Override public PiiAction resolvedAction(String workspaceId) { return PiiAction.LOG; }
        @Override public String enforceResponseBlob(String content, String workspaceId) {
            seen.add(content);
            return content;
        }
        @Override
        public java.util.List<com.dvarahq.core.pii.PiiEdit> enforceResponseEdits(
                String content, String workspaceId) {
            seen.add(content);
            return java.util.List.of();
        }
    }

    private String drain(PiiAction action, String... texts) {
        List<A2aStreamEvent> events = new ArrayList<>();
        for (String t : texts) {
            events.add(A2aStreamEvent.of(
                    "{\"result\":{\"message\":{\"parts\":[{\"kind\":\"text\",\"text\":\"" + t + "\"}]}}}"));
        }
        var iterator = new A2aGuardedSseIterator(
                events.iterator(), new CardEnforcer(action), "t1", 256, 64, o -> { });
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

    /** The real built-in credit-card shape, whitespace separators and all. */
    private record CardEnforcer(PiiAction action) implements PiiEnforcer {

        private static final Pattern CARD_PATTERN = Pattern.compile(
                "(?:4\\d{3}|5[1-5]\\d{2}|3[47]\\d{2}|6(?:011|5\\d{2}))[\\s-]?\\d{4}[\\s-]?\\d{4}[\\s-]?\\d{1,4}");

        @Override public ChatRequest enforceRequest(ChatRequest r, String t) { return r; }
        @Override public ChatResponse enforceResponse(ChatResponse r, String t) { return r; }
        @Override public ChatRequest stripForCache(ChatRequest r, String t) { return r; }
        @Override public PiiAction resolvedAction(String workspaceId) { return action; }
        @Override
        public java.util.List<com.dvarahq.core.pii.PiiEdit> enforceResponseEdits(
                String content, String workspaceId) {
            // Real spans, so the guard can place each replacement in the node it came from without
            // diffing two whole strings.
            if (content == null || content.isEmpty()) {
                return java.util.List.of();
            }
            var m = CARD_PATTERN.matcher(content);
            var edits = new java.util.ArrayList<com.dvarahq.core.pii.PiiEdit>();
            while (m.find()) {
                if (action == PiiAction.BLOCK) {
                    throw new GatewayException("PII_DETECTED", "Response blocked: PII detected");
                }
                if (action != PiiAction.LOG) {
                    edits.add(new com.dvarahq.core.pii.PiiEdit(m.start(), m.end(), "[REDACTED_CARD]"));
                }
            }
            return edits;
        }


        @Override
        public String enforceResponseBlob(String content, String workspaceId) {
            if (content == null || content.isEmpty()) {
                return content;
            }
            var m = CARD_PATTERN.matcher(content);
            if (!m.find()) {
                return content;
            }
            if (action == PiiAction.BLOCK) {
                throw new GatewayException("PII_DETECTED", "Response blocked: PII detected");
            }
            if (action == PiiAction.LOG) {
                return content;
            }
            return m.reset().replaceAll("[REDACTED_CARD]");
        }
    }
}

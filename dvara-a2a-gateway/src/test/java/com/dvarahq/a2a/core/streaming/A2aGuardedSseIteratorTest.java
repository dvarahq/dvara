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
import com.dvarahq.core.pii.PiiEnforcer;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit test for the A2A streaming guard. A fake {@link PiiEnforcer} redacts "SECRET" and
 * BLOCKs on "BLOCKME"; the iterator must redact in-flight, terminate on block, and tally the outcome.
 */
class A2aGuardedSseIteratorTest {

    private static final PiiEnforcer FAKE = new PiiEnforcer() {
        @Override public ChatRequest enforceRequest(ChatRequest r, String t) { return r; }
        @Override public ChatResponse enforceResponse(ChatResponse r, String t) { return r; }
        @Override public ChatRequest stripForCache(ChatRequest r, String t) { return r; }
        // This fake rewrites text, so it withholds — and it has to say so. The guard asks
        // resolvedAction to decide whether it may release events as they arrive, and the interface
        // default of LOG used to mean "release everything", which is a fake describing an enforcer
        // that cannot exist: one that redacts while claiming to pass everything through.
        @Override public com.dvarahq.core.pii.PiiAction resolvedAction(String workspaceId) {
            return com.dvarahq.core.pii.PiiAction.REDACT;
        }
        @Override public String enforceResponseBlob(String content, String workspaceId) {
            return enforceBlob(content, workspaceId);
        }
        @Override public java.util.List<com.dvarahq.core.pii.PiiEdit> enforceResponseEdits(
                String content, String workspaceId) {
            if (content.contains("BLOCKME")) {
                throw new GatewayException("PII_DETECTED", "blocked");
            }
            var edits = new java.util.ArrayList<com.dvarahq.core.pii.PiiEdit>();
            int at = content.indexOf("SECRET");
            while (at >= 0) {
                edits.add(new com.dvarahq.core.pii.PiiEdit(at, at + 6, "[REDACTED]"));
                at = content.indexOf("SECRET", at + 6);
            }
            return edits;
        }
        @Override public String enforceBlob(String content, String workspaceId) {
            if (content.contains("BLOCKME")) {
                throw new GatewayException("PII_DETECTED", "blocked");
            }
            return content.replace("SECRET", "[REDACTED]");
        }
    };

    private static A2aStreamEvent event(String text) {
        return A2aStreamEvent.of("{\"result\":{\"message\":{\"parts\":[{\"kind\":\"text\",\"text\":\"" + text + "\"}]}}}");
    }

    private A2aGuardedSseIterator guard(List<A2aStreamEvent> events, AtomicReference<A2aGuardedSseIterator.Outcome> out) {
        return new A2aGuardedSseIterator(events.iterator(), FAKE, "t1", 256, 64, out::set);
    }

    private List<A2aStreamEvent> drain(A2aGuardedSseIterator it) {
        List<A2aStreamEvent> emitted = new ArrayList<>();
        while (it.hasNext()) {
            emitted.add(it.next());
        }
        return emitted;
    }

    @Test
    void cleanEvents_passThroughUnchanged() {
        var out = new AtomicReference<A2aGuardedSseIterator.Outcome>();
        List<A2aStreamEvent> emitted = drain(guard(List.of(event("hello there"), event("world")), out));
        assertThat(emitted).hasSize(2);
        assertThat(emitted.get(0).data()).contains("hello there");
        assertThat(out.get().enforcedGroupCount()).isZero();
        assertThat(out.get().eventCount()).isEqualTo(2);
        assertThat(out.get().blocked()).isFalse();
    }

    @Test
    void pii_isRedactedInFlight_andCounted() {
        var out = new AtomicReference<A2aGuardedSseIterator.Outcome>();
        List<A2aStreamEvent> emitted = drain(guard(List.of(event("my SECRET token")), out));
        assertThat(emitted).hasSize(1);
        assertThat(emitted.get(0).data()).contains("[REDACTED]").doesNotContain("SECRET");
        assertThat(out.get().enforcedGroupCount()).isEqualTo(1);
    }

    @Test
    void blockedPii_terminatesStream_withContentFilter() {
        var out = new AtomicReference<A2aGuardedSseIterator.Outcome>();
        A2aGuardedSseIterator it = guard(List.of(event("please BLOCKME now"), event("never reached")), out);
        List<A2aStreamEvent> emitted = drain(it);

        assertThat(emitted).hasSize(1);
        assertThat(emitted.get(0).finishReason()).isEqualTo("content_filter");
        assertThat(emitted.get(0).done()).isTrue();
        assertThat(emitted.get(0).data()).contains("a2a_pii_detected");
        assertThat(out.get().blocked()).isTrue();
        assertThat(out.get().errorCode()).isEqualTo("A2A_PII_DETECTED");
        // second event never consumed
        assertThat(it.hasNext()).isFalse();
    }

    @Test
    void metadataOnlyEvent_forwardedUntouched() {
        var out = new AtomicReference<A2aGuardedSseIterator.Outcome>();
        A2aStreamEvent meta = A2aStreamEvent.of("{\"result\":{\"status\":\"working\"}}");
        List<A2aStreamEvent> emitted = drain(guard(List.of(meta), out));
        assertThat(emitted).hasSize(1);
        assertThat(out.get().enforcedGroupCount()).isZero();
    }

    @Test
    void unparseableEvent_isRefusedRatherThanForwardedUnchecked() {
        // This asserted the opposite until a payload the guard could not read was forwarded
        // on the reasoning that it carried no text worth scanning. That is an assumption about
        // content nobody parsed, and a malformed event carrying an email was reproduced reaching the
        // client. A parse failure says only that we do not know what is in it.
        var out = new AtomicReference<A2aGuardedSseIterator.Outcome>();
        List<A2aStreamEvent> emitted = drain(guard(List.of(A2aStreamEvent.of("not json")), out));
        assertThat(emitted).hasSize(1);
        assertThat(emitted.get(0).data())
                .doesNotContain("not json")
                .contains("a2a_pii_enforcement_failed");
    }

    /**
     * Every string in a data part is scanned in a stream as in a single answer: redacted where it is, at any
     * depth, with numbers and the text part left as they were.
     */
    @Test
    void piiInADataPart_isRedactedInFlight_andCounted() {
        var out = new AtomicReference<A2aGuardedSseIterator.Outcome>();
        A2aStreamEvent ev = A2aStreamEvent.of("""
                {"result":{"kind":"artifact-update","taskId":"t","contextId":"c","artifact":{"artifactId":"a",
                 "parts":[{"kind":"text","text":"fine"},
                  {"kind":"data","data":{"card":"my SECRET","list":[{"x":"SECRET"}],"days":3}}]}}}""");
        List<A2aStreamEvent> emitted = drain(guard(List.of(ev), out));

        assertThat(emitted).hasSize(1);
        assertThat(emitted.get(0).data()).doesNotContain("SECRET")
                .contains("\"card\":\"my [REDACTED]\"").contains("\"x\":\"[REDACTED]\"")
                .contains("\"days\":3").contains("\"text\":\"fine\"");
        assertThat(out.get().piiEntityCount()).isEqualTo(2);
        assertThat(out.get().enforcedGroupCount()).isEqualTo(2);
    }

    /** At 1.0 a data part may be a bare string; it is scanned too. */
    @Test
    void piiInABareStringDataPart_isRedacted() {
        var out = new AtomicReference<A2aGuardedSseIterator.Outcome>();
        List<A2aStreamEvent> emitted = drain(guard(List.of(A2aStreamEvent.of("""
                {"result":{"kind":"message","messageId":"m","parts":[{"kind":"data","data":"SECRET here"}]}}""")),
                out));

        assertThat(emitted.get(0).data()).contains("\"data\":\"[REDACTED] here\"").doesNotContain("SECRET");
    }

    /** BLOCK on a data part ends the stream with the refusal; nothing after it is relayed. */
    @Test
    void blockedPiiInADataPart_terminatesTheStream() {
        var out = new AtomicReference<A2aGuardedSseIterator.Outcome>();
        A2aGuardedSseIterator it = guard(List.of(A2aStreamEvent.of("""
                {"result":{"artifact":{"artifactId":"a","parts":[{"kind":"data","data":{"note":"BLOCKME"}}]}}}"""),
                event("never reached")), out);
        List<A2aStreamEvent> emitted = drain(it);

        assertThat(emitted).hasSize(1);
        assertThat(emitted.get(0).data()).contains("a2a_pii_detected").doesNotContain("BLOCKME");
        assertThat(out.get().blocked()).isTrue();
        assertThat(out.get().errorCode()).isEqualTo("A2A_PII_DETECTED");
    }

    /**
     * Alternative flow: an event whose data part cannot be read ends the stream with an error, and nothing
     * more is relayed — not the event, and not what follows it. The outcome carries the code the stream summary
     * audits.
     */
    @Test
    void anUnreadableDataPart_endsTheStreamAndNothingMoreIsRelayed() {
        var out = new AtomicReference<A2aGuardedSseIterator.Outcome>();
        A2aGuardedSseIterator it = guard(List.of(event("first"),
                A2aStreamEvent.of("{\"result\":{\"artifact\":{\"parts\":[{\"kind\":\"data\",\"data\":{\"card\":"),
                event("after")), out);
        List<A2aStreamEvent> emitted = drain(it);

        assertThat(emitted).hasSize(1);
        assertThat(emitted.get(0).data()).contains("a2a_pii_enforcement_failed")
                .doesNotContain("first").doesNotContain("after");
        assertThat(out.get().errorCode()).isEqualTo("A2A_PII_ENFORCEMENT_FAILED");
    }

    /**
     * A data string is a value of its own. It is not joined with the text before it, so "SEC" at the end of
     * a message and "RET" in a data part are not one value, and neither is changed.
     */
    @Test
    void aDataStringIsNotJoinedWithText() {
        var out = new AtomicReference<A2aGuardedSseIterator.Outcome>();
        List<A2aStreamEvent> emitted = drain(guard(List.of(A2aStreamEvent.of("""
                {"result":{"kind":"message","parts":[{"kind":"text","text":"SEC"},{"kind":"data","data":"RET"}]}}""")),
                out));

        assertThat(emitted.get(0).data()).contains("\"text\":\"SEC\"").contains("\"data\":\"RET\"");
        assertThat(out.get().piiEntityCount()).isZero();
    }

    /** A closeable upstream that records close() — proves the guard releases the peer connection. */
    private static final class ClosableEvents implements java.util.Iterator<A2aStreamEvent>, AutoCloseable {
        private final java.util.Iterator<A2aStreamEvent> delegate;
        boolean closed;
        ClosableEvents(List<A2aStreamEvent> events) { this.delegate = events.iterator(); }
        @Override public boolean hasNext() { return delegate.hasNext(); }
        @Override public A2aStreamEvent next() { return delegate.next(); }
        @Override public void close() { closed = true; }
    }

    @Test
    void closeBeforeDrain_finalizesAsInterrupted_andClosesUpstream() {
        var out = new AtomicReference<A2aGuardedSseIterator.Outcome>();
        var upstream = new ClosableEvents(List.of(event("one"), event("two"), event("three")));
        A2aGuardedSseIterator it = new A2aGuardedSseIterator(upstream, FAKE, "t1", 256, 64, out::set);

        it.next();      // consume one event, then abandon (client disconnect / timeout)
        it.close();

        assertThat(out.get()).isNotNull();
        assertThat(out.get().errorCode()).isEqualTo("A2A_STREAM_INTERRUPTED");
        // THREE, not one. Nothing is emitted until the text around it has been scanned
        // whole, and these three events carry "one" "two" "three" with no whitespace at either
        // boundary — from the guard's side that is indistinguishable from one value split three
        // ways, so all of it is held until the stream ends. eventCount counts what was READ FROM THE
        // PEER, which is the right number for hop metering and is genuinely three here.
        assertThat(out.get().eventCount()).isEqualTo(3);
        assertThat(upstream.closed).isTrue();     // peer connection released
    }

    @Test
    void close_afterNaturalDrain_isIdempotent_noDoubleFinalize() {
        var count = new java.util.concurrent.atomic.AtomicInteger();
        var upstream = new ClosableEvents(List.of(event("hello")));
        A2aGuardedSseIterator it = new A2aGuardedSseIterator(upstream, FAKE, "t1", 256, 64, o -> count.incrementAndGet());
        drain(it);           // natural EOF fires finalize once
        it.close();          // must NOT finalize again
        assertThat(count.get()).isEqualTo(1);
        assertThat(upstream.closed).isTrue();
    }

    @Test
    void aFailedUpstreamFinalizesWithItsErrorCode() {
        // A peer answering 500 was recorded as a clean hop with no error code.
        var out = new AtomicReference<A2aGuardedSseIterator.Outcome>();
        var failure = new A2aStreamingConnector.UpstreamFailure(List.of(A2aStreamEvent.of(
                "{\"error\":{\"code\":\"a2a_upstream_error\",\"message\":\"Upstream agent returned 500\",\"type\":\"a2a_error\"}}"))
                .iterator(), "A2A_UPSTREAM_ERROR");

        drain(new A2aGuardedSseIterator(failure, FAKE, "t1", 256, 64, out::set));

        assertThat(out.get()).isNotNull();
        assertThat(out.get().errorCode()).isEqualTo("A2A_UPSTREAM_ERROR");
    }

    @Test
    void truncatedUpstream_finalizesWithTruncatedError() throws Exception {
        var out = new AtomicReference<A2aGuardedSseIterator.Outcome>();
        // A2aSseEventReader over a reader that throws after one event → hadReadError().
        java.io.Reader failing = new java.io.Reader() {
            private final String content = "data: {\"result\":{\"message\":{\"parts\":[{\"text\":\"hi\"}]}}}\n\n";
            private int pos;
            @Override public int read(char[] cbuf, int off, int len) throws java.io.IOException {
                if (pos < content.length()) {
                    int n = Math.min(len, content.length() - pos);
                    content.getChars(pos, pos + n, cbuf, off);
                    pos += n;
                    return n;
                }
                throw new java.io.IOException("reset");
            }
            @Override public void close() { }
        };
        var reader = new A2aSseEventReader(new java.io.BufferedReader(failing));
        A2aGuardedSseIterator it = new A2aGuardedSseIterator(reader, FAKE, "t1", 256, 64, out::set);
        while (it.hasNext()) {
            it.next();
        }
        assertThat(out.get().errorCode()).isEqualTo("A2A_UPSTREAM_TRUNCATED");
    }

    /** A peer that sends an error event mid-stream ended the stream as a complete, good hop. */
    @Test
    void aPeerErrorMidStreamEndsTheStreamAsFailed() {
        var out = new AtomicReference<A2aGuardedSseIterator.Outcome>();
        A2aGuardedSseIterator it = guard(List.of(event("partial answer"),
                A2aStreamEvent.of("{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32000,\"message\":\"backend down\"}}")),
                out);

        drain(it);

        assertThat(out.get().errorCode()).isEqualTo("A2A_UPSTREAM_ERROR");
        assertThat(it.upstreamFailure()).isEqualTo("A2A_UPSTREAM_ERROR");
    }

    @Test
    void aCleanStreamReportsNoUpstreamFailure() {
        var out = new AtomicReference<A2aGuardedSseIterator.Outcome>();
        A2aGuardedSseIterator it = guard(List.of(event("one"), event("two")), out);

        drain(it);

        assertThat(out.get().errorCode()).isNull();
        assertThat(it.upstreamFailure()).isNull();
    }
}

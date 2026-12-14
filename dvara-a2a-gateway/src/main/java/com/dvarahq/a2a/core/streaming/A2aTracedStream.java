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

import com.dvarahq.a2a.core.A2aHopTracing;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;

import java.io.Closeable;
import java.util.Iterator;

/**
 * A peer's stream that ends its hop's span when the stream ends: when it has no more events, or when it is
 * closed. The span's outcome is the stream's failure code, if it has one. Everything else is the stream's own.
 */
final class A2aTracedStream implements Iterator<A2aStreamEvent>, Closeable, A2aUpstreamOutcome {

    private final Iterator<A2aStreamEvent> upstream;
    private final A2aHopTracing.Hop hop;

    A2aTracedStream(Iterator<A2aStreamEvent> upstream, A2aHopTracing.Hop hop) {
        this.upstream = upstream;
        this.hop = hop;
    }

    @Override
    public boolean hasNext() {
        boolean more = upstream.hasNext();
        if (!more) {
            end();
        }
        return more;
    }

    @Override
    public A2aStreamEvent next() {
        return upstream.next();
    }

    @Override
    public String failureCode() {
        return A2aUpstreamOutcome.of(upstream);
    }

    @Override
    public void close() {
        try {
            if (upstream instanceof AutoCloseable c) {
                c.close();
            }
        } catch (Exception ignored) {
            // best-effort: the reader releases the peer connection
        } finally {
            end();
        }
    }

    private void end() {
        String failure = failureCode();
        hop.end(failure == null ? 200 : 0, failure);
    }
}

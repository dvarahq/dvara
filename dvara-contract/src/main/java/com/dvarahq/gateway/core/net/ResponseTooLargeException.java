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
package com.dvarahq.gateway.core.net;

/**
 * An upstream answered with more bytes than a {@link ResponseLimits} limit allows. The read was stopped at
 * the limit, so nothing past it was held or parsed.
 *
 * <p>Unchecked on purpose. An {@link java.io.IOException} is read by the HTTP clients as a transport failure, which
 * is wrapped and reported as an unreachable upstream; an answer that is too large is neither.</p>
 */
public class ResponseTooLargeException extends RuntimeException {

    private final long limitBytes;
    private final boolean streamed;

    public ResponseTooLargeException(long limitBytes, boolean streamed) {
        super((streamed ? "The streamed answer" : "The answer") + " was larger than the limit of "
                + limitBytes + " bytes");
        this.limitBytes = limitBytes;
        this.streamed = streamed;
    }

    public long limitBytes() {
        return limitBytes;
    }

    public boolean streamed() {
        return streamed;
    }

    /** The first {@code ResponseTooLargeException} in a cause chain, or null. */
    public static ResponseTooLargeException find(Throwable failure) {
        java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        int depth = 0;
        for (Throwable t = failure; t != null && depth < 16 && seen.add(t); t = t.getCause(), depth++) {
            if (t instanceof ResponseTooLargeException tooLarge) {
                return tooLarge;
            }
            for (Throwable suppressed : t.getSuppressed()) {
                if (suppressed instanceof ResponseTooLargeException tooLarge) {
                    return tooLarge;
                }
            }
        }
        return null;
    }
}

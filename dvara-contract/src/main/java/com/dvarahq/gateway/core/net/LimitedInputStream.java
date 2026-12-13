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

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Counts the bytes read from an upstream's answer and refuses the first read past a limit.
 *
 * <p>The check is on each read, so a stream is refused when it crosses the limit, not after it has been held. On the
 * refusal the stream underneath is closed first, which releases the connection without reading the rest: a caller
 * that then closes the response would otherwise drain the remainder, which is the read being refused.</p>
 */
public final class LimitedInputStream extends FilterInputStream {

    private final long limit;
    private final boolean streamed;
    private long count;
    private boolean refused;

    /**
     * @param limit    the most bytes that may be read; zero or less reads without a limit
     * @param streamed whether the answer is a stream, for the refusal's wording
     */
    public LimitedInputStream(InputStream in, long limit, boolean streamed) {
        super(in);
        this.limit = limit;
        this.streamed = streamed;
    }

    /** How many bytes have been read. */
    public long count() {
        return count;
    }

    @Override
    public int read() throws IOException {
        refuseIfRefused();
        int b = super.read();
        if (b >= 0) {
            counted(1);
        }
        return b;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        refuseIfRefused();
        int n = super.read(buffer, offset, length);
        if (n > 0) {
            counted(n);
        }
        return n;
    }

    @Override
    public long skip(long n) throws IOException {
        refuseIfRefused();
        long skipped = super.skip(n);
        if (skipped > 0) {
            counted(skipped);
        }
        return skipped;
    }

    private void counted(long n) {
        count += n;
        if (limit > 0 && count > limit) {
            refused = true;
            try {
                in.close();
            } catch (IOException | RuntimeException ignored) {
                // best effort: the refusal stands whether or not the connection closes cleanly
            }
            throw new ResponseTooLargeException(limit, streamed);
        }
    }

    private void refuseIfRefused() {
        if (refused) {
            throw new ResponseTooLargeException(limit, streamed);
        }
    }

    @Override
    public void close() throws IOException {
        if (!refused) {
            super.close();
        }
    }
}

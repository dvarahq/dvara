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
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit test for the extracted SSE parser — previously untested inline logic. */
class A2aSseEventReaderTest {

    private static List<String> parse(String sse) {
        List<String> out = new ArrayList<>();
        A2aSseEventReader r = new A2aSseEventReader(new BufferedReader(new StringReader(sse)));
        while (r.hasNext()) {
            out.add(r.next().data());
        }
        return out;
    }

    @Test
    void parsesSingleAndMultipleEvents_blankLineDelimited() {
        assertThat(parse("data: {\"a\":1}\n\ndata: {\"b\":2}\n\n"))
                .containsExactly("{\"a\":1}", "{\"b\":2}");
    }

    @Test
    void joinsMultiLineDataWithNewline() {
        assertThat(parse("data: line1\ndata: line2\n\n")).containsExactly("line1\nline2");
    }

    @Test
    void handlesDataWithNoLeadingSpace() {
        assertThat(parse("data:{\"x\":1}\n\n")).containsExactly("{\"x\":1}");
    }

    @Test
    void flushesTrailingDataWithoutBlankLine() {
        assertThat(parse("data: {\"only\":true}")).containsExactly("{\"only\":true}");
    }

    @Test
    void ignoresCommentEventIdLines_andStrayBlanks() {
        assertThat(parse(": keep-alive\nevent: message\nid: 7\ndata: {\"v\":1}\n\n\n\ndata: {\"v\":2}\n\n"))
                .containsExactly("{\"v\":1}", "{\"v\":2}");
    }

    @Test
    void emptyStream_yieldsNothing() {
        assertThat(parse("")).isEmpty();
        assertThat(parse("\n\n")).isEmpty();
    }

    @Test
    void closeIsIdempotent_andMarksNoReadErrorOnCleanEof() {
        A2aSseEventReader r = new A2aSseEventReader(new BufferedReader(new StringReader("data: x\n\n")));
        while (r.hasNext()) {
            r.next();
        }
        assertThat(r.hadReadError()).isFalse();
        r.close();
        r.close(); // idempotent, no throw
    }

    @Test
    void readError_isFlaggedAsTruncated_andFlushesBufferedData() {
        // A reader that yields one data line then throws — simulates a truncated peer stream.
        Reader failing = new Reader() {
            private final String content = "data: partial\n";
            private int pos;

            @Override
            public int read(char[] cbuf, int off, int len) throws IOException {
                if (pos < content.length()) {
                    int n = Math.min(len, content.length() - pos);
                    content.getChars(pos, pos + n, cbuf, off);
                    pos += n;
                    return n;
                }
                throw new IOException("connection reset");
            }

            @Override
            public void close() {
            }
        };
        A2aSseEventReader r = new A2aSseEventReader(new BufferedReader(failing));
        List<A2aStreamEvent> events = new ArrayList<>();
        while (r.hasNext()) {
            events.add(r.next());
        }
        assertThat(events).extracting(A2aStreamEvent::data).containsExactly("partial");
        assertThat(r.hadReadError()).isTrue();
    }

    @Test
    void aLineThatNeverEndsIsCutWhileItIsBeingRead() {
        // The cap was applied to readLine()'s RESULT, so a peer that never sends a newline
        // had already forced the whole stream into one String before any limit ran. The limit
        // bounded what was kept, not what was read.
        String endless = "data: " + "x".repeat(2_000_000);

        var reader = new A2aSseEventReader(
                new java.io.BufferedReader(new java.io.StringReader(endless)));
        var seen = new java.util.ArrayList<A2aStreamEvent>();
        while (reader.hasNext()) {
            seen.add(reader.next());
        }

        assertThat(reader.hadReadError())
                .as("the stream is cut, and marked truncated rather than reported as a clean end")
                .isTrue();
        assertThat(seen).isEmpty();
    }
}

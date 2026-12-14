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
package com.dvarahq.providers.sagemaker;

import com.dvarahq.providers.bedrock.BedrockEventStreamDecoder;

import java.io.IOException;
import java.io.InputStream;

/**
 * The bytes a SageMaker response stream carries, out of their Amazon Event Stream frames: each {@code PayloadPart}
 * event's payload, in order, so the container's own stream can be read as if it came straight from the container. A
 * {@code ModelStreamError} or {@code InternalStreamFailure} frame, or an error frame, ends the stream with an
 * {@link IOException} naming it, rather than a stream that looks merely short.
 */
final class EventStreamPayloads extends InputStream {

    private final BedrockEventStreamDecoder frames;
    private byte[] current = new byte[0];
    private int position;
    private boolean ended;

    EventStreamPayloads(InputStream in) {
        this.frames = new BedrockEventStreamDecoder(in);
    }

    @Override
    public int read() throws IOException {
        if (!fill()) {
            return -1;
        }
        return current[position++] & 0xff;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) {
            return 0;
        }
        if (!fill()) {
            return -1;
        }
        int n = Math.min(len, current.length - position);
        System.arraycopy(current, position, b, off, n);
        position += n;
        return n;
    }

    /** Makes bytes available; false at the end of the stream. */
    private boolean fill() throws IOException {
        while (position >= current.length) {
            if (ended) {
                return false;
            }
            BedrockEventStreamDecoder.Frame frame = frames.next();
            if (frame == null) {
                ended = true;
                return false;
            }
            if (frame.isException()) {
                throw new IOException("SageMaker stream failed: " + frame.exceptionType() + " "
                        + new String(frame.payload(), java.nio.charset.StandardCharsets.UTF_8));
            }
            if (frame.isError()) {
                throw new IOException("SageMaker stream failed: " + frame.errorCode() + " " + frame.errorMessage());
            }
            if ("PayloadPart".equals(frame.eventType())) {
                current = frame.payload();
                position = 0;
            }
        }
        return true;
    }
}

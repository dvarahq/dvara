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
package com.dvarahq.core.model;

import java.io.InputStream;

/**
 * The audio a provider returns for a {@link SpeechRequest}, as a stream: it is read as it arrives and passed on to
 * the caller, so the first audio reaches them before the provider has finished. {@link #close()} releases the
 * provider's connection and must be called once the stream has been read or abandoned.
 */
public final class SpeechResponse implements AutoCloseable {

    private final String contentType;
    private final InputStream audio;
    private final Runnable release;

    public SpeechResponse(String contentType, InputStream audio, Runnable release) {
        this.contentType = contentType;
        this.audio = audio;
        this.release = release;
    }

    /** The audio as the provider sent it, read once. */
    public InputStream audio() {
        return audio;
    }

    /** The provider's media type, such as {@code audio/mpeg}; null when it sent none. */
    public String contentType() {
        return contentType;
    }

    @Override
    public void close() {
        if (release != null) {
            release.run();
        }
    }
}

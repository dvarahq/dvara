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

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Config for governed A2A {@code message/stream} (SSE) hops, prefix {@code a2a.streaming}.
 */
@ConfigurationProperties(prefix = "a2a.streaming")
public class A2aStreamingProperties {

    /** The code a streaming doorway refuses with when {@link #isEnabled()} is {@code false}. */
    public static final String DISABLED_CODE = "A2A_STREAMING_DISABLED";

    /**
     * Master switch for A2A streaming: {@code message:stream} and {@code tasks:resubscribe}. When
     * {@code false}, both refuse with {@link #DISABLED_CODE} before authentication and before the peer is
     * called; {@code message:send} and the unary task operations are unaffected. It was read by nothing
     * So {@code false} used to change nothing.
     */
    private boolean enabled = true;

    /**
     * Retained for 1.x configuration compatibility. Whole-response enforcement has no scan window.
     * @deprecated ignored by the native streaming engine
     */
    @Deprecated(forRemoval = false)
    private int scanWindowSize = 256;

    /**
     * Retained for 1.x configuration compatibility. Structured continuation groups need no overlap.
     * @deprecated ignored by the native streaming engine
     */
    @Deprecated(forRemoval = false)
    private int overlapMargin = 64;

    /** Maximum detector-visible characters retained for one response. */
    private int maxHeldCharacters = 1_000_000;

    /** Maximum serialized bytes retained while delivery is Deferred. */
    private long maxHeldBytes = 8_000_000;

    /** Maximum event objects retained while delivery is Deferred. */
    private int maxHeldEvents = 20_000;

    /**
     * Characters of each text body kept from the end of a task's stream, so that a resumed stream
     * ({@code tasks/resubscribe}) is scanned together with them and a value split at the break is caught.
     * {@code 0} keeps nothing.
     */
    private int resumeCarryCharacters = A2aStreamCarry.DEFAULT_CHARACTERS;

    /** Connect timeout (seconds) for the upstream {@code message/stream} POST. */
    private int connectTimeoutSeconds = 10;

    /** Read/idle timeout (seconds) for the upstream SSE stream. */
    private int readTimeoutSeconds = 300;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getScanWindowSize() {
        return scanWindowSize;
    }

    public void setScanWindowSize(int scanWindowSize) {
        this.scanWindowSize = scanWindowSize;
    }

    public int getOverlapMargin() {
        return overlapMargin;
    }

    public void setOverlapMargin(int overlapMargin) {
        this.overlapMargin = overlapMargin;
    }

    public int getMaxHeldCharacters() {
        return maxHeldCharacters;
    }

    public void setMaxHeldCharacters(int maxHeldCharacters) {
        this.maxHeldCharacters = positive(maxHeldCharacters, 1_000_000);
    }

    public long getMaxHeldBytes() {
        return maxHeldBytes;
    }

    public void setMaxHeldBytes(long maxHeldBytes) {
        this.maxHeldBytes = maxHeldBytes > 0 ? maxHeldBytes : 8_000_000;
    }

    public int getMaxHeldEvents() {
        return maxHeldEvents;
    }

    public void setMaxHeldEvents(int maxHeldEvents) {
        this.maxHeldEvents = positive(maxHeldEvents, 20_000);
    }

    public int getResumeCarryCharacters() {
        return resumeCarryCharacters;
    }

    public void setResumeCarryCharacters(int resumeCarryCharacters) {
        this.resumeCarryCharacters = Math.max(resumeCarryCharacters, 0);
    }

    public int getConnectTimeoutSeconds() {
        return connectTimeoutSeconds;
    }

    public void setConnectTimeoutSeconds(int connectTimeoutSeconds) {
        this.connectTimeoutSeconds = connectTimeoutSeconds;
    }

    public int getReadTimeoutSeconds() {
        return readTimeoutSeconds;
    }

    public void setReadTimeoutSeconds(int readTimeoutSeconds) {
        this.readTimeoutSeconds = readTimeoutSeconds;
    }

    private static int positive(int value, int fallback) {
        return value > 0 ? value : fallback;
    }
}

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
package com.dvarahq.a2a.core;

import com.dvarahq.gateway.core.net.ResponseLimits;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * How many bytes of a peer agent's answer the gateway reads before refusing it with {@code A2A_RESPONSE_TOO_LARGE},
 * prefix {@code a2a.response-limits}. A peer's reply is written by an agent the gateway does not control, and
 * the caller's model then reads it. A workspace can set its own with {@code a2a.response-limits.*} in its metadata.
 * Zero or less turns a limit off.
 */
@ConfigurationProperties(prefix = "a2a.response-limits")
public class A2aResponseLimitsProperties {

    /** One whole answer to {@code message:send} or a task call, and a fetched Agent Card. */
    private long maxBodyBytes = ResponseLimits.DEFAULT_MAX_BODY_BYTES;

    /** All the events of one streamed answer ({@code message:stream}, {@code tasks:resubscribe}), as read. */
    private long maxStreamBytes = ResponseLimits.DEFAULT_MAX_STREAM_BYTES;

    public long getMaxBodyBytes() {
        return maxBodyBytes;
    }

    public void setMaxBodyBytes(long maxBodyBytes) {
        this.maxBodyBytes = maxBodyBytes;
    }

    public long getMaxStreamBytes() {
        return maxStreamBytes;
    }

    public void setMaxStreamBytes(long maxStreamBytes) {
        this.maxStreamBytes = maxStreamBytes;
    }

    public ResponseLimits toLimits() {
        return new ResponseLimits(maxBodyBytes, maxStreamBytes);
    }
}

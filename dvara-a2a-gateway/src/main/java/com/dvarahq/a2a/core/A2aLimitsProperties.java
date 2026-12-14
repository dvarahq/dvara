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

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Size limits on an A2A hop, prefix {@code a2a.limits}.
 */
@ConfigurationProperties(prefix = "a2a.limits")
public class A2aLimitsProperties {

    /**
     * The most text, in characters, one outbound A2A message may carry across all its parts. A larger
     * message is refused with {@code 413 A2A_MESSAGE_TOO_LARGE} before it is scanned or forwarded.
     *
     * <p>The same default as the LLM plane's {@code guardrail.max-message-length}. {@code 0} or less turns
     * the limit off. It exists because the plane had none: the PII scan's cost grows faster than the
     * message, so one large message held a gateway thread for minutes with nothing to refuse it.</p>
     */
    private int maxMessageLength = 50_000;

    public int getMaxMessageLength() {
        return maxMessageLength;
    }

    public void setMaxMessageLength(int maxMessageLength) {
        this.maxMessageLength = maxMessageLength;
    }
}

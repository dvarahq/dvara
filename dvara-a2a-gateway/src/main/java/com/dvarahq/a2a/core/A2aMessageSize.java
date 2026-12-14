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

import com.dvarahq.a2a.core.streaming.A2aStreamText;

import java.util.Optional;

/**
 * Measures an outbound A2A message against {@code a2a.limits.max-message-length}.
 *
 * <p>It counts the {@code parts[].text} the PII scan walks, through the same walker, so the limit is on
 * exactly the text a scan would read. Used by the chain's size filter ({@code message:send}) and by the
 * streaming service ({@code message:stream}), before either scans anything.</p>
 */
public final class A2aMessageSize {

    public static final String CODE = "A2A_MESSAGE_TOO_LARGE";

    private A2aMessageSize() {
    }

    /** The characters of text in every {@code parts[].text} under {@code params}. */
    public static long textLength(Object params) {
        long total = 0;
        for (A2aStreamText.TextNode n : A2aStreamText.textNodes(params)) {
            if (n.node().get("text") instanceof String s) {
                total += s.length();
            }
        }
        return total;
    }

    /** The refusal message when {@code params} is over {@code max}, or empty; {@code max <= 0} is no limit. */
    public static Optional<String> refusal(Object params, int max) {
        if (max <= 0) {
            return Optional.empty();
        }
        long length = textLength(params);
        if (length <= max) {
            return Optional.empty();
        }
        return Optional.of("Message exceeds maximum length: " + length + " > " + max);
    }
}

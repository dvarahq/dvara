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
package com.dvarahq.core.enforcement;

import com.dvarahq.core.workspace.settings.SettingsBooleans;
import java.util.Map;

/**
 * Whether a workspace checks replies for long word-for-word copies of the retrieved context in its requests:
 * the text of tool results, which is usually the largest hidden block a request carries.
 *
 * <p>Off unless a workspace turns it on with {@value #ENABLED_KEY}. Retrieved text is often meant to be
 * quoted, so the check flags only a copy of at least {@link #minWords()} words in a row, and an ordinary
 * quotation passes. {@value #MIN_WORDS_KEY} sets that length; below {@value #FLOOR_MIN_WORDS} it is raised to
 * {@value #FLOOR_MIN_WORDS}, so a short quote is never a leak.</p>
 *
 * @param enabled  whether the check runs
 * @param minWords the shortest copy, in words, that counts
 */
public record RetrievedContextCheck(boolean enabled, int minWords) {

    /** The workspace setting that turns the check on. YAML 1.1 booleans, as every workspace switch. */
    public static final String ENABLED_KEY = "guardrail.hidden-context.retrieved";
    /** The workspace setting for the shortest copy, in words, that counts. */
    public static final String MIN_WORDS_KEY = "guardrail.hidden-context.retrieved-min-words";
    /** The shortest copy that counts when the workspace says nothing. */
    public static final int DEFAULT_MIN_WORDS = 50;
    /** No setting goes below this: a sentence quoted from a source is not a leak. */
    public static final int FLOOR_MIN_WORDS = 20;

    /** The check is off. */
    public static final RetrievedContextCheck OFF = new RetrievedContextCheck(false, DEFAULT_MIN_WORDS);

    public RetrievedContextCheck {
        minWords = Math.max(FLOOR_MIN_WORDS, minWords);
    }

    /**
     * Reads a workspace's governance settings. A value that can't be read leaves the check off, or the
     * length at its default, rather than failing the request.
     */
    public static RetrievedContextCheck from(Map<String, Object> governanceSettings) {
        if (governanceSettings == null || governanceSettings.isEmpty()) {
            return OFF;
        }
        boolean enabled = Boolean.TRUE.equals(SettingsBooleans.yaml(governanceSettings.get(ENABLED_KEY)));
        int minWords = DEFAULT_MIN_WORDS;
        Object raw = governanceSettings.get(MIN_WORDS_KEY);
        if (raw != null) {
            try {
                minWords = Integer.parseInt(raw.toString().trim());
            } catch (NumberFormatException ignored) {
                // The default stands. Validation happens where the setting is written.
            }
        }
        return new RetrievedContextCheck(enabled, minWords);
    }
}

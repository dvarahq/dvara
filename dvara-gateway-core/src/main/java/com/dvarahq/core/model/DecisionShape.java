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

/**
 * The two shapes a decision call comes in. Each decision model speaks one of them, and a call in the other shape is
 * refused, never translated.
 *
 * <ul>
 *   <li>{@link #SYSTEM_ONE}: System One's {@code {model, state, questions}}, with {@code questions} an object keyed by
 *       the caller's question ids. TypeSafe, Cloudflare, Perplexity and Ollama speak it.</li>
 *   <li>{@link #OPENAI}: OpenAI's {@code {model, input, instructions, questions}}, with {@code input} text or a list of
 *       messages and parts, and {@code questions} a list of questions that carry their {@code name}.</li>
 * </ul>
 */
public enum DecisionShape {

    SYSTEM_ONE("System One", "system_one"),
    OPENAI("OpenAI", "openai");

    private final String displayName;
    private final String wireName;

    DecisionShape(String displayName, String wireName) {
        this.displayName = displayName;
        this.wireName = wireName;
    }

    /** The shape's name in an error message, such as {@code OpenAI}. */
    public String displayName() {
        return displayName;
    }

    /** The shape's name in a record, such as {@code openai}. */
    public String wireName() {
        return wireName;
    }
}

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

import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.Builder;
import lombok.Data;

import java.util.Map;

/**
 * A call to a decision model: what {@code POST /v1/decisions} sends to a provider.
 *
 * <p>A decision model reads a {@code state} (text, or JSON) and answers each of a set of {@code questions} with a
 * probability instead of writing text: a yes or no ({@code noul}), one of several named options ({@code choice}), a
 * level on a scale ({@code score}), and on some providers a region of an image. The body is carried as the caller sent
 * it, every field but {@code model}, so a field or a question type the gateway does not know reaches the provider
 * unchanged. Only {@code state} may differ: it is what the input checks left of it.
 *
 * <p>In OpenAI's shape ({@link DecisionShape#OPENAI}) the body is {@code input}, {@code instructions} and a list of
 * {@code questions} instead; there the text in {@code input} and {@code instructions} is what the checks left of it.
 */
@Data
@Builder(toBuilder = true)
public class DecisionRequest {

    /** The model the provider is asked for, by its routing name, such as {@code typesafe/jev-latest}. */
    private String model;

    /** The caller's body, every field but {@code model}: {@code state}, {@code questions} and any other. */
    private ObjectNode body;

    /**
     * Request headers the caller sent that this provider reads, passed on as they are, such as TypeSafe's
     * {@code TypeSafe-Danger-Zone-Images}. Empty when there are none.
     */
    @Builder.Default
    private Map<String, String> headers = Map.of();

    /** The shape of {@link #body}: System One's, unless the caller wrote OpenAI's. */
    @Builder.Default
    private DecisionShape shape = DecisionShape.SYSTEM_ONE;
}

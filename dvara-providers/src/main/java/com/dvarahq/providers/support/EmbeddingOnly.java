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
package com.dvarahq.providers.support;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;

import java.util.ArrayList;
import java.util.List;

/**
 * Helpers for an adapter that serves embeddings and nothing else.
 *
 * <p>The OpenAI shape lets {@code input} be one string, a list of strings, or token ids. A host that embeds only text
 * takes the first two; token ids are refused here, with a message that says so, rather than sent on to fail upstream.
 */
public final class EmbeddingOnly {

    private EmbeddingOnly() {
    }

    /**
     * The texts in {@code input}: one string becomes a list of one.
     *
     * @throws GatewayException {@code INVALID_REQUEST} when {@code input} is empty, or holds anything but strings
     */
    public static List<String> texts(Object input, String provider) {
        if (input instanceof String s) {
            return List.of(s);
        }
        if (input instanceof List<?> list && !list.isEmpty()) {
            List<String> texts = new ArrayList<>(list.size());
            for (Object item : list) {
                if (!(item instanceof String s)) {
                    throw new GatewayException("INVALID_REQUEST",
                            provider + " embeds text only: input must be a string or a list of strings, not token ids.");
                }
                texts.add(s);
            }
            return texts;
        }
        throw new GatewayException("INVALID_REQUEST",
                provider + " embeds text only: input must be a string or a non-empty list of strings.");
    }

    /** The model name the host knows: {@code prefix} (such as {@code voyage/}) is removed when present. */
    public static String stripPrefix(String model, String prefix) {
        return model != null && model.startsWith(prefix) ? model.substring(prefix.length()) : model;
    }

    /** The refusal a chat call gets: the host has no chat API. */
    public static GatewayException noChat(String provider, ChatRequest request) {
        return new GatewayException("UNSUPPORTED_CAPABILITY", provider + " serves embeddings only, so it cannot answer "
                + "a chat call for '" + (request == null ? null : request.getModel())
                + "'. Send it to /v1/embeddings, or route chat to another provider.");
    }
}

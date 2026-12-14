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

import lombok.Builder;
import lombok.Data;

import java.util.List;

/**
 * What a provider's image API returned: the images, each as base64 or a URL, and what the call used where the
 * provider reports it.
 */
@Data
@Builder(toBuilder = true)
public class ImageResponse {
    private long created;
    private List<Image> data;
    /** The size, quality, format and background the provider says it used; null where it says nothing. */
    private String size;
    private String quality;
    private String outputFormat;
    private String background;
    /** Token counts, for the models that bill in tokens; null for the ones that bill per image. */
    private Usage usage;

    /** One image: base64 data or a URL, and the prompt the model rewrote it from where it did. */
    public record Image(String b64Json, String url, String revisedPrompt) {
    }

    /** Tokens in and out, and the part of the input tokens that encoded images. */
    public record Usage(int inputTokens, int outputTokens, int totalTokens, int imageInputTokens) {
    }
}

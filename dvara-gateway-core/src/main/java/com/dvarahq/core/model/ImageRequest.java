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
 * A call to a provider's image API: a generation from a prompt, an edit of one or more images (with an optional
 * mask), or variations of one image. The fields a kind of call or a model does not take are null.
 */
@Data
@Builder(toBuilder = true)
public class ImageRequest {
    /** The image model, such as {@code gpt-image-1} or {@code dall-e-3}. */
    private String model;
    /** What to draw or change. Null for variations, which take no prompt. */
    private String prompt;
    /** How many images to return; null leaves it to the provider. */
    private Integer n;
    /** Such as {@code 1024x1024}, or {@code auto}. */
    private String size;
    /** Such as {@code low}, {@code medium}, {@code high}, {@code standard} or {@code hd}. */
    private String quality;
    /** {@code vivid} or {@code natural}, for the models that take it. */
    private String style;
    /** {@code url} or {@code b64_json}, for the models that take it. */
    private String responseFormat;
    /** {@code png}, {@code jpeg} or {@code webp}, for the models that take it. */
    private String outputFormat;
    /** {@code transparent}, {@code opaque} or {@code auto}, for the models that take it. */
    private String background;
    /** The caller's end-user id, relayed. */
    private String user;
    /** The images to edit, or the one image to vary. Null for a generation. */
    private List<ImageFile> images;
    /** Where an edit may change the image; null for none. */
    private ImageFile mask;

    /** An uploaded image: its bytes, the name it was sent with, and its media type. */
    public record ImageFile(byte[] bytes, String filename, String contentType) {
    }
}

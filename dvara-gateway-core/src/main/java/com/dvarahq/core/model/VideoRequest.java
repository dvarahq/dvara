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

/**
 * A request to start a video job on a provider's video model. The job runs on the provider; the gateway keeps
 * only which provider holds it. The fields a model does not take are null.
 */
@Data
@Builder(toBuilder = true)
public class VideoRequest {
    /** The video model, such as {@code sora-2}, with any routing prefix. */
    private String model;
    /** What to film. */
    private String prompt;
    /** The clip length in seconds, as the provider takes it ({@code 4}, {@code 8}, {@code 12}); null for its default. */
    private String seconds;
    /** The resolution, such as {@code 1280x720}; null for the provider's default. */
    private String size;
    /** An optional image the video starts from. */
    private InputReference inputReference;

    /** An image the caller sent to guide the video, with the media type known from its bytes. */
    public record InputReference(byte[] bytes, String filename, String contentType) {
    }
}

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
package com.dvarahq.gateway.core.cost;


import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Pricing configuration for a model/provider combination.
 *
 * <p>The {@code model} field supports glob patterns (e.g. {@code gpt-4o*})
 * for matching multiple model variants with a single pricing entry.</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ModelPricing {

    private String id;
    private String model;
    private String provider;
    private BigDecimal inputPricePerMillion;
    private BigDecimal outputPricePerMillion;
    /**
     * Price per million input tokens read from the provider's prompt cache. Null means no separate
     * rate: those tokens are priced at {@link #inputPricePerMillion}, as they were before this field.
     */
    private BigDecimal cachedInputPricePerMillion;
    /** Price per million input tokens written to the prompt cache. Null: {@link #inputPricePerMillion}. */
    private BigDecimal cacheWritePricePerMillion;
    /** Price per million reasoning tokens. Null: {@link #outputPricePerMillion}, which is how providers bill them. */
    private BigDecimal reasoningPricePerMillion;
    /*
     * Prices of units that are not text tokens. Each is optional: null means the model has no price for that
     * unit, and a call that consumes it is not priced. It is never priced at zero.
     */
    /** Price per million input tokens that encode images. Null: {@link #inputPricePerMillion}, as before. */
    private BigDecimal imageInputPricePerMillion;
    /**
     * Price per generated image, by size and quality. The key is {@code size/quality} (such as
     * {@code 1024x1024/hd}), {@code size} alone, or {@code *} for any image. The most specific key that
     * matches is used. Null or no matching key: images are not priced.
     */
    private java.util.Map<String, BigDecimal> imageOutputPricePerImage;
    /** Price per second of input audio, such as a transcription's. */
    private BigDecimal audioInputPricePerSecond;
    /** Price per character of text turned into speech. */
    private BigDecimal speechPricePerCharacter;
    /** Price per second of speech generated, for an upstream that bills speech by time. */
    private BigDecimal speechPricePerSecond;
    /**
     * Price per second of generated video, by resolution. The key is the resolution (such as {@code 720p}),
     * or {@code *} for any. Null or no matching key: video is not priced.
     */
    private java.util.Map<String, BigDecimal> videoPricePerSecond;
    /** Price per search, such as a rerank query. */
    private BigDecimal searchPrice;
    /** Price per document page read, such as an OCR call's. */
    private BigDecimal pagePrice;
    private Instant effectiveDate;
    private Instant createdAt;
    private Instant updatedAt;

    /**
     * The price of one generated image of this size and quality: the {@code size/quality} key, else the
     * {@code size} key, else {@code *}. Empty when there is no price for it, never zero by default.
     *
     * @param size    the image size, such as {@code 1024x1024}; null when not known
     * @param quality the image quality, such as {@code hd}; null when not known
     */
    public java.util.Optional<BigDecimal> priceOfImage(String size, String quality) {
        if (imageOutputPricePerImage == null || imageOutputPricePerImage.isEmpty()) {
            return java.util.Optional.empty();
        }
        if (size != null && quality != null) {
            BigDecimal exact = imageOutputPricePerImage.get(size + "/" + quality);
            if (exact != null) {
                return java.util.Optional.of(exact);
            }
        }
        if (size != null) {
            BigDecimal bySize = imageOutputPricePerImage.get(size);
            if (bySize != null) {
                return java.util.Optional.of(bySize);
            }
        }
        return java.util.Optional.ofNullable(imageOutputPricePerImage.get("*"));
    }

    /**
     * The price of one second of generated video at this resolution: the resolution's key, else {@code *}.
     * Empty when there is no price for it.
     *
     * @param resolution the video resolution, such as {@code 720p}; null when not known
     */
    public java.util.Optional<BigDecimal> priceOfVideoSecond(String resolution) {
        if (videoPricePerSecond == null || videoPricePerSecond.isEmpty()) {
            return java.util.Optional.empty();
        }
        if (resolution != null) {
            BigDecimal exact = videoPricePerSecond.get(resolution);
            if (exact != null) {
                return java.util.Optional.of(exact);
            }
        }
        return java.util.Optional.ofNullable(videoPricePerSecond.get("*"));
    }
}
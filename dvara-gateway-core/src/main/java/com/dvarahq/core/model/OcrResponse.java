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

/** What a provider's OCR model read: each page as markdown, with the images on it, and the pages it billed. */
@Data
@Builder(toBuilder = true)
public class OcrResponse {

    /**
     * An image found on a page.
     *
     * @param id          the provider's id for it, which the page's markdown names
     * @param topLeftX    its left edge, in pixels
     * @param topLeftY    its top edge, in pixels
     * @param bottomRightX its right edge, in pixels
     * @param bottomRightY its bottom edge, in pixels
     * @param imageBase64 the image, when the caller asked for it; otherwise null
     */
    public record Image(String id, Integer topLeftX, Integer topLeftY, Integer bottomRightX, Integer bottomRightY,
                        String imageBase64) {
    }

    /**
     * A page's size.
     *
     * @param dpi    its resolution
     * @param height its height in pixels
     * @param width  its width in pixels
     */
    public record Dimensions(Integer dpi, Integer height, Integer width) {
    }

    /**
     * One page read.
     *
     * @param index      its zero-based number in the document
     * @param markdown   its text, as markdown
     * @param images     the images on it; empty when none
     * @param dimensions its size; null when the provider gave none
     */
    public record Page(int index, String markdown, List<Image> images, Dimensions dimensions) {

        public Page {
            images = images == null ? List.of() : List.copyOf(images);
        }

        /** The same page with other text. */
        public Page withMarkdown(String text) {
            return new Page(index, text, images, dimensions);
        }
    }

    private String model;
    private List<Page> pages;
    /** The pages the provider says it read and billed; null when it said nothing. */
    private Integer pagesProcessed;
    /** The size of the document in bytes, as the provider reported it; null when it said nothing. */
    private Long docSizeBytes;
}

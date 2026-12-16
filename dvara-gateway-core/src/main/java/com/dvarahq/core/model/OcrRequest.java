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
 * A document or an image to read: what {@code POST /v1/ocr} sends to a provider's OCR model.
 *
 * <p>The document is a URL, a {@code data:} URL holding the bytes, or the id of a file already on the provider.
 */
@Data
@Builder(toBuilder = true)
public class OcrRequest {

    /** How the document is named. */
    public enum DocumentType {
        /** A PDF or another document, at {@link Document#url()}. */
        DOCUMENT_URL("document_url"),
        /** An image, at {@link Document#url()}. */
        IMAGE_URL("image_url"),
        /** A file already uploaded to the provider, by {@link Document#fileId()}. */
        FILE("file");

        private final String wireName;

        DocumentType(String wireName) {
            this.wireName = wireName;
        }

        /** The name the API uses, such as {@code document_url}. */
        public String wireName() {
            return wireName;
        }

        /** The type with this wire name, or null. */
        public static DocumentType of(String wireName) {
            for (DocumentType t : values()) {
                if (t.wireName.equals(wireName)) {
                    return t;
                }
            }
            return null;
        }
    }

    /**
     * The document to read.
     *
     * @param type   how it is named
     * @param url    its URL or {@code data:} URL; null for a file
     * @param fileId the provider's file id; null unless {@code type} is {@link DocumentType#FILE}
     * @param name   the document's name, as the caller gave it; may be null
     */
    public record Document(DocumentType type, String url, String fileId, String name) {
    }

    private String model;
    private Document document;
    /** The zero-based pages to read; null reads them all. */
    private List<Integer> pages;
    /** Whether the provider returns the images it finds, in base64. */
    private Boolean includeImageBase64;
    /** The most images to return; null for the provider's default. */
    private Integer imageLimit;
    /** The smallest image to return, in pixels on a side; null for the provider's default. */
    private Integer imageMinSize;
}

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
package com.dvarahq.core.provider;

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

class ProviderOperationTest {

    /** Serves, for each call, only the model named after that call's constant, so a crossed wire shows. */
    private final LlmProvider oneModelEach = new LlmProvider() {
        @Override public String name() { return "test"; }
        @Override public boolean supports(ChatRequest request) { return false; }
        @Override public ChatResponse chat(ChatRequest request) { return null; }
        @Override public ProviderCapabilities capabilities() { return null; }
        @Override public boolean supportsEmbedding(String model) { return "EMBEDDINGS".equals(model); }
        @Override public boolean supportsModeration(String model) { return "MODERATION".equals(model); }
        @Override public boolean supportsImageGeneration(String model) { return "IMAGE_GENERATION".equals(model); }
        @Override public boolean supportsImageEdit(String model) { return "IMAGE_EDIT".equals(model); }
        @Override public boolean supportsImageVariation(String model) { return "IMAGE_VARIATION".equals(model); }
        @Override public boolean supportsRerank(String model) { return "RERANK".equals(model); }
        @Override public boolean supportsSpeech(String model) { return "SPEECH".equals(model); }
        @Override public boolean supportsTranscription(String model) { return "TRANSCRIPTION".equals(model); }
        @Override public boolean supportsSearch(String model) { return "SEARCH".equals(model); }
        @Override public boolean supportsVideoGeneration(String model) { return "VIDEO_GENERATION".equals(model); }
        @Override public boolean supportsOcr(String model) { return "OCR".equals(model); }
        @Override public boolean supportsDecisions(String model) { return "DECISIONS".equals(model); }
    };

    private final LlmProvider chatOnly = new LlmProvider() {
        @Override public String name() { return "chat-only"; }
        @Override public boolean supports(ChatRequest request) { return true; }
        @Override public ChatResponse chat(ChatRequest request) { return null; }
        @Override public ProviderCapabilities capabilities() { return null; }
    };

    @Test
    void eachCallAsksItsOwnSupportsMethod() {
        for (ProviderOperation asked : ProviderOperation.values()) {
            for (ProviderOperation model : ProviderOperation.values()) {
                assertThat(asked.servedBy(oneModelEach, model.name()))
                        .as("%s for the model of %s", asked, model)
                        .isEqualTo(asked == model);
            }
        }
    }

    @Test
    void aProviderThatDeclaresNothingServesNothingButChat() {
        for (ProviderOperation operation : ProviderOperation.values()) {
            assertThat(operation.servedBy(chatOnly, "gpt-4o")).as(operation.name()).isFalse();
        }
    }

    @Test
    void endpointsAndOperationNamesAreEachUsedOnce() {
        assertThat(Arrays.stream(ProviderOperation.values()).map(ProviderOperation::endpoint))
                .doesNotHaveDuplicates()
                .allMatch(endpoint -> endpoint.startsWith("/v1/"));
        assertThat(Arrays.stream(ProviderOperation.values()).map(ProviderOperation::operationName))
                .doesNotHaveDuplicates();
    }

    @Test
    void theTelemetryNamesStayAsTheyWere() {
        assertThat(ProviderOperation.EMBEDDINGS.operationName()).isEqualTo("embeddings");
        assertThat(ProviderOperation.MODERATION.operationName()).isEqualTo("moderations");
        assertThat(ProviderOperation.IMAGE_GENERATION.operationName()).isEqualTo("image_generation");
        assertThat(ProviderOperation.IMAGE_EDIT.operationName()).isEqualTo("image_edit");
        assertThat(ProviderOperation.IMAGE_VARIATION.operationName()).isEqualTo("image_variation");
        assertThat(ProviderOperation.RERANK.operationName()).isEqualTo("rerank");
        assertThat(ProviderOperation.SPEECH.operationName()).isEqualTo("text_to_speech");
        assertThat(ProviderOperation.TRANSCRIPTION.operationName()).isEqualTo("transcription");
        assertThat(ProviderOperation.SEARCH.operationName()).isEqualTo("search");
        assertThat(ProviderOperation.VIDEO_GENERATION.operationName()).isEqualTo("video_generation");
        assertThat(ProviderOperation.OCR.operationName()).isEqualTo("ocr");
        assertThat(ProviderOperation.DECISIONS.operationName()).isEqualTo("decisions");
    }
}

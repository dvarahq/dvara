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

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The prices of units that are not text tokens, which are optional and never zero by default. */
class ModelPricingUnitPricesTest {

    private static final ModelPricing IMAGES = ModelPricing.builder()
            .model("image-model")
            .imageOutputPricePerImage(Map.of(
                    "1024x1024/hd", new BigDecimal("0.08"),
                    "1024x1024", new BigDecimal("0.04"),
                    "*", new BigDecimal("0.02")))
            .videoPricePerSecond(Map.of("1080p", new BigDecimal("0.50"), "*", new BigDecimal("0.10")))
            .build();

    @Test
    void theMostSpecificImagePriceIsUsed() {
        assertThat(IMAGES.priceOfImage("1024x1024", "hd")).contains(new BigDecimal("0.08"));
        assertThat(IMAGES.priceOfImage("1024x1024", "standard")).contains(new BigDecimal("0.04"));
        assertThat(IMAGES.priceOfImage("512x512", "hd")).contains(new BigDecimal("0.02"));
        assertThat(IMAGES.priceOfImage(null, null)).contains(new BigDecimal("0.02"));
    }

    @Test
    void anImageWithNoMatchingPriceIsUnpriced_notFree() {
        ModelPricing sizesOnly = ModelPricing.builder()
                .imageOutputPricePerImage(Map.of("1024x1024", new BigDecimal("0.04"))).build();

        assertThat(sizesOnly.priceOfImage("512x512", null)).isEmpty();
        assertThat(ModelPricing.builder().build().priceOfImage("1024x1024", "hd")).isEmpty();
    }

    @Test
    void videoIsPricedByResolution_elseTheDefault() {
        assertThat(IMAGES.priceOfVideoSecond("1080p")).contains(new BigDecimal("0.50"));
        assertThat(IMAGES.priceOfVideoSecond("720p")).contains(new BigDecimal("0.10"));
        assertThat(ModelPricing.builder().build().priceOfVideoSecond("720p")).isEmpty();
    }

    @Test
    void aTokenOnlyRowHasNoUnitPrices() {
        ModelPricing tokens = ModelPricing.builder()
                .inputPricePerMillion(new BigDecimal("2.50")).outputPricePerMillion(new BigDecimal("10")).build();

        assertThat(tokens.getImageInputPricePerMillion()).isNull();
        assertThat(tokens.getAudioInputPricePerSecond()).isNull();
        assertThat(tokens.getSpeechPricePerCharacter()).isNull();
        assertThat(tokens.getSpeechPricePerSecond()).isNull();
        assertThat(tokens.getSearchPrice()).isNull();
    }
}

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
package com.dvarahq.core.metering;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UsageUnitsTest {

    @Test
    void aCallOfTokensAloneHasNoUnits() {
        assertThat(UsageUnits.NONE.isEmpty()).isTrue();
        assertThat(UsageUnits.NONE.asMap()).isEmpty();
        assertThat(UsageUnits.of(null)).isSameAs(UsageUnits.NONE);
    }

    @Test
    void theMapNamesOnlyWhatWasConsumed_withWhatDescribesIt() {
        UsageUnits images = new UsageUnits(0, 2, "1024x1024", "hd", null, 0, null, null, null, 0);

        assertThat(images.isEmpty()).isFalse();
        assertThat(images.asMap()).containsExactly(
                Map.entry("images", 2), Map.entry("image_size", "1024x1024"), Map.entry("image_quality", "hd"));
    }

    @Test
    void aSizeWithNoImagesIsNotRecorded() {
        UsageUnits speech = new UsageUnits(0, 0, "1024x1024", null, null, 1200, null, null, null, 0);

        assertThat(speech.asMap()).containsExactly(Map.entry("characters", 1200L));
    }

    @Test
    void secondsAreKeptAsTheyWereReported() {
        UsageUnits audio = new UsageUnits(0, 0, null, null, new BigDecimal("12.5"), 0, null,
                new BigDecimal("4"), "720p", 3);

        assertThat(audio.asMap()).containsExactly(
                Map.entry("audio_seconds", new BigDecimal("12.5")),
                Map.entry("video_seconds", new BigDecimal("4")),
                Map.entry("video_resolution", "720p"),
                Map.entry("searches", 3));
    }

    @Test
    void zeroSecondsAreNone() {
        assertThat(new UsageUnits(0, 0, null, null, BigDecimal.ZERO, 0, null, null, null, 0).isEmpty()).isTrue();
    }

    @Test
    void imageInputTokensAreAUnit() {
        UsageUnits vision = new UsageUnits(765, 0, null, null, null, 0, null, null, null, 0);

        assertThat(vision.isEmpty()).isFalse();
        assertThat(vision.asMap()).containsExactly(Map.entry("image_input_tokens", 765));
    }

    @Test
    void aRowOfTokensAloneIsWrittenWithNoUnits_andARowWithUnitsCarriesThem() throws Exception {
        TokenUsageRecord tokens = TokenUsageRecord.builder().id("u-1").inputTokens(10).outputTokens(5).totalTokens(15)
                .build();
        TokenUsageRecord image = TokenUsageRecord.builder().id("u-2")
                .units(new UsageUnits(0, 1, "1024x1024", "hd", null, 0, null, null, null, 0)).build();

        String tokenJson = com.dvarahq.core.util.JsonMapper.instance().writeValueAsString(tokens);
        String imageJson = com.dvarahq.core.util.JsonMapper.instance().writeValueAsString(image);

        assertThat(tokenJson).doesNotContain("units");
        assertThat(imageJson).contains("\"units\"").contains("\"imageSize\":\"1024x1024\"");
        assertThat(com.dvarahq.core.util.JsonMapper.instance().readValue(imageJson, TokenUsageRecord.class).getUnits())
                .isEqualTo(image.getUnits());
    }

    @Test
    void noUnitCanBeNegative() {
        assertThatThrownBy(() -> new UsageUnits(0, -1, null, null, null, 0, null, null, null, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new UsageUnits(0, 0, null, null, new BigDecimal("-1"), 0, null, null, null, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void pagesAreAUnitOfTheirOwn() {
        UsageUnits pages = UsageUnits.ofPages(3);
        assertThat(pages.isEmpty()).isFalse();
        assertThat(pages.asMap()).containsExactly(java.util.Map.entry("pages", 3));
        assertThat(UsageUnits.ofPages(0).isEmpty()).isTrue();
        assertThatThrownBy(() -> UsageUnits.ofPages(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theConstructorWithoutPagesCountsNone() {
        UsageUnits search = new UsageUnits(0, 0, null, null, null, 0, null, null, null, 1);
        assertThat(search.pages()).isZero();
        assertThat(search.asMap()).doesNotContainKey("pages");
    }
}

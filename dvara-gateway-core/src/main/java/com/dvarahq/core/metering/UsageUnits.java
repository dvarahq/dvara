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

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What a call consumed that is not counted in tokens: images, seconds of audio or video, characters of
 * speech, searches, document pages read. A call that consumed only tokens has none, and its usage carries {@link #NONE} or null.
 *
 * <p>Each count is what the upstream reported, or what the gateway measured when the upstream reports
 * nothing. Zero means none was consumed, or none was reported.</p>
 *
 * <p>{@code imageInputTokens} is the exception: it is the part of the prompt tokens that encoded images.
 * Like the cache and reasoning counts on the usage, it is part of a token total, never added to one.</p>
 *
 * @param imageInputTokens the part of the prompt tokens that encoded input images
 * @param images           output images generated
 * @param imageSize        the size of the generated images, such as {@code 1024x1024}; null when none or not known
 * @param imageQuality     the quality of the generated images, such as {@code hd}; null when none or not known
 * @param audioSeconds     seconds of input audio, such as a transcription's
 * @param characters       characters of text turned into speech
 * @param speechSeconds    seconds of speech generated, for an upstream that bills speech by time
 * @param videoSeconds     seconds of video generated
 * @param videoResolution  the resolution of the generated video, such as {@code 720p}; null when none or not known
 * @param searches         searches run, such as rerank queries
 * @param pages            document pages read, such as an OCR call's
 * @param hostedToolCalls  the tools the provider ran itself during the call, by the output item type it reported
 *                         ({@code web_search_call}, {@code code_interpreter_call}, ...), each with how many times it
 *                         ran; empty when it ran none. Counted, not priced in tokens
 */
public record UsageUnits(int imageInputTokens,
                         int images, String imageSize, String imageQuality,
                         BigDecimal audioSeconds,
                         long characters, BigDecimal speechSeconds,
                         BigDecimal videoSeconds, String videoResolution,
                         int searches,
                         int pages,
                         @com.fasterxml.jackson.annotation.JsonInclude(
                                 com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
                         Map<String, Integer> hostedToolCalls) {

    /**
     * The attribute that holds the units a call plans to consume, set before the request filters run: on the servlet
     * request by the endpoint, and copied onto the {@code FilterContext} under the same name. An image, speech,
     * transcription, OCR or video call has no {@code max_tokens}, so a filter that checks what a call may cost before it is
     * sent reads these units instead. A chat call sets nothing.
     */
    public static final String PLANNED_ATTRIBUTE = "finops.planned-units";

    /** A call that consumed nothing but tokens. */
    public static final UsageUnits NONE = new UsageUnits(0, 0, null, null, null, 0, null, null, null, 0, 0);

    public UsageUnits {
        if (imageInputTokens < 0 || images < 0 || characters < 0 || searches < 0 || pages < 0
                || negative(audioSeconds) || negative(speechSeconds) || negative(videoSeconds)
                || (hostedToolCalls != null && hostedToolCalls.values().stream().anyMatch(n -> n == null || n < 0))) {
            throw new IllegalArgumentException("a usage unit cannot be negative");
        }
        hostedToolCalls = hostedToolCalls == null ? Map.of()
                : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(hostedToolCalls));
    }

    /** The units of a call in which the provider ran no tools of its own, as they were before those were counted. */
    public UsageUnits(int imageInputTokens,
                      int images, String imageSize, String imageQuality,
                      BigDecimal audioSeconds,
                      long characters, BigDecimal speechSeconds,
                      BigDecimal videoSeconds, String videoResolution,
                      int searches,
                      int pages) {
        this(imageInputTokens, images, imageSize, imageQuality, audioSeconds, characters, speechSeconds,
                videoSeconds, videoResolution, searches, pages, Map.of());
    }

    /** The units of a call that read no document pages, as they were before pages were counted. */
    public UsageUnits(int imageInputTokens,
                      int images, String imageSize, String imageQuality,
                      BigDecimal audioSeconds,
                      long characters, BigDecimal speechSeconds,
                      BigDecimal videoSeconds, String videoResolution,
                      int searches) {
        this(imageInputTokens, images, imageSize, imageQuality, audioSeconds, characters, speechSeconds,
                videoSeconds, videoResolution, searches, 0, Map.of());
    }

    /** {@code pages} document pages read, and nothing else. */
    public static UsageUnits ofPages(int pages) {
        return new UsageUnits(0, 0, null, null, null, 0, null, null, null, 0, pages);
    }

    /** These units with the tools the provider ran itself, by output item type; the same units when there are none. */
    public UsageUnits withHostedToolCalls(Map<String, Integer> calls) {
        if (calls == null || calls.isEmpty()) {
            return this;
        }
        return new UsageUnits(imageInputTokens, images, imageSize, imageQuality, audioSeconds, characters,
                speechSeconds, videoSeconds, videoResolution, searches, pages, calls);
    }

    /** Whether the call consumed none of these units. */
    public boolean isEmpty() {
        return imageInputTokens == 0 && images == 0 && characters == 0 && searches == 0 && pages == 0
                && zero(audioSeconds) && zero(speechSeconds) && zero(videoSeconds) && hostedToolCalls.isEmpty();
    }

    /**
     * The units the call consumed, by their wire names, as a usage row or an audit event records them:
     * {@code image_input_tokens}, {@code images}, {@code image_size}, {@code image_quality},
     * {@code audio_seconds}, {@code characters}, {@code speech_seconds}, {@code video_seconds},
     * {@code video_resolution}, {@code searches}, {@code pages} and {@code hosted_tool_calls}. Only the units consumed appear, with the size,
     * quality or resolution of what they describe; empty for {@link #NONE}.
     */
    public Map<String, Object> asMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        if (imageInputTokens > 0) {
            map.put("image_input_tokens", imageInputTokens);
        }
        if (images > 0) {
            map.put("images", images);
            putIfSet(map, "image_size", imageSize);
            putIfSet(map, "image_quality", imageQuality);
        }
        if (!zero(audioSeconds)) {
            map.put("audio_seconds", audioSeconds);
        }
        if (characters > 0) {
            map.put("characters", characters);
        }
        if (!zero(speechSeconds)) {
            map.put("speech_seconds", speechSeconds);
        }
        if (!zero(videoSeconds)) {
            map.put("video_seconds", videoSeconds);
            putIfSet(map, "video_resolution", videoResolution);
        }
        if (searches > 0) {
            map.put("searches", searches);
        }
        if (pages > 0) {
            map.put("pages", pages);
        }
        if (!hostedToolCalls.isEmpty()) {
            map.put("hosted_tool_calls", hostedToolCalls);
        }
        return map;
    }

    /** The units of a usage, or {@link #NONE} when it has none. */
    public static UsageUnits of(UsageUnits units) {
        return units != null ? units : NONE;
    }

    private static boolean negative(BigDecimal value) {
        return value != null && value.signum() < 0;
    }

    private static boolean zero(BigDecimal value) {
        return value == null || value.signum() == 0;
    }

    private static void putIfSet(Map<String, Object> map, String key, String value) {
        if (value != null && !value.isBlank()) {
            map.put(key, value);
        }
    }
}

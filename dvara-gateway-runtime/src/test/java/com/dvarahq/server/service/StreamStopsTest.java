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
package com.dvarahq.server.service;

import com.dvarahq.core.filter.StreamStopCheck;
import com.dvarahq.core.model.SseChunk;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StreamStopsTest {

    private static final StreamStopCheck.Stop WRONG_MODEL =
            new StreamStopCheck.Stop(502, "model_not_accepted", null, "The provider answered with another model.");

    /** A check that reads the chunk ends the stream on what the provider sent, before the chunk is written. */
    @Test
    void aCheckCanDecideOnTheChunk() {
        StreamStopCheck byModel = new StreamStopCheck() {
            @Override
            public Optional<Stop> check(RunningStream stream) {
                return Optional.empty();
            }

            @Override
            public Optional<Stop> check(RunningStream stream, SseChunk chunk) {
                return "other-model".equals(chunk.getUpstreamModel()) ? Optional.of(WRONG_MODEL) : Optional.empty();
            }
        };
        StreamStops.Probe probe = new StreamStops(List.of(byModel))
                .probe(new MockHttpServletRequest("POST", "/v1/chat/completions"), "gpt-4o");

        probe.checkpoint(SseChunk.builder().upstreamModel("gpt-4o").build());
        assertThatThrownBy(() -> probe.checkpoint(SseChunk.builder().upstreamModel("other-model").build()))
                .isInstanceOfSatisfying(StreamStops.StreamStoppedException.class,
                        e -> assertThat(e.stop().code()).isEqualTo("model_not_accepted"));
    }

    /** A check that only reads the stream is asked as before, with or without a chunk. */
    @Test
    void aCheckThatReadsOnlyTheStreamIsAskedAsBefore() {
        StreamStopCheck always = stream -> Optional.of(WRONG_MODEL);
        StreamStops.Probe probe = new StreamStops(List.of(always))
                .probe(new MockHttpServletRequest("POST", "/v1/chat/completions"), "gpt-4o");

        assertThatThrownBy(() -> probe.checkpoint(SseChunk.builder().build()))
                .isInstanceOf(StreamStops.StreamStoppedException.class);
        assertThatThrownBy(probe::checkpoint).isInstanceOf(StreamStops.StreamStoppedException.class);
    }
}

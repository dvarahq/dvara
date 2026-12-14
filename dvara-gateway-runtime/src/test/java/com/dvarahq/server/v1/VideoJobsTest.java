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
package com.dvarahq.server.v1;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class VideoJobsTest {

    final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-14T00:00:00Z"));
    final Clock clock = new Clock() {
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
    };

    @Test
    void aJobIsFoundOnlyByItsWorkspace() {
        VideoJobs jobs = new VideoJobs(10, Duration.ofHours(1), clock);
        VideoJobs.Job job = jobs.add("vid_1", "openai", "sora-2", "ws-1", "key-1");

        assertThat(job.id).isEqualTo("video_openai_vid_1");
        assertThat(jobs.find(job.id, "ws-1")).isPresent();
        assertThat(jobs.find(job.id, "ws-2")).isEmpty();
        assertThat(jobs.find(job.id, null)).isEmpty();
    }

    @Test
    void aJobExpires() {
        VideoJobs jobs = new VideoJobs(10, Duration.ofHours(1), clock);
        VideoJobs.Job job = jobs.add("vid_1", "openai", "sora-2", "ws-1", "key-1");
        now.set(now.get().plus(Duration.ofMinutes(61)));

        assertThat(jobs.find(job.id, "ws-1")).isEmpty();
        assertThat(jobs.list("ws-1", 10)).isEmpty();
    }

    @Test
    void theOldestJobGoesWhenFull() {
        VideoJobs jobs = new VideoJobs(2, Duration.ofHours(1), clock);
        VideoJobs.Job first = jobs.add("vid_1", "openai", "sora-2", "ws-1", "key-1");
        now.set(now.get().plusSeconds(1));
        jobs.add("vid_2", "openai", "sora-2", "ws-1", "key-1");
        now.set(now.get().plusSeconds(1));
        jobs.add("vid_3", "openai", "sora-2", "ws-1", "key-1");

        assertThat(jobs.size()).isEqualTo(2);
        assertThat(jobs.find(first.id, "ws-1")).isEmpty();
        assertThat(jobs.list("ws-1", 10)).extracting(j -> j.providerJobId).containsExactly("vid_3", "vid_2");
    }
}

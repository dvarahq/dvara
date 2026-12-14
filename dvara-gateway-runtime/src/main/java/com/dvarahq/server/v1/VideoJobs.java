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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The video jobs this gateway started, held in memory: whose each job is, and which provider holds it. A job is
 * kept for a day or until the map is full, when the oldest goes first. The provider keeps the job itself; this
 * map only lets the gateway route a later call to it and refuse a caller who did not start it.
 *
 * <p>A gateway that restarts forgets its jobs, and a job started on one gateway is not known on another: the
 * caller then gets "not found" and starts a new one.
 */
final class VideoJobs {

    /** A job as the gateway knows it. {@code metered} turns true once its usage has been recorded. */
    static final class Job {
        final String id;
        final String providerJobId;
        final String provider;
        final String model;
        final String workspaceId;
        final String apiKeyId;
        final Instant created;
        volatile boolean metered;

        Job(String id, String providerJobId, String provider, String model, String workspaceId, String apiKeyId,
            Instant created) {
            this.id = id;
            this.providerJobId = providerJobId;
            this.provider = provider;
            this.model = model;
            this.workspaceId = workspaceId;
            this.apiKeyId = apiKeyId;
            this.created = created;
        }

        /** Whether {@code workspaceId} started this job. A gateway with no workspaces has one owner. */
        boolean ownedBy(String caller) {
            return workspaceId == null ? caller == null : workspaceId.equals(caller);
        }
    }

    static final int DEFAULT_CAPACITY = 10_000;
    static final Duration DEFAULT_TTL = Duration.ofHours(24);

    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final int capacity;
    private final Duration ttl;
    private final Clock clock;

    VideoJobs() {
        this(DEFAULT_CAPACITY, DEFAULT_TTL, Clock.systemUTC());
    }

    VideoJobs(int capacity, Duration ttl, Clock clock) {
        this.capacity = capacity;
        this.ttl = ttl;
        this.clock = clock;
    }

    /** The gateway's id for a provider's job: the provider's name, then its id. */
    static String gatewayId(String provider, String providerJobId) {
        return "video_" + provider + "_" + providerJobId;
    }

    Job add(String providerJobId, String provider, String model, String workspaceId, String apiKeyId) {
        evict();
        Job job = new Job(gatewayId(provider, providerJobId), providerJobId, provider, model, workspaceId, apiKeyId,
                clock.instant());
        jobs.put(job.id, job);
        return job;
    }

    /** The job, if this gateway still holds it and {@code workspaceId} started it. */
    Optional<Job> find(String id, String workspaceId) {
        Job job = jobs.get(id);
        if (job == null || expired(job) || !job.ownedBy(workspaceId)) {
            return Optional.empty();
        }
        return Optional.of(job);
    }

    /** The caller's jobs, newest first. */
    List<Job> list(String workspaceId, int limit) {
        return jobs.values().stream()
                .filter(j -> !expired(j) && j.ownedBy(workspaceId))
                .sorted(Comparator.comparing((Job j) -> j.created).reversed())
                .limit(limit)
                .toList();
    }

    void remove(String id) {
        jobs.remove(id);
    }

    int size() {
        return jobs.size();
    }

    private boolean expired(Job job) {
        return job.created.plus(ttl).isBefore(clock.instant());
    }

    private void evict() {
        jobs.values().removeIf(this::expired);
        while (jobs.size() >= capacity) {
            jobs.values().stream().min(Comparator.comparing((Job j) -> j.created))
                    .ifPresent(oldest -> jobs.remove(oldest.id));
        }
    }
}

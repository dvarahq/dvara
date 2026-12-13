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
package com.dvarahq.gateway.core.metrics;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Records the last successful run of each scheduled sweep as
 * {@code gateway_scheduler_last_success_timestamp_seconds{job="..."}},
 * so a stalled sweep — credential-grace-expiry, PAT-expiry, audit-archive,
 * audit-chain-verify, the license monitor — becomes alertable
 * ({@code time() - gateway_scheduler_last_success_timestamp_seconds > N}).
 *
 * <p>Each {@code @Scheduled} method calls {@link #markSuccess(String)} at the
 * end of a successful run. The gauge per job is registered lazily on the first
 * mark, backed by an {@link AtomicLong} the gauge reads — so the series only
 * appears once a job has run at least once (no spurious "stalled since epoch 0"
 * before the first run), and a job that later stops running freezes its
 * timestamp, which the {@code now() - gauge} alert detects.
 *
 * <p>The {@link MeterRegistry} is optional (nullable): where none is wired the
 * mark is a no-op, so schedulers in a non-actuator context call this freely
 * without a hard dependency. Schedulers inject this helper via
 * {@code ObjectProvider} and skip the call entirely when it's absent — so this
 * class is only constructed where a scheduler and a registry exist.
 */
public class SchedulerHealthGauges {

    public static final String LAST_SUCCESS_GAUGE = "gateway_scheduler_last_success_timestamp_seconds";

    private final MeterRegistry registry;
    private final Clock clock;
    private final ConcurrentHashMap<String, AtomicLong> lastSuccessByJob = new ConcurrentHashMap<>();

    public SchedulerHealthGauges(MeterRegistry registry) {
        this(registry, Clock.systemUTC());
    }

    /** Clock-injecting constructor for deterministic tests. */
    public SchedulerHealthGauges(MeterRegistry registry, Clock clock) {
        this.registry = registry;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /**
     * Stamp {@code job}'s last-success gauge with the current epoch second.
     * First call for a job registers its gauge. Safe to call with no registry
     * (no-op) and from any thread.
     */
    public void markSuccess(String job) {
        if (job == null || job.isBlank()) {
            return;
        }
        AtomicLong holder = lastSuccessByJob.computeIfAbsent(job, j -> {
            AtomicLong value = new AtomicLong(0L);
            if (registry != null) {
                Gauge.builder(LAST_SUCCESS_GAUGE, value, AtomicLong::doubleValue)
                        .tag("job", j)
                        .description("Unix epoch seconds of the last successful run of "
                                + "this scheduled job; alert on now() minus this exceeding "
                                + "the job's interval")
                        .strongReference(true)
                        .register(registry);
            }
            return value;
        });
        holder.set(clock.instant().getEpochSecond());
    }
}

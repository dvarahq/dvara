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
package com.dvarahq.gateway.core.routing;

import com.dvarahq.gateway.core.routing.LatencyRecord;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface LatencyRecordRepository {

    LatencyRecord save(LatencyRecord record);

    /**
     * Persist a whole batch of latency snapshots atomically (telemetry ingest). The default
     * persists one at a time for lightweight stubs; the JDBC repository overrides it with a single
     * multi-row insert, idempotent on the snapshot {@code id}. Unlike the other telemetry classes a
     * latency snapshot has no natural id in-process (the tracker mints a random one per write); the
     * drain path supplies a <b>deterministic</b> {@code id} per snapshot so a retried batch dedupes
     * — {@link #save} keeps minting a random id when none is set, so in-pod behaviour is unchanged.
     */
    default void saveAll(List<LatencyRecord> records) {
        records.forEach(this::save);
    }

    List<LatencyRecord> findAll();

    List<LatencyRecord> findByProvider(String provider);

    Optional<LatencyRecord> findByProviderAndModel(String provider, String model);

    List<LatencyRecord> findByTimestampAfter(Instant timestamp);
}
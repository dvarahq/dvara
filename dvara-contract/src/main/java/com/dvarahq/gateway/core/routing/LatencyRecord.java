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

import lombok.Builder;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

@Data
// NoArgs/AllArgs so Jackson can deserialize it, matching every sibling telemetry row
// (CostRecord, TokenUsageRecord, McpToolCallRecord, A2aHopRecord). Without them a spooled
// latency row serialises fine and then cannot be read back — it would be dropped on
// drain, which looks exactly like the row being handled.
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class LatencyRecord {
    /**
     * Snapshot id. Null for in-pod writes — the tracker mints a fresh random id per write, and the
     * gauge is keyed by {@code (provider, model)} on read, not by id. The another change drain path sets a
     * <b>deterministic</b> id per snapshot so a retried batch is idempotent ({@code ON CONFLICT (id)
     * DO NOTHING}); this field carries that id across the ingest wire.
     */
    private String id;
    private String provider;
    private String model;
    private double ewmaLatencyMs;
    private double rawLatencyMs;
    private long sampleCount;
    private Instant lastUpdated;
}
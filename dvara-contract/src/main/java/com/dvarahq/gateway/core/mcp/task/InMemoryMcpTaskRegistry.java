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
package com.dvarahq.gateway.core.mcp.task;

import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * The MCP task registry kept in this process: for a gateway with no cluster, and for tests. A
 * record is dropped when its handle expires, and at most {@value #MAX_TASKS} are held; past that the oldest go first.
 * It is lost when the process stops.
 */
public final class InMemoryMcpTaskRegistry implements McpTaskRegistry {

    static final int MAX_TASKS = 100_000;

    private final ConcurrentHashMap<String, McpTaskRecord> records = new ConcurrentHashMap<>();
    private final LongSupplier nowMillis;

    public InMemoryMcpTaskRegistry() {
        this(System::currentTimeMillis);
    }

    InMemoryMcpTaskRegistry(LongSupplier nowMillis) {
        this.nowMillis = nowMillis;
    }

    @Override
    public Result apply(Mutation mutation) {
        if (mutation == null || mutation.seed() == null) {
            return Result.unavailable();
        }
        long now = nowMillis.getAsLong();
        sweep(now);
        Result[] out = new Result[1];
        records.compute(mutation.seed().key(), (key, current) -> {
            McpTaskRecord live = current != null && current.expiresAtMillis() > now ? current : null;
            out[0] = McpTaskRegistry.applyTo(live, mutation);
            return out[0].record();
        });
        return out[0];
    }

    @Override
    public Optional<McpTaskRecord> find(String workspaceId, String taskRef) {
        McpTaskRecord record = records.get(McpTaskRecord.key(workspaceId, taskRef));
        return record != null && record.expiresAtMillis() > nowMillis.getAsLong()
                ? Optional.of(record) : Optional.empty();
    }

    @Override
    public String scope() {
        return "local";
    }

    /** Records held now, expired ones included until the next sweep. */
    public int size() {
        return records.size();
    }

    private void sweep(long now) {
        if (records.size() < MAX_TASKS) {
            return;
        }
        records.values().removeIf(r -> r.expiresAtMillis() <= now);
        if (records.size() >= MAX_TASKS) {
            records.entrySet().stream()
                    .sorted(Comparator.comparingLong(e -> e.getValue().createdAtMillis()))
                    .limit(records.size() - MAX_TASKS * 9L / 10)
                    .map(Map.Entry::getKey)
                    .toList()
                    .forEach(records::remove);
        }
    }
}

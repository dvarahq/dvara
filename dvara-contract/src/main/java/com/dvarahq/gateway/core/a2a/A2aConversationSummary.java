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
package com.dvarahq.gateway.core.a2a;

import java.time.Instant;

/**
 * A derived A2A conversation — one distinct {@code context_id} in {@code a2a_hops}, with its
 * per-conversation aggregates. {@code contextId} is the A2A protocol's server-generated
 * conversation-grouping id (present on every A2A response), so this is the protocol-native
 * grouping — contrast {@link A2aSessionSummary}, which groups on DVARA's optional
 * {@code X-Session-Id} correlation header. Derived by grouping the hop-metering table, the same
 * way sessions are; read-only.
 *
 * @param contextId       the A2A conversation id (never null — null-context hops are excluded)
 * @param workspaceId        owning workspace
 * @param hopCount        number of governed hops in the conversation
 * @param errorCount      hops that errored
 * @param totalLatencyMs  summed hop latency
 * @param distinctSkills  distinct skills invoked in the conversation
 * @param firstSeen       earliest hop timestamp
 * @param lastSeen        latest hop timestamp
 */
public record A2aConversationSummary(String contextId, String workspaceId, long hopCount, long errorCount,
                                     long totalLatencyMs, long distinctSkills,
                                     Instant firstSeen, Instant lastSeen) {
}
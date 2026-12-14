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
package com.dvarahq.gateway.core.a2a.routing;

/**
 * One agent runtime that serves an A2A agent, as the gateway's config bundle lists it ({@code rts}): its
 * id, the address it reported in its heartbeat for the agent's exposure, and whether it is draining. A draining runtime
 * takes no new task, and still answers the follow-ups of the tasks it holds.
 *
 * @param runtimeId the runtime's id ({@code agents:<runtimeId>} is its certificate)
 * @param url       the A2A address the gateway sends to, never called by the control plane
 * @param draining  true when the runtime takes no new task
 */
public record A2aServingRuntime(String runtimeId, String url, boolean draining) {
}

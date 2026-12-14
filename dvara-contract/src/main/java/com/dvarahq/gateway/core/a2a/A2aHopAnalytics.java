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

import java.util.List;
import java.util.Map;

/**
 * The figures the control plane A2A analytics page shows, aggregated over a workspace's hops or the whole install.
 * Every map is ordered most frequent first.
 *
 * @param totalHops             every hop
 * @param errorHops             hops that failed
 * @param delegatedHops         hops made on someone's behalf ({@code auth_mode = DELEGATED})
 * @param piiHops               hops with PII in the request or the response
 * @param distinctConversations distinct non-blank context ids
 * @param distinctSessions      distinct non-blank session ids
 * @param distinctAgents        distinct non-blank agent ids, as source or target
 * @param policyDecisions       hops by policy decision; a blank decision counts as {@code UNSET}
 * @param errorCodes            failed hops by error code; a blank code counts as {@code UNKNOWN}
 * @param authModes             hops by auth mode; a blank mode counts as {@code STORED}
 * @param topSkills             hops by skill, blank skills left out, cut to the requested size
 * @param leaderboard           agents by hops as source or target, cut to the requested size
 */
public record A2aHopAnalytics(long totalHops, long errorHops, long delegatedHops, long piiHops,
                              long distinctConversations, long distinctSessions, long distinctAgents,
                              Map<String, Long> policyDecisions, Map<String, Long> errorCodes,
                              Map<String, Long> authModes, Map<String, Long> topSkills,
                              List<AgentHops> leaderboard) {

    /** One agent's hops as source or target, and how many of those failed. */
    public record AgentHops(String agentId, long hopCount, long errorCount) {
    }
}

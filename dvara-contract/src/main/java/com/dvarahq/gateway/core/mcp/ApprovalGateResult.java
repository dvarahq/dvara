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
package com.dvarahq.gateway.core.mcp;

import java.util.Set;

/**
 * Result of approval gate evaluation on an MCP request.
 */
public record ApprovalGateResult(
        boolean approvalRequired,
        String reason,
        Set<String> matchedRules) {

    public static final ApprovalGateResult NOT_REQUIRED =
            new ApprovalGateResult(false, null, Set.of());

    public static ApprovalGateResult required(String reason, Set<String> matchedRules) {
        return new ApprovalGateResult(true, reason, matchedRules);
    }
}
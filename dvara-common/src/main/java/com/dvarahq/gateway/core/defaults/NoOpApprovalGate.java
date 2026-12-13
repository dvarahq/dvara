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
package com.dvarahq.gateway.core.defaults;

import com.dvarahq.gateway.core.mcp.ApprovalGate;
import com.dvarahq.gateway.core.mcp.ApprovalGateResult;
import com.dvarahq.gateway.core.mcp.McpRequest;

import java.util.Optional;

/**
 * No-op approval gate. Never requires approval.
 */
public class NoOpApprovalGate implements ApprovalGate {

    @Override
    public ApprovalGateResult evaluate(McpRequest request) {
        return ApprovalGateResult.NOT_REQUIRED;
    }

    @Override
    public void recordDecision(String eventId, String action) {
    }

    @Override
    public Optional<String> awaitDecision(String eventId, long timeoutSeconds) {
        return Optional.of("approve");
    }
}
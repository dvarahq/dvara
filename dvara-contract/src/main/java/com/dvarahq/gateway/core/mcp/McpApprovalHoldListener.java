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

import java.time.Duration;
import java.time.Instant;

/**
 * Told while a tool call waits for a human approval, so the caller can say the call is held rather than
 * slow. The approval gate calls it once as soon as the call is held and again at each interval until the decision
 * or the timeout. It is never called after the gate has stopped waiting.
 *
 * <p>An implementation must not block and must not throw; the gate ignores what it throws.
 */
@FunctionalInterface
public interface McpApprovalHoldListener {

    /**
     * @param approvalId the pending approval's id, the one the Console's Approvals queue shows
     * @param expiresAt  when the approval times out and the workspace's default action applies
     * @param waited     how long the call has been held so far
     */
    void onHeld(String approvalId, Instant expiresAt, Duration waited);
}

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

/**
 * A held tool call's or A2A hop's approval could not be registered with the store a reviewer reads. No
 * reviewer can see it, so it must not be waited on, nor reported as a timeout: the approval gate applies the
 * workspace's default action at once and records {@code MCP_APPROVAL_UNAVAILABLE} or {@code A2A_APPROVAL_UNAVAILABLE}.
 * Both planes use this one type, so they treat a failed registration the same way.
 */
public class ApprovalRegistrationException extends RuntimeException {

    private final int status;

    /**
     * @param status the HTTP status the control plane answered with, or {@code 0} when it gave none (unreachable,
     *               timed out)
     */
    public ApprovalRegistrationException(String message, int status, Throwable cause) {
        super(message, cause);
        this.status = status;
    }

    /** The HTTP status the control plane answered with, or {@code 0} when it gave none. */
    public int status() {
        return status;
    }
}

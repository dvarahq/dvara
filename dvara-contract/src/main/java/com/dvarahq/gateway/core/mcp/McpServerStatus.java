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

public enum McpServerStatus {
    ACTIVE,
    SUSPENDED,
    DISABLED,

    /**
     * The server's tool catalog was found to be carrying instructions to the model.
     *
     * <p>Set automatically at tool sync by {@code ToolPoisoningScanner}, never by an operator form.
     * It needs no enforcement code of its own: every gate on this enum tests {@code != ACTIVE}, so a
     * quarantined server is refused at call time ({@code 503 mcp_server_unavailable}, naming the state), never
     * listed or failed over to, and travels on the signed config bundle as its id, workspace and status only —
     * never its tool catalog or credentials. An operator who judges it a false positive returns it to {@code ACTIVE} in the
     * Console — which is the recoverable direction, and the reason the scan fails closed.</p>
     */
    QUARANTINED
}
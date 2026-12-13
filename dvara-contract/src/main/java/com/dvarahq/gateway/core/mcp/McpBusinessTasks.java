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

import com.dvarahq.gateway.core.auth.BusinessStreamActor;

import java.util.Optional;

/**
 * The seam through which the MCP plane asks whether a call is a business task: a call to a protected server's
 * one tool that a business system has checked for the end user, with no MCP session. The paid build supplies it
 * ({@code McpBusinessTaskAuthorizer} in mcp-gateway-paid, which asks the business task API); with none, no server is
 * protected and the plane serves no business stream.
 */
public interface McpBusinessTasks {

    /** Whether calls to {@code serverId} are business tasks the plane must check. */
    boolean protects(String serverId);

    /** The checked actor of a single business task call, or empty when the call is not one or is refused. */
    Optional<BusinessStreamActor> authorize(McpRequest request);

    /** The checked actor of a business task call that opens a stream, or empty when it is not one or is refused. */
    Optional<BusinessStreamActor> openStream(McpRequest request);

    /** Whether {@code actor} may reconnect to the stream at {@code uri} on {@code serverId}. */
    boolean reconnect(String serverId, String uri, BusinessStreamActor actor, String authorization, String proof);
}

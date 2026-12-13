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
package com.dvarahq.gateway.core.upstreamaccess;

import java.util.List;

/**
 * Where a gateway gets the short-lived access of an upstream connected with the authorization code grant: on a
 * gateway that serves from the bundle, the control plane over its internal channel. Absent everywhere else, and then the
 * grant is refused. An implementation never throws: a failure to reach the source is an
 * {@link UpstreamAccess.Refused} with {@link UpstreamAccess#UNAVAILABLE}.
 */
@FunctionalInterface
public interface UpstreamAccessSource {

    /**
     * Asks for the access once; the caller keeps it.
     *
     * @param workspaceId  the workspace that owns the MCP server or A2A agent
     * @param connectionId the setting's {@code refreshTokenRef}
     * @param scopes       the setting's scopes
     */
    UpstreamAccess fetch(String workspaceId, String connectionId, List<String> scopes);
}

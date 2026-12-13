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
package com.dvarahq.gateway.core.net;

import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;

/**
 * The response limits for a call on one plane: the fleet values, with the workspace's own laid over them.
 *
 * <p>A workspace that cannot be read gets the fleet values. That is the safe direction for a limit whose job is to
 * bound memory: the fleet values are what the operator chose for every workspace.</p>
 */
public class ResponseLimitResolver {

    private static final Logger log = LoggerFactory.getLogger(ResponseLimitResolver.class);

    private final ResponseLimits fleet;
    private final WorkspaceRepository workspaces;
    private final String keyPrefix;

    /**
     * @param fleet      the plane's fleet values
     * @param workspaces where a workspace's own values are read; null uses the fleet values for every workspace
     * @param keyPrefix  {@link ResponseLimits#MCP_KEY_PREFIX} or {@link ResponseLimits#A2A_KEY_PREFIX}
     */
    public ResponseLimitResolver(ResponseLimits fleet, WorkspaceRepository workspaces, String keyPrefix) {
        this.fleet = fleet != null ? fleet : ResponseLimits.DEFAULTS;
        this.workspaces = workspaces;
        this.keyPrefix = keyPrefix;
    }

    /** The fleet values alone, for a caller with no workspace. */
    public static ResponseLimitResolver fleetOnly(ResponseLimits fleet) {
        return new ResponseLimitResolver(fleet, null, ResponseLimits.MCP_KEY_PREFIX);
    }

    public ResponseLimits fleet() {
        return fleet;
    }

    public ResponseLimits limitsFor(String workspaceId) {
        if (workspaces == null || workspaceId == null) {
            return fleet;
        }
        try {
            Map<String, Object> settings = workspaces.findById(workspaceId)
                    .map(Workspace::governanceSettings).orElse(null);
            return fleet.overriddenBy(settings, keyPrefix);
        } catch (RuntimeException e) {
            log.warn("Could not read the response limits of workspace {}; the fleet limits apply: {}",
                    workspaceId, e.toString());
            return fleet;
        }
    }
}

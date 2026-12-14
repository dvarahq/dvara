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

/**
 * Where A2A session kills are kept so that every gateway pod, and a pod that restarts, refuses a killed session
 *. The session tracker holds its sessions in memory on each pod; a kill held only there was ignored by the
 * other pods and forgotten on restart.
 *
 * <p>A kill belongs to one workspace: session ids are the client's choice, so the same id in another workspace is
 * another session.</p>
 */
public interface A2aSessionKillStore {

    /** Saves a kill. Saving the same kill again changes nothing. */
    void kill(String workspaceId, String sessionId);

    /** Whether this workspace's session was killed on any pod. */
    boolean isKilled(String workspaceId, String sessionId);
}

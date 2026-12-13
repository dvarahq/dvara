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
package com.dvarahq.gateway.core.session;

/**
 * The sessions the control plane killed for every gateway. {@link SessionKillIndex} asks it after its local
 * and relayed kills. A gateway with no control plane has none; with a control plane, its deny list is passed in.
 */
@FunctionalInterface
public interface SessionDenyList {

    /** No deny list: only kills made on this gateway, or relayed to it, are held. */
    SessionDenyList NONE = key -> false;

    /** True when the session {@code key}, or the same key on the A2A plane, is on the deny list. */
    boolean denied(String key);
}

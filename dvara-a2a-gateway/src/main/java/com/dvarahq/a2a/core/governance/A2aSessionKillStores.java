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
package com.dvarahq.a2a.core.governance;

import com.dvarahq.gateway.core.a2a.A2aSessionKillStore;

import java.util.List;

/**
 * How the fleet's kill stores combine into the one the session tracker reads. The paid build supplies it
 * (a2a-gateway-paid: a kill in any store counts); with none, the tracker reads no store and a kill counts on this
 * gateway only.
 */
@FunctionalInterface
public interface A2aSessionKillStores {

    /** The one store for {@code stores}; null reads none. */
    A2aSessionKillStore combine(List<A2aSessionKillStore> stores);
}

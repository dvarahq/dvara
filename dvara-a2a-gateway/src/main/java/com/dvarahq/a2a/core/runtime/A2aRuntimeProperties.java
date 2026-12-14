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
package com.dvarahq.a2a.core.runtime;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code a2a.runtimes.*}: whether this gateway fronts agent runtimes that do not speak A2A (env
 * {@code A2A_RUNTIMES_ENABLED}). Off by default: a hop to a runtime agent is then refused with
 * {@code A2A_RUNTIME_DISABLED}, and nothing is sent.
 */
@ConfigurationProperties(prefix = "a2a.runtimes")
public class A2aRuntimeProperties {

    private boolean enabled = false;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }
}

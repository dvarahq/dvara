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
package com.dvarahq.a2a.core.extension;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code a2a.extensions.*}: the fleet default of the A2A extension allow-list (env
 * {@code A2A_EXTENSIONS_ALLOWED}, comma-separated). A workspace's own {@code a2a.extensions.allowed} setting replaces
 * it. Empty, the default, allows no extension.
 */
@ConfigurationProperties(prefix = "a2a.extensions")
public class A2aExtensionProperties {

    /** Extension URIs, or URI prefixes ending in {@code *}, every workspace without its own list may use. */
    private List<String> allowed = new ArrayList<>();

    public List<String> getAllowed() {
        return allowed;
    }

    public void setAllowed(List<String> allowed) {
        this.allowed = allowed != null ? allowed : new ArrayList<>();
    }
}

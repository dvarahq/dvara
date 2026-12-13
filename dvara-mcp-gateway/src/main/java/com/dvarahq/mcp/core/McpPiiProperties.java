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
package com.dvarahq.mcp.core;

import com.dvarahq.core.pii.PiiAction;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("dvara.mcp-gateway.pii")
public class McpPiiProperties {

    private boolean enabled = true;
    private PiiAction defaultAction = PiiAction.LOG;
    private boolean scanResponses = true;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public PiiAction getDefaultAction() {
        return defaultAction;
    }

    public void setDefaultAction(PiiAction defaultAction) {
        this.defaultAction = defaultAction;
    }

    public boolean isScanResponses() {
        return scanResponses;
    }

    public void setScanResponses(boolean scanResponses) {
        this.scanResponses = scanResponses;
    }
}

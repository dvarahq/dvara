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
package com.dvarahq.mcp.core.filter;

import com.dvarahq.gateway.core.net.ResponseLimits;
import com.dvarahq.mcp.core.apps.McpAppCatalog;
import com.dvarahq.mcp.core.apps.McpAppKeys;
import com.dvarahq.mcp.core.apps.McpApps;
import com.dvarahq.mcp.core.extension.McpExtensionAllowList;
import com.dvarahq.mcp.core.extension.McpExtensionGovernor;
import com.dvarahq.mcp.core.input.McpInputRequestFilter;
import com.dvarahq.mcp.core.input.McpSamplingSettings;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The gateway reads the keys the control plane writes from the contract's classes: its filters' and engines'
 * constants are the contract's, and the contract's check of an arguments limit accepts exactly what the filter reads.
 */
class GatewayReadsTheContractsSettingsKeysTest {

    @Test
    void theGatewaysConstantsAreTheContracts() {
        assertThat(McpInputRequestFilter.SAMPLING_MODE_KEY).isSameAs(McpSamplingSettings.MODE_KEY);
        assertThat(McpInputRequestFilter.SAMPLING_MODEL_KEY).isSameAs(McpSamplingSettings.MODEL_KEY);
        assertThat(McpInputRequestFilter.SAMPLING_BY_GATEWAY).isSameAs(McpSamplingSettings.GATEWAY);
        assertThat(McpExtensionGovernor.WORKSPACE_KEY).isSameAs(McpExtensionAllowList.WORKSPACE_KEY);
        assertThat(McpArgumentsSizeFilter.WORKSPACE_KEY).isSameAs(McpArgumentsSizeSettings.WORKSPACE_KEY);
        assertThat(McpArgumentsSizeFilter.DEFAULT_MAX_ARGUMENTS_BYTES)
                .isEqualTo(McpArgumentsSizeSettings.DEFAULT_MAX_ARGUMENTS_BYTES);
        assertThat(McpApps.EXTENSION_ID).isSameAs(McpAppKeys.EXTENSION_ID);
        assertThat(McpApps.MIME_TYPE).isSameAs(McpAppKeys.MIME_TYPE);
        assertThat(McpApps.RESOURCE_URI).isSameAs(McpAppKeys.RESOURCE_URI);
        assertThat(McpApps.VISIBILITY).isSameAs(McpAppKeys.VISIBILITY);
        assertThat(McpApps.SYNC_SETTINGS).isSameAs(McpAppKeys.SYNC_SETTINGS);
        assertThat(McpAppCatalog.SYNCED_EVENT).isSameAs(McpAppKeys.SYNCED_EVENT);
    }

    @Test
    void theContractsCheckAcceptsExactlyWhatTheFilterReads() {
        List<Object> values = Arrays.asList(1, 2048L, 1.0, 1.5, 0, -1, "1048576", " 64 ", "1_048_576", "", "x", "1.5",
                Long.MAX_VALUE, true, null);
        for (Object value : values) {
            assertThat(McpArgumentsSizeSettings.positive(value)).as("%s", value)
                    .isEqualTo(ResponseLimits.positive(value));
        }
    }
}

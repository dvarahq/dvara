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
package com.dvarahq.mcp.server.web;

import com.dvarahq.mcp.server.metrics.McpMetrics;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * The MCP plane's access log and metrics see a percent-encoded {@code /mcp/} request, as the handler does.
 * They matched the raw URI, so {@code /%6Dcp/tools} reached the plane unlogged and uncounted.
 */
class McpPlaneFilterPathTest {

    private static MockHttpServletRequest request(String uri) {
        return new MockHttpServletRequest("POST", uri);
    }

    @Test
    void theAccessLogCoversAPercentEncodedMcpPath() {
        var filter = new McpAccessLogFilter();

        assertThat(filter.shouldNotFilter(request("/mcp/srv/tools/call"))).isFalse();
        assertThat(filter.shouldNotFilter(request("/%6Dcp/srv/tools/call"))).isFalse();
        assertThat(filter.shouldNotFilter(request("/v1/chat/completions"))).isTrue();
    }

    @Test
    void theMetricsFilterCoversAPercentEncodedMcpPath() {
        var filter = new McpMetricsFilter(mock(McpMetrics.class));

        assertThat(filter.shouldNotFilter(request("/mcp/srv/tools/call"))).isFalse();
        assertThat(filter.shouldNotFilter(request("/%6Dcp/srv/tools/call"))).isFalse();
        assertThat(filter.shouldNotFilter(request("/v1/chat/completions"))).isTrue();
    }
}

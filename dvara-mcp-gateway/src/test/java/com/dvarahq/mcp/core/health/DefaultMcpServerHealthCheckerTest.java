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
package com.dvarahq.mcp.core.health;

import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerHealthResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.net.ConnectException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * The health result's message is shown in the control plane, to a workspace user in the workspace pages.
 * The checker catches everything itself, so this is the only place the message can be made safe.
 */
class DefaultMcpServerHealthCheckerTest {

    private MockRestServiceServer server;
    private DefaultMcpServerHealthChecker checker;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        checker = new DefaultMcpServerHealthChecker(builder.build());
    }

    private static McpServer mcp() {
        return McpServer.builder().serverId("s1").url("https://10.0.4.17/mcp").build();
    }

    @Test
    void reachable() {
        server.expect(requestTo("https://10.0.4.17/mcp")).andRespond(withSuccess());

        assertThat(checker.checkHealth(mcp()).reachable()).isTrue();
    }

    /** An MCP endpoint refusing a plain GET has answered; it is up. */
    @Test
    void aServerThatRefusesTheGetIsReachable() {
        server.expect(requestTo("https://10.0.4.17/mcp"))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators
                        .withStatus(org.springframework.http.HttpStatus.METHOD_NOT_ALLOWED));

        McpServerHealthResult health = checker.checkHealth(mcp());

        assertThat(health.reachable()).isTrue();
        assertThat(health.httpStatus()).isEqualTo(405);
    }

    @Test
    void anHttpErrorGivesTheStatus() {
        server.expect(requestTo("https://10.0.4.17/mcp")).andRespond(withServerError());

        McpServerHealthResult health = checker.checkHealth(mcp());

        assertThat(health.reachable()).isFalse();
        assertThat(health.errorMessage()).startsWith("HTTP 500");
    }

    @Test
    void aNetworkFailure_isDescribedWithoutTheLibraryText() {
        server.expect(requestTo("https://10.0.4.17/mcp"))
                .andRespond(withException(new ConnectException("Connection refused: 10.0.4.17:443")));

        McpServerHealthResult health = checker.checkHealth(mcp());

        assertThat(health.reachable()).isFalse();
        assertThat(health.errorMessage())
                .isEqualTo("the connection to the MCP server was refused")
                .doesNotContain("10.0.4.17");
    }
}

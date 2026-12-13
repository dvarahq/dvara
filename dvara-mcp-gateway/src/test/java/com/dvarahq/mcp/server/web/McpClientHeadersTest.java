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

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

/** Which of the client's headers are captured so that a server could have them forwarded. */
class McpClientHeadersTest {

    @Test
    void credentialsCookiesAndTheGatewaysOwnHeadersAreNeverCaptured() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer dvara-key");
        request.addHeader("Cookie", "session=1");
        request.addHeader("X-Dvara-Delegated-Authorization", "Bearer user-token");
        request.addHeader("Mcp-Session-Id", "s-1");
        request.addHeader("Host", "gateway");
        request.addHeader("X-Tenant-Id", "t-42");
        request.addHeader("X-Tenant-Id", "second value");

        var captured = McpClientHeaders.capture(request);

        assertThat(captured).containsOnlyKeys("x-tenant-id");
        assertThat(captured.get("x-tenant-id")).isEqualTo("t-42");
    }
}

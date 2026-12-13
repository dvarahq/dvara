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
package com.dvarahq.mcp.core.upstream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * A gateway still starts STDIO servers. This module's tests run without the control-plane marker, as the
 * gateway image does; the control plane's refusal is proved on the control plane's own classpath ({@code
 * The control planeStartsNoStdioServerTest}).
 */
class StdioHostTest {

    @Test
    void aGatewayStartsStdioServers() {
        assertThat(StdioHost.startsStdio()).isTrue();
        assertThatCode(() -> StdioHost.check("files")).doesNotThrowAnyException();
    }

    @Test
    void theRefusalIsFoundUnderAWrapper() {
        StdioHost.StdioRefused refused = new StdioHost.StdioRefused("files");
        RuntimeException wrapped = new RuntimeException("outer", new IllegalStateException("middle", refused));

        assertThat(StdioHost.StdioRefused.find(wrapped)).isSameAs(refused);
        assertThat(StdioHost.StdioRefused.find(new RuntimeException("other"))).isNull();
        assertThat(refused.getMessage()).startsWith(StdioHost.REFUSAL).endsWith("(MCP server 'files')");
    }
}

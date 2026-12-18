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

import com.dvarahq.gateway.core.mcp.McpTransport;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Tool calls and tool sync resolve a server's transport the same way. */
class EffectiveMcpTransportTest {

    @Test
    @SuppressWarnings("deprecation")
    void aMissingTransportAndTheDeprecatedAliasMeanRest() {
        assertThat(EffectiveMcpTransport.of(null)).isEqualTo(McpTransport.REST);
        assertThat(EffectiveMcpTransport.of(McpTransport.HTTP_SSE)).isEqualTo(McpTransport.REST);
    }

    @Test
    @SuppressWarnings("deprecation")
    void everyOtherTransportIsUsedAsStored() {
        for (McpTransport t : McpTransport.values()) {
            if (t != McpTransport.HTTP_SSE) {
                assertThat(EffectiveMcpTransport.of(t)).as("%s", t).isEqualTo(t);
            }
        }
    }
}

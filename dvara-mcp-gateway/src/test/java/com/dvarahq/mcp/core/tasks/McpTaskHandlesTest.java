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
package com.dvarahq.mcp.core.tasks;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The gateway's own task ids. A handle opens only on a gateway with the same secret, only for its workspace,
 * only until it expires, and carries nothing a caller can read.
 */
class McpTaskHandlesTest {

    private static final Instant NOW = Instant.parse("2026-10-07T12:00:00Z");
    private final McpTaskHandles handles = McpTaskHandles.fromAuditSecret("secret-a", Duration.ofDays(7),
            Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void aHandleOpensForItsWorkspaceWithEverythingItWasSealedWith() {
        String sealed = handles.seal("ws-1", "srv", "up-42", "key:k1");

        McpTaskHandles.Opened opened = handles.open(sealed, "ws-1");

        assertThat(opened.problem()).isNull();
        assertThat(opened.handle().serverId()).isEqualTo("srv");
        assertThat(opened.handle().upstreamTaskId()).isEqualTo("up-42");
        assertThat(opened.handle().owner()).isEqualTo("key:k1");
        assertThat(opened.handle().expiresAt()).isEqualTo(NOW.plus(Duration.ofDays(7)));
        assertThat(opened.handle().ref()).isEqualTo(McpTaskHandles.ref("srv", "up-42")).hasSize(16);
    }

    /** The server's id, the workspace and the owner are sealed, not encoded: none can be read from the handle. */
    @Test
    void aHandleRevealsNothingAndIsNeverTheSameTwice() {
        String one = handles.seal("ws-1", "srv", "up-42", "key:k1");
        String two = handles.seal("ws-1", "srv", "up-42", "key:k1");

        assertThat(one).startsWith(McpTaskHandles.PREFIX).isNotEqualTo(two);
        String decoded = new String(Base64.getUrlDecoder().decode(one.substring(McpTaskHandles.PREFIX.length())),
                java.nio.charset.StandardCharsets.ISO_8859_1);
        assertThat(decoded).doesNotContain("up-42").doesNotContain("ws-1").doesNotContain("k1");
    }

    @Test
    void aHandleForAnotherWorkspaceIsNotHonoured() {
        String sealed = handles.seal("ws-1", "srv", "up-42", "key:k1");

        assertThat(handles.open(sealed, "ws-2").problem()).isEqualTo(McpTaskHandles.Problem.OTHER_WORKSPACE);
        assertThat(handles.open(sealed, "ws-2").handle()).isNull();
    }

    @Test
    void aChangedOrForeignHandleIsUnknown() {
        String sealed = handles.seal("ws-1", "srv", "up-42", "key:k1");
        int at = McpTaskHandles.PREFIX.length() + 20;   // inside the sealed bytes, not the last, partial character
        String changed = sealed.substring(0, at) + (sealed.charAt(at) == 'A' ? 'B' : 'A') + sealed.substring(at + 1);
        McpTaskHandles otherGateway = McpTaskHandles.fromAuditSecret("secret-b", Duration.ofDays(7),
                Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat(handles.open(changed, "ws-1").problem()).isEqualTo(McpTaskHandles.Problem.UNKNOWN_TASK);
        assertThat(otherGateway.open(sealed, "ws-1").problem()).isEqualTo(McpTaskHandles.Problem.UNKNOWN_TASK);
        // The server's own id, which a caller might try to guess, is not a handle.
        assertThat(handles.open("up-42", "ws-1").problem()).isEqualTo(McpTaskHandles.Problem.UNKNOWN_TASK);
        assertThat(handles.open(McpTaskHandles.PREFIX + "x".repeat(5000), "ws-1").problem())
                .isEqualTo(McpTaskHandles.Problem.UNKNOWN_TASK);
    }

    @Test
    void aHandlePastItsAgeHasExpired() {
        String sealed = handles.seal("ws-1", "srv", "up-42", "key:k1");
        McpTaskHandles later = McpTaskHandles.fromAuditSecret("secret-a", Duration.ofDays(7),
                Clock.fixed(NOW.plus(Duration.ofDays(7)), ZoneOffset.UTC));

        assertThat(later.open(sealed, "ws-1").problem()).isEqualTo(McpTaskHandles.Problem.EXPIRED);
    }

    @Test
    void withoutTheAuditSecretNoHandleCanBeSealedOrOpened() {
        McpTaskHandles none = McpTaskHandles.fromAuditSecret("  ", null, null);

        assertThat(none.available()).isFalse();
        assertThat(none.open(handles.seal("ws-1", "srv", "up-42", "key:k1"), "ws-1").problem())
                .isEqualTo(McpTaskHandles.Problem.UNKNOWN_TASK);
        assertThatThrownBy(() -> none.seal("ws-1", "srv", "up-42", "key:k1"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("dvara.audit.hmac-secret");
    }
}

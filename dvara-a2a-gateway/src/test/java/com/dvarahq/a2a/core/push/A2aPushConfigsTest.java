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
package com.dvarahq.a2a.core.push;

import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The peer is given a gateway callback; the caller sees its own webhook. */
class A2aPushConfigsTest {

    private final A2aPushCallbacks callbacks = A2aPushCallbacks.fromAuditSecret("test-only-audit-secret-for-configs");
    private final A2aPushProperties properties = new A2aPushProperties();
    private final WorkspaceRepository workspaces = mock(WorkspaceRepository.class);

    private A2aPushConfigs configs() {
        properties.setCallbackBaseUrl("https://gw.example.com/");
        return new A2aPushConfigs(callbacks, properties, workspaces);
    }

    private static Map<String, Object> config() {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("url", "https://hooks.example.com/x");
        cfg.put("token", "client-token");
        cfg.put("authentication", new LinkedHashMap<>(Map.of("schemes", List.of("Bearer"), "credentials", "cred-1")));
        return cfg;
    }

    @Test
    void theWebhookIsSealedIntoAGatewayCallback() {
        A2aPushConfigs configs = configs();
        Map<String, Object> cfg = config();

        A2aPushConfigs.Prepared prepared = configs.prepare("ws-1", "peer", "task-1", cfg);

        assertThat(prepared.governed()).isTrue();
        assertThat(prepared.refused()).isFalse();
        String url = (String) cfg.get("url");
        assertThat(url).startsWith("https://gw.example.com/a2a/peer/push:notify/");
        assertThat(cfg).doesNotContainKey("authentication");
        String sealed = url.substring(url.lastIndexOf('/') + 1);
        assertThat(callbacks.tokenMatches(sealed, (String) cfg.get("token"))).isTrue();
        A2aPushCallbacks.Callback callback = callbacks.open(sealed);
        assertThat(callback.webhookUrl()).isEqualTo("https://hooks.example.com/x");
        assertThat(callback.webhookToken()).isEqualTo("client-token");
        assertThat(callback.credentials()).isEqualTo("cred-1");
        assertThat(callback.schemes()).containsExactly("Bearer");
        assertThat(callback.workspaceId()).isEqualTo("ws-1");
        assertThat(callback.taskId()).isEqualTo("task-1");
        assertThat(url).doesNotContain("hooks.example.com").doesNotContain("cred-1");
    }

    @Test
    void aPeersAnswerIsRestoredToTheWorkspacesWebhook() {
        A2aPushConfigs configs = configs();
        Map<String, Object> cfg = config();
        configs.prepare("ws-1", "peer", "task-1", cfg);
        Map<String, Object> answer = new LinkedHashMap<>(Map.of("result",
                List.of(new LinkedHashMap<>(Map.of("taskId", "task-1", "pushNotificationConfig", cfg)))));

        configs.restore(answer, "ws-1", "peer");

        assertThat(cfg).containsEntry("url", "https://hooks.example.com/x").containsEntry("token", "client-token");
    }

    /** A peer that echoes another workspace's callback does not get that workspace's webhook read out. */
    @Test
    void anotherWorkspacesCallbackIsNotOpened() {
        A2aPushConfigs configs = configs();
        Map<String, Object> cfg = config();
        configs.prepare("ws-other", "peer", "task-1", cfg);
        String callbackUrl = (String) cfg.get("url");

        configs.restore(cfg, "ws-1", "peer");

        assertThat(cfg).containsEntry("url", callbackUrl);
        assertThat(cfg.get("token")).isNotEqualTo("client-token");
    }

    @Test
    void withoutACallbackBaseUrlAPushConfigIsRefused() {
        A2aPushConfigs configs = new A2aPushConfigs(callbacks, properties, workspaces);
        Map<String, Object> cfg = config();

        A2aPushConfigs.Prepared prepared = configs.prepare("ws-1", "peer", "task-1", cfg);

        assertThat(prepared.refused()).isTrue();
        assertThat(prepared.refusal()).contains("a2a.push.callback-base-url").contains("direct");
        assertThat(cfg).containsEntry("url", "https://hooks.example.com/x");
    }

    @Test
    void aWorkspaceThatChoseDirectDeliveryKeepsItsWebhook() {
        Workspace ws = mock(Workspace.class);
        when(ws.governanceSettings()).thenReturn(Map.of(A2aPushConfigs.DELIVERY_KEY, "direct"));
        when(workspaces.findById("ws-1")).thenReturn(Optional.of(ws));
        Map<String, Object> cfg = config();

        A2aPushConfigs.Prepared prepared = configs().prepare("ws-1", "peer", "task-1", cfg);

        assertThat(prepared.governed()).isFalse();
        assertThat(prepared.refused()).isFalse();
        assertThat(cfg).containsEntry("url", "https://hooks.example.com/x").containsKey("authentication");
    }
    /** Direct delivery cannot translate: refused when the caller and the agent speak different versions. */
    @Test
    void directDeliveryAcrossVersionsIsRefused_andAllowedAtOneVersion() {
        Workspace ws = mock(Workspace.class);
        when(ws.governanceSettings()).thenReturn(Map.of(A2aPushConfigs.DELIVERY_KEY, "direct"));
        when(workspaces.findById("ws-1")).thenReturn(Optional.of(ws));

        A2aPushConfigs.Prepared across = configs().prepare("ws-1", "peer", "task-1", config(), "0.3", "1.0");
        assertThat(across.refused()).isTrue();
        assertThat(across.refusal()).startsWith("Direct push delivery cannot translate between A2A 1.0 (the agent) "
                + "and A2A 0.3 (the caller)");

        assertThat(configs().prepare("ws-1", "peer", "task-1", config(), "1.0", "1.0").refused()).isFalse();
    }

    /** A governed callback remembers both versions, so a notification is delivered in the caller's. */
    @Test
    void aGovernedCallbackRemembersTheCallersAndTheAgentsVersions() {
        Map<String, Object> cfg = config();
        configs().prepare("ws-1", "peer", "task-1", cfg, "1.0", "0.3");

        String url = (String) cfg.get("url");
        A2aPushCallbacks.Callback callback = callbacks.open(url.substring(url.lastIndexOf('/') + 1));
        assertThat(callback.callerVersion()).isEqualTo("1.0");
        assertThat(callback.peerVersion()).isEqualTo("0.3");
    }
}

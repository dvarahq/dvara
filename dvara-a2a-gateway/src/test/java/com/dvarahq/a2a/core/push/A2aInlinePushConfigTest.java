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

import com.dvarahq.gateway.core.a2a.A2aEndpointTransport;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A push config inside {@code message/send} or {@code message/stream} used to reach the peer unchecked. It
 * gets what {@code pushConfig:set} gets.
 */
class A2aInlinePushConfigTest {

    private static A2aInlinePushConfig inline(String baseUrl) {
        A2aPushProperties properties = new A2aPushProperties();
        properties.setCallbackBaseUrl(baseUrl);
        return new A2aInlinePushConfig(new A2aPushConfigs(
                A2aPushCallbacks.fromAuditSecret("test-only-secret-inline"), properties, null),
                A2aEndpointTransport.httpsOnly());
    }

    private static A2aRequest send(String webhook) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("message", Map.of("role", "user", "parts", java.util.List.of()));
        params.put("configuration", Map.of("pushNotificationConfig", Map.of("url", webhook, "token", "t")));
        return A2aRequest.builder().workspaceId("ws").targetAgentId("peer").operation("message/send")
                .params(params).build();
    }

    @Test
    @SuppressWarnings("unchecked")
    void theWebhookInAMessageIsReplacedByAGatewayCallback() {
        A2aRequest request = send("https://8.8.8.8/hook");

        assertThat(inline("https://gw.example.com").govern(request)).isEmpty();

        Map<String, Object> push = (Map<String, Object>) ((Map<String, Object>) request.getParams().get("configuration"))
                .get("pushNotificationConfig");
        assertThat((String) push.get("url")).startsWith("https://gw.example.com/a2a/peer/push:notify/");
    }

    @Test
    void aLoopbackOrPlainHttpWebhookInAMessageIsRefused() {
        assertThat(inline("https://gw.example.com").govern(send("https://127.0.0.1/hook")))
                .hasValueSatisfying(r -> assertThat(r.code()).isEqualTo("A2A_PUSH_URL_BLOCKED"));
        assertThat(inline("https://gw.example.com").govern(send("http://8.8.8.8/hook")))
                .hasValueSatisfying(r -> assertThat(r.message()).contains("https"));
    }

    @Test
    void withoutACallbackBaseUrlTheMessageIsRefused() {
        assertThat(inline(null).govern(send("https://8.8.8.8/hook")))
                .hasValueSatisfying(r -> assertThat(r.status()).isEqualTo(503));
    }

    @Test
    void aMessageWithoutAPushConfigIsUntouched() {
        A2aRequest request = A2aRequest.builder().params(Map.of("message", Map.of())).build();
        assertThat(inline(null).govern(request)).isEmpty();
    }
}

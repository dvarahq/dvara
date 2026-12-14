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

import com.dvarahq.a2a.core.A2aErrors;
import com.dvarahq.gateway.core.a2a.A2aEndpointTransport;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.net.EgressUrlValidator;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * A push config sent inside a message: {@code message/send} and {@code message/stream} may carry
 * {@code params.configuration.pushNotificationConfig}, which asks the peer to post the task's updates to a webhook.
 * It went to the peer as it was: unchecked, and around the gateway. It gets what {@code pushConfig:set} gets: the
 * webhook URL is checked (egress and HTTPS), and the peer is given a gateway callback instead.
 *
 * <p>As a chain filter it runs at order 445 on {@code message/send}: after the size check (440), before policy
 * (450). The streaming service calls {@link #govern} at the same step.</p>
 */
public class A2aInlinePushConfig implements A2aFilter {

    public static final String URL_BLOCKED_CODE = "A2A_PUSH_URL_BLOCKED";

    /** Why the message was refused. */
    public record Refusal(int status, String code, String message) {
    }

    private final A2aPushConfigs configs;
    private final A2aEndpointTransport transport;

    public A2aInlinePushConfig(A2aPushConfigs configs, A2aEndpointTransport transport) {
        this.configs = configs;
        this.transport = transport;
    }

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        Optional<Refusal> refused = govern(request);
        if (refused.isPresent()) {
            return A2aErrors.error(refused.get().status(), refused.get().code(), refused.get().message());
        }
        return chain.doFilter(request);
    }

    @Override
    public int order() {
        return 445;
    }

    /** Checks and rewrites the message's push config, if it has one. The request's params are replaced by a copy. */
    @SuppressWarnings("unchecked")
    public Optional<Refusal> govern(A2aRequest request) {
        Map<String, Object> params = request.getParams();
        if (params == null || !(params.get("configuration") instanceof Map<?, ?> configuration)
                || !(configuration.get("pushNotificationConfig") instanceof Map<?, ?> push)) {
            return Optional.empty();
        }
        Object url = push.get("url");
        String value = url instanceof String s ? s : null;
        String blocked = value == null ? "pushNotificationConfig.url is required" : EgressUrlValidator.reject(value);
        if (blocked == null) {
            blocked = transport.rejectCallback(value);
        }
        if (blocked != null) {
            return Optional.of(new Refusal(400, URL_BLOCKED_CODE, "Push-notification webhook URL rejected: " + blocked));
        }
        Map<String, Object> cfg = new LinkedHashMap<>((Map<String, Object>) push);
        String taskId = params.get("message") instanceof Map<?, ?> m && m.get("taskId") instanceof String t ? t : null;
        A2aPushConfigs.Prepared prepared = configs.prepare(request.getWorkspaceId(), request.getTargetAgentId(),
                taskId, cfg, com.dvarahq.a2a.core.wire.A2aWire.callerVersion(request),
                com.dvarahq.a2a.core.wire.A2aWire.peerVersion(request));
        if (prepared.refused()) {
            return Optional.of(new Refusal(503, A2aPushConfigs.NOT_AVAILABLE_CODE, prepared.refusal()));
        }
        Map<String, Object> newConfiguration = new LinkedHashMap<>((Map<String, Object>) configuration);
        newConfiguration.put("pushNotificationConfig", cfg);
        Map<String, Object> newParams = new LinkedHashMap<>(params);
        newParams.put("configuration", newConfiguration);
        request.setParams(newParams);
        return Optional.empty();
    }
}

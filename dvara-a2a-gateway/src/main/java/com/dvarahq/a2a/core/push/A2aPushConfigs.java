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

import com.dvarahq.core.id.Ids;
import com.dvarahq.core.workspace.WorkspaceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Puts the gateway between a peer and a workspace's push-notification webhook.
 *
 * <p>When a push config goes to a peer, the workspace's webhook URL, token and credentials are replaced by a
 * gateway callback URL and a notification token (see {@link A2aPushCallbacks}). When a config comes back from the
 * peer (the answers to {@code set}, {@code get} and {@code list}), the workspace's own URL and token are put back, so
 * the caller sees what it set.</p>
 *
 * <p>A workspace can keep the old, direct delivery with the governance setting {@value #DELIVERY_KEY}{@code =direct}.
 * Its webhook URL is still checked (egress and HTTPS) and forwarded as it is; the peer then posts to it without the
 * gateway, so its notifications are not scanned, audited or recorded.</p>
 */
public class A2aPushConfigs {

    private static final Logger log = LoggerFactory.getLogger(A2aPushConfigs.class);

    /** The workspace governance setting: {@code gateway} (the default) or {@code direct}. */
    public static final String DELIVERY_KEY = "a2a.push.delivery";

    /** A push config refused because governed push is not set up on this gateway. */
    public static final String NOT_AVAILABLE_CODE = "A2A_PUSH_NOT_AVAILABLE";

    /** The path segment of a callback URL: {@code /a2a/{agentId}/push:notify/{sealed}}. */
    public static final String NOTIFY_SEGMENT = "push:notify";

    /** What preparing a push config for the peer decided. */
    public record Prepared(boolean governed, String refusal, String callbackId) {
        public boolean refused() {
            return refusal != null;
        }
    }

    private final A2aPushCallbacks callbacks;
    private final A2aPushProperties properties;
    private final WorkspaceRepository workspaces;

    public A2aPushConfigs(A2aPushCallbacks callbacks, A2aPushProperties properties, WorkspaceRepository workspaces) {
        this.callbacks = callbacks;
        this.properties = properties;
        this.workspaces = workspaces;
    }

    /** True when this gateway can hand out callbacks: it has a key and knows its own public URL. */
    public boolean available() {
        return callbacks != null && baseUrl() != null;
    }

    /** Why governed push is not available, for the refusal and the startup log; null when it is. */
    public String unavailableReason() {
        if (callbacks == null) {
            return "the gateway has no dvara.audit.hmac-secret to seal push callbacks with";
        }
        if (baseUrl() == null) {
            return "a2a.push.callback-base-url (A2A_PUSH_CALLBACK_BASE_URL) is not set, so the gateway cannot give "
                    + "the peer a callback URL";
        }
        return null;
    }

    /** True when the workspace chose direct delivery. A setting that cannot be read means governed. */
    public boolean direct(String workspaceId) {
        if (workspaces == null || workspaceId == null) {
            return false;
        }
        try {
            return workspaces.findById(workspaceId)
                    .map(w -> w.governanceSettings() == null ? null : w.governanceSettings().get(DELIVERY_KEY))
                    .map(v -> "direct".equals(String.valueOf(v).trim().toLowerCase(Locale.ROOT)))
                    .orElse(false);
        } catch (RuntimeException e) {
            log.warn("Could not read {} for workspace {}: {}", DELIVERY_KEY, workspaceId, e.getMessage());
            return false;
        }
    }

    /**
     * Rewrites a push config, in place, so the peer posts to the gateway. The caller has already checked the
     * workspace's webhook URL.
     *
     * @param config the {@code pushNotificationConfig} object, mutable
     */
    public Prepared prepare(String workspaceId, String agentId, String taskId, Map<String, Object> config) {
        return prepare(workspaceId, agentId, taskId, config, null, null);
    }

    /**
     * As {@link #prepare(String, String, String, Map)}, remembering the caller's and the peer's A2A versions
     * in the callback, so a notification is delivered in the version its caller speaks. Direct delivery cannot
     * translate (the peer posts to the webhook itself), so it is refused when the two versions differ.
     */
    public Prepared prepare(String workspaceId, String agentId, String taskId, Map<String, Object> config,
                            String callerVersion, String peerVersion) {
        if (direct(workspaceId)) {
            if (callerVersion != null && peerVersion != null && !callerVersion.equals(peerVersion)) {
                return new Prepared(true, "Direct push delivery cannot translate between A2A " + peerVersion
                        + " (the agent) and A2A " + callerVersion + " (the caller). Set the workspace's "
                        + DELIVERY_KEY + " to governed, or call at A2A " + peerVersion + ".", null);
            }
            return new Prepared(false, null, null);
        }
        String reason = unavailableReason();
        if (reason != null) {
            return new Prepared(true, "Governed push notifications are not available: " + reason + ". Set it, or set "
                    + "the workspace's " + DELIVERY_KEY + " to direct.", null);
        }
        String credentials = null;
        List<String> schemes = List.of();
        if (config.get("authentication") instanceof Map<?, ?> auth) {
            Object c = auth.get("credentials");
            credentials = c == null ? null : c.toString();
            if (auth.get("schemes") instanceof List<?> s) {
                schemes = s.stream().map(String::valueOf).toList();
            }
        }
        String id = Ids.newId();
        Object token = config.get("token");
        String sealed = callbacks.seal(new A2aPushCallbacks.Callback(id, workspaceId, agentId, taskId,
                String.valueOf(config.get("url")), token == null ? null : token.toString(), credentials, schemes,
                Instant.now().plus(Duration.ofHours(Math.max(1, properties.getCallbackTtlHours()))),
                callerVersion, peerVersion));
        config.put("url", callbackUrl(agentId, sealed));
        config.put("token", callbacks.peerToken(sealed));
        config.remove("authentication");   // the peer authenticates to the gateway with the token
        return new Prepared(true, null, id);
    }

    /**
     * Puts the workspace's own webhook URL and token back into every push config in a peer's answer. Credentials are
     * never echoed back. Only a callback sealed for this workspace and agent is opened: a peer that serves several
     * workspaces could otherwise echo another workspace's callback and have its webhook and token read out.
     */
    public void restore(Object node, String workspaceId, String agentId) {
        restoreNode(node, workspaceId, agentId);
    }

    @SuppressWarnings("unchecked")
    private void restoreNode(Object node, String workspaceId, String agentId) {
        if (callbacks == null || baseUrl() == null) {
            return;
        }
        if (node instanceof Map<?, ?> map) {
            if (map.get("url") instanceof String url) {
                String sealed = sealedFrom(url);
                A2aPushCallbacks.Callback callback = sealed == null ? null : callbacks.open(sealed);
                if (callback != null && java.util.Objects.equals(callback.workspaceId(), workspaceId)
                        && java.util.Objects.equals(callback.agentId(), agentId)) {
                    Map<String, Object> m = (Map<String, Object>) map;
                    m.put("url", callback.webhookUrl());
                    if (callback.webhookToken() != null) {
                        m.put("token", callback.webhookToken());
                    } else {
                        m.remove("token");
                    }
                }
            }
            for (Object v : map.values()) {
                restoreNode(v, workspaceId, agentId);
            }
        } else if (node instanceof List<?> list) {
            for (Object v : list) {
                restoreNode(v, workspaceId, agentId);
            }
        }
    }

    /** The callback URL for a sealed callback. */
    public String callbackUrl(String agentId, String sealed) {
        return baseUrl() + "/a2a/" + URLEncoder.encode(agentId, StandardCharsets.UTF_8) + "/" + NOTIFY_SEGMENT + "/"
                + sealed;
    }

    private String sealedFrom(String url) {
        String base = baseUrl();
        String marker = "/" + NOTIFY_SEGMENT + "/";
        int at = url.indexOf(marker);
        if (base == null || !url.startsWith(base + "/a2a/") || at < 0) {
            return null;
        }
        return url.substring(at + marker.length());
    }

    private String baseUrl() {
        String base = properties.getCallbackBaseUrl();
        if (base == null || base.isBlank()) {
            return null;
        }
        base = base.trim();
        return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }
}

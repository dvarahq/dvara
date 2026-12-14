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
package com.dvarahq.a2a.server.web;

import com.dvarahq.a2a.core.A2aDiscoveryProperties;
import com.dvarahq.a2a.core.A2aDoorwayControls;
import com.dvarahq.a2a.core.audit.A2aAuditEvents;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.apikey.PlaneApiKeyScope;
import com.dvarahq.gateway.core.auth.NarrowScopes;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The A2A agents a caller may use, as an ARD static manifest: {@code GET /a2a/.well-known/ard.json}.
 * Experimental and off by default ({@code a2a.discovery.ard.enabled}); off, the path is 404.
 *
 * <p>A static manifest only: no {@code POST /search}, no federation. ARD requires search of a registry, so the gateway
 * does not claim to be one; any ARD consumer reads a manifest.
 *
 * <p><b>Who may read it.</b> The caller is checked by the A2A chain's own auth step, through
 * {@link A2aDoorwayControls}, as on every other A2A doorway: a DVARA API key, a control-plane service token or a
 * configured identity provider's service client. A refused credential (unknown, revoked, expired, another audience,
 * no workspace) is {@code 401 A2A_AUTH_*}; a suspended workspace is {@code 403 A2A_WORKSPACE_SUSPENDED}, recorded as
 * on the other doorways. The manifest keeps no check of its own beside the scope rule below.
 *
 * <p><b>Scopes.</b> The credential must hold {@code a2a:read} or plain {@code a2a:send}, else
 * {@code 403 A2A_SCOPE_DENIED}: it may use no agent, so it is shown none. An API key with no scopes is unrestricted, as
 * everywhere. A service token is read by its own scopes, not its stand-in key's: a token with no scope, or one narrowed
 * to some agents ({@code a2a:send:<agent>}) without {@code a2a:read}, reads nothing. A token that also carries narrow
 * {@code a2a:send:<agent>} scopes is shown only those agents.
 *
 * <p><b>What it lists.</b> The ACTIVE agents of the caller's own workspace (the API key's, or the one the service token
 * names), from the config bundle, and nothing of any other workspace. A per-hop policy may still refuse a listed agent.
 * Each read is recorded as {@value A2aAuditEvents#ARD_MANIFEST_READ}.
 */
@RestController
public class A2aArdController {

    private static final Logger log = LoggerFactory.getLogger(A2aArdController.class);

    static final String PATH = "/a2a/.well-known/ard.json";

    private final ObjectProvider<A2aDiscoveryProperties> properties;
    private final ObjectProvider<A2aDoorwayControls> doorwayControls;
    private final ObjectProvider<A2aAgentRepository> agents;
    private final ObjectProvider<A2aAuditWriter> auditWriter;

    public A2aArdController(ObjectProvider<A2aDiscoveryProperties> properties,
                            ObjectProvider<A2aDoorwayControls> doorwayControls,
                            ObjectProvider<A2aAgentRepository> agents,
                            ObjectProvider<A2aAuditWriter> auditWriter) {
        this.properties = properties;
        this.doorwayControls = doorwayControls;
        this.agents = agents;
        this.auditWriter = auditWriter;
    }

    @GetMapping(PATH)
    public ResponseEntity<Map<String, Object>> manifest(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            HttpServletRequest request) {
        A2aDiscoveryProperties config = properties.getIfAvailable();
        if (config == null || config.getArd() == null || !config.getArd().isEnabled()) {
            return ResponseEntity.notFound().build();
        }
        A2aRequest caller = authorize(authorization, request);
        String workspaceId = caller.getWorkspaceId();
        String publisher = A2aArdManifest.publisher(config.getArd().getPublisher());

        A2aAgentRepository repository = agents.getIfAvailable();
        List<String> tokenScopes = caller.getCallerScopes();
        List<A2aAgent> listed = repository == null ? List.of() : repository.findByWorkspaceId(workspaceId).stream()
                .filter(a -> a != null && a.getAgentId() != null && workspaceId.equals(a.getWorkspaceId()))
                .filter(a -> a.getStatus() == A2aAgentStatus.ACTIVE)
                // A service token narrowed to some agents is shown only those, as tools/list shows only its tools.
                .filter(a -> tokenScopes == null || NarrowScopes.allowsAgent(tokenScopes, a.getAgentId()))
                .sorted(Comparator.comparing(A2aAgent::getAgentId))
                .toList();
        List<Map<String, Object>> entries = listed.stream()
                .map(a -> A2aArdManifest.entry(a, publisher, cardUrl(a.getAgentId())))
                .toList();
        recordRead(caller, entries.size());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("entries", entries);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                // Built for one caller's workspace and key: never shared, and not kept.
                .cacheControl(CacheControl.noStore().cachePrivate())
                .header(HttpHeaders.VARY, HttpHeaders.AUTHORIZATION)
                .body(body);
    }

    /**
     * The caller, through the chain's auth step: its workspace, name, key id and, for a service token, its
     * scopes and calling agent. Throws the A2A plane's refusals, which its exception advice answers.
     */
    private A2aRequest authorize(String authorization, HttpServletRequest http) {
        A2aDoorwayControls controls = doorwayControls.getIfAvailable();
        if (controls == null) {
            throw new GatewayException("A2A_NOT_AVAILABLE", "The A2A plane is not available");
        }
        A2aRequest probe = A2aRequest.builder().principal(bearer(authorization))
                .traceId(http.getAttribute(A2aTraceIdFilter.ATTR) instanceof String t ? t : null)
                .build();
        http.setAttribute(A2aAccessLogFilter.ATTR_REQUEST, probe);   // the access log names the workspace
        controls.authenticate(probe).ifPresent(A2aDoorwayControls::refuse);

        String workspaceId = probe.getWorkspaceId();
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new GatewayException("A2A_AUTH_INVALID", "Invalid API key");
        }
        if (!mayUseAnAgent(probe)) {
            throw new GatewayException("A2A_SCOPE_DENIED", "This credential's scopes cover no A2A operation, so it "
                    + "may use no agent; listing needs a2a:read or a2a:send.");
        }
        return probe;
    }

    /**
     * {@code a2a:read} or plain {@code a2a:send}. A service token by its own scopes: its stand-in key adds plain
     * {@code a2a:send} for narrow ones, which would let a token for one agent read the whole list.
     */
    static boolean mayUseAnAgent(A2aRequest caller) {
        List<String> scopes = caller.getCallerScopes() != null
                ? (caller.getCallerScopes().isEmpty() ? List.of("none") : caller.getCallerScopes())
                : caller.getKeyScopes();
        return PlaneApiKeyScope.permits(scopes, Optional.of(PlaneApiKeyScope.A2A_READ))
                || PlaneApiKeyScope.permits(scopes, Optional.of(PlaneApiKeyScope.A2A_SEND));
    }

    /** {@value A2aAuditEvents#ARD_MANIFEST_READ}. Best-effort: the answer does not depend on it. */
    private void recordRead(A2aRequest caller, int entryCount) {
        A2aAuditWriter writer = auditWriter.getIfAvailable();
        if (writer == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("principal", caller.getPrincipal());
            payload.put("api_key_id", caller.getApiKeyId());
            payload.put("auth_method", caller.getCallerScopes() != null ? "service" : "api_key");
            if (caller.getCallingAgent() != null) {
                payload.put("calling_agent", caller.getCallingAgent());
            }
            payload.put("entry_count", entryCount);
            payload.put("trace_id", caller.getTraceId());
            writer.write(new AuditEvent(Ids.newId(), Instant.now(), caller.getWorkspaceId(),
                    A2aAuditEvents.ARD_MANIFEST_READ, payload));
        } catch (Exception e) {
            log.warn("Failed to write {} audit event: {}", A2aAuditEvents.ARD_MANIFEST_READ, e.getMessage());
        }
    }

    private static String cardUrl(String agentId) {
        return ServletUriComponentsBuilder.fromCurrentContextPath()
                .path("/a2a/{agentId}/.well-known/agent-card.json").buildAndExpand(agentId).encode().toUriString();
    }

    private static String bearer(String authorization) {
        if (authorization != null && authorization.startsWith("Bearer ")) {
            return authorization.substring(7);
        }
        return authorization;
    }
}

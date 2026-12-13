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

import com.dvarahq.mcp.core.auth.McpCallerAuthenticator;
import com.dvarahq.mcp.core.auth.McpOAuthProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OAuth 2.0 Protected Resource Metadata (RFC 9728) for the MCP plane. MCP 2026-07-28:
 * <i>"MCP servers MUST implement OAuth 2.0 Protected Resource Metadata"</i>, and the document
 * <i>"MUST include the {@code authorization_servers} field containing at least one authorization
 * server."</i>
 *
 * <p>Served at both locations a client probes: the path-inserted URI for the configured resource
 * ({@code /.well-known/oauth-protected-resource/mcp} for {@code https://host/mcp}) and the root
 * ({@code /.well-known/oauth-protected-resource}). The 401 challenge names the first. Any other path
 * under the prefix, and everything when {@code dvara.mcp-gateway.oauth.enabled} is off, is 404: a
 * gateway that accepts no tokens has no authorization server to advertise.</p>
 *
 * <p>Unauthenticated by design — a client reads it before it has a token.</p>
 */
@RestController
public class ProtectedResourceMetadataController {

    private final org.springframework.beans.factory.ObjectProvider<McpCallerAuthenticator> authenticator;

    /**
     * An {@code ObjectProvider}: a context without the MCP plane's authenticator (a web slice, a control
     * plane) still builds, and serves no metadata.
     */
    @org.springframework.beans.factory.annotation.Autowired
    public ProtectedResourceMetadataController(
            org.springframework.beans.factory.ObjectProvider<McpCallerAuthenticator> authenticator) {
        this.authenticator = authenticator;
    }

    /** For tests and hand wiring. */
    public ProtectedResourceMetadataController(McpCallerAuthenticator authenticator) {
        this(new org.springframework.beans.factory.support.StaticListableBeanFactory(
                java.util.Map.of("mcpCallerAuthenticator", authenticator)).getBeanProvider(McpCallerAuthenticator.class));
    }

    @GetMapping({McpCallerAuthenticator.WELL_KNOWN_PREFIX, McpCallerAuthenticator.WELL_KNOWN_PREFIX + "/**"})
    public ResponseEntity<Map<String, Object>> metadata(HttpServletRequest request) {
        McpCallerAuthenticator available = authenticator.getIfAvailable();
        var oauth = available == null ? java.util.Optional.<McpOAuthProperties>empty() : available.oauthProperties();
        if (oauth.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        McpOAuthProperties properties = oauth.get();
        String suffix = request.getRequestURI().substring(
                request.getContextPath().length() + McpCallerAuthenticator.WELL_KNOWN_PREFIX.length());
        if (suffix.endsWith("/")) {
            suffix = suffix.substring(0, suffix.length() - 1);
        }
        String resourcePath = URI.create(properties.getResource().trim()).getRawPath();
        if (resourcePath == null || resourcePath.equals("/")) {
            resourcePath = "";
        }
        if (!suffix.isEmpty() && !suffix.equals(resourcePath)) {
            return ResponseEntity.notFound().build();
        }

        // The environment's issuers and those set in the control plane. RFC 9728 needs at least one; until a
        // provider is set there is nothing a client could sign in with, so there is no document.
        List<String> issuers = available.authorizationServers();
        if (issuers.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("resource", properties.getResource().trim());
        body.put("authorization_servers", issuers);
        if (properties.getScopesSupported() != null && !properties.getScopesSupported().isEmpty()) {
            body.put("scopes_supported", List.copyOf(properties.getScopesSupported()));
        }
        // OAuth 2.1 §5.1.1 / MCP Token Requirements: the Authorization header, and nothing else.
        body.put("bearer_methods_supported", List.of("header"));
        if (properties.getResourceName() != null && !properties.getResourceName().isBlank()) {
            body.put("resource_name", properties.getResourceName());
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePublic())
                .body(body);
    }
}

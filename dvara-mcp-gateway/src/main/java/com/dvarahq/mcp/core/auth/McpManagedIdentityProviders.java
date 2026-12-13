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
package com.dvarahq.mcp.core.auth;

import com.dvarahq.gateway.core.mcp.signin.McpIdentityProvider;
import com.dvarahq.gateway.core.mcp.signin.McpSignInSettings;
import com.dvarahq.gateway.core.mcp.signin.McpSignInSettingsRepository;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;

/**
 * The identity providers set on the control plane's MCP sign-in page, as the token validator reads issuers. The
 * settings come from the config bundle, so every call sees the latest bundle; the conversion is redone only when the
 * settings change.
 *
 * <p>Only enabled providers are offered. A provider whose issuer the gateway's environment also names is left to the
 * environment's settings: the validator asks the environment first.</p>
 */
public class McpManagedIdentityProviders {

    private final McpSignInSettingsRepository repository;
    private volatile Converted converted = new Converted(null, List.of());

    public McpManagedIdentityProviders(McpSignInSettingsRepository repository) {
        this.repository = repository;
    }

    /** The settings now. Never null. */
    public McpSignInSettings settings() {
        McpSignInSettings settings = repository.current().settings();
        return settings == null ? McpSignInSettings.NONE : settings;
    }

    /** The enabled provider with exactly this issuer. */
    public Optional<McpIdentityProvider> provider(String issuer) {
        return settings().byIssuer(issuer);
    }

    /** The enabled providers as the validator's authorization servers. */
    public List<McpOAuthProperties.AuthorizationServer> authorizationServers() {
        McpSignInSettings settings = settings();
        Converted held = converted;
        if (held.settings() == settings) {
            return held.servers();
        }
        List<McpOAuthProperties.AuthorizationServer> servers = new ArrayList<>();
        for (McpIdentityProvider provider : settings.providers()) {
            if (provider.enabled() && provider.issuer() != null) {
                servers.add(toServer(provider));
            }
        }
        Converted next = new Converted(settings, List.copyOf(servers));
        converted = next;
        return next.servers();
    }

    static McpOAuthProperties.AuthorizationServer toServer(McpIdentityProvider provider) {
        McpOAuthProperties.AuthorizationServer server = new McpOAuthProperties.AuthorizationServer();
        server.setIssuer(provider.issuer());
        server.setJwkSetUri(provider.jwkSetUri());
        server.setWorkspace(provider.workspace());
        server.setAudiences(new ArrayList<>(provider.audiences()));
        server.setScopeClaims(new ArrayList<>(provider.effectiveScopeClaims()));
        server.setScopeMappings(new LinkedHashMap<>(provider.scopeMappings()));
        server.setWorkspaceClaim(provider.effectiveWorkspaceClaim());
        return server;
    }

    private record Converted(McpSignInSettings settings, List<McpOAuthProperties.AuthorizationServer> servers) {
    }
}

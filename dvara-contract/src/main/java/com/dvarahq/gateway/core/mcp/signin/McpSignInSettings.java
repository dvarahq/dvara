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
package com.dvarahq.gateway.core.mcp.signin;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The MCP sign-in settings set in the control plane, install-wide: the identity providers whose tokens the MCP plane
 * accepts and the address of the consent page.
 *
 * @param providers       in the order the page lists them
 * @param consentPageUrl  the address users reach the control plane on, such as {@code https://control.example.com}; a
 *                        consent link is this plus {@code /mcp-consent}. Needed only when a provider asks for consent.
 */
public record McpSignInSettings(List<McpIdentityProvider> providers, String consentPageUrl) {

    public static final McpSignInSettings NONE = new McpSignInSettings(List.of(), null);

    /** The path of the consent page on the control plane. */
    public static final String CONSENT_PATH = "/mcp-consent";

    public McpSignInSettings {
        providers = providers == null ? List.of() : List.copyOf(providers);
        consentPageUrl = consentPageUrl == null || consentPageUrl.isBlank() ? null : stripSlash(consentPageUrl.trim());
    }

    public boolean isEmpty() {
        return providers.isEmpty() && consentPageUrl == null;
    }

    public Optional<McpIdentityProvider> provider(String id) {
        return providers.stream().filter(p -> p.id() != null && p.id().equals(id)).findFirst();
    }

    /** The enabled provider whose issuer is exactly {@code issuer}. */
    public Optional<McpIdentityProvider> byIssuer(String issuer) {
        if (issuer == null) {
            return Optional.empty();
        }
        return providers.stream().filter(McpIdentityProvider::enabled).filter(p -> issuer.equals(p.issuer())).findFirst();
    }

    /** These settings with {@code provider} added, or put in place of the one with id {@code replacing}. */
    public McpSignInSettings with(McpIdentityProvider provider, String replacing) {
        List<McpIdentityProvider> next = new ArrayList<>();
        boolean placed = false;
        for (McpIdentityProvider p : providers) {
            if (replacing != null && replacing.equals(p.id())) {
                next.add(provider);
                placed = true;
            } else {
                next.add(p);
            }
        }
        if (!placed) {
            next.add(provider);
        }
        return new McpSignInSettings(next, consentPageUrl);
    }

    public McpSignInSettings without(String id) {
        return new McpSignInSettings(providers.stream().filter(p -> !p.id().equals(id)).toList(), consentPageUrl);
    }

    public McpSignInSettings withConsentPageUrl(String url) {
        return new McpSignInSettings(providers, url);
    }

    /** The consent link for one request. Null when no consent page address is set. */
    public String consentLink(McpIdentityProvider provider, String clientId, String workspaceId, String serverId,
                              String tool) {
        if (consentPageUrl == null) {
            return null;
        }
        Map<String, String> query = new LinkedHashMap<>();
        query.put("provider", provider.id());
        query.put("client_id", clientId);
        query.put("workspace", workspaceId);
        query.put("server", serverId);
        if (tool != null) {
            query.put("tool", tool);
        }
        StringBuilder link = new StringBuilder(consentPageUrl).append(CONSENT_PATH);
        char sep = '?';
        for (Map.Entry<String, String> e : query.entrySet()) {
            link.append(sep).append(e.getKey()).append('=')
                    .append(java.net.URLEncoder.encode(e.getValue(), java.nio.charset.StandardCharsets.UTF_8));
            sep = '&';
        }
        return link.toString();
    }

    /** Every provider's problems, and the settings' own: ids and issuers unique, a consent page when consent is on. */
    public List<McpSignInProblem> problems() {
        List<McpSignInProblem> p = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        Set<String> issuers = new HashSet<>();
        for (McpIdentityProvider provider : providers) {
            p.addAll(provider.problems());
            if (provider.id() != null && !ids.add(provider.id())) {
                p.add(new McpSignInProblem("id", "Another provider has the ID " + provider.id() + "."));
            }
            if (provider.issuer() != null && !issuers.add(provider.issuer())) {
                p.add(new McpSignInProblem("issuer", "Another provider has the issuer " + provider.issuer() + "."));
            }
            if (provider.consentRequired() && consentPageUrl == null) {
                p.add(new McpSignInProblem("consentRequired", "Set the consent page address first: the gateway "
                        + "sends users there to allow a client."));
            }
        }
        if (consentPageUrl != null) {
            String problem = McpIdentityProvider.urlProblem(consentPageUrl, true, false);
            if (problem != null) {
                p.add(new McpSignInProblem("consentPageUrl", "The consent page address " + problem));
            }
        }
        return p;
    }

    private static String stripSlash(String s) {
        String out = s;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }
}

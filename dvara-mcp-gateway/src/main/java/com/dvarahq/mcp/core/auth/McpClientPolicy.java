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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Decides whether the OAuth client a token was issued to may call the MCP plane.
 *
 * <ol>
 *   <li>An allow-list, when configured, is the whole answer: a listed client is accepted (a pre-registered id
 *       or a published metadata document), an unlisted one refused.</li>
 *   <li>Without one, a Client ID Metadata Document client is accepted: its identity is one its owner published
 *       at an https URL, and the authorization server checked it.</li>
 *   <li>Anything else is presumed dynamically registered, which MCP 2026-07-28 deprecates. It is refused when
 *       {@code require-metadata-document} is on or {@code dcr-sunset} has passed, and otherwise accepted, logged
 *       once per client as deprecated, and marked deprecated on every call's audit record.</li>
 * </ol>
 */
public class McpClientPolicy {

    private static final Logger log = LoggerFactory.getLogger(McpClientPolicy.class);
    private static final int MAX_WARNED = 10_000;

    public sealed interface Decision {
    }

    public record Accepted(McpClientIdentity client) implements Decision {
    }

    public record Refused(String code, String message, McpClientIdentity client) implements Decision {
    }

    private final McpOAuthProperties.Clients settings;
    private final Clock clock;
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    public McpClientPolicy(McpOAuthProperties.Clients settings) {
        this(settings, Clock.systemUTC());
    }

    McpClientPolicy(McpOAuthProperties.Clients settings, Clock clock) {
        this.settings = settings != null ? settings : new McpOAuthProperties.Clients();
        this.clock = clock;
    }

    public Decision evaluate(String clientId) {
        McpClientIdentity.Registration registration = McpClientIdentity.classify(clientId);
        List<String> allowed = settings.getAllowed();
        if (allowed != null && !allowed.isEmpty()) {
            if (clientId != null && allowed.stream().anyMatch(entry -> matches(entry, clientId))) {
                return new Accepted(new McpClientIdentity(clientId, registration, true, false));
            }
            return new Refused("MCP_CLIENT_NOT_ALLOWED", clientId == null
                    ? "The access token names no OAuth client, and this gateway accepts only the clients it lists"
                    : "OAuth client " + clientId + " is not one this gateway accepts",
                    new McpClientIdentity(clientId, registration, false, false));
        }
        if (registration == McpClientIdentity.Registration.METADATA_DOCUMENT) {
            return new Accepted(new McpClientIdentity(clientId, registration, false, false));
        }

        McpClientIdentity deprecated = new McpClientIdentity(clientId, registration, false, true);
        LocalDate sunset = settings.getDcrSunset();
        if (settings.isRequireMetadataDocument()
                || (sunset != null && LocalDate.now(clock).isAfter(sunset))) {
            return new Refused("MCP_CLIENT_REGISTRATION_DEPRECATED",
                    "Dynamically registered OAuth clients are no longer accepted; use a Client ID Metadata "
                            + "Document client, or ask an administrator to list this client", deprecated);
        }
        String key = clientId == null ? "<none>" : clientId;
        if (warned.size() < MAX_WARNED && warned.add(key)) {
            log.warn("MCP OAuth client {} is not a Client ID Metadata Document and is not listed in "
                            + "dvara.mcp-gateway.oauth.clients.allowed, so it is presumed dynamically registered. "
                            + "MCP 2026-07-28 deprecates Dynamic Client Registration; {}",
                    key, sunset != null ? "it will be refused after " + sunset
                            : "set dvara.mcp-gateway.oauth.clients.dcr-sunset to record when it will be refused");
        }
        return new Accepted(deprecated);
    }

    /** Exact match, or for an https entry ending in "/", a metadata document under that path on that host. */
    static boolean matches(String entry, String clientId) {
        if (entry.equals(clientId)) {
            return true;
        }
        if (!entry.endsWith("/") || !McpClientIdentity.isMetadataDocumentUrl(clientId)) {
            return false;
        }
        try {
            URI prefix = URI.create(entry);
            URI client = URI.create(clientId);
            return "https".equals(prefix.getScheme())
                    && prefix.getRawAuthority() != null
                    && prefix.getRawAuthority().toLowerCase(Locale.ROOT)
                            .equals(client.getRawAuthority().toLowerCase(Locale.ROOT))
                    && client.getRawPath().startsWith(prefix.getRawPath())
                    && client.getRawPath().length() > prefix.getRawPath().length()
                    // No climbing out of the prefix.
                    && !client.getRawPath().contains("/../") && !client.getRawPath().contains("%2e")
                    && !client.getRawPath().contains("%2E");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}

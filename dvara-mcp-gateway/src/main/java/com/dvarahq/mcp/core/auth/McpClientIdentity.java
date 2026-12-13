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

import java.net.URI;
import java.util.Locale;

/**
 * The OAuth client an MCP access token was issued to, and how that client came to have its identifier
 * (MCP 2026-07-28 <i>Client Registration</i>).
 *
 * <p>MCP 2026-07-28 deprecates Dynamic Client Registration in favour of Client ID Metadata Documents: a
 * client whose {@code client_id} is an https URL serving its own metadata. The gateway sees only the token,
 * so it classifies by the identifier's shape:</p>
 * <ul>
 *   <li>{@link Registration#METADATA_DOCUMENT} — an https URL with a path, which is the form the
 *       specification requires of a CIMD {@code client_id}. The authorization server fetched and checked
 *       the document before issuing the token; the identity is one its owner published.</li>
 *   <li>{@link Registration#REGISTERED} — anything else: pre-registered with the authorization server, or
 *       dynamically registered. The two cannot be told apart from a token. An operator names the
 *       pre-registered ones in {@code clients.allowed}; the rest are presumed dynamic, and deprecated.</li>
 *   <li>{@link Registration#NONE} — the token names no client.</li>
 * </ul>
 *
 * @param clientId     the identifier, from {@code client_id}, {@code azp}, {@code cid} or {@code appid}
 * @param registration how it was obtained, as far as its shape says
 * @param allowListed  whether {@code dvara.mcp-gateway.oauth.clients.allowed} names it
 * @param deprecated   accepted through the DCR deprecation window, not by a published identity or allow-list
 */
public record McpClientIdentity(String clientId, Registration registration, boolean allowListed, boolean deprecated) {

    public enum Registration {
        METADATA_DOCUMENT,
        REGISTERED,
        NONE;

        /** The value recorded in audit events and offered to policy. */
        public String value() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public static Registration classify(String clientId) {
        if (clientId == null || clientId.isBlank()) {
            return Registration.NONE;
        }
        return isMetadataDocumentUrl(clientId) ? Registration.METADATA_DOCUMENT : Registration.REGISTERED;
    }

    /**
     * The shape MCP 2026-07-28 requires of a CIMD {@code client_id}: <i>"MUST use the "https" scheme and
     * contain a path component"</i>. No fragment, no user info (draft-ietf-oauth-client-id-metadata-document).
     */
    static boolean isMetadataDocumentUrl(String clientId) {
        try {
            URI uri = URI.create(clientId);
            return "https".equals(uri.getScheme()) && uri.getHost() != null && uri.getRawUserInfo() == null
                    && uri.getRawFragment() == null && uri.getRawPath() != null
                    && !uri.getRawPath().isEmpty() && !uri.getRawPath().equals("/");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}

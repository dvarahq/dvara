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
package com.dvarahq.gateway.core.mcp;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * How the gateway authenticates to an MCP server beyond a bearer token: where the credential goes, the extra
 * headers sent with it, and which of the calling client's own headers are passed on.
 *
 * <p>Holds no secret. A secret header holds a credential reference ({@link McpUpstreamHeader.Kind#SECRET}). The rules
 * every part must follow are in {@link McpUpstreamAuthRules}; the control plane applies them when the server is saved or
 * imported, and the gateway again before each call. Null on a server means a bearer token and nothing else, as before.
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class McpUpstreamAuth {

    /** Where the credential goes. Null is {@link McpCredentialPlacement#BEARER}. */
    private McpCredentialPlacement placement;

    /** {@link McpCredentialPlacement#HEADER}: the header the credential goes in, such as {@code X-API-Key}. */
    private String headerName;

    /**
     * {@link McpCredentialPlacement#HEADER}: a word put before the credential, such as {@code Token} for
     * {@code Authorization: Token <credential>}. Null sends the credential alone.
     */
    private String scheme;

    /** Headers sent on every request: literals, secret references and per-caller templates. */
    private List<McpUpstreamHeader> headers;

    /**
     * The calling client's headers passed on to the server, by name. Empty passes none, which is the default. Never
     * {@code Authorization}, a cookie, a hop-by-hop header or one the gateway sets itself.
     */
    private List<String> forwardHeaders;

    /**
     * obtain the credential from a token endpoint with the OAuth 2.0 client credentials grant, instead of a
     * stored one; or (a DELEGATED server) exchange the caller's token for one (RFC 8693). The token goes where
     * {@link #placement} says. A server with this set has no stored credential, so a token that cannot be obtained
     * refuses the call; nothing else is sent in its place.
     */
    private com.dvarahq.gateway.core.oauth.UpstreamOAuth oauth;

    /**
     * sign every request with AWS Signature Version 4 instead of sending a credential header. The server's
     * credential reference names the access key (or, when an operator allows it, the gateway signs with its own AWS
     * identity). A request that cannot be signed is refused; it is never sent unsigned.
     */
    private com.dvarahq.gateway.core.aws.UpstreamSigV4 sigv4;

    /**
     * Set when a gateway could not read this from its config bundle. The server is then refused rather than called
     * without the headers it needs. Never stored or serialized.
     */
    @JsonIgnore
    private boolean unreadable;

    /** Whether this asks for nothing beyond the default bearer token. */
    @JsonIgnore
    public boolean isEmpty() {
        return !unreadable && (placement == null || placement == McpCredentialPlacement.BEARER)
                && blank(headerName) && blank(scheme)
                && (headers == null || headers.isEmpty()) && (forwardHeaders == null || forwardHeaders.isEmpty())
                && !hasOAuth() && !hasSigV4();
    }

    /** whether requests are signed with SigV4. */
    @JsonIgnore
    public boolean hasSigV4() {
        return sigv4 != null && !sigv4.isEmpty();
    }

    /** whether the credential comes from a token endpoint. */
    @JsonIgnore
    public boolean hasOAuth() {
        return oauth != null && !oauth.isEmpty();
    }

    /** whether the credential is the caller's token exchanged at a token endpoint (RFC 8693). */
    @JsonIgnore
    public boolean hasTokenExchange() {
        return hasOAuth() && oauth.isTokenExchange();
    }

    /** The placement in force: {@link McpCredentialPlacement#BEARER} when none is set. */
    @JsonIgnore
    public McpCredentialPlacement effectivePlacement() {
        return placement != null ? placement : McpCredentialPlacement.BEARER;
    }

    /** Whether any header depends on the caller: a template, or a forwarded client header. */
    @JsonIgnore
    public boolean isPerCaller() {
        return (forwardHeaders != null && !forwardHeaders.isEmpty())
                || (headers != null && headers.stream().anyMatch(h -> h != null
                        && h.getKind() == McpUpstreamHeader.Kind.TEMPLATE));
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}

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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Finds an authorization server's keys from its metadata, the way MCP 2026-07-28 requires a client
 * to find them (<i>Authorization Server Discovery</i>), and refuses metadata a client would refuse.
 *
 * <ul>
 *   <li>Well-known URIs are tried in the specification's order: RFC 8414 with path insertion, then
 *       OpenID Connect Discovery with path insertion, then OpenID path appending (for an issuer with a
 *       path); RFC 8414 then OpenID (for one without).</li>
 *   <li>The document's {@code issuer} must be <em>identical</em> to the issuer used to build the URL
 *       (RFC 8414 §3.3). A document that names another issuer is not used, and discovery stops: that
 *       is the signature of a mix-up attempt or a misconfigured proxy, and falling through to the next
 *       URL would hide it.</li>
 *   <li>With {@code requirePkce}, {@code code_challenge_methods_supported} must list {@code S256}. An
 *       MCP client must refuse a server that does not, so advertising one would only move the failure
 *       into every client.</li>
 * </ul>
 */
public class AuthorizationServerMetadataResolver {

    /** Fetches a JSON document; empty when the URL answers anything but 200. */
    @FunctionalInterface
    public interface Fetcher {
        Optional<Map<String, Object>> fetch(URI uri) throws IOException;
    }

    /** What discovery found. */
    public record Metadata(String issuer, URI jwksUri, URI documentUri) {
    }

    /** Discovery failed; the message names the issuer and the reason, never a token. */
    public static class DiscoveryException extends RuntimeException {
        public DiscoveryException(String message) {
            super(message);
        }
    }

    private final Fetcher fetcher;
    private final boolean requirePkce;

    public AuthorizationServerMetadataResolver(Fetcher fetcher, boolean requirePkce) {
        this.fetcher = fetcher;
        this.requirePkce = requirePkce;
    }

    /** A resolver that fetches over HTTP, following no redirects. */
    public static AuthorizationServerMetadataResolver http(Duration timeout, boolean requirePkce) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        ObjectMapper mapper = new ObjectMapper();
        Fetcher fetcher = uri -> {
            HttpRequest request = HttpRequest.newBuilder(uri).timeout(timeout)
                    .header("Accept", "application/json").GET().build();
            try {
                HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
                if (response.statusCode() != 200) {
                    return Optional.empty();
                }
                return Optional.of(mapper.readValue(response.body(), new TypeReference<Map<String, Object>>() { }));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted fetching " + uri, e);
            }
        };
        return new AuthorizationServerMetadataResolver(fetcher, requirePkce);
    }

    /** The metadata URLs to try for {@code issuer}, in the specification's order. */
    public static List<URI> candidateUris(String issuer) {
        URI uri = URI.create(issuer);
        String origin = uri.getScheme() + "://" + uri.getRawAuthority();
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        if (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        List<URI> candidates = new ArrayList<>();
        if (path.isEmpty()) {
            candidates.add(URI.create(origin + "/.well-known/oauth-authorization-server"));
            candidates.add(URI.create(origin + "/.well-known/openid-configuration"));
        } else {
            candidates.add(URI.create(origin + "/.well-known/oauth-authorization-server" + path));
            candidates.add(URI.create(origin + "/.well-known/openid-configuration" + path));
            candidates.add(URI.create(origin + path + "/.well-known/openid-configuration"));
        }
        return candidates;
    }

    public Metadata resolve(String issuer) {
        for (URI candidate : candidateUris(issuer)) {
            Optional<Map<String, Object>> document;
            try {
                document = fetcher.fetch(candidate);
            } catch (IOException | RuntimeException e) {
                document = Optional.empty();
            }
            if (document.isEmpty()) {
                continue;
            }
            return validate(issuer, candidate, document.get());
        }
        throw new DiscoveryException("No authorization server metadata found for issuer " + issuer
                + " at " + candidateUris(issuer));
    }

    Metadata validate(String issuer, URI documentUri, Map<String, Object> document) {
        Object advertised = document.get("issuer");
        // Identical, not equivalent: no case folding, no trailing-slash or default-port leniency.
        if (!(advertised instanceof String s) || !s.equals(issuer)) {
            throw new DiscoveryException("Authorization server metadata at " + documentUri + " names issuer "
                    + advertised + ", not " + issuer + "; refusing to use it");
        }
        if (requirePkce) {
            Object methods = document.get("code_challenge_methods_supported");
            if (!(methods instanceof List<?> list) || !list.contains("S256")) {
                throw new DiscoveryException("Authorization server " + issuer + " does not advertise PKCE with "
                        + "S256 (code_challenge_methods_supported), which MCP clients require; refusing it. Set "
                        + "dvara.mcp-gateway.oauth.require-pkce=false only if clients reach it another way");
            }
        }
        Object jwks = document.get("jwks_uri");
        if (!(jwks instanceof String jwksUri) || jwksUri.isBlank()) {
            throw new DiscoveryException("Authorization server metadata for " + issuer + " has no jwks_uri");
        }
        URI parsed;
        try {
            parsed = URI.create(jwksUri);
        } catch (IllegalArgumentException e) {
            throw new DiscoveryException("Authorization server " + issuer + " jwks_uri is not a URI");
        }
        if (!"https".equalsIgnoreCase(parsed.getScheme()) && !isLoopback(parsed)) {
            throw new DiscoveryException("Authorization server " + issuer + " jwks_uri is not https: " + jwksUri);
        }
        return new Metadata(issuer, parsed, documentUri);
    }

    private static boolean isLoopback(URI uri) {
        return "http".equalsIgnoreCase(uri.getScheme())
                && ("localhost".equalsIgnoreCase(uri.getHost()) || "127.0.0.1".equals(uri.getHost()));
    }
}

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

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Ready-made MCP sign-in settings for the identity providers most installs use. A preset fills the issuer,
 * the key and metadata addresses, the extra audience and the claim mapping from one or two values the admin types,
 * such as the Okta domain or the Entra tenant. It only fills fields: the admin can change every field afterwards.
 *
 * <p>The values follow each vendor's public documentation:</p>
 * <ul>
 *   <li><b>Okta</b>: a custom authorization server ({@code https://{domain}/oauth2/{id}}; {@code default} unless
 *       another is named). Keys at {@code /v1/keys}, metadata at {@code /.well-known/oauth-authorization-server}.
 *       Scopes in {@code scp} (an array), the client in {@code cid}, the user's id in {@code uid}.</li>
 *   <li><b>Entra ID</b>: v2 endpoints with a tenant-specific issuer ({@code https://login.microsoftonline.com/{tenant}/v2.0}).
 *       A v2 access token's {@code aud} is the API application's client id, so that id is an extra accepted audience.
 *       Delegated permissions arrive in {@code scp} (space-separated), application permissions in {@code roles};
 *       {@code MCP.Read} and {@code MCP.Call} map to the plane's scopes. The user is {@code oid}: {@code sub} differs
 *       for every application, so it cannot match the consent sign-in.</li>
 *   <li><b>Auth0</b>: the issuer ends with a slash ({@code https://{domain}/}). The custom API's identifier is the
 *       token's audience. Scopes in {@code scope}, RBAC permissions in {@code permissions}. A custom claim may be
 *       namespaced ({@code https://example.com/dvara_workspace}).</li>
 *   <li><b>Keycloak</b>: realm URLs ({@code {base}/realms/{realm}}), keys at
 *       {@code /protocol/openid-connect/certs}. Scopes in {@code scope}, realm roles in {@code realm_access.roles};
 *       roles {@code mcp-read} and {@code mcp-call} map to the plane's scopes.</li>
 *   <li><b>Custom</b>: nothing filled but the defaults; every field is typed by hand.</li>
 * </ul>
 */
public enum McpIdpPreset {

    OKTA("Okta", List.of(
            new Input("domain", "Okta domain", "Your Okta or custom domain, such as example.okta.com.", true),
            new Input("authorizationServerId", "Authorization server ID",
                    "The custom authorization server. Leave empty for default.", false))),

    ENTRA_ID("Microsoft Entra ID", List.of(
            new Input("tenantId", "Directory (tenant) ID",
                    "The tenant's ID, a GUID. Not common, organizations or consumers: tokens name the tenant.", true),
            new Input("apiClientId", "API application (client) ID",
                    "The client ID of the app registration that exposes the MCP API. v2 tokens carry it as aud.",
                    true))),

    AUTH0("Auth0", List.of(
            new Input("domain", "Auth0 domain", "Your tenant or custom domain, such as example.us.auth0.com.", true),
            new Input("apiIdentifier", "API identifier",
                    "The identifier of the Auth0 API for the gateway. Tokens carry it as aud. "
                            + "Best set to the gateway's MCP address.", true),
            new Input("claimNamespace", "Claim namespace",
                    "Optional. The namespace your Action puts custom claims under, such as https://example.com/.",
                    false))),

    KEYCLOAK("Keycloak", List.of(
            new Input("baseUrl", "Keycloak address",
                    "Such as https://sso.example.com. Add /auth for Keycloak 16 and older.", true),
            new Input("realm", "Realm", "The realm that issues the tokens.", true))),

    CUSTOM("Other provider", List.of());

    /** One value the admin types to fill a preset. */
    public record Input(String name, String label, String help, boolean required) {

        /** The form field that holds it. */
        public String field() {
            return "preset." + name;
        }
    }

    /** What a preset filled, and what was wrong with the values it was given. */
    public record Filled(McpIdentityProvider provider, List<McpSignInProblem> problems) {

        public boolean ok() {
            return problems.isEmpty();
        }
    }

    /** The scopes the plane checks: {@code mcp:read} to list, {@code mcp:call} to call. */
    public static final String READ = "mcp:read";
    public static final String CALL = "mcp:call";

    private static final Pattern HOST = Pattern.compile(
            "[A-Za-z0-9]([A-Za-z0-9-]{0,62}[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,62}[A-Za-z0-9])?)+(:\\d{1,5})?");
    private static final Pattern GUID = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9._~-]{1,128}");

    private final String label;
    private final List<Input> inputs;

    McpIdpPreset(String label, List<Input> inputs) {
        this.label = label;
        this.inputs = inputs;
    }

    public String label() {
        return label;
    }

    public List<Input> inputs() {
        return inputs;
    }

    /** The preset a form names, or {@link #CUSTOM} for a blank or unknown one. */
    public static McpIdpPreset of(String name) {
        if (name == null || name.isBlank()) {
            return CUSTOM;
        }
        try {
            return valueOf(name.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException e) {
            return CUSTOM;
        }
    }

    /**
     * The settings this preset gives for {@code values}. The id, name, workspace binding and consent switch are left
     * for the admin. On a problem, the fields that could be filled are filled and the problem names its input.
     */
    public Filled fill(Map<String, String> values) {
        Map<String, String> in = new LinkedHashMap<>();
        List<McpSignInProblem> problems = new ArrayList<>();
        for (Input input : inputs) {
            String value = values == null ? null : values.get(input.name());
            value = value == null ? "" : value.trim();
            if (input.required() && value.isEmpty()) {
                problems.add(new McpSignInProblem(input.field(), input.label() + " is required."));
            }
            in.put(input.name(), value);
        }
        McpIdentityProvider.Builder b = McpIdentityProvider.builder().preset(this).presetInputs(in);
        switch (this) {
            case OKTA -> {
                String domain = host(in.get("domain"), "preset.domain", "Okta domain", problems);
                String server = in.get("authorizationServerId").isEmpty() ? "default" : in.get("authorizationServerId");
                if (!SEGMENT.matcher(server).matches()) {
                    problems.add(new McpSignInProblem("preset.authorizationServerId",
                            "Authorization server ID may hold letters, digits, '.', '_', '~' and '-' only."));
                }
                if (domain != null) {
                    String issuer = "https://" + domain + "/oauth2/" + server;
                    b.issuer(issuer).jwkSetUri(issuer + "/v1/keys")
                            .metadataUrl(issuer + "/.well-known/oauth-authorization-server");
                }
                b.scopeClaims(List.of("scp")).userClaim("uid").consentUserClaim("sub");
            }
            case ENTRA_ID -> {
                String tenant = in.get("tenantId");
                if (!tenant.isEmpty() && !GUID.matcher(tenant).matches()) {
                    String lower = tenant.toLowerCase(Locale.ROOT);
                    problems.add(new McpSignInProblem("preset.tenantId",
                            lower.equals("common") || lower.equals("organizations") || lower.equals("consumers")
                                    ? "Use the tenant's ID, not " + tenant + ": a token's issuer always names one tenant."
                                    : "The tenant ID is a GUID, such as 72f988bf-86f1-41af-91ab-2d7cd011db47."));
                } else if (!tenant.isEmpty()) {
                    tenant = tenant.toLowerCase(Locale.ROOT);
                    String base = "https://login.microsoftonline.com/" + tenant;
                    b.issuer(base + "/v2.0").jwkSetUri(base + "/discovery/v2.0/keys")
                            .metadataUrl(base + "/v2.0/.well-known/openid-configuration");
                }
                String api = in.get("apiClientId");
                if (!api.isEmpty() && !GUID.matcher(api).matches()) {
                    problems.add(new McpSignInProblem("preset.apiClientId",
                            "The API application's client ID is a GUID."));
                } else if (!api.isEmpty()) {
                    b.audiences(List.of(api.toLowerCase(Locale.ROOT)));
                }
                Map<String, String> mappings = new LinkedHashMap<>();
                mappings.put("MCP.Read", READ);
                mappings.put("MCP.Call", CALL);
                b.scopeClaims(List.of("scp", "roles")).scopeMappings(mappings).userClaim("oid").consentUserClaim("oid");
            }
            case AUTH0 -> {
                String domain = host(in.get("domain"), "preset.domain", "Auth0 domain", problems);
                if (domain != null) {
                    String issuer = "https://" + domain + "/";
                    b.issuer(issuer).jwkSetUri(issuer + ".well-known/jwks.json")
                            .metadataUrl(issuer + ".well-known/openid-configuration");
                }
                if (!in.get("apiIdentifier").isEmpty()) {
                    b.audiences(List.of(in.get("apiIdentifier")));
                }
                String namespace = in.get("claimNamespace");
                if (!namespace.isEmpty()) {
                    URI ns = parse(namespace);
                    if (ns == null || !"https".equalsIgnoreCase(ns.getScheme()) || ns.getHost() == null) {
                        problems.add(new McpSignInProblem("preset.claimNamespace",
                                "The claim namespace is an https URL, such as https://example.com/."));
                    } else {
                        b.workspaceClaim((namespace.endsWith("/") ? namespace : namespace + "/")
                                + McpIdentityProvider.DEFAULT_WORKSPACE_CLAIM);
                    }
                }
                b.scopeClaims(List.of("scope", "permissions")).userClaim("sub").consentUserClaim("sub");
            }
            case KEYCLOAK -> {
                String base = in.get("baseUrl");
                while (base.endsWith("/")) {
                    base = base.substring(0, base.length() - 1);
                }
                URI uri = base.isEmpty() ? null : parse(base);
                if (!base.isEmpty() && (uri == null || uri.getHost() == null || uri.getQuery() != null
                        || uri.getFragment() != null || !"https".equalsIgnoreCase(uri.getScheme()))) {
                    problems.add(new McpSignInProblem("preset.baseUrl",
                            "The Keycloak address is an https URL, such as https://sso.example.com."));
                    uri = null;
                }
                String realm = in.get("realm");
                if (!realm.isEmpty() && !SEGMENT.matcher(realm).matches()) {
                    problems.add(new McpSignInProblem("preset.realm",
                            "The realm name may hold letters, digits, '.', '_', '~' and '-' only."));
                    realm = "";
                }
                if (uri != null && !realm.isEmpty()) {
                    String issuer = base + "/realms/" + realm;
                    b.issuer(issuer).jwkSetUri(issuer + "/protocol/openid-connect/certs")
                            .metadataUrl(issuer + "/.well-known/openid-configuration");
                }
                Map<String, String> mappings = new LinkedHashMap<>();
                mappings.put("mcp-read", READ);
                mappings.put("mcp-call", CALL);
                b.scopeClaims(List.of("scope", "realm_access.roles")).scopeMappings(mappings)
                        .userClaim("sub").consentUserClaim("sub");
            }
            case CUSTOM -> b.scopeClaims(List.of("scope", "scp")).userClaim("sub").consentUserClaim("sub");
        }
        return new Filled(b.build(), List.copyOf(problems));
    }

    /** A host name the admin typed, with any https:// and trailing slash taken off; null when it is not one. */
    private static String host(String value, String field, String label, List<McpSignInProblem> problems) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        String v = value;
        if (v.regionMatches(true, 0, "https://", 0, 8)) {
            v = v.substring(8);
        }
        while (v.endsWith("/")) {
            v = v.substring(0, v.length() - 1);
        }
        if (!HOST.matcher(v).matches()) {
            problems.add(new McpSignInProblem(field, label + " is a host name, such as example.com, with no path."));
            return null;
        }
        return v.toLowerCase(Locale.ROOT);
    }

    private static URI parse(String value) {
        try {
            return URI.create(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}

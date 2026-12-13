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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * One identity provider whose access tokens the MCP plane accepts, set on the control plane's MCP sign-in page and
 * delivered to gateways on the config bundle. A gateway accepts these tokens only when
 * {@code dvara.mcp-gateway.oauth.enabled} is on and {@code dvara.mcp-gateway.oauth.resource} is set: turning token
 * sign-in on stays a deployment decision.
 *
 * @param id               short name, unique on the install; in consent links
 * @param name             what people see
 * @param preset           the preset the fields were filled from; it changes nothing at run time
 * @param presetInputs     the values the preset was filled from, kept so the form can show them again
 * @param enabled          off keeps the settings but accepts no token from this issuer
 * @param issuer           compared with a token's {@code iss} character for character
 * @param jwkSetUri        where the keys are; blank means read from the metadata
 * @param metadataUrl      the provider's OpenID or OAuth metadata, used to check the settings and for consent
 * @param audiences        audiences accepted besides the gateway's MCP address (Entra's API client id)
 * @param scopeClaims      the claims that hold scopes or roles; empty means {@code scope} and {@code scp}
 * @param scopeMappings    a provider value and the plane scope it grants, such as {@code MCP.Read → mcp:read};
 *                         values not listed are kept as they are
 * @param workspaceClaim   the claim naming the workspace
 * @param workspace        bind every token from this issuer to one workspace instead
 * @param userClaim        the access-token claim that names the user for consent ({@code oid} on Entra)
 * @param consentRequired  each user allows each client before it may use a server or tool
 * @param consentClientId  the client the control plane signs the user in with on the consent page
 * @param consentUserClaim the ID-token claim that names the same user as {@code userClaim}
 */
public record McpIdentityProvider(String id, String name, McpIdpPreset preset, Map<String, String> presetInputs,
                                  boolean enabled, String issuer, String jwkSetUri, String metadataUrl,
                                  List<String> audiences, List<String> scopeClaims, Map<String, String> scopeMappings,
                                  String workspaceClaim, String workspace, String userClaim,
                                  boolean consentRequired, String consentClientId, String consentUserClaim) {

    /** The workspace claim when none is set, the same as the gateway's {@code workspace-claim} default. */
    public static final String DEFAULT_WORKSPACE_CLAIM = "dvara_workspace";

    /** The scope claims when none are set, as the gateway reads a token from a configured issuer. */
    public static final List<String> DEFAULT_SCOPE_CLAIMS = List.of("scope", "scp");

    /** The plane scopes a mapping may grant. */
    public static final Set<String> PLANE_SCOPES = Set.of(McpIdpPreset.READ, McpIdpPreset.CALL);

    static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");
    private static final Pattern CLAIM = Pattern.compile("[A-Za-z0-9_.:/#-]{1,256}");
    private static final Pattern PLAIN_CLAIM = Pattern.compile("[A-Za-z0-9_:-]{1,128}");
    private static final int MAX_AUDIENCES = 10;
    private static final int MAX_SCOPE_CLAIMS = 10;
    private static final int MAX_MAPPINGS = 50;

    public McpIdentityProvider {
        preset = preset == null ? McpIdpPreset.CUSTOM : preset;
        presetInputs = presetInputs == null ? Map.of() : Map.copyOf(presetInputs);
        id = trim(id);
        name = trim(name);
        issuer = trim(issuer);
        jwkSetUri = trim(jwkSetUri);
        metadataUrl = trim(metadataUrl);
        audiences = clean(audiences);
        scopeClaims = clean(scopeClaims);
        Map<String, String> m = new LinkedHashMap<>();
        if (scopeMappings != null) {
            scopeMappings.forEach((k, v) -> {
                if (k != null && !k.isBlank()) {
                    m.put(k.trim(), v == null ? "" : v.trim());
                }
            });
        }
        scopeMappings = java.util.Collections.unmodifiableMap(m);
        workspaceClaim = trim(workspaceClaim);
        workspace = trim(workspace);
        userClaim = trim(userClaim);
        consentClientId = trim(consentClientId);
        consentUserClaim = trim(consentUserClaim);
    }

    public static Builder builder() {
        return new Builder();
    }

    public Builder toBuilder() {
        return new Builder().id(id).name(name).preset(preset).presetInputs(presetInputs).enabled(enabled)
                .issuer(issuer).jwkSetUri(jwkSetUri).metadataUrl(metadataUrl).audiences(audiences)
                .scopeClaims(scopeClaims).scopeMappings(scopeMappings).workspaceClaim(workspaceClaim)
                .workspace(workspace).userClaim(userClaim).consentRequired(consentRequired)
                .consentClientId(consentClientId).consentUserClaim(consentUserClaim);
    }

    /** The scope claims a token is read with: the ones set, or {@link #DEFAULT_SCOPE_CLAIMS}. */
    public List<String> effectiveScopeClaims() {
        return scopeClaims.isEmpty() ? DEFAULT_SCOPE_CLAIMS : scopeClaims;
    }

    /** The workspace claim a token is read with. */
    public String effectiveWorkspaceClaim() {
        return workspaceClaim == null ? DEFAULT_WORKSPACE_CLAIM : workspaceClaim;
    }

    /**
     * The plane scopes a token carries: every value of every scope claim, each passed through the mappings. A value
     * with no mapping is kept as it is, so {@code mcp:read} works on any provider.
     */
    public List<String> scopesOf(Map<String, ?> claims) {
        Set<String> out = new LinkedHashSet<>();
        for (String claim : effectiveScopeClaims()) {
            for (String value : McpClaims.words(claims, claim)) {
                out.add(scopeMappings.getOrDefault(value, value));
            }
        }
        return List.copyOf(out);
    }

    /** What is wrong with these settings, each tied to its field. Empty when they can be saved. */
    public List<McpSignInProblem> problems() {
        List<McpSignInProblem> p = new ArrayList<>();
        if (id == null || !ID.matcher(id).matches()) {
            p.add(new McpSignInProblem("id", "The ID is 1 to 63 lower-case letters, digits and '-', "
                    + "starting with a letter or digit, such as okta-corp."));
        }
        if (name == null) {
            p.add(new McpSignInProblem("name", "The name is required."));
        } else if (name.length() > 100) {
            p.add(new McpSignInProblem("name", "The name is at most 100 characters."));
        }
        String issuerProblem = urlProblem(issuer, true, false);
        if (issuerProblem != null) {
            p.add(new McpSignInProblem("issuer", "The issuer " + issuerProblem));
        } else if (isEntraMultiTenant(issuer)) {
            p.add(new McpSignInProblem("issuer", "Use the tenant's own issuer: a token from Entra ID names its "
                    + "tenant, never common, organizations or consumers."));
        }
        String jwksProblem = jwkSetUri == null ? null : urlProblem(jwkSetUri, false, true);
        if (jwksProblem != null) {
            p.add(new McpSignInProblem("jwkSetUri", "The key set address " + jwksProblem));
        }
        String metadataProblem = urlProblem(metadataUrl, true, true);
        if (metadataProblem != null) {
            p.add(new McpSignInProblem("metadataUrl", "The metadata address " + metadataProblem));
        }
        if (audiences.size() > MAX_AUDIENCES) {
            p.add(new McpSignInProblem("audiences", "At most " + MAX_AUDIENCES + " extra audiences."));
        }
        if (scopeClaims.size() > MAX_SCOPE_CLAIMS) {
            p.add(new McpSignInProblem("scopeClaims", "At most " + MAX_SCOPE_CLAIMS + " scope claims."));
        }
        for (String claim : scopeClaims) {
            if (!CLAIM.matcher(claim).matches()) {
                p.add(new McpSignInProblem("scopeClaims", "'" + claim + "' is not a claim name."));
                break;
            }
        }
        if (scopeMappings.size() > MAX_MAPPINGS) {
            p.add(new McpSignInProblem("scopeMappings", "At most " + MAX_MAPPINGS + " scope mappings."));
        }
        for (Map.Entry<String, String> e : scopeMappings.entrySet()) {
            if (!PLANE_SCOPES.contains(e.getValue())) {
                p.add(new McpSignInProblem("scopeMappings", "'" + e.getKey() + "' maps to '" + e.getValue()
                        + "'. Map a value to mcp:read or mcp:call."));
                break;
            }
            if (e.getKey().chars().anyMatch(Character::isWhitespace)) {
                p.add(new McpSignInProblem("scopeMappings", "'" + e.getKey() + "' has a space; a scope never does."));
                break;
            }
        }
        if (workspaceClaim != null && !CLAIM.matcher(workspaceClaim).matches()) {
            p.add(new McpSignInProblem("workspaceClaim", "The workspace claim is not a claim name."));
        }
        if (workspace != null && workspace.length() > 255) {
            p.add(new McpSignInProblem("workspace", "The workspace ID is too long."));
        }
        if (userClaim != null && !PLAIN_CLAIM.matcher(userClaim).matches()) {
            p.add(new McpSignInProblem("userClaim", "The user claim is one top-level claim name, such as sub."));
        }
        if (consentUserClaim != null && !PLAIN_CLAIM.matcher(consentUserClaim).matches()) {
            p.add(new McpSignInProblem("consentUserClaim", "The ID token's user claim is one claim name, such as sub."));
        }
        if (consentRequired) {
            if (userClaim == null) {
                p.add(new McpSignInProblem("userClaim", "Consent needs the claim that names the user."));
            }
            if (consentClientId == null) {
                p.add(new McpSignInProblem("consentClientId", "Consent needs the client ID users sign in with "
                        + "on the consent page."));
            } else if (consentClientId.length() > 255 || consentClientId.chars().anyMatch(Character::isWhitespace)) {
                p.add(new McpSignInProblem("consentClientId", "The client ID has no spaces and is at most 255 characters."));
            }
            if (consentUserClaim == null) {
                p.add(new McpSignInProblem("consentUserClaim", "Consent needs the ID token's claim that names the user."));
            }
        }
        return p;
    }

    /** Whether the issuer is Entra's multi-tenant one, which no token carries. */
    static boolean isEntraMultiTenant(String issuer) {
        URI uri = parse(issuer);
        if (uri == null || uri.getHost() == null || !uri.getHost().equalsIgnoreCase("login.microsoftonline.com")) {
            return false;
        }
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        return path.startsWith("/common") || path.startsWith("/organizations") || path.startsWith("/consumers");
    }

    /**
     * Why {@code value} is not an acceptable address, or null. https only; http is accepted for localhost so a
     * provider running on the same machine can be tried out.
     */
    static String urlProblem(String value, boolean required, boolean queryAllowed) {
        if (value == null) {
            return required ? "is required." : null;
        }
        URI uri = parse(value);
        if (uri == null || !uri.isAbsolute() || uri.getHost() == null) {
            return "is not an absolute URL.";
        }
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        boolean localHttp = "http".equalsIgnoreCase(uri.getScheme())
                && ("localhost".equalsIgnoreCase(uri.getHost()) || "127.0.0.1".equals(uri.getHost()));
        if (!https && !localHttp) {
            return "must use https (http only for localhost).";
        }
        if (uri.getFragment() != null || (!queryAllowed && uri.getQuery() != null)) {
            return queryAllowed ? "must have no fragment." : "must have no query or fragment.";
        }
        return null;
    }

    private static URI parse(String value) {
        if (value == null) {
            return null;
        }
        try {
            return URI.create(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String trim(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static List<String> clean(List<String> values) {
        if (values == null) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                out.add(v.trim());
            }
        }
        return List.copyOf(out);
    }

    /** Builds a provider; unset fields take the defaults a custom provider gets. */
    public static final class Builder {
        private String id;
        private String name;
        private McpIdpPreset preset = McpIdpPreset.CUSTOM;
        private Map<String, String> presetInputs = Map.of();
        private boolean enabled = true;
        private String issuer;
        private String jwkSetUri;
        private String metadataUrl;
        private List<String> audiences = List.of();
        private List<String> scopeClaims = List.of();
        private Map<String, String> scopeMappings = Map.of();
        private String workspaceClaim = DEFAULT_WORKSPACE_CLAIM;
        private String workspace;
        private String userClaim = "sub";
        private boolean consentRequired;
        private String consentClientId;
        private String consentUserClaim = "sub";

        private Builder() {
        }

        public Builder id(String v) { this.id = v; return this; }
        public Builder name(String v) { this.name = v; return this; }
        public Builder preset(McpIdpPreset v) { this.preset = v; return this; }
        public Builder presetInputs(Map<String, String> v) { this.presetInputs = v; return this; }
        public Builder enabled(boolean v) { this.enabled = v; return this; }
        public Builder issuer(String v) { this.issuer = v; return this; }
        public Builder jwkSetUri(String v) { this.jwkSetUri = v; return this; }
        public Builder metadataUrl(String v) { this.metadataUrl = v; return this; }
        public Builder audiences(List<String> v) { this.audiences = v; return this; }
        public Builder scopeClaims(List<String> v) { this.scopeClaims = v; return this; }
        public Builder scopeMappings(Map<String, String> v) { this.scopeMappings = v; return this; }
        public Builder workspaceClaim(String v) { this.workspaceClaim = v; return this; }
        public Builder workspace(String v) { this.workspace = v; return this; }
        public Builder userClaim(String v) { this.userClaim = v; return this; }
        public Builder consentRequired(boolean v) { this.consentRequired = v; return this; }
        public Builder consentClientId(String v) { this.consentClientId = v; return this; }
        public Builder consentUserClaim(String v) { this.consentUserClaim = v; return this; }

        public McpIdentityProvider build() {
            return new McpIdentityProvider(id, name, preset, presetInputs, enabled, issuer, jwkSetUri, metadataUrl,
                    audiences, scopeClaims, scopeMappings, workspaceClaim, workspace, userClaim, consentRequired,
                    consentClientId, consentUserClaim);
        }
    }
}

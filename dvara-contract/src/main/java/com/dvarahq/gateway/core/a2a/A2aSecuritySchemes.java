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
package com.dvarahq.gateway.core.a2a;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Reads the OAuth 2.0 security schemes an A2A Agent Card declares, and checks a registry row's
 * outbound auth configuration against A2A v1.0.
 *
 * <p>Two card shapes are read, because peers on both are live:
 * <ul>
 *   <li><b>v1.0</b> (the proto's JSON mapping): {@code securitySchemes.<name>.oauth2SecurityScheme.flows.<flow>},
 *       with {@code pkceRequired} on {@code authorizationCode}.</li>
 *   <li><b>v0.3</b> (OpenAPI shape): {@code securitySchemes.<name> = {type: "oauth2", flows: {<flow>: ...}}}.</li>
 * </ul>
 *
 * <p>Pure and side-effect free: registration, discovery and the outbound hop each call it and decide
 * for themselves whether a finding is a warning or a refusal.
 */
public final class A2aSecuritySchemes {

    private A2aSecuritySchemes() {
    }

    /** The flows a registration surface offers: A2A v1.0's, without the deprecated Implicit and Password. */
    public static final List<A2aOAuthFlow> REGISTRABLE_FLOWS = List.of(
            A2aOAuthFlow.AUTHORIZATION_CODE, A2aOAuthFlow.CLIENT_CREDENTIALS, A2aOAuthFlow.DEVICE_CODE);

    /** One OAuth flow a card declares, under the named security scheme. */
    public record DeclaredFlow(String scheme, A2aOAuthFlow flow, boolean pkceRequired) {
    }

    /** Every OAuth flow the card declares, in card order. An absent or malformed card declares none. */
    public static List<DeclaredFlow> oauthFlows(Map<String, Object> card) {
        List<DeclaredFlow> out = new ArrayList<>();
        if (card == null || !(card.get("securitySchemes") instanceof Map<?, ?> schemes)) {
            return out;
        }
        for (Map.Entry<?, ?> e : schemes.entrySet()) {
            String name = String.valueOf(e.getKey());
            if (!(e.getValue() instanceof Map<?, ?> scheme)) {
                continue;
            }
            Object flows = null;
            if (scheme.get("oauth2SecurityScheme") instanceof Map<?, ?> v1) {
                flows = v1.get("flows");
            } else if (scheme.get("oauth2_security_scheme") instanceof Map<?, ?> v1Snake) {
                flows = v1Snake.get("flows");
            } else if ("oauth2".equalsIgnoreCase(String.valueOf(scheme.get("type")))) {
                flows = scheme.get("flows");
            }
            if (!(flows instanceof Map<?, ?> flowMap)) {
                continue;
            }
            for (Map.Entry<?, ?> f : flowMap.entrySet()) {
                A2aOAuthFlow flow = A2aOAuthFlow.fromCardKey(String.valueOf(f.getKey()));
                if (flow == null) {
                    continue;
                }
                boolean pkce = f.getValue() instanceof Map<?, ?> body
                        && (Boolean.TRUE.equals(body.get("pkceRequired")) || Boolean.TRUE.equals(body.get("pkce_required"))
                        || "true".equalsIgnoreCase(String.valueOf(body.get("pkceRequired"))));
                out.add(new DeclaredFlow(name, flow, pkce));
            }
        }
        return out;
    }

    /**
     * Warnings for a card: one per deprecated flow it declares. Empty for a v1.0-clean card.
     * These are the sentences discovery stamps on the served card and records in the audit event.
     */
    public static List<String> cardWarnings(Map<String, Object> card) {
        List<String> warnings = new ArrayList<>();
        for (DeclaredFlow f : oauthFlows(card)) {
            if (f.flow().deprecated()) {
                warnings.add("Security scheme '" + f.scheme() + "' declares the OAuth 2.0 " + label(f.flow())
                        + " flow, which A2A v1.0 deprecates; " + replacement(f.flow()));
            }
        }
        return warnings;
    }

    /**
     * The registration-time check: what a Console, Portal or Automation API save refuses.
     * Returns the reason, or null when the configuration is acceptable.
     *
     * <ul>
     *   <li>An OAuth flow is meaningful only on the {@code OAUTH2} scheme.</li>
     *   <li>Implicit and Password cannot be registered.</li>
     *   <li>PKCE is a property of the Authorization Code flow only.</li>
     *   <li>A peer card requiring PKCE (the row's cached card) refuses a row that uses Authorization
     *       Code without it.</li>
     * </ul>
     *
     * <p>A card the caller <em>supplies</em> is checked separately, by {@link #rejectSuppliedCard}: a card
     * DVARA fetched itself is the peer's, and a deprecated flow on it is a discovery warning, not a
     * reason to refuse an unrelated edit of the row.
     */
    public static String rejectRegistration(A2aAgent agent) {
        String config = rejectConfiguration(agent);
        return config != null ? config : rejectPkce(agent);
    }

    /**
     * Apply the control plane's pages form's OAuth fields to a row. A scheme other than {@code OAUTH2} carries no
     * flow, so switching away clears it. A null {@code oauthFlow} (the field was not posted) leaves the row's
     * flow as it is; a posted form sets both fields, an unticked PKCE box being false.
     *
     * @throws IllegalArgumentException for an unknown flow name
     */
    public static void applyForm(A2aAgent agent, String oauthFlow, String oauthPkce) {
        if (agent.getAuthScheme() != A2aAuthScheme.OAUTH2) {
            agent.setOauthFlow(null);
            agent.setOauthPkce(false);
            return;
        }
        if (oauthFlow == null) {
            return;
        }
        agent.setOauthFlow(A2aOAuthFlow.parse(oauthFlow));
        agent.setOauthPkce(oauthPkce != null
                && ("true".equalsIgnoreCase(oauthPkce.trim()) || "on".equalsIgnoreCase(oauthPkce.trim())));
    }

    /** {@link #rejectRegistration}, as an {@link IllegalArgumentException} for the form surfaces. */
    public static void requireRegistrable(A2aAgent agent) {
        String reason = rejectRegistration(agent);
        if (reason != null) {
            throw new IllegalArgumentException(reason);
        }
    }

    /** A card supplied at registration that declares Implicit or Password is refused, not stored. */
    public static String rejectSuppliedCard(Map<String, Object> card) {
        List<String> warnings = cardWarnings(card);
        return warnings.isEmpty() ? null : "The Agent Card is not valid for A2A v1.0: " + warnings.getFirst();
    }

    /**
     * The outbound check, applied before every hop: refuses a row a registration surface would
     * have refused (a deprecated flow reaching us from an older row or a bundle), and a row the peer's
     * cached card says cannot satisfy PKCE. A row that predates the flow column (no flow recorded) is not refused;
     * discovery warns about it instead.
     */
    public static String rejectOutbound(A2aAgent agent) {
        String config = rejectConfiguration(agent);
        return config != null ? config : rejectPkce(agent);
    }

    /** The row's own fields, without reference to any card. */
    public static String rejectConfiguration(A2aAgent agent) {
        if (agent == null) {
            return null;
        }
        A2aOAuthFlow flow = agent.getOauthFlow();
        if (flow == null) {
            return agent.isOauthPkce()
                    ? "PKCE applies only to the OAuth 2.0 Authorization Code flow; set oauth_flow to AUTHORIZATION_CODE"
                    : null;
        }
        if (agent.getAuthScheme() != A2aAuthScheme.OAUTH2) {
            return "An OAuth flow applies only to the OAUTH2 auth scheme, not "
                    + (agent.getAuthScheme() == null ? "API_KEY" : agent.getAuthScheme().name());
        }
        if (flow.deprecated()) {
            return "The OAuth 2.0 " + label(flow) + " flow is deprecated in A2A v1.0 and cannot be used; "
                    + replacement(flow);
        }
        if (agent.isOauthPkce() && flow != A2aOAuthFlow.AUTHORIZATION_CODE) {
            return "PKCE applies only to the OAuth 2.0 Authorization Code flow, not " + label(flow);
        }
        return null;
    }

    /**
     * A peer whose card sets {@code pkceRequired} on its Authorization Code flow cannot be reached with
     * an Authorization Code token obtained without PKCE. Applies only where DVARA holds the credential
     * (STORED): a DELEGATED hop forwards the caller's own token, and the caller is the OAuth client.
     */
    static String rejectPkce(A2aAgent agent) {
        if (agent == null || agent.getAuthScheme() != A2aAuthScheme.OAUTH2
                || agent.getOauthFlow() != A2aOAuthFlow.AUTHORIZATION_CODE || agent.isOauthPkce()
                || agent.getAuthMode() == A2aAuthMode.DELEGATED) {
            return null;
        }
        for (DeclaredFlow f : oauthFlows(agent.getAgentCard())) {
            if (f.flow() == A2aOAuthFlow.AUTHORIZATION_CODE && f.pkceRequired()) {
                return "The peer's Agent Card requires PKCE on the Authorization Code flow (scheme '"
                        + f.scheme() + "'), and this agent is configured without it; enable PKCE for the "
                        + "stored credential, or use a flow the peer accepts without it";
            }
        }
        return null;
    }

    // ---- the scheme the card declares, against the scheme the row uses ----

    /** The header DVARA sends a STORED {@code API_KEY} credential in. */
    public static final String API_KEY_HEADER = "X-API-Key";

    /** The the control plane's pages form value that asks for the auth scheme to be taken from the peer's card. */
    public static final String FROM_CARD = "FROM_CARD";

    /**
     * One security scheme an Agent Card declares, under its name. {@code location} and {@code parameter} are the
     * API key's {@code in}/{@code name}; {@code httpScheme} is the HTTP scheme ({@code bearer}, {@code basic}).
     */
    public record DeclaredScheme(String name, A2aAuthScheme type, String location, String parameter,
                                 String httpScheme) {
        /** DVARA can send this scheme a bearer token: HTTP bearer, OAuth 2.0 or OpenID Connect. */
        boolean takesBearer() {
            return switch (type) {
                case OAUTH2, OPENID_CONNECT -> true;
                case HTTP -> httpScheme == null || "bearer".equalsIgnoreCase(httpScheme);
                default -> false;
            };
        }
    }

    /**
     * Every security scheme the card declares, in card order. Both shapes are read: A2A v1.0's
     * ({@code apiKeySecurityScheme}, {@code httpAuthSecurityScheme}, {@code oauth2SecurityScheme},
     * {@code openIdConnectSecurityScheme}, {@code mtlsSecurityScheme}) and v0.3's ({@code type}). A scheme of
     * a kind neither names is skipped.
     */
    public static List<DeclaredScheme> declaredSchemes(Map<String, Object> card) {
        List<DeclaredScheme> out = new ArrayList<>();
        if (card == null || !(card.get("securitySchemes") instanceof Map<?, ?> schemes)) {
            return out;
        }
        for (Map.Entry<?, ?> e : schemes.entrySet()) {
            if (e.getValue() instanceof Map<?, ?> scheme) {
                DeclaredScheme d = declared(String.valueOf(e.getKey()), scheme);
                if (d != null) {
                    out.add(d);
                }
            }
        }
        return out;
    }

    private static DeclaredScheme declared(String name, Map<?, ?> scheme) {
        Map<?, ?> body;
        if ((body = wrapped(scheme, "apiKeySecurityScheme", "api_key_security_scheme")) != null) {
            return new DeclaredScheme(name, A2aAuthScheme.API_KEY, text(body, "location", "in"), text(body, "name"), null);
        }
        if ((body = wrapped(scheme, "httpAuthSecurityScheme", "http_auth_security_scheme")) != null) {
            return new DeclaredScheme(name, A2aAuthScheme.HTTP, null, null, text(body, "scheme"));
        }
        if (wrapped(scheme, "oauth2SecurityScheme", "oauth2_security_scheme") != null) {
            return new DeclaredScheme(name, A2aAuthScheme.OAUTH2, null, null, null);
        }
        if (wrapped(scheme, "openIdConnectSecurityScheme", "open_id_connect_security_scheme") != null) {
            return new DeclaredScheme(name, A2aAuthScheme.OPENID_CONNECT, null, null, null);
        }
        if (wrapped(scheme, "mtlsSecurityScheme", "mtls_security_scheme") != null) {
            return new DeclaredScheme(name, A2aAuthScheme.MUTUAL_TLS, null, null, null);
        }
        String type = text(scheme, "type");
        if (type == null) {
            return null;
        }
        return switch (type.toLowerCase(java.util.Locale.ROOT)) {
            case "apikey" -> new DeclaredScheme(name, A2aAuthScheme.API_KEY, text(scheme, "in", "location"),
                    text(scheme, "name"), null);
            case "http" -> new DeclaredScheme(name, A2aAuthScheme.HTTP, null, null, text(scheme, "scheme"));
            case "oauth2" -> new DeclaredScheme(name, A2aAuthScheme.OAUTH2, null, null, null);
            case "openidconnect" -> new DeclaredScheme(name, A2aAuthScheme.OPENID_CONNECT, null, null, null);
            case "mutualtls", "mtls" -> new DeclaredScheme(name, A2aAuthScheme.MUTUAL_TLS, null, null, null);
            default -> null;
        };
    }

    /**
     * The declared schemes one credential can satisfy. With no security requirements on the card, every declared
     * scheme. With requirements ({@code security} in v0.3, {@code securityRequirements} in v1.0), only the schemes a
     * requirement names on their own: a requirement naming two schemes needs both at once, and DVARA sends one
     * credential.
     */
    public static List<DeclaredScheme> acceptedSchemes(Map<String, Object> card) {
        List<DeclaredScheme> declared = declaredSchemes(card);
        List<List<String>> requirements = requirements(card);
        if (requirements.isEmpty()) {
            return declared;
        }
        java.util.Set<String> alone = new java.util.HashSet<>();
        for (List<String> r : requirements) {
            if (r.size() == 1) {
                alone.add(r.getFirst());
            }
        }
        return declared.stream().filter(d -> alone.contains(d.name())).toList();
    }

    /** Each security requirement on the card, as the scheme names it lists. An empty list means "no auth". */
    static List<List<String>> requirements(Map<String, Object> card) {
        List<List<String>> out = new ArrayList<>();
        if (card == null) {
            return out;
        }
        Object raw = card.get("securityRequirements");
        if (raw == null) {
            raw = card.get("security_requirements");
        }
        if (raw == null) {
            raw = card.get("security");
        }
        if (!(raw instanceof List<?> list)) {
            return out;
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> req)) {
                continue;
            }
            Map<?, ?> names = req.get("schemes") instanceof Map<?, ?> v1 ? v1 : req;
            out.add(names.keySet().stream().map(String::valueOf).toList());
        }
        return out;
    }

    /**
     * The peer's card leaves mutual TLS as the only way in: it lists security requirements, none of them is
     * empty, and every scheme a requirement names on its own is {@code mutualTLS}. A card with no requirements, or
     * one that also accepts a token, does not require a client certificate.
     */
    public static boolean cardRequiresClientCertificate(Map<String, Object> card) {
        List<List<String>> requirements = requirements(card);
        return !requirements.isEmpty() && !authOptional(card) && derive(card) == A2aAuthScheme.MUTUAL_TLS;
    }

    /** The card makes authentication optional: one of its requirements is empty. */
    static boolean authOptional(Map<String, Object> card) {
        return requirements(card).stream().anyMatch(List::isEmpty);
    }

    /**
     * The auth scheme the card leaves no doubt about: the one type every scheme it accepts shares. Null when it
     * declares none, or schemes of more than one type, so the operator must choose.
     */
    public static A2aAuthScheme derive(Map<String, Object> card) {
        java.util.Set<A2aAuthScheme> types = new java.util.LinkedHashSet<>();
        acceptedSchemes(card).forEach(d -> types.add(d.type()));
        return types.size() == 1 ? types.iterator().next() : null;
    }

    /** "OAUTH2 ('oauth'), API_KEY ('key')" — the card's schemes, for a message. */
    public static String describe(List<DeclaredScheme> schemes) {
        if (schemes.isEmpty()) {
            return "no scheme";
        }
        return String.join(", ", schemes.stream().map(d -> d.type().name() + " ('" + d.name() + "')").toList());
    }

    /**
     * How the row's auth disagrees with the peer's card, or null when it does not, or when there is nothing
     * to compare (no card, or a card that declares no scheme). A finding is a warning: the hop still goes out as
     * the row says, so a configuration that works is never broken by a card DVARA reads differently.
     *
     * <ul>
     *   <li>STORED: the row's scheme must be one the card accepts, and for an API key, sent where the card says.
     *       HTTP basic is noted, because DVARA sends a bearer token.</li>
     *   <li>DELEGATED: the caller's token goes out as an HTTP bearer token whatever the row's scheme. That is noted
     *       when the card accepts no bearer scheme. It is not refused: DVARA does not hold the caller's
     *       credential, the peer judges it, and some peers accept a bearer token beside the scheme they declare.</li>
     * </ul>
     */
    public static String authSchemeFinding(A2aAgent agent, Map<String, Object> card) {
        if (agent == null || declaredSchemes(card).isEmpty()) {
            return null;
        }
        List<DeclaredScheme> accepted = acceptedSchemes(card);
        if (accepted.isEmpty()) {
            return "The peer's Agent Card requires several security schemes together ("
                    + describe(declaredSchemes(card)) + "); DVARA sends one credential";
        }
        if (agent.getAuthMode() == A2aAuthMode.DELEGATED) {
            if (accepted.stream().noneMatch(DeclaredScheme::takesBearer)) {
                return "Auth mode DELEGATED forwards the caller's token as an HTTP bearer token, but the peer's "
                        + "Agent Card accepts only " + describe(accepted) + ". Hops are not refused; the peer "
                        + "decides whether to accept the token";
            }
            return null;
        }
        A2aAuthScheme scheme = agent.getAuthScheme() != null ? agent.getAuthScheme() : A2aAuthScheme.API_KEY;
        if (scheme == A2aAuthScheme.AWS_SIGV4) {
            // An Agent Card cannot declare SigV4; a peer behind AWS IAM is checked by AWS, not by its card.
            return null;
        }
        List<DeclaredScheme> same = accepted.stream().filter(d -> d.type() == scheme).toList();
        if (same.isEmpty()) {
            return "Auth scheme " + scheme.name() + " does not match the peer's Agent Card, which accepts "
                    + describe(accepted) + ". Hops still use " + scheme.name()
                    + "; change the auth scheme to one the card accepts";
        }
        if (scheme == A2aAuthScheme.API_KEY && same.stream().noneMatch(A2aSecuritySchemes::sentAsDeclared)) {
            DeclaredScheme d = same.getFirst();
            return "The peer's Agent Card expects the API key in " + (d.location() == null ? "header" : d.location())
                    + " '" + (d.parameter() == null ? API_KEY_HEADER : d.parameter()) + "' (scheme '" + d.name()
                    + "'); DVARA sends it in the " + API_KEY_HEADER + " header";
        }
        if (scheme == A2aAuthScheme.HTTP && same.stream().noneMatch(DeclaredScheme::takesBearer)) {
            return "The peer's Agent Card declares HTTP '" + same.getFirst().httpScheme() + "' authentication (scheme '"
                    + same.getFirst().name() + "'); DVARA sends the credential as a bearer token";
        }
        return null;
    }

    private static boolean sentAsDeclared(DeclaredScheme d) {
        boolean header = d.location() == null || "header".equalsIgnoreCase(d.location());
        return header && (d.parameter() == null || API_KEY_HEADER.equalsIgnoreCase(d.parameter()));
    }

    /**
     * The auth a hop used, for the hop record: the row's scheme for a STORED credential,
     * {@code DELEGATED_BEARER} for a forwarded caller token, {@code NONE} when no credential went out (a mutual-TLS
     * peer is still {@code MUTUAL_TLS}: its credential is the client certificate). Null before an agent resolved.
     */
    public static String schemeUsed(A2aRequest request) {
        A2aAgent agent = request == null ? null : request.getResolvedAgent();
        if (agent == null) {
            return null;
        }
        A2aAuthScheme scheme = agent.getAuthScheme() != null ? agent.getAuthScheme() : A2aAuthScheme.API_KEY;
        boolean credential = request.getResolvedCredential() != null && !request.getResolvedCredential().isBlank();
        if (agent.getAuthMode() == A2aAuthMode.DELEGATED) {
            return credential ? "DELEGATED_BEARER" : "NONE";
        }
        if (scheme == A2aAuthScheme.MUTUAL_TLS || scheme == A2aAuthScheme.AWS_SIGV4) {
            return scheme.name();   // A SigV4 hop is always signed, with the gateway's identity or a stored key
        }
        return credential ? scheme.name() : "NONE";
    }

    /**
     * The fingerprint of the stored credential the hop sent to the peer, for its hop record, or null.
     *
     * <p>Null when no agent resolved, for a {@code DELEGATED} agent (the caller's own token is not a stored
     * credential, and indexing it would put end-user tokens in the lookup for stored ones), and when no
     * credential resolved. Never the credential: {@link com.dvarahq.core.credential.CredentialFingerprint} is an
     * HMAC, the one the LLM and MCP planes use.</p>
     */
    public static String storedCredentialFingerprint(A2aRequest request) {
        A2aAgent agent = request == null ? null : request.getResolvedAgent();
        if (agent == null || agent.getAuthMode() == A2aAuthMode.DELEGATED) {
            return null;
        }
        return com.dvarahq.core.credential.CredentialFingerprint.of(request.getResolvedCredential());
    }

    private static Map<?, ?> wrapped(Map<?, ?> scheme, String camel, String snake) {
        if (scheme.get(camel) instanceof Map<?, ?> m) {
            return m;
        }
        return scheme.get(snake) instanceof Map<?, ?> m ? m : null;
    }

    private static String text(Map<?, ?> map, String... keys) {
        for (String k : keys) {
            Object v = map.get(k);
            if (v != null && !String.valueOf(v).isBlank()) {
                return String.valueOf(v).trim();
            }
        }
        return null;
    }

    private static String label(A2aOAuthFlow flow) {
        return switch (flow) {
            case AUTHORIZATION_CODE -> "Authorization Code";
            case CLIENT_CREDENTIALS -> "Client Credentials";
            case DEVICE_CODE -> "Device Code";
            case IMPLICIT -> "Implicit";
            case PASSWORD -> "Password";
        };
    }

    private static String replacement(A2aOAuthFlow flow) {
        return flow == A2aOAuthFlow.IMPLICIT
                ? "use Authorization Code with PKCE"
                : "use Authorization Code with PKCE, or Device Code";
    }
}

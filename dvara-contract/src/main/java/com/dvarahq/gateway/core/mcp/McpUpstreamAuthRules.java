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

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The rules for an MCP server's {@link McpUpstreamAuth}, in one place so the control plane (on save and on import)
 * and the gateway (before each call) apply the same ones.
 *
 * <p>No header the gateway sets itself, no hop-by-hop header and no cookie can be set or passed on. {@code
 * Authorization} can carry only the credential, never a static header or a forwarded one. No value can hold a line
 * break, which is how one header is turned into two.
 */
public final class McpUpstreamAuthRules {

    /** The most static headers, and the most forwarded names, a server can have. */
    public static final int MAX_HEADERS = 20;

    /** The longest header value, literal or resolved. */
    public static final int MAX_VALUE_LENGTH = 4096;

    private static final int MAX_NAME_LENGTH = 128;

    /** RFC 9110 token characters. */
    private static final Pattern TOKEN = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");

    /** A scheme word: {@code Token}, {@code ApiKey}, {@code Bearer}. */
    private static final Pattern SCHEME = Pattern.compile("[A-Za-z0-9._~+/-]{1,32}");

    /** A placeholder: {@code {{user.id}}}, {@code {{claim.tenant}}}. */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([A-Za-z0-9_.:-]+)\\s*}}");

    /** The fixed placeholders. {@code claim.<name>} is the one open family. */
    public static final Set<String> VARIABLES = Set.of("user.id", "workspace.id", "key.id", "auth.issuer",
            "client.id");

    /** The prefix of a claim placeholder. */
    public static final String CLAIM_PREFIX = "claim.";

    /**
     * Headers no part of this can set or pass on: framing and hop-by-hop headers (RFC 9110 section 7.6.1), cookies,
     * and the headers the gateway or its HTTP client set themselves.
     */
    private static final Set<String> NEVER = Set.of(
            "host", "content-length", "content-type", "content-encoding", "transfer-encoding", "connection",
            "keep-alive", "te", "trailer", "upgrade", "expect", "proxy-authorization", "proxy-authenticate",
            "proxy-connection", "cookie", "set-cookie", "accept", "last-event-id", "traceparent", "tracestate",
            "baggage", "x-trace-id", "x-session-id", "x-forwarded-for", "x-forwarded-host", "x-forwarded-proto",
            "forwarded", "x-real-ip");

    /** Prefixes the gateway owns: the MCP transport's headers and its own. */
    private static final List<String> NEVER_PREFIXES = List.of("mcp-", "x-dvara-");

    private McpUpstreamAuthRules() {
    }

    /** Whether a header name is one the gateway owns or that must never cross it, ignoring case. */
    public static boolean isReserved(String name) {
        if (name == null) {
            return true;
        }
        String lower = name.trim().toLowerCase(Locale.ROOT);
        return NEVER.contains(lower) || NEVER_PREFIXES.stream().anyMatch(lower::startsWith);
    }

    /** Whether a client header may be offered for forwarding at all: not reserved, not {@code Authorization}. */
    public static boolean isForwardable(String name) {
        return name != null && !isReserved(name) && !"authorization".equalsIgnoreCase(name.trim());
    }

    /**
     * Checks a server's settings.
     *
     * @param auth     the settings; null is the default and always passes
     * @param authMode the server's auth mode: a delegated server forwards a caller's token, which is not
     *                 {@code user:password}, so it cannot use Basic
     * @return every problem found, in plain words; empty when there are none
     */
    public static List<String> problems(McpUpstreamAuth auth, McpAuthMode authMode) {
        return problems(auth, authMode, false);
    }

    /**
     * {@link #problems(McpUpstreamAuth, McpAuthMode)}, with the OAuth token URL's {@code https://} rule left to the
     * gateway's token client when {@code oauthPlaintextAllowed} is true. Only the gateway passes true.
     */
    public static List<String> problems(McpUpstreamAuth auth, McpAuthMode authMode, boolean oauthPlaintextAllowed) {
        return problems(auth, authMode, oauthPlaintextAllowed, false);
    }

    /**
     * As {@link #problems(McpUpstreamAuth, McpAuthMode, boolean)}, with the OAuth authorization code grant
     * accepted when {@code authorizationCodeAllowed}: only a gateway that gets the access from its control plane passes
     * true.
     */
    public static List<String> problems(McpUpstreamAuth auth, McpAuthMode authMode, boolean oauthPlaintextAllowed,
                                        boolean authorizationCodeAllowed) {
        List<String> problems = new ArrayList<>();
        if (auth == null) {
            return problems;
        }
        if (auth.isUnreadable()) {
            problems.add("The upstream authentication settings could not be read.");
            return problems;
        }
        if (auth.hasOAuth()) {
            // client credentials obtain the server's own token, so not for a DELEGATED server; token
            // exchange trades the caller's token, so only for one. Neither is user:password.
            if (auth.hasTokenExchange()) {
                if (authMode != McpAuthMode.DELEGATED) {
                    problems.add("Token exchange trades the caller's token for one the server accepts; it is for a "
                            + "DELEGATED server. Use DELEGATED, or the client credentials grant.");
                }
            } else if (auth.getOauth().isAuthorizationCode()) {
                if (authMode == McpAuthMode.DELEGATED) {
                    problems.add("The authorization code grant acts with an administrator's consent, the server's own "
                            + "access; a DELEGATED server forwards the caller's token instead. Use STORED.");
                }
            } else if (authMode == McpAuthMode.DELEGATED) {
                problems.add("OAuth client credentials obtain the server's own token; a DELEGATED server forwards the "
                        + "caller's token instead. Use STORED, or token exchange.");
            }
            if (auth.effectivePlacement() == McpCredentialPlacement.BASIC) {
                problems.add("An OAuth access token goes as Bearer or in a named header, not as Basic.");
            }
            problems.addAll(com.dvarahq.gateway.core.oauth.UpstreamOAuthRules.problems(auth.getOauth(),
                    oauthPlaintextAllowed, authorizationCodeAllowed));
        }
        if (auth.hasSigV4()) {
            // the signature is the credential: there is no caller's token to sign with and no header to place.
            if (authMode == McpAuthMode.DELEGATED) {
                problems.add("SigV4 signs with AWS credentials the gateway holds; a DELEGATED server forwards the "
                        + "caller's token instead. Use STORED.");
            }
            if (auth.hasOAuth()) {
                problems.add("A server signs with SigV4 or obtains an OAuth token, not both.");
            }
            if (auth.getPlacement() != null && auth.getPlacement() != McpCredentialPlacement.BEARER
                    || !blank(auth.getHeaderName()) || !blank(auth.getScheme())) {
                problems.add("A SigV4 signature goes in Authorization; a credential placement, header name or scheme "
                        + "does not apply.");
            }
            problems.addAll(com.dvarahq.gateway.core.aws.UpstreamSigV4Rules.problems(auth.getSigv4()));
        }
        Set<String> used = new LinkedHashSet<>();
        McpCredentialPlacement placement = auth.effectivePlacement();
        switch (placement) {
            case BEARER, BASIC -> {
                if (!blank(auth.getHeaderName()) || !blank(auth.getScheme())) {
                    problems.add("A credential header name and scheme are only for the HEADER placement.");
                }
                if (placement == McpCredentialPlacement.BASIC && authMode == McpAuthMode.DELEGATED) {
                    problems.add("Basic needs a stored user:password secret; a DELEGATED server forwards the "
                            + "caller's token. Use BEARER or HEADER.");
                }
                used.add("authorization");
            }
            case HEADER -> {
                String name = auth.getHeaderName();
                if (blank(name)) {
                    problems.add("The HEADER placement needs a header name, such as X-API-Key.");
                } else {
                    String nameProblem = nameProblem(name, "Credential header");
                    if (nameProblem != null) {
                        problems.add(nameProblem);
                    } else {
                        used.add(name.trim().toLowerCase(Locale.ROOT));
                    }
                }
                if (!blank(auth.getScheme()) && !SCHEME.matcher(auth.getScheme().trim()).matches()) {
                    problems.add("The credential scheme must be one word of letters, digits or ._~+/- "
                            + "(at most 32), such as Token.");
                }
            }
        }
        List<McpUpstreamHeader> headers = auth.getHeaders() != null ? auth.getHeaders() : List.of();
        if (headers.size() > MAX_HEADERS) {
            problems.add("At most " + MAX_HEADERS + " static headers.");
        }
        for (McpUpstreamHeader h : headers) {
            if (h == null || blank(h.getName())) {
                problems.add("Every static header needs a name.");
                continue;
            }
            String label = "Header " + h.getName().trim();
            String nameProblem = nameProblem(h.getName(), label);
            if (nameProblem != null) {
                problems.add(nameProblem);
                continue;
            }
            if ("authorization".equalsIgnoreCase(h.getName().trim())) {
                problems.add("Authorization carries the credential; set the credential placement instead of a "
                        + "static Authorization header.");
                continue;
            }
            if (auth.hasSigV4() && amz(h.getName())) {
                problems.add(label + ": an x-amz- header is set by the SigV4 signature.");
                continue;
            }
            if (!used.add(h.getName().trim().toLowerCase(Locale.ROOT))) {
                problems.add(label + " is set twice.");
            }
            if (h.getKind() == null) {
                problems.add(label + " needs a kind: LITERAL, SECRET or TEMPLATE.");
                continue;
            }
            if (blank(h.getValue())) {
                problems.add(label + " needs a value.");
                continue;
            }
            String valueProblem = valueProblem(h.getValue());
            if (valueProblem != null) {
                problems.add(label + ": " + valueProblem);
                continue;
            }
            if (h.getKind() == McpUpstreamHeader.Kind.TEMPLATE) {
                String templateProblem = templateProblem(h.getValue());
                if (templateProblem != null) {
                    problems.add(label + ": " + templateProblem);
                }
            }
        }
        List<String> forward = auth.getForwardHeaders() != null ? auth.getForwardHeaders() : List.of();
        if (forward.size() > MAX_HEADERS) {
            problems.add("At most " + MAX_HEADERS + " forwarded headers.");
        }
        for (String name : forward) {
            if (blank(name)) {
                problems.add("A forwarded header needs a name.");
                continue;
            }
            String nameProblem = nameProblem(name, "Forwarded header " + name.trim());
            if (nameProblem != null) {
                problems.add(nameProblem);
            } else if ("authorization".equalsIgnoreCase(name.trim())) {
                problems.add("Authorization can never be forwarded from the client.");
            } else if (auth.hasSigV4() && amz(name)) {
                problems.add("Forwarded header " + name.trim() + ": an x-amz- header is set by the SigV4 signature.");
            } else if (!used.add(name.trim().toLowerCase(Locale.ROOT))) {
                problems.add("Forwarded header " + name.trim() + " is already set by the gateway.");
            }
        }
        return problems;
    }

    /**
     * why a server's stored credential and its OAuth setting cannot both be set, or null. A server with OAuth
     * has no stored credential, so a token that cannot be obtained never falls back to one.
     */
    public static String oauthConflict(McpUpstreamAuth auth, String credentialRef) {
        if (auth != null && auth.hasOAuth() && credentialRef != null && !credentialRef.isBlank()) {
            return "A server that obtains its token with OAuth has no stored credential. Clear the credential "
                    + "reference; the client secret goes in the OAuth settings.";
        }
        return null;
    }

    /**
     * why a server's delegation choice does not fit, or null. A DELEGATED server says how the caller's token
     * reaches it: exchanged at a token endpoint, or passed through unchanged by an explicit choice. Never both, never
     * neither, so forwarding a caller's token is never a quiet default. A STORED server passes nothing through.
     */
    public static String delegationProblem(McpUpstreamAuth auth, McpAuthMode authMode, boolean passthrough) {
        boolean exchange = auth != null && auth.hasTokenExchange();
        if (authMode == McpAuthMode.DELEGATED) {
            if (exchange && passthrough) {
                return "A DELEGATED server either exchanges the caller's token or passes it through, not both.";
            }
            if (!exchange && !passthrough) {
                return "A DELEGATED server must say how the caller's token reaches the server: exchange it for a "
                        + "token scoped to the server (token exchange), or pass it through unchanged.";
            }
        } else if (passthrough) {
            return "Passing the caller's token through is for a DELEGATED server.";
        }
        return null;
    }

    /**
     * why a server's SigV4 setting does not fit the rest of it, or null: the credential reference (STORED needs
     * one, GATEWAY takes none) and the transport (a STDIO server is a local process, with nothing to sign).
     */
    public static String sigv4Conflict(McpUpstreamAuth auth, String credentialRef, McpTransport transport) {
        if (auth == null || !auth.hasSigV4()) {
            return null;
        }
        if (transport == McpTransport.STDIO) {
            return "A STDIO server is a local process; SigV4 signs HTTP requests only.";
        }
        return com.dvarahq.gateway.core.aws.UpstreamSigV4Rules.credentialProblem(auth.getSigv4(), credentialRef);
    }

    private static boolean amz(String name) {
        return name != null && name.trim().toLowerCase(Locale.ROOT).startsWith("x-amz-");
    }

    /** {@link #problems}, as one exception for a form or an import. */
    public static void validate(McpUpstreamAuth auth, McpAuthMode authMode) {
        List<String> problems = problems(auth, authMode);
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException(String.join(" ", problems));
        }
    }

    /** Why a value cannot be sent, or null: a line break or other control character, or too long. */
    public static String valueProblem(String value) {
        if (value == null) {
            return null;
        }
        if (value.length() > MAX_VALUE_LENGTH) {
            return "the value is longer than " + MAX_VALUE_LENGTH + " characters";
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c < 0x20 && c != '\t') || c == 0x7f) {
                return "the value holds a line break or another control character";
            }
        }
        return null;
    }

    /**
     * Fills a template's placeholders from the caller.
     *
     * @param variables the caller's value for a placeholder name, or null when it has none
     * @return the value, or null when a placeholder has no value (the call is then refused)
     */
    public static String render(String template, Function<String, String> variables) {
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String value = variables.apply(m.group(1));
            if (value == null || value.isBlank()) {
                return null;
            }
            m.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        m.appendTail(out);
        return out.toString();
    }

    /** The placeholder names a template uses, in order. */
    public static List<String> placeholders(String template) {
        List<String> names = new ArrayList<>();
        Matcher m = PLACEHOLDER.matcher(template == null ? "" : template);
        while (m.find()) {
            names.add(m.group(1));
        }
        return names;
    }

    // ---- the form's text ------------------------------------------------------------------------------------

    /** What a secret header's value starts with in the form's text. */
    public static final String SECRET_PREFIX = "secret:";

    /**
     * Reads the form's static headers: one per line, {@code Name: value}. A value {@code secret:<reference>} is a
     * secret reference; a value with a {@code {{placeholder}}} is a template; anything else is a literal.
     *
     * @return null for blank text
     * @throws IllegalArgumentException for a line with no colon
     */
    public static List<McpUpstreamHeader> parseHeaders(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        List<McpUpstreamHeader> headers = new ArrayList<>();
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw new IllegalArgumentException("Each header line must read Name: value.");
            }
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            McpUpstreamHeader.Kind kind;
            if (value.regionMatches(true, 0, SECRET_PREFIX, 0, SECRET_PREFIX.length())) {
                kind = McpUpstreamHeader.Kind.SECRET;
                value = value.substring(SECRET_PREFIX.length()).trim();
            } else if (PLACEHOLDER.matcher(value).find()) {
                kind = McpUpstreamHeader.Kind.TEMPLATE;
            } else {
                kind = McpUpstreamHeader.Kind.LITERAL;
            }
            headers.add(McpUpstreamHeader.builder().name(name).kind(kind).value(value).build());
        }
        return headers.isEmpty() ? null : headers;
    }

    /** The form's text for stored headers; the reverse of {@link #parseHeaders}. */
    public static String formatHeaders(List<McpUpstreamHeader> headers) {
        if (headers == null || headers.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (McpUpstreamHeader h : headers) {
            if (h == null) {
                continue;
            }
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append(h.getName()).append(": ");
            if (h.getKind() == McpUpstreamHeader.Kind.SECRET) {
                out.append(SECRET_PREFIX);
            }
            out.append(h.getValue());
        }
        return out.toString();
    }

    /** Reads a comma- or space-separated list of header names; null for blank text. */
    public static List<String> parseNames(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        List<String> names = new ArrayList<>();
        for (String part : text.split("[,\\s]+")) {
            if (!part.isBlank()) {
                names.add(part.trim());
            }
        }
        return names.isEmpty() ? null : names;
    }

    /**
     * The names of the headers a server's settings send, in order, for an audit record. Never a value: the credential
     * header and static headers by name, and forwarded ones by name.
     */
    public static List<String> headerNames(McpUpstreamAuth auth) {
        List<String> names = new ArrayList<>();
        if (auth == null) {
            return names;
        }
        if (auth.effectivePlacement() == McpCredentialPlacement.HEADER && !blank(auth.getHeaderName())) {
            names.add(auth.getHeaderName().trim());
        }
        if (auth.getHeaders() != null) {
            auth.getHeaders().stream().filter(h -> h != null && !blank(h.getName()))
                    .forEach(h -> names.add(h.getName().trim()));
        }
        return names;
    }

    /** For an audit record: each static header's name with its kind, never its value. */
    public static Map<String, String> headerKinds(McpUpstreamAuth auth) {
        Map<String, String> kinds = new java.util.LinkedHashMap<>();
        if (auth != null && auth.getHeaders() != null) {
            for (McpUpstreamHeader h : auth.getHeaders()) {
                if (h != null && !blank(h.getName()) && h.getKind() != null) {
                    kinds.put(h.getName().trim(), h.getKind().name().toLowerCase(Locale.ROOT));
                }
            }
        }
        return kinds;
    }

    private static String nameProblem(String name, String label) {
        String trimmed = name.trim();
        if (trimmed.length() > MAX_NAME_LENGTH || !TOKEN.matcher(trimmed).matches()) {
            return label + " is not a valid header name.";
        }
        if (isReserved(trimmed)) {
            return label + " cannot be set: the gateway sets it, or it must never cross the gateway.";
        }
        return null;
    }

    private static String templateProblem(String template) {
        List<String> names = placeholders(template);
        if (names.isEmpty()) {
            return "a template needs at least one placeholder, such as {{user.id}}";
        }
        for (String name : names) {
            if (!VARIABLES.contains(name)
                    && !(name.startsWith(CLAIM_PREFIX) && name.length() > CLAIM_PREFIX.length())) {
                return "unknown placeholder {{" + name + "}}; use user.id, workspace.id, key.id, auth.issuer, "
                        + "client.id or claim.<name>";
            }
        }
        String rest = PLACEHOLDER.matcher(template).replaceAll("");
        if (rest.contains("{{") || rest.contains("}}")) {
            return "a placeholder is not closed";
        }
        return null;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}

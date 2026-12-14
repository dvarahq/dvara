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
package com.dvarahq.a2a.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The security schemes and security requirements of the Agent Card the gateway serves, written in the shape
 * of the version the card is served in. See {@code docs/adr/A2A-VERSION-POLICY.md} § 13.
 *
 * <p>The two versions use the same key, {@code securitySchemes}, for different shapes, so one card cannot carry both:
 * <ul>
 *   <li><b>0.3</b> (OpenAPI): {@code {"type": "http", "scheme": "bearer"}}; requirements in {@code security},
 *       {@code [{"bearer": []}]}, on the card and on each skill.</li>
 *   <li><b>1.0</b> ({@code a2a.proto}, a {@code oneof}): {@code {"httpAuthSecurityScheme": {"scheme": "bearer"}}};
 *       requirements in {@code securityRequirements}, {@code [{"schemes": {"bearer": {"list": []}}}]}.</li>
 * </ul>
 * Each scheme is read in whichever shape the peer wrote it and written in the card's version. The fields map one to
 * one, except:
 * <ul>
 *   <li>1.0's OAuth 2.0 {@code deviceCode} flow has no 0.3 form. It is left out of the 0.3 card; a scheme with no
 *       other flow is left out whole.</li>
 *   <li>1.0's {@code pkceRequired} has no 0.3 field. It is left out of the 0.3 card.</li>
 *   <li>A scheme that is in neither shape is left out of both cards.</li>
 * </ul>
 * What is left out is named, with the reason, in {@code x-dvara-security-schemes-omitted} on the served card. A
 * requirement that names a scheme left out is left out too: the caller could not meet it.
 */
public final class A2aCardSecurity {

    /** The served card's member that names what could not be written in its version, and why. */
    public static final String OMITTED_KEY = "x-dvara-security-schemes-omitted";

    private static final String API_KEY = "apiKeySecurityScheme";
    private static final String HTTP = "httpAuthSecurityScheme";
    private static final String OAUTH2 = "oauth2SecurityScheme";
    private static final String OIDC = "openIdConnectSecurityScheme";
    private static final String MTLS = "mtlsSecurityScheme";
    private static final List<String> V1_WRAPPERS = List.of(API_KEY, HTTP, OAUTH2, OIDC, MTLS);

    /** The 0.3 flows, which are also 1.0's except {@code deviceCode}. */
    private static final List<String> V03_FLOWS = List.of("authorizationCode", "clientCredentials", "implicit", "password");
    private static final Set<String> V03_TYPES = Set.of("apiKey", "http", "oauth2", "openIdConnect", "mutualTLS");

    private A2aCardSecurity() {
    }

    /**
     * Rewrites {@code card} (a copy the caller owns) so its schemes and requirements are in {@code version}'s shape,
     * and removes the other version's requirement key. A card that declares no schemes and no requirements is left
     * as it is.
     *
     * @param version {@link A2aProtocolVersions#V0_3} or {@link A2aProtocolVersions#V1_0}
     */
    public static void write(Map<String, Object> card, String version) {
        boolean v1 = A2aProtocolVersions.V1_0.equals(version);
        List<Map<String, Object>> omitted = new ArrayList<>();
        Set<String> dropped = new java.util.HashSet<>();

        Object rawSchemes = card.get("securitySchemes");
        if (rawSchemes instanceof Map<?, ?> schemes) {
            Map<String, Object> out = new LinkedHashMap<>();
            schemes.forEach((k, v) -> {
                String name = String.valueOf(k);
                Map<String, Object> written = v instanceof Map<?, ?> scheme
                        ? (v1 ? toV1(name, scheme, omitted) : toV03(name, scheme, omitted)) : null;
                if (written != null) {
                    out.put(name, written);
                } else {
                    dropped.add(name);
                    if (!(v instanceof Map<?, ?>)) {
                        omitted.add(omission(name, "not a security scheme object"));
                    }
                }
            });
            card.put("securitySchemes", out);
        }

        writeRequirements(card, v1, dropped, omitted, "the card");
        if (card.get("skills") instanceof List<?> skills) {
            List<Object> out = new ArrayList<>(skills.size());
            for (Object s : skills) {
                if (s instanceof Map<?, ?> skill) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    skill.forEach((k, v) -> copy.put(String.valueOf(k), v));
                    writeRequirements(copy, v1, dropped, omitted,
                            "skill '" + A2aProtocolVersions.echo(String.valueOf(copy.get("id"))) + "'");
                    out.add(copy);
                } else {
                    out.add(s);
                }
            }
            card.put("skills", out);
        }
        if (!omitted.isEmpty()) {
            card.put(OMITTED_KEY, omitted);
        }
    }

    // ------------------------------------------------------------------------------------------- schemes

    /** One scheme in the 1.0 shape, or null when it has none (the reason added to {@code omitted}). */
    private static Map<String, Object> toV1(String name, Map<?, ?> scheme, List<Map<String, Object>> omitted) {
        for (String wrapper : V1_WRAPPERS) {
            if (field(scheme, wrapper) instanceof Map<?, ?> body) {
                return Map.of(wrapper, copy(body));
            }
        }
        String type = field(scheme, "type") instanceof String t ? t : null;
        if (type == null || !V03_TYPES.contains(type)) {
            omitted.add(omission(name, "not a security scheme of A2A 0.3 or 1.0"));
            return null;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        switch (type) {
            case "apiKey" -> {
                put(body, "description", scheme.get("description"));
                put(body, "location", scheme.get("in"));
                put(body, "name", scheme.get("name"));
                return Map.of(API_KEY, body);
            }
            case "http" -> {
                put(body, "description", scheme.get("description"));
                put(body, "scheme", scheme.get("scheme"));
                put(body, "bearerFormat", scheme.get("bearerFormat"));
                return Map.of(HTTP, body);
            }
            case "oauth2" -> {
                put(body, "description", scheme.get("description"));
                Map<String, Object> flows = new LinkedHashMap<>();
                if (scheme.get("flows") instanceof Map<?, ?> f) {
                    for (String flow : V03_FLOWS) {
                        if (f.get(flow) instanceof Map<?, ?> fb) {
                            flows.put(flow, copy(fb));
                        }
                    }
                }
                body.put("flows", flows);
                put(body, "oauth2MetadataUrl", scheme.get("oauth2MetadataUrl"));
                return Map.of(OAUTH2, body);
            }
            case "openIdConnect" -> {
                put(body, "description", scheme.get("description"));
                put(body, "openIdConnectUrl", scheme.get("openIdConnectUrl"));
                return Map.of(OIDC, body);
            }
            default -> {   // mutualTLS
                put(body, "description", scheme.get("description"));
                return Map.of(MTLS, body);
            }
        }
    }

    /** One scheme in the 0.3 shape, or null when it has none (the reason added to {@code omitted}). */
    private static Map<String, Object> toV03(String name, Map<?, ?> scheme, List<Map<String, Object>> omitted) {
        if (scheme.get("type") instanceof String t && V03_TYPES.contains(t)) {
            Map<String, Object> out = copy(scheme);
            V1_WRAPPERS.forEach(out::remove);
            return out;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (field(scheme, API_KEY) instanceof Map<?, ?> b) {
            out.put("type", "apiKey");
            put(out, "description", field(b, "description"));
            put(out, "in", field(b, "location"));
            put(out, "name", field(b, "name"));
        } else if (field(scheme, HTTP) instanceof Map<?, ?> b) {
            out.put("type", "http");
            put(out, "description", field(b, "description"));
            put(out, "scheme", field(b, "scheme"));
            put(out, "bearerFormat", field(b, "bearerFormat"));
        } else if (field(scheme, OAUTH2) instanceof Map<?, ?> b) {
            Map<String, Object> flows = new LinkedHashMap<>();
            Map<?, ?> in = field(b, "flows") instanceof Map<?, ?> f ? f : Map.of();
            for (String flow : V03_FLOWS) {
                if (field(in, flow) instanceof Map<?, ?> fb) {
                    flows.put(flow, v03Flow(fb));
                    if (flow.equals("authorizationCode") && field(fb, "pkceRequired") != null) {
                        omitted.add(omission(name, "pkceRequired has no A2A 0.3 field; the flow is kept without it"));
                    }
                }
            }
            if (field(in, "deviceCode") != null) {
                omitted.add(omission(name, flows.isEmpty()
                        ? "the OAuth 2.0 deviceCode flow has no A2A 0.3 form, and the scheme has no other flow"
                        : "the OAuth 2.0 deviceCode flow has no A2A 0.3 form; the scheme's other flows are kept"));
            }
            if (flows.isEmpty()) {
                if (field(in, "deviceCode") == null) {
                    omitted.add(omission(name, "an OAuth 2.0 scheme with no flow"));
                }
                return null;
            }
            out.put("type", "oauth2");
            put(out, "description", field(b, "description"));
            out.put("flows", flows);
            put(out, "oauth2MetadataUrl", field(b, "oauth2MetadataUrl"));
        } else if (field(scheme, OIDC) instanceof Map<?, ?> b) {
            out.put("type", "openIdConnect");
            put(out, "description", field(b, "description"));
            put(out, "openIdConnectUrl", field(b, "openIdConnectUrl"));
        } else if (field(scheme, MTLS) instanceof Map<?, ?> b) {
            out.put("type", "mutualTLS");
            put(out, "description", field(b, "description"));
        } else {
            omitted.add(omission(name, "not a security scheme of A2A 0.3 or 1.0"));
            return null;
        }
        return out;
    }

    /** A 1.0 flow in 0.3's shape: the URLs and scopes (0.3 requires {@code scopes}), without {@code pkceRequired}. */
    private static Map<String, Object> v03Flow(Map<?, ?> flow) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String f : List.of("authorizationUrl", "tokenUrl", "refreshUrl")) {
            put(out, f, field(flow, f));
        }
        out.put("scopes", field(flow, "scopes") instanceof Map<?, ?> s ? copy(s) : new LinkedHashMap<>());
        return out;
    }

    // ---------------------------------------------------------------------------------------- requirements

    /**
     * Writes one object's requirements (the card's or a skill's) in the version's key, from either version's key,
     * and removes the other key. A requirement that names a scheme left out is left out.
     */
    private static void writeRequirements(Map<String, Object> target, boolean v1, Set<String> dropped,
                                          List<Map<String, Object>> omitted, String where) {
        Object v1Key = target.containsKey("securityRequirements") ? target.get("securityRequirements")
                : target.get("security_requirements");
        Object v03Key = target.get("security");
        if (v1Key == null && v03Key == null) {
            return;
        }
        List<Map<String, List<Object>>> requirements = v1Key instanceof List<?> l1 ? fromV1(l1)
                : v03Key instanceof List<?> l03 ? fromV03(l03) : List.of();
        target.remove("securityRequirements");
        target.remove("security_requirements");
        target.remove("security");

        List<Map<String, List<Object>>> kept = new ArrayList<>();
        for (Map<String, List<Object>> r : requirements) {
            if (r.keySet().stream().anyMatch(dropped::contains)) {
                omitted.add(Map.of("requirement", where,
                        "reason", "names a scheme left out of this version's card: " + String.join(", ", r.keySet())));
            } else {
                kept.add(r);
            }
        }
        if (kept.isEmpty() && !requirements.isEmpty()) {
            return;    // every alternative named a scheme left out: no requirement is better than an unmeetable one
        }
        if (v1) {
            List<Object> out = new ArrayList<>();
            for (Map<String, List<Object>> r : kept) {
                Map<String, Object> schemes = new LinkedHashMap<>();
                r.forEach((name, scopes) -> schemes.put(name, Map.of("list", scopes)));
                out.add(Map.of("schemes", schemes));
            }
            target.put("securityRequirements", out);
        } else {
            target.put("security", new ArrayList<>(kept));
        }
    }

    /** 1.0's {@code [{"schemes": {"name": {"list": [...]}}}]} as {@code [{"name": [...]}]}. */
    private static List<Map<String, List<Object>>> fromV1(List<?> list) {
        List<Map<String, List<Object>>> out = new ArrayList<>();
        for (Object o : list) {
            Map<String, List<Object>> r = new LinkedHashMap<>();
            if (o instanceof Map<?, ?> m && m.get("schemes") instanceof Map<?, ?> schemes) {
                schemes.forEach((name, scopes) -> r.put(String.valueOf(name),
                        scopes instanceof Map<?, ?> s && s.get("list") instanceof List<?> l
                                ? new ArrayList<>(l) : new ArrayList<>()));
            }
            out.add(r);
        }
        return out;
    }

    /** 0.3's {@code [{"name": [...]}]}. */
    private static List<Map<String, List<Object>>> fromV03(List<?> list) {
        List<Map<String, List<Object>>> out = new ArrayList<>();
        for (Object o : list) {
            Map<String, List<Object>> r = new LinkedHashMap<>();
            if (o instanceof Map<?, ?> m) {
                m.forEach((name, scopes) -> r.put(String.valueOf(name),
                        scopes instanceof List<?> l ? new ArrayList<>(l) : new ArrayList<>()));
            }
            out.add(r);
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------- helpers

    /**
     * A 1.0 field by its JSON name, or by its proto name ({@code bearer_format}), which ProtoJSON also reads. Never
     * used on a map whose keys are data (a flow's {@code scopes}).
     */
    private static Object field(Map<?, ?> m, String jsonName) {
        Object v = m.get(jsonName);
        return v != null ? v : m.get(snake(jsonName));
    }

    private static String snake(String camel) {
        StringBuilder b = new StringBuilder(camel.length() + 4);
        for (char c : camel.toCharArray()) {
            if (Character.isUpperCase(c)) {
                b.append('_').append(Character.toLowerCase(c));
            } else {
                b.append(c);
            }
        }
        return b.toString();
    }

    private static void put(Map<String, Object> out, String key, Object value) {
        if (value != null) {
            out.put(key, value);
        }
    }

    private static Map<String, Object> copy(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    private static Map<String, Object> omission(String scheme, String reason) {
        return Map.of("scheme", A2aProtocolVersions.echo(scheme), "reason", reason);
    }
}

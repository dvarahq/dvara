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
package com.dvarahq.gateway.core.a2a.card;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The JSON a signer of each Agent Card version signed, rebuilt from the card as served. See
 * {@code docs/adr/A2A-AGENT-CARD-SIGNATURES.md}.
 *
 * <p>A2A v1.0.1 §8.4.3: a verifier must "remove properties with default values from the received Agent Card",
 * exclude {@code signatures}, canonicalize with RFC 8785 and verify. §8.4.1 says what a default is: the card's
 * Protocol Buffer field presence (§5.7). A field marked {@code REQUIRED} is always kept; a field with the
 * {@code optional} keyword is kept when it is present; any other field is dropped when it holds its default
 * ({@code ""}, {@code false}, {@code 0}, an empty array or an empty map). A message field is kept when present. And
 * §5.7 signs the card "reconstructed" from its Protocol Buffer form, so a field the v1.0 {@code AgentCard} does not
 * have is not part of what was signed. A server that serves v0.3 callers too writes the v0.3 fields ({@code url},
 * {@code preferredTransport}, {@code protocolVersion}, {@code security}, a scheme's {@code type}) beside the v1.0
 * ones; the a2a-python SDK does this, and signs only the v1.0 card.
 *
 * <p>Each form is a function of the card as served, so a signature over one form cannot cover a card that differs
 * in any field the form keeps. The forms, in the order they are tried:
 * <ol>
 *   <li>{@link Form#AS_SERVED} — the card, less {@code signatures}. A signer that serves exactly what it signed, and
 *       every card that verified .</li>
 *   <li>{@link Form#V1_0} (v1.0 cards) — §8.4.3: the card rebuilt over the v1.0 {@code AgentCard} schema, with
 *       default-valued fields removed by the presence rules above.</li>
 *   <li>{@link Form#V1_0_REFERENCE_SDK} (v1.0 cards) — {@link Form#V1_0} with every empty string, array and object
 *       then removed, at any depth. This is what the a2a-python 1.x signer produces ({@code MessageToDict}, then
 *       {@code _clean_empty}); it differs from §8.4.1 only for an empty value, for example a security requirement
 *       with no scopes, {@code {"schemes": {"bearer": {}}}}, which it drops.</li>
 *   <li>{@link Form#V0_3_REFERENCE_SDK} (v0.3 cards) — the v0.3 specification defines no canonical form. Its
 *       reference SDK signs the card with fields equal to their default removed ({@code protocolVersion "0.3.0"},
 *       {@code preferredTransport "JSONRPC"}, each security scheme's {@code type}), nulls removed and empty values
 *       removed. Fields it does not know are kept, so they must be signed.</li>
 * </ol>
 * A v1.0 card is never read as v0.3 to verify it, and a v0.3 card is never rebuilt over the v1.0 schema.
 */
public final class A2aCardCanonicalForms {

    /** Which rebuilt JSON a signature verified over. */
    public enum Form {
        AS_SERVED("as served"),
        V1_0("A2A 1.0 §8.4.3, default values removed"),
        V1_0_REFERENCE_SDK("A2A 1.0, default and empty values removed, as the a2a-python SDK signs"),
        V0_3_REFERENCE_SDK("A2A 0.3, default and empty values removed, as the a2a-python SDK signs");

        private final String label;

        Form(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    private A2aCardCanonicalForms() {
    }

    /** How a v1.0 field is written: §5.7 presence decides whether its default value is dropped. */
    private enum Shape { SCALAR, OPTIONAL_SCALAR, MESSAGE, REPEATED, MAP, STRUCT }

    /** A field of a v1.0 message: its shape, whether it is {@code REQUIRED}, and its message type, if any. */
    private record Field(Shape shape, boolean required, String type) {
    }

    private static Field req(Shape shape, String type) {
        return new Field(shape, true, type);
    }

    private static Field opt(Shape shape, String type) {
        return new Field(shape, false, type);
    }

    private static final Field STR = opt(Shape.SCALAR, null);
    private static final Field REQ_STR = req(Shape.SCALAR, null);
    private static final Field OPT_SCALAR = opt(Shape.OPTIONAL_SCALAR, null);
    private static final Field STRINGS = opt(Shape.REPEATED, null);
    private static final Field REQ_STRINGS = req(Shape.REPEATED, null);
    private static final Field STRING_MAP = opt(Shape.MAP, null);
    private static final Field REQ_STRING_MAP = req(Shape.MAP, null);

    /**
     * The v1.0 Agent Card messages, from {@code specification/a2a.proto} at v1.0.1, by their JSON names.
     * {@code signatures} is left out: it is never part of the signed content.
     */
    private static final Map<String, Map<String, Field>> V1_SCHEMA = Map.ofEntries(
            Map.entry("AgentCard", Map.ofEntries(
                    Map.entry("name", REQ_STR),
                    Map.entry("description", REQ_STR),
                    Map.entry("supportedInterfaces", req(Shape.REPEATED, "AgentInterface")),
                    Map.entry("provider", opt(Shape.MESSAGE, "AgentProvider")),
                    Map.entry("version", REQ_STR),
                    Map.entry("documentationUrl", OPT_SCALAR),
                    Map.entry("capabilities", req(Shape.MESSAGE, "AgentCapabilities")),
                    Map.entry("securitySchemes", opt(Shape.MAP, "SecurityScheme")),
                    Map.entry("securityRequirements", opt(Shape.REPEATED, "SecurityRequirement")),
                    Map.entry("defaultInputModes", REQ_STRINGS),
                    Map.entry("defaultOutputModes", REQ_STRINGS),
                    Map.entry("skills", req(Shape.REPEATED, "AgentSkill")),
                    Map.entry("iconUrl", OPT_SCALAR))),
            Map.entry("AgentInterface", Map.of(
                    "url", REQ_STR, "protocolBinding", REQ_STR, "tenant", STR, "protocolVersion", REQ_STR)),
            Map.entry("AgentProvider", Map.of("url", REQ_STR, "organization", REQ_STR)),
            Map.entry("AgentCapabilities", Map.of(
                    "streaming", OPT_SCALAR, "pushNotifications", OPT_SCALAR,
                    "extensions", opt(Shape.REPEATED, "AgentExtension"), "extendedAgentCard", OPT_SCALAR)),
            Map.entry("AgentExtension", Map.of(
                    "uri", STR, "description", STR, "required", STR, "params", opt(Shape.STRUCT, null))),
            Map.entry("AgentSkill", Map.of(
                    "id", REQ_STR, "name", REQ_STR, "description", REQ_STR, "tags", REQ_STRINGS,
                    "examples", STRINGS, "inputModes", STRINGS, "outputModes", STRINGS,
                    "securityRequirements", opt(Shape.REPEATED, "SecurityRequirement"))),
            Map.entry("SecurityRequirement", Map.of("schemes", opt(Shape.MAP, "StringList"))),
            Map.entry("StringList", Map.of("list", STRINGS)),
            // A oneof: each member has presence, so a member that is present is kept.
            Map.entry("SecurityScheme", Map.of(
                    "apiKeySecurityScheme", opt(Shape.MESSAGE, "APIKeySecurityScheme"),
                    "httpAuthSecurityScheme", opt(Shape.MESSAGE, "HTTPAuthSecurityScheme"),
                    "oauth2SecurityScheme", opt(Shape.MESSAGE, "OAuth2SecurityScheme"),
                    "openIdConnectSecurityScheme", opt(Shape.MESSAGE, "OpenIdConnectSecurityScheme"),
                    "mtlsSecurityScheme", opt(Shape.MESSAGE, "MutualTlsSecurityScheme"))),
            Map.entry("APIKeySecurityScheme", Map.of("description", STR, "location", REQ_STR, "name", REQ_STR)),
            Map.entry("HTTPAuthSecurityScheme", Map.of("description", STR, "scheme", REQ_STR, "bearerFormat", STR)),
            Map.entry("OAuth2SecurityScheme", Map.of(
                    "description", STR, "flows", req(Shape.MESSAGE, "OAuthFlows"), "oauth2MetadataUrl", STR)),
            Map.entry("OpenIdConnectSecurityScheme", Map.of("description", STR, "openIdConnectUrl", REQ_STR)),
            Map.entry("MutualTlsSecurityScheme", Map.of("description", STR)),
            Map.entry("OAuthFlows", Map.of(
                    "authorizationCode", opt(Shape.MESSAGE, "AuthorizationCodeOAuthFlow"),
                    "clientCredentials", opt(Shape.MESSAGE, "ClientCredentialsOAuthFlow"),
                    "implicit", opt(Shape.MESSAGE, "ImplicitOAuthFlow"),
                    "password", opt(Shape.MESSAGE, "PasswordOAuthFlow"),
                    "deviceCode", opt(Shape.MESSAGE, "DeviceCodeOAuthFlow"))),
            Map.entry("AuthorizationCodeOAuthFlow", Map.of(
                    "authorizationUrl", REQ_STR, "tokenUrl", REQ_STR, "refreshUrl", STR,
                    "scopes", REQ_STRING_MAP, "pkceRequired", STR)),
            Map.entry("ClientCredentialsOAuthFlow", Map.of(
                    "tokenUrl", REQ_STR, "refreshUrl", STR, "scopes", REQ_STRING_MAP)),
            Map.entry("DeviceCodeOAuthFlow", Map.of(
                    "deviceAuthorizationUrl", REQ_STR, "tokenUrl", REQ_STR, "refreshUrl", STR,
                    "scopes", REQ_STRING_MAP)),
            Map.entry("ImplicitOAuthFlow", Map.of("authorizationUrl", STR, "refreshUrl", STR, "scopes", STRING_MAP)),
            Map.entry("PasswordOAuthFlow", Map.of("tokenUrl", STR, "refreshUrl", STR, "scopes", STRING_MAP)));

    /** The v0.3 security scheme types, each the default {@code type} of its own scheme class in the reference SDK. */
    private static final Set<String> V03_SCHEME_TYPES = Set.of("apiKey", "http", "oauth2", "openIdConnect", "mutualTLS");

    /** The forms to try for a card of this version, in order. Each is the card less {@code signatures}. */
    public static List<Form> formsFor(String version) {
        return A2aAgentCard.V1_0.equals(version)
                ? List.of(Form.AS_SERVED, Form.V1_0, Form.V1_0_REFERENCE_SDK)
                : List.of(Form.AS_SERVED, Form.V0_3_REFERENCE_SDK);
    }

    /** The card rebuilt in this form, without {@code signatures}. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> rebuild(Map<String, Object> card, Form form) {
        return switch (form) {
            case AS_SERVED -> {
                Map<String, Object> out = new LinkedHashMap<>(card);
                out.remove("signatures");
                yield out;
            }
            case V1_0 -> v1(card, "AgentCard", true);
            case V1_0_REFERENCE_SDK -> {
                Object cleaned = cleanEmpty(v1(card, "AgentCard", true));
                yield cleaned instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
            }
            case V0_3_REFERENCE_SDK -> {
                Map<String, Object> out = new LinkedHashMap<>(card);
                out.remove("signatures");
                if ("0.3.0".equals(out.get("protocolVersion"))) {
                    out.remove("protocolVersion");
                }
                if ("JSONRPC".equals(out.get("preferredTransport"))) {
                    out.remove("preferredTransport");
                }
                if (out.get("securitySchemes") instanceof Map<?, ?> schemes) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    schemes.forEach((name, scheme) -> {
                        if (scheme instanceof Map<?, ?> s && s.get("type") instanceof String t
                                && V03_SCHEME_TYPES.contains(t)) {
                            Map<Object, Object> without = new LinkedHashMap<>(s);
                            without.remove("type");
                            copy.put(String.valueOf(name), without);
                        } else {
                            copy.put(String.valueOf(name), scheme);
                        }
                    });
                    out.put("securitySchemes", copy);
                }
                Object cleaned = cleanEmpty(out);
                yield cleaned instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
            }
        };
    }

    /**
     * The members of each v0.3 object the reference SDK's card model knows. Its model ignores any other
     * member, so a v0.3 SDK verifier canonicalizes the card without them.
     */
    private static final Map<String, Map<String, String>> V03_MODEL = Map.of(
            "AgentCard", mapOf("additionalInterfaces", "AgentInterface", "capabilities", "AgentCapabilities",
                    "defaultInputModes", "", "defaultOutputModes", "", "description", "", "documentationUrl", "",
                    "iconUrl", "", "name", "", "preferredTransport", "", "protocolVersion", "", "provider", "AgentProvider",
                    "security", "", "securitySchemes", "", "skills", "AgentSkill",
                    "supportsAuthenticatedExtendedCard", "", "url", "", "version", ""),
            "AgentInterface", mapOf("transport", "", "url", ""),
            "AgentCapabilities", mapOf("extensions", "AgentExtension", "pushNotifications", "",
                    "stateTransitionHistory", "", "streaming", ""),
            "AgentExtension", mapOf("description", "", "params", "", "required", "", "uri", ""),
            "AgentProvider", mapOf("organization", "", "url", ""),
            "AgentSkill", mapOf("description", "", "examples", "", "id", "", "inputModes", "", "name", "",
                    "outputModes", "", "security", "", "tags", ""));

    private static Map<String, String> mapOf(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    /**
     * A v0.3 card as the v0.3 reference SDK's verifier rebuilds it: {@link Form#V0_3_REFERENCE_SDK}, and then
     * only the members its card model knows. The gateway signs this form beside {@link Form#V0_3_REFERENCE_SDK}, so a
     * v0.3 SDK verifies the card it serves although the card carries {@code x-dvara-*} members. Never a form a card is
     * verified over here: a signature over fewer members cannot cover the card as served.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> v03SdkModel(Map<String, Object> card) {
        Object kept = cleanEmpty(known(rebuild(card, Form.V0_3_REFERENCE_SDK), "AgentCard"));   // what is left empty goes too
        return kept instanceof Map<?, ?> m ? (Map<String, Object>) m : new LinkedHashMap<>();
    }

    private static Object known(Object value, String type) {
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            list.forEach(o -> out.add(known(o, type)));
            return out;
        }
        Map<String, String> fields = V03_MODEL.get(type);
        if (!(value instanceof Map<?, ?> map) || fields == null) {
            return value;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        map.forEach((k, v) -> {
            String child = fields.get(String.valueOf(k));
            if (child != null) {
                out.put(String.valueOf(k), child.isEmpty() ? v : known(v, child));
            }
        });
        return out;
    }

    /**
     * The v1.0 card with only the fields of the v1.0 {@code AgentCard}, every value kept: what the gateway governs and
     * serves when a signature verified over a v1.0 form, so a field outside what was signed is never served as signed.
     */
    public static Map<String, Object> v1Fields(Map<String, Object> card) {
        return v1(card, "AgentCard", false);
    }

    /** Rebuild one v1.0 message: unknown fields dropped, and, when asked, default values dropped by §5.7. */
    private static Map<String, Object> v1(Map<?, ?> message, String type, boolean dropDefaults) {
        Map<String, Field> fields = V1_SCHEMA.get(type);
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : message.entrySet()) {
            String name = camel(String.valueOf(e.getKey()));
            Field field = fields.get(name);
            Object value = e.getValue();
            if (field == null || value == null) {
                continue;    // not a field of this message (or JSON null, which proto JSON reads as unset)
            }
            Object kept = switch (field.shape()) {
                case SCALAR -> !dropDefaults || field.required() || !isDefault(value) ? value : null;
                case OPTIONAL_SCALAR, STRUCT -> value;
                case MESSAGE -> value instanceof Map<?, ?> m ? v1(m, field.type(), dropDefaults) : value;
                case REPEATED -> value instanceof List<?> list
                        ? (dropDefaults && !field.required() && list.isEmpty() ? null : elements(list, field, dropDefaults))
                        : value;
                case MAP -> value instanceof Map<?, ?> map
                        ? (dropDefaults && !field.required() && map.isEmpty() ? null : values(map, field, dropDefaults))
                        : value;
            };
            if (kept != null) {
                out.put(name, kept);
            }
        }
        return out;
    }

    private static List<Object> elements(List<?> list, Field field, boolean dropDefaults) {
        List<Object> out = new ArrayList<>(list.size());
        for (Object o : list) {
            out.add(field.type() != null && o instanceof Map<?, ?> m ? v1(m, field.type(), dropDefaults) : o);
        }
        return out;
    }

    private static Map<String, Object> values(Map<?, ?> map, Field field, boolean dropDefaults) {
        Map<String, Object> out = new LinkedHashMap<>();
        map.forEach((k, v) -> out.put(String.valueOf(k),
                field.type() != null && v instanceof Map<?, ?> m ? v1(m, field.type(), dropDefaults) : v));
        return out;
    }

    /** The proto3 default of a scalar: the empty string, false, or zero. */
    private static boolean isDefault(Object value) {
        return "".equals(value) || Boolean.FALSE.equals(value)
                || value instanceof Number n && n.doubleValue() == 0d;
    }

    /** Proto JSON accepts a field's original name as well as its JSON name: {@code protocol_binding} is read as {@code protocolBinding}. */
    private static String camel(String name) {
        if (name.indexOf('_') < 0) {
            return name;
        }
        StringBuilder b = new StringBuilder(name.length());
        boolean upper = false;
        for (char c : name.toCharArray()) {
            if (c == '_') {
                upper = true;
            } else {
                b.append(upper ? Character.toUpperCase(c) : c);
                upper = false;
            }
        }
        return b.toString();
    }

    /** Remove empty strings, arrays and objects, and nulls, at any depth; null when nothing is left. */
    private static Object cleanEmpty(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            map.forEach((k, v) -> {
                Object c = cleanEmpty(v);
                if (c != null) {
                    out.put(String.valueOf(k), c);
                }
            });
            return out.isEmpty() ? null : out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            for (Object o : list) {
                Object c = cleanEmpty(o);
                if (c != null) {
                    out.add(c);
                }
            }
            return out.isEmpty() ? null : out;
        }
        if ("".equals(value)) {
            return null;
        }
        return value;
    }
}

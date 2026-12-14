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
package com.dvarahq.a2a.core.file;

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aApiKeyBinding;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aAuthScheme;
import com.dvarahq.gateway.core.a2a.A2aPolicy;
import com.dvarahq.gateway.core.a2a.A2aPolicyStatus;
import com.dvarahq.gateway.core.a2a.card.A2aCardSigningKey;
import com.dvarahq.gateway.core.registry.AllowedCallers;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.KeyUse;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

/**
 * The {@code a2a} section of {@code gateway.yaml}: the A2A agents, A2A policies, API-key bindings and Agent Card
 * signing keys of a gateway that runs alone, with no control plane.
 *
 * <pre>
 * a2a:
 *   agents:
 *     - agent_id: billing            # required
 *       workspace: default           # default: default
 *       endpoint_url: https://billing.example.com/a2a   # required
 *       card_url: https://billing.example.com/.well-known/agent-card.json
 *       skills_allow_list: [refund]
 *       auth_scheme: API_KEY         # API_KEY, HTTP, OPENID_CONNECT or MUTUAL_TLS
 *       auth_mode: STORED            # STORED or DELEGATED
 *       credential_ref: BILLING_KEY  # optional, resolved as a provider credential is
 *       tags: [finance]
 *       allowed_users: {groups: [], users: [], agents: [], api_keys: []}
 *       status: ACTIVE               # ACTIVE or SUSPENDED
 *   policies:
 *     - name: no-refunds-at-night    # required, unique per workspace
 *       workspace: default
 *       dsl: |                       # required: the A2A policy DSL
 *         rules: []
 *       status: ACTIVE               # ACTIVE or DRAFT
 *   key_bindings:
 *     - api_key_id: key-1            # required: the id of an API key in this file
 *       workspace: default
 *       agent_id: billing            # required: an agent above, in the same workspace
 *       may_start_chains: false
 *   card_signing_keys:
 *     - private_key_file: /run/secrets/a2a-card.jwk   # required: an EC P-256 private JWK
 *       kid: card-2026               # optional: taken from the JWK, or its thumbprint
 *       status: ACTIVE               # ACTIVE (signs; at most one) or RETIRED (published only)
 *       retired_at: 2026-12-01T00:00:00Z   # RETIRED only
 * </pre>
 *
 * <p>The file is found as the gateway finds it: {@code DVARA_CONFIG_FILE}, then {@code GATEWAY_CONFIG_FILE}, then
 * {@code ./gateway.yaml}. {@code ${VAR}} and {@code ${VAR:-default}} are replaced from the environment first. A
 * mistake in the section stops the start, with every problem named.
 *
 * <p>A signing key is never in the file itself: the file names another file, read once at start. A relative path is
 * read from the directory of {@code gateway.yaml}. The private key is kept in memory only and never printed.
 */
public record GatewayYamlA2a(List<A2aAgent> agents, List<A2aPolicy> policies, List<A2aApiKeyBinding> keyBindings,
                             List<FileCardSigningKey> cardSigningKeys) {

    /** The top-level key this class reads. */
    public static final String SECTION = "a2a";
    static final String DEFAULT_WORKSPACE = "default";
    /** Who made a key read from a file, as {@link A2aCardSigningKey#createdBy()} carries it. */
    static final String CREATED_BY = "gateway.yaml";

    public static final GatewayYamlA2a NONE = new GatewayYamlA2a(List.of(), List.of(), List.of(), List.of());

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory())
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final ObjectMapper SNAKE = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final java.util.regex.Pattern ENV_REF =
            java.util.regex.Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)(?::-(.*?))?}");

    private static final List<String> SECTIONS = List.of("agents", "policies", "key_bindings", "card_signing_keys");
    private static final List<String> AGENT_KEYS = List.of("agent_id", "workspace", "endpoint_url", "card_url",
            "skills_allow_list", "auth_scheme", "auth_mode", "credential_ref", "peer_tenant", "workload_identity",
            "delegated_passthrough", "agent_public_key", "card_key_set_fetch", "owner", "owner_contact", "tags",
            "allowed_users", "status");
    private static final List<String> POLICY_KEYS = List.of("name", "workspace", "description", "dsl", "status");
    private static final List<String> BINDING_KEYS = List.of("api_key_id", "workspace", "agent_id", "may_start_chains");
    private static final List<String> KEY_KEYS = List.of("private_key_file", "kid", "status", "retired_at");

    /**
     * A card signing key read from a file: the key as the plane's key store holds it, with no encrypted private part,
     * and the private key in memory, or null for a retired key whose file holds only the public part.
     */
    public record FileCardSigningKey(A2aCardSigningKey key, ECKey privateKey) {

        /** The private key is never printed. */
        @Override
        public String toString() {
            return "FileCardSigningKey[" + key + "]";
        }
    }

    public GatewayYamlA2a {
        agents = agents == null ? List.of() : List.copyOf(agents);
        policies = policies == null ? List.of() : List.copyOf(policies);
        keyBindings = keyBindings == null ? List.of() : List.copyOf(keyBindings);
        cardSigningKeys = cardSigningKeys == null ? List.of() : List.copyOf(cardSigningKeys);
    }

    /** Reads the file the gateway reads. {@link #NONE} when there is no file or it has no {@code a2a} section. */
    public static GatewayYamlA2a load(Function<String, String> env) {
        Path path = configPath(env);
        if (!Files.exists(path)) {
            return NONE;
        }
        String text;
        try {
            text = Files.readString(path);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read " + path + ": " + e.getMessage(), e);
        }
        Path dir = path.toAbsolutePath().getParent();
        return parse(resolveEnv(text, env), path.toString(), dir);
    }

    /**
     * Parses the whole file's text and returns its {@code a2a} section, checked.
     *
     * @param dir the directory a relative {@code private_key_file} is read from
     */
    public static GatewayYamlA2a parse(String yaml, String source, Path dir) {
        JsonNode root;
        try {
            root = YAML.readTree(yaml);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to parse " + source + ": " + e.getMessage(), e);
        }
        JsonNode a2a = root == null ? null : root.get(SECTION);
        if (a2a == null || a2a.isNull()) {
            return NONE;
        }
        if (!a2a.isObject()) {
            throw new IllegalStateException(source + " is not valid:\n  - a2a: must be a map");
        }
        List<String> errors = new ArrayList<>();
        unknownKeys(a2a, SECTIONS, "a2a", errors);
        List<A2aAgent> agents = agents(a2a.get("agents"), errors);
        List<A2aPolicy> policies = policies(a2a.get("policies"), errors);
        List<A2aApiKeyBinding> bindings = keyBindings(a2a.get("key_bindings"), agents, errors);
        List<FileCardSigningKey> keys = cardSigningKeys(a2a.get("card_signing_keys"), dir, errors);
        if (!errors.isEmpty()) {
            throw new IllegalStateException(source + " is not valid:\n  - " + String.join("\n  - ", errors));
        }
        return new GatewayYamlA2a(agents, policies, bindings, keys);
    }

    private static List<A2aAgent> agents(JsonNode list, List<String> errors) {
        List<A2aAgent> out = new ArrayList<>();
        if (!isList(list, "a2a.agents", errors)) {
            return out;
        }
        Set<String> seen = new HashSet<>();
        Instant now = Instant.now();
        for (int i = 0; i < list.size(); i++) {
            JsonNode n = list.get(i);
            String at = "a2a.agents[" + i + "]";
            if (!isMap(n, at, errors)) {
                continue;
            }
            unknownKeys(n, AGENT_KEYS, at, errors);
            String agentId = text(n, "agent_id");
            if (agentId == null) {
                errors.add(at + ".agent_id: required field is missing");
                continue;
            }
            String workspace = orDefault(text(n, "workspace"), DEFAULT_WORKSPACE);
            if (!seen.add(workspace + "/" + agentId)) {
                errors.add(at + ": agent " + agentId + " is declared twice in workspace " + workspace);
                continue;
            }
            String endpoint = text(n, "endpoint_url");
            if (endpoint == null) {
                errors.add(at + ".endpoint_url: required field is missing");
            }
            A2aAuthScheme scheme = enumOf(A2aAuthScheme.class, text(n, "auth_scheme"), at + ".auth_scheme", errors);
            A2aAuthMode mode = enumOf(A2aAuthMode.class, text(n, "auth_mode"), at + ".auth_mode", errors);
            A2aAgentStatus status = enumOf(A2aAgentStatus.class, text(n, "status"), at + ".status", errors);
            AllowedCallers allowed = null;
            if (n.hasNonNull("allowed_users")) {
                try {
                    allowed = SNAKE.convertValue(n.get("allowed_users"), AllowedCallers.class);
                } catch (IllegalArgumentException e) {
                    errors.add(at + ".allowed_users: " + firstLine(e.getMessage()));
                }
            }
            out.add(A2aAgent.builder()
                    .id(workspace + ":" + agentId)
                    .agentId(agentId)
                    .workspaceId(workspace)
                    .endpointUrl(endpoint)
                    .cardUrl(text(n, "card_url"))
                    .skillsAllowList(strings(n, "skills_allow_list"))
                    .authScheme(scheme)
                    .authMode(mode)
                    .credentialRef(text(n, "credential_ref"))
                    .peerTenant(text(n, "peer_tenant"))
                    .workloadIdentity(text(n, "workload_identity"))
                    .delegatedPassthrough(bool(n, "delegated_passthrough", at, errors))
                    .agentPublicKey(text(n, "agent_public_key"))
                    .cardKeySetFetch(bool(n, "card_key_set_fetch", at, errors))
                    .owner(text(n, "owner"))
                    .ownerContact(text(n, "owner_contact"))
                    .tags(strings(n, "tags"))
                    .allowedUsers(allowed)
                    .status(status == null ? A2aAgentStatus.ACTIVE : status)
                    .version(1)
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
        }
        return out;
    }

    private static List<A2aPolicy> policies(JsonNode list, List<String> errors) {
        List<A2aPolicy> out = new ArrayList<>();
        if (!isList(list, "a2a.policies", errors)) {
            return out;
        }
        Set<String> seen = new HashSet<>();
        Instant now = Instant.now();
        for (int i = 0; i < list.size(); i++) {
            JsonNode n = list.get(i);
            String at = "a2a.policies[" + i + "]";
            if (!isMap(n, at, errors)) {
                continue;
            }
            unknownKeys(n, POLICY_KEYS, at, errors);
            String name = text(n, "name");
            if (name == null) {
                errors.add(at + ".name: required field is missing");
                continue;
            }
            String workspace = orDefault(text(n, "workspace"), DEFAULT_WORKSPACE);
            if (!seen.add(workspace + "/" + name)) {
                errors.add(at + ": policy " + name + " is declared twice in workspace " + workspace);
                continue;
            }
            String dsl = text(n, "dsl");
            if (dsl == null) {
                errors.add(at + ".dsl: required field is missing");
            }
            A2aPolicyStatus status = enumOf(A2aPolicyStatus.class, text(n, "status"), at + ".status", errors);
            out.add(A2aPolicy.builder()
                    .id(workspace + ":" + name)
                    .workspaceId(workspace)
                    .name(name)
                    .description(text(n, "description"))
                    .dsl(dsl)
                    .status(status == null ? A2aPolicyStatus.ACTIVE : status)
                    .version(1)
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
        }
        return out;
    }

    private static List<A2aApiKeyBinding> keyBindings(JsonNode list, List<A2aAgent> agents, List<String> errors) {
        List<A2aApiKeyBinding> out = new ArrayList<>();
        if (!isList(list, "a2a.key_bindings", errors)) {
            return out;
        }
        Set<String> agentsByWorkspace = new HashSet<>();
        agents.forEach(a -> agentsByWorkspace.add(a.getWorkspaceId() + "/" + a.getAgentId()));
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < list.size(); i++) {
            JsonNode n = list.get(i);
            String at = "a2a.key_bindings[" + i + "]";
            if (!isMap(n, at, errors)) {
                continue;
            }
            unknownKeys(n, BINDING_KEYS, at, errors);
            String keyId = text(n, "api_key_id");
            String agentId = text(n, "agent_id");
            if (keyId == null) {
                errors.add(at + ".api_key_id: required field is missing");
            }
            if (agentId == null) {
                errors.add(at + ".agent_id: required field is missing");
            }
            if (keyId == null || agentId == null) {
                continue;
            }
            String workspace = orDefault(text(n, "workspace"), DEFAULT_WORKSPACE);
            if (!agentsByWorkspace.contains(workspace + "/" + agentId)) {
                errors.add(at + ".agent_id: no agent " + agentId + " in workspace " + workspace + " under a2a.agents");
            }
            if (!seen.add(keyId)) {
                errors.add(at + ": API key " + keyId + " is bound twice (a key is bound to one agent)");
                continue;
            }
            out.add(new A2aApiKeyBinding(keyId, workspace, agentId, bool(n, "may_start_chains", at, errors)));
        }
        return out;
    }

    private static List<FileCardSigningKey> cardSigningKeys(JsonNode list, Path dir, List<String> errors) {
        List<FileCardSigningKey> out = new ArrayList<>();
        if (!isList(list, "a2a.card_signing_keys", errors)) {
            return out;
        }
        Set<String> kids = new HashSet<>();
        int active = 0;
        Instant now = Instant.now();
        for (int i = 0; i < list.size(); i++) {
            JsonNode n = list.get(i);
            String at = "a2a.card_signing_keys[" + i + "]";
            if (!isMap(n, at, errors)) {
                continue;
            }
            unknownKeys(n, KEY_KEYS, at, errors);
            A2aCardSigningKey.Status status =
                    enumOf(A2aCardSigningKey.Status.class, text(n, "status"), at + ".status", errors);
            boolean retired = status == A2aCardSigningKey.Status.RETIRED;
            Instant retiredAt = null;
            String retiredText = text(n, "retired_at");
            if (retired && retiredText == null) {
                errors.add(at + ".retired_at: required for a RETIRED key");
            } else if (!retired && retiredText != null) {
                errors.add(at + ".retired_at: only a RETIRED key has one");
            } else if (retiredText != null) {
                try {
                    retiredAt = Instant.parse(retiredText);
                } catch (DateTimeParseException e) {
                    errors.add(at + ".retired_at: not an ISO-8601 instant, for example 2026-12-01T00:00:00Z");
                }
            }
            String file = text(n, "private_key_file");
            if (file == null) {
                errors.add(at + ".private_key_file: required field is missing (the key itself never goes in "
                        + "gateway.yaml)");
                continue;
            }
            Path path = dir == null ? Path.of(file) : dir.resolve(file);
            ECKey jwk = readKey(path, at + ".private_key_file", !retired, errors);
            if (jwk == null) {
                continue;
            }
            String kid;
            try {
                String given = text(n, "kid");
                if (given != null && jwk.getKeyID() != null && !given.equals(jwk.getKeyID())) {
                    errors.add(at + ".kid: '" + given + "' differs from the key id in " + path.getFileName());
                    continue;
                }
                kid = given != null ? given : jwk.getKeyID() != null ? jwk.getKeyID()
                        : jwk.computeThumbprint().toString();
            } catch (Exception e) {
                errors.add(at + ".private_key_file: the key's thumbprint could not be computed");
                continue;
            }
            if (!kids.add(kid)) {
                errors.add(at + ": key id " + kid + " is declared twice");
                continue;
            }
            if (!retired) {
                active++;
            }
            ECKey withId = new ECKey.Builder(jwk).keyID(kid).keyUse(KeyUse.SIGNATURE)
                    .algorithm(JWSAlgorithm.ES256).build();
            A2aCardSigningKey key = new A2aCardSigningKey(kid, JWSAlgorithm.ES256.getName(),
                    withId.toPublicJWK().toJSONString(), null,
                    retired ? A2aCardSigningKey.Status.RETIRED : A2aCardSigningKey.Status.ACTIVE,
                    now, retiredAt, CREATED_BY);
            out.add(new FileCardSigningKey(key, retired || !withId.isPrivate() ? null : withId));
        }
        if (active > 1) {
            errors.add("a2a.card_signing_keys: " + active + " keys are ACTIVE; at most one signs, mark the others "
                    + "RETIRED with retired_at");
        }
        return out;
    }

    /** The JWK in {@code path}: an EC P-256 key, private when {@code mustBePrivate}. Null, with an error, otherwise. */
    private static ECKey readKey(Path path, String at, boolean mustBePrivate, List<String> errors) {
        String text;
        try {
            text = Files.readString(path);
        } catch (IOException e) {
            errors.add(at + ": " + path + " cannot be read (" + e.getClass().getSimpleName() + ")");
            return null;
        }
        JWK jwk;
        try {
            jwk = JWK.parse(text.trim());
        } catch (Exception e) {
            // never the parser's message: it can quote the file
            errors.add(at + ": " + path + " is not a JWK");
            return null;
        }
        if (!(jwk instanceof ECKey ec) || !Curve.P_256.equals(ec.getCurve())) {
            errors.add(at + ": " + path + " is not an EC P-256 key (card signing uses ES256)");
            return null;
        }
        if (mustBePrivate && !ec.isPrivate()) {
            errors.add(at + ": " + path + " holds only a public key; an ACTIVE key needs its private part");
            return null;
        }
        return ec;
    }

    static Path configPath(Function<String, String> env) {
        for (String name : List.of("DVARA_CONFIG_FILE", "GATEWAY_CONFIG_FILE")) {
            String value = env.apply(name);
            if (value != null && !value.isBlank()) {
                return Path.of(value.trim());
            }
        }
        return Path.of("gateway.yaml");
    }

    static String resolveEnv(String text, Function<String, String> env) {
        var m = ENV_REF.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String value = env.apply(m.group(1));
            if (value == null) {
                value = m.group(2);
            }
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(value == null ? m.group() : value));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static boolean isList(JsonNode list, String at, List<String> errors) {
        if (list == null || list.isNull()) {
            return false;
        }
        if (!list.isArray()) {
            errors.add(at + ": must be a list");
            return false;
        }
        return true;
    }

    private static boolean isMap(JsonNode n, String at, List<String> errors) {
        if (n == null || !n.isObject()) {
            errors.add(at + ": must be a map");
            return false;
        }
        return true;
    }

    private static void unknownKeys(JsonNode n, List<String> valid, String at, List<String> errors) {
        for (var it = n.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!valid.contains(key)) {
                errors.add(at + "." + key + ": not a setting (valid: " + String.join(", ", valid) + ")");
            }
        }
    }

    private static String text(JsonNode n, String key) {
        JsonNode v = n == null ? null : n.get(key);
        if (v == null || v.isNull() || v.isContainerNode()) {
            return null;
        }
        String s = v.asText().trim();
        return s.isEmpty() ? null : s;
    }

    private static boolean bool(JsonNode n, String key, String at, List<String> errors) {
        JsonNode v = n.get(key);
        if (v == null || v.isNull()) {
            return false;
        }
        if (v.isBoolean()) {
            return v.asBoolean();
        }
        String s = v.asText().trim().toLowerCase(Locale.ROOT);
        if (s.equals("true") || s.equals("false")) {
            return s.equals("true");
        }
        errors.add(at + "." + key + ": must be true or false");
        return false;
    }

    private static List<String> strings(JsonNode n, String key) {
        JsonNode v = n.get(key);
        if (v == null || v.isNull()) {
            return null;
        }
        List<String> out = new ArrayList<>();
        if (v.isArray()) {
            v.forEach(e -> {
                if (!e.isNull() && !e.asText().isBlank()) {
                    out.add(e.asText().trim());
                }
            });
        } else if (!v.asText().isBlank()) {
            out.add(v.asText().trim());
        }
        return out;
    }

    private static <E extends Enum<E>> E enumOf(Class<E> type, String value, String at, List<String> errors) {
        if (value == null) {
            return null;
        }
        try {
            return Enum.valueOf(type, value.toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException e) {
            errors.add(at + ": unsupported value '" + value + "' (valid: "
                    + String.join(", ", java.util.Arrays.stream(type.getEnumConstants()).map(Enum::name).toList()) + ")");
            return null;
        }
    }

    private static String orDefault(String value, String fallback) {
        return value == null ? fallback : value;
    }

    private static String firstLine(String message) {
        if (message == null) {
            return "could not be read";
        }
        int nl = message.indexOf('\n');
        return nl < 0 ? message : message.substring(0, nl);
    }
}

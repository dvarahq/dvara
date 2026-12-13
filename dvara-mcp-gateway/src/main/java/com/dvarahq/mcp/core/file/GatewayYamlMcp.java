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
package com.dvarahq.mcp.core.file;

import com.dvarahq.gateway.core.mcp.McpAuthMode;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.gateway.core.mcp.VirtualMcpServer;
import com.dvarahq.gateway.core.mcp.signin.McpSignInSettings;
import com.dvarahq.gateway.core.registry.AllowedCallers;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * The {@code mcp} section of {@code gateway.yaml}: the MCP servers, virtual MCP servers and MCP sign-in settings of a
 * gateway that runs alone, with no control plane.
 *
 * <pre>
 * mcp:
 *   servers:
 *     - server_id: github            # required
 *       workspace: default           # default: default
 *       transport: STREAMABLE_HTTP   # REST, STREAMABLE_HTTP, SSE, STDIO or REST_BRIDGE
 *       url: https://api.example.com/mcp
 *       credential_ref: GITHUB_TOKEN # optional, resolved as a provider credential is
 *       auth_mode: STORED            # STORED or DELEGATED
 *       command: npx                 # STDIO only, with args and env
 *       tags: [code]
 *       allowed_users: {groups: [], users: [], agents: [], api_keys: []}
 *       status: ACTIVE
 *       tools: []                    # optional; the tool sync fills it
 *   virtual_servers:
 *     - name: everyday
 *       workspace: default
 *       members: [github]
 *       tools: [search_code]         # optional allow list
 *   sign_in:
 *     consent_page_url: https://login.example.com/consent
 *     providers: []                  # identity providers, as McpIdentityProvider names its fields
 * </pre>
 *
 * <p>The file is found as the gateway finds it: {@code DVARA_CONFIG_FILE}, then {@code GATEWAY_CONFIG_FILE}, then
 * {@code ./gateway.yaml}. {@code ${VAR}} and {@code ${VAR:-default}} are replaced from the environment first. A
 * mistake in the section stops the start, with every problem named.
 */
public record GatewayYamlMcp(List<McpServer> servers, List<VirtualMcpServer> virtualServers,
                             McpSignInSettings signIn) {

    /** The top-level key this class reads. */
    public static final String SECTION = "mcp";

    static final String DEFAULT_WORKSPACE = "default";

    public static final GatewayYamlMcp NONE = new GatewayYamlMcp(List.of(), List.of(), McpSignInSettings.NONE);

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory())
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final ObjectMapper SNAKE = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final TypeReference<List<McpToolDefinition>> TOOLS = new TypeReference<>() { };
    private static final java.util.regex.Pattern ENV_REF =
            java.util.regex.Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)(?::-(.*?))?}");

    public GatewayYamlMcp {
        servers = servers == null ? List.of() : List.copyOf(servers);
        virtualServers = virtualServers == null ? List.of() : List.copyOf(virtualServers);
        signIn = signIn == null ? McpSignInSettings.NONE : signIn;
    }

    /** Reads the file the gateway reads. {@link #NONE} when there is no file or it has no {@code mcp} section. */
    public static GatewayYamlMcp load(Function<String, String> env) {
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
        return parse(resolveEnv(text, env), path.toString());
    }

    /** Parses the whole file's text and returns its {@code mcp} section, checked. */
    public static GatewayYamlMcp parse(String yaml, String source) {
        JsonNode root;
        try {
            root = YAML.readTree(yaml);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to parse " + source + ": " + e.getMessage(), e);
        }
        JsonNode mcp = root == null ? null : root.get(SECTION);
        if (mcp == null || mcp.isNull()) {
            return NONE;
        }
        List<String> errors = new ArrayList<>();
        if (!mcp.isObject()) {
            throw new IllegalStateException(source + " is not valid:\n  - mcp: must be a map");
        }
        for (var it = mcp.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!List.of("servers", "virtual_servers", "sign_in").contains(key)) {
                errors.add("mcp." + key + ": not a setting (valid: servers, virtual_servers, sign_in)");
            }
        }
        List<McpServer> servers = servers(mcp.get("servers"), errors);
        List<VirtualMcpServer> virtuals = virtualServers(mcp.get("virtual_servers"), servers, errors);
        McpSignInSettings signIn = signIn(mcp.get("sign_in"), errors);
        if (!errors.isEmpty()) {
            throw new IllegalStateException(source + " is not valid:\n  - " + String.join("\n  - ", errors));
        }
        return new GatewayYamlMcp(servers, virtuals, signIn);
    }

    private static List<McpServer> servers(JsonNode list, List<String> errors) {
        List<McpServer> out = new ArrayList<>();
        if (list == null || list.isNull()) {
            return out;
        }
        if (!list.isArray()) {
            errors.add("mcp.servers: must be a list");
            return out;
        }
        java.util.Set<String> seen = new java.util.HashSet<>();
        Instant now = Instant.now();
        for (int i = 0; i < list.size(); i++) {
            JsonNode n = list.get(i);
            String at = "mcp.servers[" + i + "]";
            String serverId = text(n, "server_id");
            if (serverId == null) {
                errors.add(at + ".server_id: required field is missing");
                continue;
            }
            String workspace = orDefault(text(n, "workspace"), DEFAULT_WORKSPACE);
            if (!seen.add(workspace + "/" + serverId)) {
                errors.add(at + ": server " + serverId + " is declared twice in workspace " + workspace);
                continue;
            }
            McpTransport transport = enumOf(McpTransport.class, text(n, "transport"), at + ".transport", errors);
            McpAuthMode authMode = enumOf(McpAuthMode.class, text(n, "auth_mode"), at + ".auth_mode", errors);
            McpServerStatus status = enumOf(McpServerStatus.class, text(n, "status"), at + ".status", errors);
            String url = text(n, "url");
            String command = text(n, "command");
            if (transport == McpTransport.STDIO ? command == null : url == null) {
                errors.add(at + ": " + (transport == McpTransport.STDIO ? "command" : "url")
                        + " is required for transport " + (transport == null ? McpTransport.STREAMABLE_HTTP : transport));
            }
            List<McpToolDefinition> tools = null;
            if (n.hasNonNull("tools")) {
                try {
                    tools = SNAKE.convertValue(n.get("tools"), TOOLS);
                } catch (IllegalArgumentException e) {
                    errors.add(at + ".tools: " + firstLine(e.getMessage()));
                }
            }
            AllowedCallers allowed = null;
            if (n.hasNonNull("allowed_users")) {
                try {
                    allowed = SNAKE.convertValue(n.get("allowed_users"), AllowedCallers.class);
                } catch (IllegalArgumentException e) {
                    errors.add(at + ".allowed_users: " + firstLine(e.getMessage()));
                }
            }
            out.add(McpServer.builder()
                    .id(orDefault(text(n, "id"), workspace + ":" + serverId))
                    .serverId(serverId)
                    .workspaceId(workspace)
                    .transport(transport == null ? McpTransport.STREAMABLE_HTTP : transport)
                    .url(url)
                    .credentialRef(text(n, "credential_ref"))
                    .authMode(authMode == null ? McpAuthMode.STORED : authMode)
                    .command(command)
                    .args(strings(n, "args"))
                    .env(stringMap(n, "env", at, errors))
                    .callHeaders(stringMap(n, "call_headers", at, errors))
                    .endpointPath(text(n, "endpoint_path"))
                    .tags(strings(n, "tags"))
                    .owner(text(n, "owner"))
                    .allowedUsers(allowed)
                    .toolCatalog(tools)
                    .status(status == null ? McpServerStatus.ACTIVE : status)
                    .version(1)
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
        }
        return out;
    }

    private static List<VirtualMcpServer> virtualServers(JsonNode list, List<McpServer> servers, List<String> errors) {
        List<VirtualMcpServer> out = new ArrayList<>();
        if (list == null || list.isNull()) {
            return out;
        }
        if (!list.isArray()) {
            errors.add("mcp.virtual_servers: must be a list");
            return out;
        }
        java.util.Set<String> seen = new java.util.HashSet<>();
        Instant now = Instant.now();
        for (int i = 0; i < list.size(); i++) {
            JsonNode n = list.get(i);
            String at = "mcp.virtual_servers[" + i + "]";
            String name = text(n, "name");
            if (name == null) {
                errors.add(at + ".name: required field is missing");
                continue;
            }
            String workspace = orDefault(text(n, "workspace"), DEFAULT_WORKSPACE);
            if (!seen.add(workspace + "/" + name)) {
                errors.add(at + ": virtual server " + name + " is declared twice in workspace " + workspace);
                continue;
            }
            List<String> members = strings(n, "members");
            if (members == null || members.isEmpty()) {
                errors.add(at + ".members: name at least one server");
            } else {
                for (String member : members) {
                    boolean declared = servers.stream().anyMatch(s -> s.getServerId().equals(member)
                            && s.getWorkspaceId().equals(workspace));
                    if (!declared) {
                        errors.add(at + ".members: " + member + " is not a server of workspace " + workspace);
                    }
                }
            }
            List<String> tools = strings(n, "tools");
            out.add(VirtualMcpServer.builder()
                    .id(workspace + ":" + name)
                    .name(name)
                    .workspaceId(workspace)
                    .memberServerIds(members == null ? List.of() : members)
                    .toolAllowList(tools == null ? null : new LinkedHashSet<>(tools))
                    .status(McpServerStatus.ACTIVE)
                    .version(1)
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
        }
        return out;
    }

    private static McpSignInSettings signIn(JsonNode n, List<String> errors) {
        if (n == null || n.isNull()) {
            return McpSignInSettings.NONE;
        }
        try {
            McpSignInSettings settings = SNAKE.convertValue(n, McpSignInSettings.class);
            return settings == null ? McpSignInSettings.NONE : settings;
        } catch (IllegalArgumentException e) {
            errors.add("mcp.sign_in: " + firstLine(e.getMessage()));
            return McpSignInSettings.NONE;
        }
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

    private static String text(JsonNode n, String key) {
        JsonNode v = n == null ? null : n.get(key);
        if (v == null || v.isNull() || v.isContainerNode()) {
            return null;
        }
        String s = v.asText().trim();
        return s.isEmpty() ? null : s;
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

    private static Map<String, String> stringMap(JsonNode n, String key, String at, List<String> errors) {
        JsonNode v = n.get(key);
        if (v == null || v.isNull()) {
            return null;
        }
        if (!v.isObject()) {
            errors.add(at + "." + key + ": must be a map");
            return null;
        }
        Map<String, String> out = new java.util.LinkedHashMap<>();
        v.fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue().isNull() ? "" : e.getValue().asText()));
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

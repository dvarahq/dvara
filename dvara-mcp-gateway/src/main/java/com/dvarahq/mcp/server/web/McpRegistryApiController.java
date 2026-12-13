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
package com.dvarahq.mcp.server.web;

import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.core.workspace.WorkspaceStatus;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.mcp.core.auth.McpAuthOutcome;
import com.dvarahq.mcp.core.auth.McpCaller;
import com.dvarahq.mcp.core.auth.McpCallerAuthenticator;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The MCP Registry read API, per caller: the read half of the generic registry API {@code v0.1}, so an MCP
 * host that reads a registry can list what this gateway lets the caller use. Experimental and off by default
 * ({@code dvara.mcp-gateway.discovery.enabled}); off, every path here is 404.
 *
 * <ul>
 *   <li>{@code GET /mcp/v0.1/servers} — cursor paging ({@code cursor}, {@code limit}), {@code search} (substring of
 *       the name), {@code version} ({@code latest} or exact).</li>
 *   <li>{@code GET /mcp/v0.1/servers/{namespace}/{name}/versions} — the one version this gateway knows.</li>
 *   <li>{@code GET /mcp/v0.1/servers/{namespace}/{name}/versions/{version}} — {@code latest} or that version.</li>
 * </ul>
 *
 * <p><b>Who sees what.</b> The caller presents the credential {@code /mcp} takes (an API key, or an access token
 * when OAuth is on), checked by the same {@link McpCallerAuthenticator}. A key the MCP plane would refuse is refused
 * here the same way. A key whose scopes cover neither {@code mcp:read} nor {@code mcp:call} is 403: it may use no MCP
 * server, so it is shown none. A suspended workspace is 403. Everything else lists the ACTIVE servers of the caller's
 * own workspace, from the config bundle, and nothing of any other workspace. Virtual servers are not listed.
 *
 * <p><b>Read only.</b> No publish, update, delete or status endpoint: a caller cannot write to the registry.
 *
 * <p>The server name in the per-server paths is the literal {@code namespace/name} form. The API asks clients to
 * URL-encode the slash ({@code %2F}); the gateway's servlet container refuses an encoded slash in a path, so that form
 * is answered 400 before it reaches this controller.
 */
@RestController
public class McpRegistryApiController {

    static final String BASE = "/mcp/v0.1/servers";

    private final ObjectProvider<McpRegistryApiProperties> properties;
    private final ObjectProvider<McpCallerAuthenticator> authenticator;
    private final ObjectProvider<ApiKeyRepository> apiKeys;
    private final ObjectProvider<McpServerRepository> servers;
    private final ObjectProvider<WorkspaceRepository> workspaces;

    public McpRegistryApiController(ObjectProvider<McpRegistryApiProperties> properties,
                                    ObjectProvider<McpCallerAuthenticator> authenticator,
                                    ObjectProvider<ApiKeyRepository> apiKeys,
                                    ObjectProvider<McpServerRepository> servers,
                                    ObjectProvider<WorkspaceRepository> workspaces) {
        this.properties = properties;
        this.authenticator = authenticator;
        this.apiKeys = apiKeys;
        this.servers = servers;
        this.workspaces = workspaces;
    }

    @GetMapping(BASE)
    public ResponseEntity<Map<String, Object>> list(
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "search", required = false) String search,
            @RequestParam(value = "version", required = false) String version,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            HttpServletRequest request) {
        McpRegistryApiProperties config = properties.getIfAvailable();
        if (config == null || !config.isEnabled()) {
            return ResponseEntity.notFound().build();
        }
        request.setAttribute(McpAccessLogFilter.ATTR_OPERATION, "registry/list");
        Access access = authorize(authorization, request);
        if (access.refusal() != null) {
            return access.refusal();
        }
        String namespace = McpRegistryEntries.namespace(config.getNamespace());
        String mcpUrl = mcpUrl();
        String after = decodeCursor(cursor);
        int pageSize = pageSize(limit, config);
        String term = search == null || search.isBlank() ? null : search.strip().toLowerCase(Locale.ROOT);

        List<Map<String, Object>> page = new ArrayList<>();
        String last = null;
        boolean more = false;
        for (Listed listed : listed(access.workspaceId(), namespace)) {
            if (after != null && listed.name().compareTo(after) <= 0) {
                continue;
            }
            if (term != null && !listed.name().toLowerCase(Locale.ROOT).contains(term)) {
                continue;
            }
            if (version != null && !version.isBlank() && !"latest".equals(version)
                    && !version.equals(McpRegistryEntries.version(listed.server()))) {
                continue;
            }
            if (page.size() == pageSize) {
                more = true;
                break;
            }
            page.add(McpRegistryEntries.response(listed.server(), namespace, mcpUrl));
            last = listed.name();
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("count", page.size());
        if (more && last != null) {
            metadata.put("nextCursor", encodeCursor(last));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("servers", page);
        body.put("metadata", metadata);
        return ok(body);
    }

    @GetMapping(BASE + "/{namespace}/{name}/versions")
    public ResponseEntity<Map<String, Object>> versions(
            @PathVariable String namespace, @PathVariable String name,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            HttpServletRequest request) {
        McpRegistryApiProperties config = properties.getIfAvailable();
        if (config == null || !config.isEnabled()) {
            return ResponseEntity.notFound().build();
        }
        request.setAttribute(McpAccessLogFilter.ATTR_OPERATION, "registry/get");
        Access access = authorize(authorization, request);
        if (access.refusal() != null) {
            return access.refusal();
        }
        String ns = McpRegistryEntries.namespace(config.getNamespace());
        Optional<Listed> found = find(access.workspaceId(), ns, namespace + "/" + name);
        if (found.isEmpty()) {
            return notFound("Server not found");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("servers", List.of(McpRegistryEntries.response(found.get().server(), ns, mcpUrl())));
        body.put("metadata", Map.of("count", 1));
        return ok(body);
    }

    @GetMapping(BASE + "/{namespace}/{name}/versions/{version}")
    public ResponseEntity<Map<String, Object>> version(
            @PathVariable String namespace, @PathVariable String name, @PathVariable String version,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            HttpServletRequest request) {
        McpRegistryApiProperties config = properties.getIfAvailable();
        if (config == null || !config.isEnabled()) {
            return ResponseEntity.notFound().build();
        }
        request.setAttribute(McpAccessLogFilter.ATTR_OPERATION, "registry/get");
        Access access = authorize(authorization, request);
        if (access.refusal() != null) {
            return access.refusal();
        }
        String ns = McpRegistryEntries.namespace(config.getNamespace());
        Optional<Listed> found = find(access.workspaceId(), ns, namespace + "/" + name);
        if (found.isEmpty()) {
            return notFound("Server not found");
        }
        if (!"latest".equals(version) && !version.equals(McpRegistryEntries.version(found.get().server()))) {
            return notFound("Server version not found");
        }
        return ok(McpRegistryEntries.response(found.get().server(), ns, mcpUrl()));
    }

    /** One listed server and its registry name. */
    private record Listed(String name, McpServer server) {
    }

    /** What the caller may see, or the refusal to send. */
    private record Access(String workspaceId, ResponseEntity<Map<String, Object>> refusal) {
    }

    /**
     * The caller's workspace's ACTIVE servers, by name. Two ids that clean to the same name keep the first, so a
     * name always means one server.
     */
    private List<Listed> listed(String workspaceId, String namespace) {
        McpServerRepository repository = servers.getIfAvailable();
        if (repository == null) {
            return List.of();
        }
        Map<String, Listed> byName = new LinkedHashMap<>();
        repository.findByWorkspaceId(workspaceId).stream()
                .filter(s -> s != null && s.getServerId() != null && workspaceId.equals(s.getWorkspaceId()))
                .filter(s -> s.getStatus() == McpServerStatus.ACTIVE)
                .sorted(Comparator.comparing(McpServer::getServerId))
                .forEach(s -> byName.putIfAbsent(McpRegistryEntries.name(namespace, s.getServerId()),
                        new Listed(McpRegistryEntries.name(namespace, s.getServerId()), s)));
        List<Listed> sorted = new ArrayList<>(byName.values());
        sorted.sort(Comparator.comparing(Listed::name));
        return sorted;
    }

    private Optional<Listed> find(String workspaceId, String namespace, String name) {
        return listed(workspaceId, namespace).stream().filter(l -> l.name().equals(name)).findFirst();
    }

    /**
     * The caller's workspace, or the refusal: 401 for a missing or bad credential (with the OAuth challenge when OAuth
     * is on), 403 for a key that may use no MCP server, 403 for a suspended workspace.
     */
    private Access authorize(String authorization, HttpServletRequest request) {
        McpCallerAuthenticator auth = authenticator.getIfAvailable(() -> {
            ApiKeyRepository keys = apiKeys.getIfAvailable();
            return keys == null ? null : new McpCallerAuthenticator(keys);
        });
        if (auth == null) {
            return new Access(null, refuse(new McpAuthOutcome.Refused(503, "MCP_NOT_AVAILABLE",
                    "The MCP plane is not available", null, null), null));
        }
        McpAuthOutcome outcome = auth.authenticate(bearer(authorization));
        if (outcome instanceof McpAuthOutcome.Refused refused) {
            return new Access(null, refuse(refused, auth));
        }
        McpCaller caller = ((McpAuthOutcome.Authenticated) outcome).caller();
        // A key may list what it may use: one whose scopes allow either MCP operation. The authenticator applies its
        // own rule to each, so an access token is held to its scopes exactly as on /mcp.
        Optional<McpAuthOutcome.Refused> read = auth.authorize(caller, "tools/list");
        if (read.isPresent() && auth.authorize(caller, "tools/call").isPresent()) {
            return new Access(null, refuse(new McpAuthOutcome.Refused(403, "MCP_SCOPE_DENIED",
                    "This credential's scopes cover no MCP operation, so it may use no MCP server; listing needs "
                            + "mcp:read or mcp:call.", read.get().bearerError(), "mcp:read"), auth));
        }
        String workspaceId = caller.workspaceId();
        if (workspaceId == null || workspaceId.isBlank()) {
            return new Access(null, refuse(new McpAuthOutcome.Refused(403, "MCP_WORKSPACE_REQUIRED",
                    "This credential names no workspace", null, null), auth));
        }
        WorkspaceRepository repository = workspaces.getIfAvailable();
        Workspace workspace = repository == null ? null : repository.findById(workspaceId).orElse(null);
        if (workspace != null && workspace.getStatus() != WorkspaceStatus.ACTIVE) {
            return new Access(null, refuse(new McpAuthOutcome.Refused(403, "WORKSPACE_SUSPENDED",
                    "Workspace is suspended", null, null), auth));
        }
        request.setAttribute(McpAccessLogFilter.ATTR_WORKSPACE_ID, workspaceId);
        return new Access(workspaceId, null);
    }

    private static ResponseEntity<Map<String, Object>> refuse(McpAuthOutcome.Refused refused,
                                                               McpCallerAuthenticator auth) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(refused.status())
                .contentType(MediaType.APPLICATION_JSON);
        if (auth != null) {
            auth.challenge(refused).ifPresent(value -> builder.header(HttpHeaders.WWW_AUTHENTICATE, value));
        }
        return builder.body(Map.of("error", Map.of(
                "message", refused.message(),
                "type", "mcp_error",
                "code", refused.code().toLowerCase(Locale.ROOT))));
    }

    private static ResponseEntity<Map<String, Object>> notFound(String message) {
        return ResponseEntity.status(404).contentType(MediaType.APPLICATION_JSON).body(Map.of("error", message));
    }

    /** Built for one caller's workspace and key: never shared, and not kept long. */
    private static ResponseEntity<Map<String, Object>> ok(Map<String, Object> body) {
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore().cachePrivate())
                .header(HttpHeaders.VARY, HttpHeaders.AUTHORIZATION)
                .body(body);
    }

    private static String mcpUrl() {
        return ServletUriComponentsBuilder.fromCurrentContextPath().path("/mcp").toUriString();
    }

    private static int pageSize(Integer limit, McpRegistryApiProperties config) {
        int max = Math.max(1, config.getMaxLimit());
        int value = limit == null ? config.getDefaultLimit() : limit;
        return Math.min(Math.max(1, value), max);
    }

    /** The last name of the previous page, from the opaque cursor; null for none or one that cannot be read. */
    static String decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        try {
            return new String(Base64.getUrlDecoder().decode(cursor.strip()), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static String encodeCursor(String name) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(name.getBytes(StandardCharsets.UTF_8));
    }

    private static String bearer(String authorization) {
        if (authorization != null && authorization.startsWith("Bearer ")) {
            return authorization.substring(7);
        }
        return authorization;
    }
}

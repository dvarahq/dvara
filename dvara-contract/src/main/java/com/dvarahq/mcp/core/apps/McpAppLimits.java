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
package com.dvarahq.mcp.core.apps;

import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What an MCP App's template may ask the host for, per workspace: the external domains its CSP may name, the
 * browser permissions it may request, and how large it may be.
 *
 * <p>MCP Apps: "Empty or omitted = no external connections (secure default)", and the host "MUST NOT allow undeclared
 * domains". The host builds the iframe's CSP from the template's {@code _meta.ui.csp}, so whatever domains the
 * template declares, the host allows. The gateway serves a template only when each declared domain, and each
 * requested permission, is on these lists. Both are empty by default: a template that loads nothing from outside and
 * asks for no permission is served; any other is refused until an operator allows what it needs.</p>
 *
 * <ul>
 *   <li>Domains: the workspace's {@value #DOMAINS_KEY} when set, else {@code dvara.mcp-gateway.apps.allowed-domains}.
 *       An entry is an origin ({@code https://api.example.com}) or a wildcard origin ({@code https://*.example.com},
 *       which covers any subdomain and a wildcard below it).</li>
 *   <li>Permissions: the workspace's {@value #PERMISSIONS_KEY} when set, else
 *       {@code dvara.mcp-gateway.apps.allowed-permissions}: {@code camera}, {@code microphone}, {@code geolocation},
 *       {@code clipboardWrite}.</li>
 *   <li>Size: {@code dvara.mcp-gateway.apps.max-resource-bytes}, 1 MiB by default, for the HTML after a blob is
 *       decoded.</li>
 * </ul>
 */
public class McpAppLimits {

    private static final Logger log = LoggerFactory.getLogger(McpAppLimits.class);

    /** The workspace setting that replaces the fleet's domain list. */
    public static final String DOMAINS_KEY = "mcp.apps.allowed-domains";
    /** The workspace setting that replaces the fleet's permission list. */
    public static final String PERMISSIONS_KEY = "mcp.apps.allowed-permissions";
    /** The permissions MCP Apps defines. */
    public static final Set<String> PERMISSIONS = Set.of("camera", "microphone", "geolocation", "clipboardWrite");
    public static final long DEFAULT_MAX_BYTES = 1_048_576L;

    /** One workspace's lists. */
    public record Allowed(List<String> domains, Set<String> permissions, long maxBytes) {
    }

    private final List<String> fleetDomains;
    private final Set<String> fleetPermissions;
    private final long maxBytes;
    private final WorkspaceRepository workspaces;

    public McpAppLimits(Collection<String> fleetDomains, Collection<String> fleetPermissions, long maxBytes,
                        WorkspaceRepository workspaces) {
        this.fleetDomains = domains(fleetDomains);
        this.fleetPermissions = permissions(fleetPermissions);
        this.maxBytes = maxBytes > 0 ? maxBytes : DEFAULT_MAX_BYTES;
        this.workspaces = workspaces;
    }

    /** Nothing external, no permission, the default size. */
    public static McpAppLimits none() {
        return new McpAppLimits(List.of(), List.of(), DEFAULT_MAX_BYTES, null);
    }

    /** The lists for a workspace: its own where it sets them, the fleet's otherwise; nothing when unreadable. */
    public Allowed forWorkspace(String workspaceId) {
        if (workspaces == null || workspaceId == null) {
            return new Allowed(fleetDomains, fleetPermissions, maxBytes);
        }
        try {
            Map<String, Object> settings = workspaces.findById(workspaceId).map(Workspace::governanceSettings)
                    .orElse(null);
            List<String> domains = settings != null && settings.containsKey(DOMAINS_KEY)
                    ? domains(entries(settings.get(DOMAINS_KEY))) : fleetDomains;
            Set<String> permissions = settings != null && settings.containsKey(PERMISSIONS_KEY)
                    ? permissions(entries(settings.get(PERMISSIONS_KEY))) : fleetPermissions;
            return new Allowed(domains, permissions, maxBytes);
        } catch (RuntimeException e) {
            // Refusing is the safe direction: the template is not served, the tool still works as text.
            log.warn("Could not read the MCP Apps allow-lists of workspace {}, allowing nothing: {}", workspaceId,
                    e.toString());
            return new Allowed(List.of(), Set.of(), maxBytes);
        }
    }

    /**
     * The workspace's per-server and per-tool rules ({@value McpAppRules#KEY}). None when it sets none or
     * there is no workspace; {@link McpAppRules#UNREADABLE}, which refuses every App, when its settings cannot be read.
     */
    public McpAppRules rulesFor(String workspaceId) {
        if (workspaces == null || workspaceId == null) {
            return McpAppRules.NONE;
        }
        try {
            Map<String, Object> settings = workspaces.findById(workspaceId).map(Workspace::governanceSettings)
                    .orElse(null);
            return settings != null ? McpAppRules.parse(settings.get(McpAppRules.KEY)) : McpAppRules.NONE;
        } catch (RuntimeException e) {
            log.warn("Could not read the MCP Apps rules of workspace {}, refusing every App: {}", workspaceId,
                    e.toString());
            return McpAppRules.UNREADABLE;
        }
    }

    /**
     * What is wrong with a value for {@value #DOMAINS_KEY}, one message per bad entry. An entry is an origin,
     * {@code scheme://host[:port]}, or a wildcard origin {@code scheme://*.host[:port]}, with {@code http},
     * {@code https}, {@code ws} or {@code wss} and no path. A wildcard must leave at least two labels
     * ({@code https://*.example.com}): {@code https://*.com} would allow a whole top-level domain. At runtime a bad
     * entry is ignored, so a list that saves with one denies what the operator meant to allow; the control plane and the
     * GitOps import refuse it instead.
     */
    public static List<String> domainProblems(Object value) {
        List<String> problems = new ArrayList<>();
        for (String entry : entries(value)) {
            String why = domainProblem(entry.trim());
            if (why != null) {
                problems.add(DOMAINS_KEY + ": '" + entry.trim() + "' " + why);
            }
        }
        return problems;
    }

    /**
     * What is wrong with a value for {@value #PERMISSIONS_KEY}. MCP Apps (SEP-1865,
     * {@code UIResourceMeta.permissions}) names four: {@code camera}, {@code microphone}, {@code geolocation} and
     * {@code clipboardWrite} ("Maps to Permission Policy `clipboard-write` feature"). Names are compared as written.
     */
    public static List<String> permissionProblems(Object value) {
        List<String> problems = new ArrayList<>();
        for (String entry : entries(value)) {
            String p = entry.trim();
            if (!PERMISSIONS.contains(p)) {
                problems.add(PERMISSIONS_KEY + ": '" + p + "' is not an MCP Apps permission. Use camera, microphone, "
                        + "geolocation or clipboardWrite.");
            }
        }
        return problems;
    }

    /** A list value as stored: entries separated by ", "; {@code null} when blank (the fleet default applies). */
    public static String normalise(Object value) {
        if (value == null || value.toString().isBlank()) {
            return null;
        }
        List<String> list = entries(value instanceof Collection<?> ? value : value.toString());
        return list.isEmpty() ? "none" : String.join(", ", list.stream().map(String::trim).toList());
    }

    private static final java.util.regex.Pattern ORIGIN = java.util.regex.Pattern.compile(
            "(https?|wss?)://(\\*\\.)?([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*)"
                    + "(:[0-9]{1,5})?/?");

    private static String domainProblem(String entry) {
        java.util.regex.Matcher m = ORIGIN.matcher(entry.toLowerCase(Locale.ROOT));
        if (!m.matches()) {
            return "is not an origin. Write it as https://api.example.com or https://*.example.com, with no path.";
        }
        if (m.group(2) != null && !m.group(3).contains(".")) {
            return "allows a whole top-level domain. A wildcard needs a domain under it, as in https://*.example.com.";
        }
        if (m.group(7) != null && Integer.parseInt(m.group(7).substring(1)) > 65535) {
            return "has a port above 65535.";
        }
        return null;
    }

    /** Whether a declared origin is on the list. */
    public static boolean allows(List<String> allowed, String declared) {
        String d = normalize(declared);
        if (d == null) {
            return false;
        }
        for (String entry : allowed) {
            if (entry.equals(d)) {
                return true;
            }
            int star = entry.indexOf("://*.");
            if (star > 0) {
                String scheme = entry.substring(0, star + 3);
                String suffix = entry.substring(star + 4);   // ".example.com"
                if (d.startsWith(scheme)) {
                    String host = d.substring(scheme.length());
                    if (host.startsWith("*.")) {
                        host = host.substring(1);   // a declared wildcard is covered by an equal or wider one
                    }
                    if (host.endsWith(suffix) && host.length() >= suffix.length()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** An origin as compared: lower case, no trailing slash; {@code null} when it is not text. */
    static String normalize(String origin) {
        if (origin == null || origin.isBlank()) {
            return null;
        }
        String o = origin.trim().toLowerCase(Locale.ROOT);
        while (o.endsWith("/")) {
            o = o.substring(0, o.length() - 1);
        }
        return o;
    }

    /** A setting as a list: a YAML list, or one string separated by commas or spaces. "none" alone is empty. */
    static List<String> entries(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof Collection<?> c) {
            for (Object o : c) {
                if (o != null) {
                    out.add(o.toString());
                }
            }
        } else if (value != null) {
            for (String s : value.toString().split("[,\\s]+")) {
                out.add(s);
            }
        }
        out.removeIf(String::isBlank);
        if (out.size() == 1 && "none".equalsIgnoreCase(out.get(0).trim())) {
            out.clear();
        }
        return out;
    }

    private static List<String> domains(Collection<String> raw) {
        List<String> out = new ArrayList<>();
        if (raw != null) {
            for (String r : raw) {
                String n = normalize(r);
                if (n == null || "none".equals(n)) {
                    continue;
                }
                if (!n.contains("://")) {
                    log.warn("MCP Apps: ignoring allowed domain '{}': it must be an origin such as "
                            + "https://api.example.com", r);
                    continue;
                }
                out.add(n);
            }
        }
        return List.copyOf(out);
    }

    private static Set<String> permissions(Collection<String> raw) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        if (raw != null) {
            for (String r : raw) {
                String p = r != null ? r.trim() : "";
                if (PERMISSIONS.contains(p)) {
                    out.add(p);
                } else if (!p.isEmpty() && !"none".equalsIgnoreCase(p)) {
                    log.warn("MCP Apps: ignoring allowed permission '{}': it must be one of {}", r, PERMISSIONS);
                }
            }
        }
        return Set.copyOf(out);
    }
}

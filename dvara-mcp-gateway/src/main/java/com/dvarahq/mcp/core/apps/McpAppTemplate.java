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

import com.dvarahq.gateway.core.canonical.CanonicalJson;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One {@code ui://} template as a {@code resources/read} content item gives it, and the checks the gateway
 * makes before it reaches the host.
 *
 * <p>MCP Apps: "{@code mimeType} MUST be {@code text/html;profile=mcp-app}", "Content MUST be provided via either
 * {@code text} (string) or {@code blob} (base64-encoded)", and the template's {@code _meta.ui} carries
 * {@code csp} ({@code connectDomains}, {@code resourceDomains}, {@code frameDomains}, {@code baseUriDomains}),
 * {@code permissions}, {@code domain} and {@code prefersBorder}. Hosts should "Generate hash/signature for resources"
 * and "Implement allowlists/blocklists based on resource hashes": {@link #hash} is that hash.</p>
 *
 * @param uri      the server's own URI
 * @param mimeType as sent
 * @param html     the HTML: {@code text}, or {@code blob} decoded as UTF-8; {@code null} when neither is usable
 * @param ui       the template's {@code _meta.ui}, or an empty map
 * @param fromBlob whether the HTML came from a {@code blob}
 */
public record McpAppTemplate(String uri, String mimeType, String html, Map<String, Object> ui, boolean fromBlob) {

    /** The {@code _meta.ui.csp} lists, each a CSP directive the host builds. */
    public static final List<String> CSP_LISTS = List.of("connectDomains", "resourceDomains", "frameDomains",
            "baseUriDomains");

    private static final CanonicalJson CANONICAL = new CanonicalJson();

    /** The template in a content item; {@code html} is {@code null} when the blob is not base64. */
    @SuppressWarnings("unchecked")
    public static McpAppTemplate of(Map<String, Object> item) {
        String html = item.get("text") instanceof String t ? t : null;
        boolean fromBlob = false;
        if (html == null && item.get("blob") instanceof String b) {
            fromBlob = true;
            try {
                html = new String(Base64.getDecoder().decode(b.strip()), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                html = null;
            }
        }
        Map<String, Object> ui = item.get("_meta") instanceof Map<?, ?> meta
                && meta.get(McpApps.META_KEY) instanceof Map<?, ?> u
                ? new LinkedHashMap<>((Map<String, Object>) u) : new LinkedHashMap<>();
        return new McpAppTemplate(item.get("uri") instanceof String s ? s : null,
                item.get("mimeType") instanceof String m ? m : null, html, ui, fromBlob);
    }

    /** {@code sha256:} over the canonical JSON of the HTML and the template's {@code _meta.ui}. */
    public String hash() {
        Map<String, Object> pinned = new LinkedHashMap<>();
        pinned.put("html", html);
        pinned.put("ui", ui);
        return CANONICAL.contentHash(pinned);
    }

    /** The HTML's size in bytes, UTF-8. */
    public long bytes() {
        return html != null ? html.getBytes(StandardCharsets.UTF_8).length : 0;
    }

    /** Every origin the CSP lists name, in order, without repeats. */
    public List<String> domains() {
        List<String> out = new ArrayList<>();
        if (ui.get("csp") instanceof Map<?, ?> csp) {
            for (String list : CSP_LISTS) {
                if (csp.get(list) instanceof List<?> values) {
                    for (Object v : values) {
                        String s = String.valueOf(v);
                        if (!out.contains(s)) {
                            out.add(s);
                        }
                    }
                }
            }
        }
        return out;
    }

    /** The permissions the template asks for. */
    public List<String> permissions() {
        List<String> out = new ArrayList<>();
        if (ui.get("permissions") instanceof Map<?, ?> p) {
            p.keySet().forEach(k -> out.add(String.valueOf(k)));
        }
        return out;
    }

    /** Why a template may not reach the host, with what was found; {@code null} when it may. */
    public record Problem(String reason, String message, List<String> values) {
    }

    /** A CSP list that is not a list of strings, a type that is not MCP Apps', or no HTML. */
    public static final String MALFORMED = "malformed";
    public static final String WRONG_MIME_TYPE = "wrong_mime_type";
    public static final String TOO_LARGE = "too_large";
    public static final String DOMAIN_NOT_ALLOWED = "domain_not_allowed";
    public static final String PERMISSION_NOT_ALLOWED = "permission_not_allowed";

    /** The first check this template fails against a workspace's lists, or {@code null}. */
    public Problem check(McpAppLimits.Allowed allowed) {
        if (mimeType == null || !McpApps.MIME_TYPE.equals(mimeType.replace(" ", ""))) {
            return new Problem(WRONG_MIME_TYPE, "An MCP App template must have the MIME type " + McpApps.MIME_TYPE
                    + ".", mimeType != null ? List.of(clean(mimeType)) : List.of());
        }
        if (html == null) {
            return new Problem(MALFORMED, "An MCP App template must carry its HTML as text or as a base64 blob.",
                    List.of());
        }
        if (bytes() > allowed.maxBytes()) {
            return new Problem(TOO_LARGE, "The MCP App template is " + bytes() + " bytes; the limit is "
                    + allowed.maxBytes() + ".", List.of());
        }
        if (ui.get("csp") instanceof Map<?, ?> csp) {
            for (String list : CSP_LISTS) {
                Object v = csp.get(list);
                if (v != null && !(v instanceof List<?> l && l.stream().allMatch(String.class::isInstance))) {
                    return new Problem(MALFORMED, "The MCP App template's csp." + list + " is not a list of origins.",
                            List.of(list));
                }
            }
        } else if (ui.get("csp") != null) {
            return new Problem(MALFORMED, "The MCP App template's csp is not an object.", List.of());
        }
        List<String> refused = new ArrayList<>();
        for (String d : domains()) {
            if (!McpAppLimits.allows(allowed.domains(), d)) {
                refused.add(clean(d));
            }
        }
        if (!refused.isEmpty()) {
            return new Problem(DOMAIN_NOT_ALLOWED, "The MCP App template asks the host to allow domains this "
                    + "workspace does not allow: " + String.join(", ", refused) + ".", refused);
        }
        List<String> notAllowed = new ArrayList<>();
        for (String p : permissions()) {
            if (!allowed.permissions().contains(p)) {
                notAllowed.add(clean(p));
            }
        }
        if (!notAllowed.isEmpty()) {
            return new Problem(PERMISSION_NOT_ALLOWED, "The MCP App template asks for browser permissions this "
                    + "workspace does not allow: " + String.join(", ", notAllowed) + ".", notAllowed);
        }
        return null;
    }

    /** Server-supplied text: no control characters, at most 200 characters. */
    static String clean(String value) {
        String c = value.replaceAll("\\p{Cntrl}", "_");
        return c.length() > 200 ? c.substring(0, 200) : c;
    }
}

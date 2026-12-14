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
package com.dvarahq.server.v1;

import com.dvarahq.core.exception.GatewayException;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The domains a web search is held to: the gateway's own lists, and the caller's, merged so the caller can narrow
 * the gateway's lists but never widen them. A domain covers its subdomains, so {@code example.com} also covers
 * {@code docs.example.com}.
 *
 * <p>The lists go to the provider, and every result is checked against them again here, so a provider that ignores
 * a filter, or applies it differently, cannot return a page the lists rule out.
 *
 * @param include only results from these domains, or any domain when empty
 * @param exclude never results from these domains
 */
record SearchDomains(List<String> include, List<String> exclude) {

    private static final Pattern DOMAIN = Pattern.compile("^(?=.{1,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)*"
            + "[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$");

    SearchDomains {
        include = List.copyOf(include);
        exclude = List.copyOf(exclude);
    }

    /**
     * The lists a call is held to. Excluded domains add up. The caller's included domains are kept only where the
     * gateway's own list covers them; when every one falls outside it the call is refused, since none of what it
     * asked for may be searched.
     */
    static SearchDomains merge(List<String> gatewayInclude, List<String> gatewayExclude,
                               List<String> callerInclude, List<String> callerExclude) {
        List<String> gIn = normalize(gatewayInclude, "dvara.llm-gateway.search.include-domains");
        List<String> gEx = normalize(gatewayExclude, "dvara.llm-gateway.search.exclude-domains");
        List<String> cIn = normalize(callerInclude, "include_domains");
        List<String> cEx = normalize(callerExclude, "exclude_domains");

        List<String> include;
        if (gIn.isEmpty()) {
            include = cIn;
        } else if (cIn.isEmpty()) {
            include = gIn;
        } else {
            include = cIn.stream().filter(d -> covers(gIn, d)).toList();
            if (include.isEmpty()) {
                throw new GatewayException("INVALID_REQUEST", "None of include_domains " + cIn
                        + " is a domain this gateway searches; it searches only " + gIn + ".");
            }
        }
        Set<String> exclude = new LinkedHashSet<>(gEx);
        exclude.addAll(cEx);
        return new SearchDomains(include, new ArrayList<>(exclude));
    }

    /** Whether a result at {@code url} may be returned: an https or http address on an allowed domain. */
    boolean allows(String url) {
        String host = hostOf(url);
        if (host == null) {
            return false;
        }
        if (covers(exclude, host)) {
            return false;
        }
        return include.isEmpty() || covers(include, host);
    }

    /** The lower-case host of {@code url}, or null when it is no http or https address. */
    static String hostOf(String url) {
        if (url == null) {
            return null;
        }
        try {
            URI uri = new URI(url.trim());
            String scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("https") || scheme.equalsIgnoreCase("http"))) {
                return null;
            }
            String host = uri.getHost();
            return host == null ? null : stripDot(host.toLowerCase(Locale.ROOT));
        } catch (java.net.URISyntaxException e) {
            return null;
        }
    }

    /** Whether one of {@code domains} is {@code host} or a parent of it. */
    static boolean covers(List<String> domains, String host) {
        for (String d : domains) {
            if (host.equals(d) || host.endsWith("." + d)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The domains in {@code raw}, lower-cased, with a leading {@code *.} and a trailing dot dropped, and duplicates
     * removed. Anything else that is no domain name, such as a URL or a path, is refused, naming {@code field}.
     */
    static List<String> normalize(List<String> raw, String field) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String r : raw) {
            String d = r == null ? "" : stripDot(r.trim().toLowerCase(Locale.ROOT));
            if (d.startsWith("*.")) {
                d = d.substring(2);
            }
            if (!DOMAIN.matcher(d).matches()) {
                throw new GatewayException("INVALID_REQUEST", field + " takes domain names such as example.com, "
                        + "not '" + r + "'.");
            }
            out.add(d);
        }
        return List.copyOf(out);
    }

    private static String stripDot(String s) {
        return s.endsWith(".") ? s.substring(0, s.length() - 1) : s;
    }
}

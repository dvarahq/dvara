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
package com.dvarahq.gateway.core.net;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

/**
 * Boundary SSRF guard for user-supplied outbound URLs — webhook targets, MCP server endpoints, and
 * A2A push-notification config URLs. A pure-JDK utility (no Spring/module deps) so it can run on any
 * surface: the control plane and the A2A data
 * plane.
 *
 * <p>When a caller-supplied URL is fetched or forwarded server-side it is a classic SSRF amplification.
 * This validator runs at the create/update boundary so a URL pointing at loopback, private,
 * link-local, or cloud-metadata space is never stored, fetched, or handed to a peer.</p>
 *
 * <p><b>Posture &amp; residual.</b> If the host resolves, every resolved address is checked (so literal
 * {@code 169.254.169.254}, {@code 10.x}, {@code localhost}, octal/decimal IP forms, IPv6 ULA, etc. are
 * blocked). If the host does <em>not</em> resolve it is allowed — an unresolvable host is not a reachable
 * SSRF target, and chasing DNS-rebinding (resolves safe at save, internal at fetch) fully requires a
 * fetch-time check or a network-level egress policy. Operators should still run a k8s NetworkPolicy /
 * egress proxy as belt-and-suspenders.</p>
 */
public final class EgressUrlValidator {

    private EgressUrlValidator() {
    }

    private static final String GENERIC =
            "URL must be a public endpoint. Private, loopback, link-local, "
                    + "or cloud-metadata addresses are not allowed.";

    /**
     * @return {@code null} if the URL is acceptable, otherwise a user-facing error message (the
     *         nullable-error-string convention used by the Portal / Console controllers).
     */
    public static String reject(String rawUrl) {
        return reject(rawUrl, false);
    }

    /**
     * As {@link #reject(String)}, but optionally tolerating <em>private</em> address space.
     *
     * <p><b>Why this distinction exists.</b> The categories this validator blocks are not
     * equally suspicious. Loopback, the any-address, link-local (which is where every cloud
     * metadata service lives) and multicast are <em>never</em> a legitimate destination for a
     * governed upstream — nobody registers an MCP server on {@code 169.254.169.254}. Private
     * address space is the opposite: RFC1918, CGNAT and IPv6 ULA are exactly where an in-cluster
     * MCP server, a sidecar, or a VPC-internal endpoint actually lives.</p>
     *
     * <p>So a single "block everything internal" rule is right for a workspace-supplied webhook
     * target and wrong for a server registration on a private network. Blocking the second breaks
     * the ordinary Kubernetes and Compose topology — including this repository's own local stack,
     * where the upstream is reachable only as a container name on a private bridge.</p>
     *
     * <p>{@code allowPrivateNetworks} therefore <b>never</b> relaxes the first group. It relaxes
     * only site-local, CGNAT and ULA, and callers are expected to pair it with a network egress
     * policy — this is a layer, not the whole control.</p>
     *
     * @param rawUrl               the caller-supplied URL
     * @param allowPrivateNetworks tolerate RFC1918 / CGNAT / IPv6-ULA destinations
     * @return {@code null} if acceptable, else a user-facing message
     */
    public static String reject(String rawUrl, boolean allowPrivateNetworks) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "URL is required.";
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (IllegalArgumentException e) {
            return "URL is malformed.";
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            return "URL must use http or https.";
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            return "URL must include a host.";
        }
        // URI.getHost() returns IPv6 literals wrapped in brackets.
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }

        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            // Unresolvable → not a reachable SSRF target. Allowed by design; see class Javadoc.
            return null;
        }
        for (InetAddress addr : addresses) {
            if (isBlockedAddress(addr, allowPrivateNetworks)) {
                return GENERIC;
            }
        }
        return null;
    }

    /**
     * True when {@code address} is a destination {@link #reject(String, boolean)} refuses. For a check at connect
     * time, after the host has been resolved for the actual request: a host that resolved to a public
     * address when the URL was checked can resolve to an internal one a moment later (DNS rebinding).
     */
    public static boolean isBlockedAddress(InetAddress address, boolean allowPrivateNetworks) {
        if (isAlwaysBlocked(address) || (!allowPrivateNetworks && isPrivateNetwork(address))) {
            return true;
        }
        // An IPv6 address that carries an IPv4 one is judged by the IPv4 address too, so 64:ff9b::a9fe:a9fe
        // (NAT64) or 2002:a9fe:a9fe:: (6to4) cannot reach 169.254.169.254 where the literal would be refused.
        InetAddress embedded = embeddedIpv4(address);
        return embedded != null
                && (isAlwaysBlocked(embedded) || (!allowPrivateNetworks && isPrivateNetwork(embedded)));
    }

    /**
     * The IPv4 address inside an IPv6 one, or null: NAT64 well-known prefix {@code 64:ff9b::/96} (the last
     * four bytes), 6to4 {@code 2002::/16} (bytes 2 to 5), and the deprecated IPv4-compatible {@code ::a.b.c.d}.
     * IPv4-mapped {@code ::ffff:a.b.c.d} needs no case: Java already turns it into an {@code Inet4Address}.
     */
    static InetAddress embeddedIpv4(InetAddress address) {
        byte[] b = address.getAddress();
        if (b.length != 16) {
            return null;
        }
        int from = -1;
        if (b[0] == 0x00 && b[1] == 0x64 && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B
                && allZero(b, 4, 12)) {
            from = 12;                                    // 64:ff9b::/96
        } else if (b[0] == 0x20 && b[1] == 0x02) {
            from = 2;                                     // 2002::/16
        } else if (allZero(b, 0, 12) && !allZero(b, 12, 16)
                && !(allZero(b, 12, 15) && b[15] == 1)) {
            from = 12;                                    // ::a.b.c.d, not :: or ::1
        }
        if (from < 0) {
            return null;
        }
        return literal(java.util.Arrays.copyOfRange(b, from, from + 4));
    }

    private static boolean allZero(byte[] b, int from, int to) {
        for (int i = from; i < to; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Cloud metadata services that are NOT link-local, so the link-local check misses them and
     * the private-network allowance would otherwise accept them. Every other major provider's
     * endpoint is in 169.254/16.
     */
    private static final java.util.List<InetAddress> METADATA_OUTSIDE_LINK_LOCAL = java.util.List.of(
            literal(new byte[] {(byte) 0xfd, 0x00, 0x0e, (byte) 0xc2, 0, 0, 0, 0,
                    0, 0, 0, 0, 0, 0, 0x02, 0x54}),            // AWS IMDS over IPv6: fd00:ec2::254 (unique-local)
            literal(new byte[] {100, 100, 100, (byte) 200}));  // Alibaba Cloud: 100.100.100.200 (CGNAT)

    private static InetAddress literal(byte[] address) {
        try {
            return InetAddress.getByAddress(address);
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Never a legitimate governed upstream, whatever the deployment topology. */
    private static boolean isAlwaysBlocked(InetAddress addr) {
        return addr.isLoopbackAddress()        // 127/8, ::1 — the gateway talking to itself
                || addr.isAnyLocalAddress()    // 0.0.0.0, ::
                || addr.isLinkLocalAddress()   // 169.254/16 — most cloud metadata services; fe80::/10
                || addr.isMulticastAddress()
                || METADATA_OUTSIDE_LINK_LOCAL.contains(addr);
    }

    /** Internal address space — hostile in a webhook, ordinary for an in-cluster upstream. */
    private static boolean isPrivateNetwork(InetAddress addr) {
        if (addr.isSiteLocalAddress()) {       // 10/8, 172.16/12, 192.168/16, fec0::/10
            return true;
        }
        byte[] b = addr.getAddress();
        if (b.length == 4) {
            int o0 = b[0] & 0xFF;
            int o1 = b[1] & 0xFF;
            // 100.64.0.0/10 — carrier-grade NAT / common cluster-internal range.
            return o0 == 100 && o1 >= 64 && o1 <= 127;
        }
        // IPv6 unique-local fc00::/7 (not covered by isSiteLocalAddress).
        return b.length == 16 && (b[0] & 0xFE) == 0xFC;
    }
}
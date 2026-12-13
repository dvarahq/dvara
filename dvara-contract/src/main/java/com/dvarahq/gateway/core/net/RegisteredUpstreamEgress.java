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

/**
 * The address check for calls to a registered MCP server or A2A peer: MCP tool calls, tool sync and the health
 * check, A2A hops, streams and Agent Card reads.
 *
 * <p>The URL was checked with {@link EgressUrlValidator} when it was saved. Each call resolves the host again, so these
 * clients are built on {@link EgressGuardedHttp}, which checks the address it connects to. Private networks are
 * allowed: in-cluster MCP servers and peers are normal, and the page a URL was saved on, with its own private-network
 * setting, is not recorded. Loopback, the any-address, link-local and cloud metadata, and multicast are refused.</p>
 *
 * <p>Applications take {@link #STANDARD}. A test context may register {@link #loopbackAllowedForTests()} as a bean,
 * because its stand-in servers listen on loopback. No property selects it.</p>
 */
public final class RegisteredUpstreamEgress {

    /** Private networks allowed; the always-blocked group refused. */
    public static final RegisteredUpstreamEgress STANDARD =
            new RegisteredUpstreamEgress(false, InetAddress::getAllByName);

    /** Connections one client keeps, in all and to one host. */
    static final int MAX_CONNECTIONS = 1000;

    private final boolean loopbackAllowed;
    private final EgressGuardedHttp.Resolver resolver;

    private RegisteredUpstreamEgress(boolean loopbackAllowed, EgressGuardedHttp.Resolver resolver) {
        this.loopbackAllowed = loopbackAllowed;
        this.resolver = resolver;
    }

    /** As {@link #STANDARD}, but loopback answers pass, for test servers. Every other refusal stays. */
    public static RegisteredUpstreamEgress loopbackAllowedForTests() {
        return new RegisteredUpstreamEgress(true, InetAddress::getAllByName);
    }

    /**
     * Whether this is the test check that lets loopback through. Only a test context registers one; the upstream OAuth
     * token client then also accepts a plain {@code http://} token endpoint on loopback, where test servers listen
     *. Never true for {@link #STANDARD}.
     */
    public boolean loopbackAllowed() {
        return loopbackAllowed;
    }

    /** The same check, with host names answered by {@code resolver}. For tests. */
    public RegisteredUpstreamEgress resolvedBy(EgressGuardedHttp.Resolver resolver) {
        return new RegisteredUpstreamEgress(loopbackAllowed, resolver);
    }

    /**
     * A guarded client builder with this check; callers add their timeouts and TLS. Connections are not held to the
     * guarded client's small default pool: MCP sessions and A2A streams hold one each for as long as they last, and
     * the JDK clients these replace had no limit.
     */
    public EgressGuardedHttp.Builder http() {
        EgressGuardedHttp.Builder builder = EgressGuardedHttp.builder()
                .allowPrivateNetworks(true)
                .resolver(resolver)
                .connectionLimits(MAX_CONNECTIONS, MAX_CONNECTIONS);
        if (loopbackAllowed) {
            builder.refuseOnly(address -> !address.isLoopbackAddress()
                    && EgressUrlValidator.isBlockedAddress(address, true));
        }
        return builder;
    }
}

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
package com.dvarahq.gateway.core.a2a;

import java.net.URI;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;

/**
 * Whether DVARA may talk to an A2A peer over plain {@code http://}.
 *
 * <p>The A2A specification makes HTTPS mandatory. DVARA is the component that holds the credentials: a hop carries
 * the workspace's stored credential or the caller's delegated token, and a plaintext hop discloses both to the
 * network. So a peer's endpoint must be {@code https://}: registration refuses anything else (Console, Portal,
 * config import), and the gateway refuses to send a hop, open a stream or fetch an Agent Card over anything else.
 * A push-notification callback must be {@code https://} too.</p>
 *
 * <p><b>The development escape hatch.</b> {@value #PROPERTY} ({@code DVARA_A2A_ALLOW_PLAINTEXT_ENDPOINTS}) allows
 * {@code http://} for local stacks and tests whose stub peers have no certificate. It is honoured only on a
 * development profile ({@link #DEV_PROFILES}, or no profile). On any other profile, such as the {@code production}
 * profile the shipped Compose file and chart set, it is ignored and the process says so at startup. Every agent
 * saved under it is audited with {@code endpoint_plaintext=true}.</p>
 */
public final class A2aEndpointTransport {

    /** The escape hatch. */
    public static final String PROPERTY = "dvara.a2a.allow-plaintext-endpoints";

    /** The error code a refused endpoint carries. */
    public static final String REFUSED_CODE = "A2A_ENDPOINT_NOT_HTTPS";

    /** The profiles the escape hatch works on; Spring's {@code default} is what runs when none is set. */
    public static final Set<String> DEV_PROFILES = Set.of("dev", "test", "ci", "local", "default");

    private static final A2aEndpointTransport HTTPS_ONLY = new A2aEndpointTransport(false, false);
    private static final A2aEndpointTransport PLAINTEXT_ALLOWED = new A2aEndpointTransport(true, false);

    private final boolean plaintextAllowed;
    private final boolean requestIgnored;

    private A2aEndpointTransport(boolean plaintextAllowed, boolean requestIgnored) {
        this.plaintextAllowed = plaintextAllowed;
        this.requestIgnored = requestIgnored;
    }

    /** The shipped posture: {@code https://} only. */
    public static A2aEndpointTransport httpsOnly() {
        return HTTPS_ONLY;
    }

    /** {@code http://} allowed as well. For development stacks and tests only. */
    public static A2aEndpointTransport plaintextAllowed() {
        return PLAINTEXT_ALLOWED;
    }

    /**
     * The posture a process runs with: the escape hatch applies only when it is requested and a development profile
     * is active (or none is).
     */
    public static A2aEndpointTransport forStartup(boolean requested, String[] activeProfiles) {
        if (!requested) {
            return HTTPS_ONLY;
        }
        return isDevProfile(activeProfiles) ? PLAINTEXT_ALLOWED : new A2aEndpointTransport(false, true);
    }

    static boolean isDevProfile(String[] activeProfiles) {
        if (activeProfiles == null || activeProfiles.length == 0) {
            return true;
        }
        return Arrays.stream(activeProfiles).anyMatch(DEV_PROFILES::contains);
    }

    /** True when {@code http://} endpoints are accepted. */
    public boolean allowsPlaintext() {
        return plaintextAllowed;
    }

    /** True when the escape hatch was set but ignored, because no development profile is active. */
    public boolean requestIgnored() {
        return requestIgnored;
    }

    /** True for an {@code http://} URL. */
    public static boolean isPlaintext(String url) {
        return "http".equals(scheme(url));
    }

    /**
     * Why DVARA may not talk to this peer endpoint, or null when it may. Null and blank pass: a missing URL is
     * refused by the caller's own required-field check.
     */
    public String reject(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String scheme = scheme(url);
        if ("https".equals(scheme) || ("http".equals(scheme) && plaintextAllowed)) {
            return null;
        }
        return REFUSED_CODE + ": A2A requires HTTPS, so the endpoint must start with https:// (got '"
                + (scheme == null ? "no scheme" : scheme + "://") + "'). Plain http:// is accepted only on a"
                + " development profile with " + PROPERTY + "=true.";
    }

    /**
     * {@link #reject(String)} for an agent about to be saved. An agent that is out of service (disabled or suspended)
     * is not refused: DVARA sends it nothing, and an agent registered over {@code http://} before the rule must stay
     * editable so it can be taken out of service or moved to {@code https://}.
     */
    public String rejectAgent(A2aAgent agent) {
        if (agent == null || (agent.getStatus() != null && agent.getStatus() != A2aAgentStatus.ACTIVE)) {
            return null;
        }
        return reject(agent.getEndpointUrl());
    }

    /** Why a push-notification callback URL is refused, or null. */
    public String rejectCallback(String url) {
        String reason = reject(url);
        return reason == null ? null : "the webhook URL must be https:// (A2A requires HTTPS; "
                + "plain http:// is accepted only on a development profile with " + PROPERTY + "=true)";
    }

    private static String scheme(String url) {
        if (url == null) {
            return null;
        }
        try {
            String scheme = URI.create(url.trim()).getScheme();
            return scheme == null ? null : scheme.toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}

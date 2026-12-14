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
package com.dvarahq.a2a.core.upstream;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAuthMode;
import com.dvarahq.gateway.core.a2a.A2aAuthScheme;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aSecuritySchemes;
import com.dvarahq.gateway.core.net.ClientCertificate;
import com.dvarahq.gateway.core.net.GatewayClientIdentity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The client certificate a hop presents to a peer that authenticates callers with mutual TLS, for every place
 * a hop is sent: the registry filter, the streaming and task services, and the extended Agent Card fetch.
 *
 * <p>A {@code STORED} {@code MUTUAL_TLS} agent's credential reference names a credential holding the certificate and
 * its private key ({@link ClientCertificate}). It is resolved like any credential reference (only a credential the
 * agent's workspace owns) by the caller, and read here. The certificate is presented only on connections to
 * that agent's endpoint ({@code A2aPeerTls}).
 *
 * <p>A hop to an agent served by an AgentRun runtime that the config bundle names (a copy routed to one
 * runtime) presents the gateway's own enrolment certificate ({@link GatewayClientIdentity}) when the agent has no
 * certificate of its own, so a runtime set to accept calls only through a gateway knows the call came through one.
 * With the gateway not enrolled, or its certificate out of its dates, the hop goes on without one, as before.
 *
 * <p>Refused before anything is sent, with {@value #REFUSED_EVENT} recorded:
 * <ul>
 *   <li>{@value #REQUIRED_CODE}: the agent is {@code MUTUAL_TLS} and no credential resolved, or the peer's Agent Card
 *       accepts only mutual TLS and the agent has another scheme (or forwards the caller's token).</li>
 *   <li>{@value #INVALID_CODE}: the credential is not a certificate and matching key, or the certificate is expired or
 *       not yet valid.</li>
 * </ul>
 */
public class A2aClientCertificates {

    private static final Logger log = LoggerFactory.getLogger(A2aClientCertificates.class);

    /** A hop refused because the peer needs a client certificate and the agent has none. */
    public static final String REQUIRED_CODE = "A2A_CLIENT_CERT_REQUIRED";

    /** A hop refused because the agent's client certificate cannot be used. */
    public static final String INVALID_CODE = "A2A_CLIENT_CERT_INVALID";

    /** The audit event of either refusal. Names the reason and the certificate's fingerprint, never the key. */
    public static final String REFUSED_EVENT = "A2A_CLIENT_CERT_REFUSED";

    /** The audit field that names the certificate a hop presented. */
    public static final String FINGERPRINT_FIELD = "client_cert_sha256";

    /**
     * The audit field that says whose certificate a hop presented: {@value #SOURCE_AGENT} for the agent's own
     * {@code MUTUAL_TLS} credential, {@value #SOURCE_GATEWAY} for the gateway's enrolment certificate.
     */
    public static final String SOURCE_FIELD = "client_cert_source";

    /** {@link #SOURCE_FIELD} for the agent's own credential. */
    public static final String SOURCE_AGENT = "agent";

    /** {@link #SOURCE_FIELD} for the gateway's enrolment certificate. */
    public static final String SOURCE_GATEWAY = "gateway";

    /** Parsed certificates kept, by the SHA-256 of the credential value; a rotated credential is read afresh. */
    private static final int CACHE_SIZE = 256;

    /** No audit writer: refusals still happen, they are not recorded. For a service built without one. */
    public static final A2aClientCertificates UNRECORDED = new A2aClientCertificates(null, Clock.systemUTC());

    /** The outcome of {@link #resolve}. */
    public sealed interface Outcome permits NotUsed, Presented, Refused {
    }

    /** The hop presents no client certificate. */
    public record NotUsed() implements Outcome {
    }

    /** The hop presents this certificate. */
    public record Presented(ClientCertificate certificate) implements Outcome {
    }

    /** The hop is refused with {@code code} (502). The message names the agent and the reason, never the key. */
    public record Refused(String code, String reason, String message) implements Outcome {
    }

    private final AuditWriter auditWriter;
    private final Clock clock;
    private final GatewayClientIdentity gatewayIdentity;
    private final Map<String, ClientCertificate> parsed = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ClientCertificate> eldest) {
                    return size() > CACHE_SIZE;
                }
            });

    /** @param auditWriter null records nothing; the refusal does not depend on it */
    public A2aClientCertificates(AuditWriter auditWriter, Clock clock) {
        this(auditWriter, clock, null);
    }

    /**
     * @param auditWriter     null records nothing; the refusal does not depend on it
     * @param gatewayIdentity the gateway's enrolment certificate, read on every hop; null when the gateway does
     *                        not enrol, and hops to runtimes then present none
     */
    public A2aClientCertificates(AuditWriter auditWriter, Clock clock, GatewayClientIdentity gatewayIdentity) {
        this.auditWriter = auditWriter;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.gatewayIdentity = gatewayIdentity;
    }

    /** The given instance, or {@link #UNRECORDED} for null. */
    public static A2aClientCertificates orUnrecorded(A2aClientCertificates certificates) {
        return certificates != null ? certificates : UNRECORDED;
    }

    /**
     * Whether a hop to {@code agent} presents a client certificate, and which.
     *
     * @param credential the agent's resolved credential (for a {@code STORED} agent, its credential reference's value)
     * @param traceId    the hop's trace id for the record, or null
     */
    public Outcome resolve(A2aAgent agent, String credential, String traceId) {
        Outcome outcome = decide(agent, credential);
        if (outcome instanceof Refused refused) {
            log.warn("A2A client certificate refused: agentId={} reason={} trace_id={}", agent.getAgentId(),
                    refused.reason(), traceId);
            record(agent, refused, credential, traceId);
        }
        return outcome;
    }

    /**
     * {@link #resolve} for a hop's request: on {@link Presented} the certificate is set on the request.
     *
     * @return the refusal, or null when the hop may go on
     */
    public Refused apply(A2aRequest request) {
        A2aAgent agent = request.getResolvedAgent();
        if (agent == null) {
            return null;
        }
        Outcome outcome = resolve(agent, request.getResolvedCredential(), request.getTraceId());
        if (outcome instanceof Presented presented) {
            request.setClientCertificate(presented.certificate());
        }
        return outcome instanceof Refused refused ? refused : null;
    }

    /** The fingerprint field for a hop's audit payload: set only when the hop presents a certificate. */
    public static void stamp(Map<String, Object> payload, A2aRequest request) {
        if (request != null && request.getClientCertificate() != null) {
            payload.put(FINGERPRINT_FIELD, request.getClientCertificate().sha256());
            // An agent that has no certificate of its own was shown the gateway's
            payload.put(SOURCE_FIELD, presentsCertificate(request.getResolvedAgent()) ? SOURCE_AGENT : SOURCE_GATEWAY);
        }
    }

    /**
     * Why a hop that carries a client certificate cannot be sent to {@code url}, or null. The certificate is presented
     * only on a connection to the agent's registered scheme, host and port, and only by a client that can present it.
     * A hop that carries none returns null.
     *
     * @param canPresent whether the connector has per-peer TLS ({@code A2aPeerTls}) to present it with
     */
    public static String refusal(A2aRequest request, boolean canPresent, String url) {
        if (request == null || request.getClientCertificate() == null) {
            return null;
        }
        A2aAgent agent = request.getResolvedAgent();
        if (!canPresent) {
            return "this gateway cannot present the client certificate of A2A agent '"
                    + (agent == null ? null : agent.getAgentId()) + "'";
        }
        if (agent == null || agent.getEndpointUrl() == null || url == null) {
            return "the A2A agent has no registered endpoint to present its client certificate to";
        }
        if (!url.equals(agent.getEndpointUrl())) {
            String offOrigin = com.dvarahq.gateway.core.a2a.A2aPeerInterfaces.urlRefusal(url, agent.getEndpointUrl());
            if (offOrigin != null) {
                return "the client certificate of A2A agent '" + agent.getAgentId()
                        + "' is presented only to its registered endpoint: " + offOrigin;
            }
        }
        return null;
    }

    /** True for an agent whose own credential is a client certificate. */
    public static boolean presentsCertificate(A2aAgent agent) {
        return agent != null && agent.getAuthMode() != A2aAuthMode.DELEGATED
                && agent.getAuthScheme() == A2aAuthScheme.MUTUAL_TLS;
    }

    private Outcome decide(A2aAgent agent, String credential) {
        if (!presentsCertificate(agent)) {
            ClientCertificate gateway = gatewayCertificate(agent);
            if (gateway != null) {
                return new Presented(gateway);
            }
            if (A2aSecuritySchemes.cardRequiresClientCertificate(agent.getAgentCard())) {
                return new Refused(REQUIRED_CODE, "card_requires_mutual_tls", "The Agent Card of A2A agent '"
                        + agent.getAgentId() + "' accepts only mutual TLS; set the agent's auth scheme to MUTUAL_TLS"
                        + " and name a credential holding its client certificate and key");
            }
            return new NotUsed();
        }
        if (credential == null || credential.isBlank()) {
            return new Refused(REQUIRED_CODE, "no_client_certificate", "A2A agent '" + agent.getAgentId()
                    + "' uses mutual TLS and no client certificate resolved from its credential reference");
        }
        ClientCertificate certificate;
        try {
            certificate = parse(credential);
        } catch (ClientCertificate.Invalid e) {
            return new Refused(INVALID_CODE, e.reason(), "The client certificate of A2A agent '" + agent.getAgentId()
                    + "' cannot be used: " + e.getMessage());
        }
        Instant now = clock.instant();
        if (now.isAfter(certificate.notAfter())) {
            return new Refused(INVALID_CODE, "expired", "The client certificate of A2A agent '" + agent.getAgentId()
                    + "' (sha256 " + certificate.sha256() + ") expired at " + certificate.notAfter());
        }
        if (now.isBefore(certificate.notBefore())) {
            return new Refused(INVALID_CODE, "not_yet_valid", "The client certificate of A2A agent '"
                    + agent.getAgentId() + "' (sha256 " + certificate.sha256() + ") is not valid before "
                    + certificate.notBefore());
        }
        return new Presented(certificate);
    }

    /**
     * The gateway's enrolment certificate for a hop to {@code agent}: only for a copy routed to a runtime the
     * bundle names, and only while the certificate is within its dates. Null otherwise.
     */
    private ClientCertificate gatewayCertificate(A2aAgent agent) {
        if (gatewayIdentity == null || agent == null || agent.getRoutedRuntimeId() == null) {
            return null;
        }
        ClientCertificate certificate;
        try {
            certificate = gatewayIdentity.current();
        } catch (RuntimeException e) {
            log.warn("The gateway's enrolment certificate cannot be read for A2A agent {}: {}", agent.getAgentId(),
                    e.getMessage());
            return null;
        }
        if (certificate == null) {
            return null;
        }
        if (certificate.isOutsideValidity(clock.instant())) {
            log.warn("The gateway's enrolment certificate (sha256 {}) is outside its dates; the hop to runtime {} of "
                    + "A2A agent {} presents none", certificate.sha256(), agent.getRoutedRuntimeId(), agent.getAgentId());
            return null;
        }
        return certificate;
    }

    private ClientCertificate parse(String credential) throws ClientCertificate.Invalid {
        String key = digest(credential);
        ClientCertificate cached = parsed.get(key);
        if (cached != null) {
            return cached;
        }
        ClientCertificate certificate = ClientCertificate.parse(credential);
        parsed.put(key, certificate);
        return certificate;
    }

    private void record(A2aAgent agent, Refused refused, String credential, String traceId) {
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("agent_id", agent.getAgentId());
            payload.put("auth_scheme", agent.getAuthScheme() == null ? null : agent.getAuthScheme().name());
            payload.put("auth_mode", agent.getAuthMode() == null ? null : agent.getAuthMode().name());
            payload.put("error_code", refused.code());
            payload.put("reason", refused.reason());
            if (credential != null && !credential.isBlank() && INVALID_CODE.equals(refused.code())) {
                try {
                    payload.put(FINGERPRINT_FIELD, parse(credential).sha256());
                } catch (ClientCertificate.Invalid ignored) {
                    // nothing readable to name
                }
            }
            payload.put("policy_decision", "DENY");
            payload.put("trace_id", traceId);
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), agent.getWorkspaceId(), REFUSED_EVENT,
                    payload));
        } catch (Exception e) {
            log.warn("Failed to write {} audit event: {}", REFUSED_EVENT, e.getMessage());
        }
    }

    private static String digest(String value) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}

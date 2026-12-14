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
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aUpstreamSigV4Rules;
import com.dvarahq.gateway.core.aws.AwsClockSkew;
import com.dvarahq.gateway.core.aws.AwsGatewayCredentials;
import com.dvarahq.gateway.core.aws.UpstreamSigV4Access;
import com.dvarahq.gateway.core.aws.UpstreamSigV4Signer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The signer of a hop to an {@code AWS_SIGV4} A2A agent, for every place a hop resolves its credential: the
 * registry filter, the streaming and task services, and the Agent Card fetches.
 *
 * <p>The access key is the agent's stored credential (resolved like any other, only one its workspace owns), or the
 * gateway's own AWS identity when the agent says so and an operator allows it. Any failure refuses the hop with
 * {@value #FAILED_CODE} and writes {@value #REFUSED_EVENT}: a hop to such an agent is never sent unsigned or with
 * another credential.
 */
public class A2aUpstreamSigV4 {

    private static final Logger log = LoggerFactory.getLogger(A2aUpstreamSigV4.class);

    /** The error code of a hop refused because it could not be signed. */
    public static final String FAILED_CODE = "A2A_UPSTREAM_SIGV4_FAILED";

    /** The audit event of that refusal. Names the reason, never a secret. */
    public static final String REFUSED_EVENT = "A2A_UPSTREAM_SIGV4_REFUSED";

    private final AwsGatewayCredentials gateway;
    private final AwsClockSkew clock;
    private final AuditWriter auditWriter;

    /**
     * @param gateway     the gateway's own identity; null refuses agents that sign with it
     * @param clock       the per-host clock skew; null uses a new one
     * @param auditWriter null records nothing; the refusal does not depend on it
     */
    public A2aUpstreamSigV4(AwsGatewayCredentials gateway, AwsClockSkew clock, AuditWriter auditWriter) {
        this.gateway = gateway;
        this.clock = clock != null ? clock : new AwsClockSkew();
        this.auditWriter = auditWriter;
    }

    /** One that signs with stored credentials only and records nothing, for a service with none wired. */
    public static A2aUpstreamSigV4 orUnrecorded(A2aUpstreamSigV4 sigv4) {
        return sigv4 != null ? sigv4 : new A2aUpstreamSigV4(null, null, null);
    }

    /**
     * For an {@code AWS_SIGV4} agent: works out the credentials and puts the hop's signer on the request, replacing its
     * resolved credential with what it signs with. Null when the hop can go; the refusal otherwise, with nothing
     * left on the request to send.
     */
    public UpstreamSigV4Access.Refused apply(A2aRequest request) {
        A2aAgent agent = request.getResolvedAgent();
        request.setUpstreamSigner(null);
        if (agent == null || !agent.usesUpstreamSigV4()) {
            return null;
        }
        var outcome = resolve(agent, request.getResolvedCredential());
        if (outcome instanceof UpstreamSigV4Access.Refused refused) {
            request.setResolvedCredential(null);
            log.warn("A2A upstream SigV4 refused: agentId={} reason={} trace_id={}", agent.getAgentId(),
                    refused.reason(), request.getTraceId());
            record(agent, refused, request.getTraceId());
            return refused;
        }
        var ready = (UpstreamSigV4Access.Ready) outcome;
        request.setResolvedCredential(ready.credential());
        request.setUpstreamSigner(new UpstreamSigV4Signer(agent.getUpstreamSigV4(), ready.credentials(), clock));
        return null;
    }

    /**
     * The signer for a request outside a hop (an Agent Card fetch), or null when the agent does not use SigV4. A
     * refusal is recorded and thrown as {@link IllegalStateException}, so nothing is fetched unsigned.
     *
     * @param stored the resolved value of the agent's credential reference, or null
     */
    public UpstreamSigV4Signer signerFor(A2aAgent agent, String stored) {
        if (agent == null || !agent.usesUpstreamSigV4()) {
            return null;
        }
        var outcome = resolve(agent, stored);
        if (outcome instanceof UpstreamSigV4Access.Refused refused) {
            record(agent, refused, null);
            throw new IllegalStateException(FAILED_CODE + ": " + refused.message());
        }
        var ready = (UpstreamSigV4Access.Ready) outcome;
        return new UpstreamSigV4Signer(agent.getUpstreamSigV4(), ready.credentials(), clock);
    }

    private UpstreamSigV4Access.Outcome resolve(A2aAgent agent, String stored) {
        List<String> problems = A2aUpstreamSigV4Rules.problems(agent);
        if (!problems.isEmpty()) {
            return new UpstreamSigV4Access.Refused("sigv4_invalid_settings", "The SigV4 settings of A2A agent '"
                    + agent.getAgentId() + "' are not valid: " + String.join(" ", problems));
        }
        return UpstreamSigV4Access.resolve(agent.getUpstreamSigV4(), stored, gateway,
                "A2A agent '" + agent.getAgentId() + "'");
    }

    private void record(A2aAgent agent, UpstreamSigV4Access.Refused refused, String traceId) {
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("agent_id", agent.getAgentId());
            payload.put("auth_scheme", agent.getAuthScheme() == null ? null : agent.getAuthScheme().name());
            var sigv4 = agent.getUpstreamSigV4();
            if (sigv4 != null) {
                payload.put("aws_region", sigv4.getRegion());
                payload.put("aws_service", sigv4.getService());
                payload.put("credential_source", sigv4.effectiveCredentials() == com.dvarahq.gateway.core.aws
                        .UpstreamSigV4.Source.GATEWAY ? UpstreamSigV4Access.GATEWAY_SOURCE
                        : UpstreamSigV4Access.STORED_SOURCE);
            }
            payload.put("reason", refused.reason());
            payload.put("policy_decision", "DENY");
            payload.put("trace_id", traceId);
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), agent.getWorkspaceId(), REFUSED_EVENT,
                    payload));
        } catch (Exception e) {
            log.warn("Failed to write {} audit event: {}", REFUSED_EVENT, e.getMessage());
        }
    }
}

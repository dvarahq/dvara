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
package com.dvarahq.a2a.core.governance;

import com.dvarahq.a2a.core.A2aErrors;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.a2a.A2aAgentCall;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * One agent calls another for a person, under the calling runtime's own identity. When a hop carries the
 * agent-call field ({@value A2aAgentCall#HEADER}), {@link A2aCallerAccess} asks this class first: the field must verify
 * ({@link FieldCheck}), and then names who calls. The person ({@code sub}, {@code owner_iss}, {@code email}) is
 * the hop's user, and the calling agent its source, for the target agent's allowed users, A2A policy and the record.
 * The allowed users check that follows is the one every caller gets, so the field admits no one that list leaves out.
 *
 * <p>A field that does not verify refuses the hop with 403 {@value #CODE} and the event of the same name. So does a field
 * sent with a person's own token as well ({@code user_token_present}), since the field is how one agent calls another
 * without passing that token on, or a field naming another agent than the hop's verified source ({@code agent_mismatch}).
 * When the target's allowed users admit the hop only by its {@code agents} list, the bundle must also map that agent to
 * the runtime that signed the field ({@link #agentMapsToSigner}), else the hop is refused ({@code agent_mismatch}).
 * A hop with no field is untouched.
 */
public class A2aAgentCalls {

    private static final Logger log = LoggerFactory.getLogger(A2aAgentCalls.class);

    /** The error code and audit event of a refused agent-call field. */
    public static final String CODE = "A2A_AGENT_CALL_REFUSED";

    /** The reason when the field comes with a person's own token. */
    public static final String USER_TOKEN_PRESENT = "user_token_present";

    /** The reason when the field names another calling agent than the hop's verified source. */
    public static final String AGENT_MISMATCH = "agent_mismatch";

    /**
     * Whether the bundle maps a calling agent to the runtime that signed the field: one of the workspace's A2A agent
     * entries for that agent lists the runtime among its serving runtimes.
     */
    @FunctionalInterface
    public interface AgentRuntimes {
        boolean serves(String workspaceId, String agentId, String runtimeId);
    }

    /**
     * Checks one agent-call field. The paid build supplies it, over the control plane's CA and the enrolled runtimes;
     * with none, every field is refused ({@code no_trust_anchor}), as on a gateway that is not enrolled.
     */
    @FunctionalInterface
    public interface FieldCheck {
        Verdict verify(String header, String workspaceId, String targetAgentId);
    }

    /**
     * What {@link FieldCheck} found: the verified call, or the reason it is refused. {@code runtimeId}, {@code agentId}
     * and {@code runId} are set on a refusal too when the field was readable, for the record; they are not trusted then.
     */
    public record Verdict(A2aAgentCall call, String reason, String runtimeId, String agentId, String runId) {
        public boolean verified() {
            return call != null;
        }

        public static Verdict refused(String reason) {
            return new Verdict(null, reason, null, null, null);
        }
    }

    /** The reason when no field check is wired: nothing to check a field against. */
    public static final String NO_TRUST_ANCHOR = "no_trust_anchor";

    /** The reason when the field could not be read or checked. */
    public static final String MALFORMED = "malformed";

    private final FieldCheck verifier;
    private final A2aAuditWriter auditWriter;
    private final MeterRegistry meters;

    /** Null maps no agent to any runtime, so an agents entry never admits an agent call. */
    private AgentRuntimes agentRuntimes;

    public void setAgentRuntimes(AgentRuntimes agentRuntimes) {
        this.agentRuntimes = agentRuntimes;
    }

    /**
     * @param verifier    null refuses every field ({@code no_trust_anchor})
     * @param auditWriter null records nothing; the refusal does not depend on it
     * @param meters      null counts nothing
     */
    public A2aAgentCalls(FieldCheck verifier, A2aAuditWriter auditWriter, MeterRegistry meters) {
        this.verifier = verifier;
        this.auditWriter = auditWriter;
        this.meters = meters;
    }

    /**
     * Checks the hop's field once, and stamps the verified caller on {@code request}.
     *
     * @return the refusal, or empty (no field, or a field that verified)
     */
    public Optional<A2aResponse> admit(A2aRequest request) {
        String header = request.getAgentCallHeader();
        if (header == null || request.getAgentCall() != null) {
            return Optional.empty();
        }
        String target = request.getResolvedAgent() != null ? request.getResolvedAgent().getAgentId()
                : request.getTargetAgentId();
        if (request.isCallerSignedIn() || request.getDelegatedToken() != null || request.getAuthSubject() != null) {
            return Optional.of(refuse(request, target, USER_TOKEN_PRESENT, null, null, null));
        }
        Verdict outcome;
        if (verifier == null) {
            outcome = Verdict.refused(NO_TRUST_ANCHOR);
        } else {
            try {
                outcome = verifier.verify(header, request.getWorkspaceId(), target);
            } catch (RuntimeException e) {
                log.warn("Agent-call field could not be checked: {}", e.toString());
                outcome = Verdict.refused(MALFORMED);
            }
            if (outcome == null) {
                outcome = Verdict.refused(MALFORMED);
            }
        }
        if (!outcome.verified()) {
            return Optional.of(refuse(request, target, outcome.reason(), outcome.runtimeId(),
                    outcome.agentId(), outcome.runId()));
        }
        A2aAgentCall call = outcome.call();
        String source = request.getSourceAgentId() != null ? request.getSourceAgentId() : request.getCallingAgent();
        if (source != null && !source.equals(call.agentId())) {
            return Optional.of(refuse(request, target, AGENT_MISMATCH, call.runtimeId(), call.agentId(),
                    call.runId()));
        }
        request.setAgentCall(call);
        request.setSourceAgentId(call.agentId());
        request.setAuthSubject(call.subject());
        request.setAuthIssuer(call.ownerIssuer());
        request.setAuthEmail(call.email());
        request.setAuthGroups(call.groups().isEmpty() ? null : call.groups());
        count("verified", "none");
        return Optional.empty();
    }

    /**
     * Whether the hop's verified field may rest on its {@code agent} value: the bundle maps that agent to the runtime
     * that signed the field. Asked only when the target's allowed users admit the hop by its {@code agents} list.
     */
    public boolean agentMapsToSigner(A2aRequest request) {
        A2aAgentCall call = request.getAgentCall();
        if (call == null || agentRuntimes == null) {
            return false;
        }
        try {
            return agentRuntimes.serves(call.workspaceId(), call.agentId(), call.runtimeId());
        } catch (RuntimeException e) {
            log.warn("Could not read which runtimes serve agent {}: {}", call.agentId(), e.toString());
            return false;
        }
    }

    /** The refusal of a hop whose allowed users rest on an agent the bundle does not map to the signing runtime. */
    public A2aResponse refuseUnmappedAgent(A2aRequest request, String target) {
        A2aAgentCall call = request.getAgentCall();
        return refuse(request, target, AGENT_MISMATCH, call.runtimeId(), call.agentId(), call.runId());
    }

    private A2aResponse refuse(A2aRequest request, String target, String reason, String runtimeId, String agentId,
                               String runId) {
        log.info("A2A agent-call field refused: reason={} target={} runtime={} workspace={} trace_id={}", reason, target,
                runtimeId, request.getWorkspaceId(), request.getTraceId());
        count("refused", reason);
        if (auditWriter != null) {
            try {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("plane", "a2a");
                p.put("target_agent_id", target);
                p.put("operation", request.getOperation());
                p.put("api_key_id", request.getApiKeyId());
                p.put("reason", reason);
                p.put("runtime_id", runtimeId);
                p.put("calling_agent", agentId);
                p.put("run_id", runId);
                p.put("policy_decision", "DENY");
                p.put("error_code", CODE);
                p.put("trace_id", request.getTraceId());
                p.values().removeIf(java.util.Objects::isNull);
                auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(), CODE, p));
            } catch (Exception e) {
                log.warn("Failed to write {}: {}", CODE, e.getMessage());
            }
        }
        return A2aErrors.error(403, CODE, "The agent-call field was refused: " + reason);
    }

    /** The metric counting each check the cluster's store of used fields did not answer. */
    public static final String REPLAY_FALLBACK_METRIC = "gateway_agent_call_replay_fallback_total";

    /**
     * What runs when the cluster's store of used fields does not answer and the gateway's own list decides
     * alone: counts {@value #REPLAY_FALLBACK_METRIC} and logs a warning.
     */
    public static Runnable replayFallback(MeterRegistry meters) {
        return () -> {
            log.warn("The cluster's store of used agent-call fields did not answer; this gateway's own list decided");
            if (meters != null) {
                meters.counter(REPLAY_FALLBACK_METRIC).increment();
            }
        };
    }

    private void count(String outcome, String reason) {
        if (meters != null) {
            meters.counter("gateway_agent_call_total", "outcome", outcome, "reason", reason).increment();
        }
    }
}

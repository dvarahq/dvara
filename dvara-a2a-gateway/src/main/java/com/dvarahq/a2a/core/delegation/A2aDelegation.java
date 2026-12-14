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
package com.dvarahq.a2a.core.delegation;

import com.dvarahq.a2a.core.A2aErrors;
import com.dvarahq.a2a.core.audit.A2aAuditEvents;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.id.Ids;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aDelegationChain;
import com.dvarahq.gateway.core.a2a.A2aDelegationCycleRule;
import com.dvarahq.gateway.core.a2a.A2aDelegationMode;
import com.dvarahq.gateway.core.a2a.A2aDelegationSettings;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.trace.RequestIds;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * The signed delegation chain on an A2A hop: read and verify the chain a hop arrives with, and forward the
 * chain with this hop appended. Shared by the {@code message:send} filters and the {@code message:stream} doorway,
 * so both behave the same.
 *
 * <ol>
 *   <li><b>Arrival</b> ({@link #admit}). A chain in {@code X-Dvara-Delegation}, or in the message metadata under
 *       {@code dvara.delegation}, must verify: its tag, its workspace (the caller's), its session (the hop's) and its
 *       expiry. Any failure refuses the hop with {@code 403 A2A_DELEGATION_CHAIN_INVALID}, and is audited: a chain
 *       that is present but bad fails closed. No chain makes the hop the root of a new chain.</li>
 *   <li><b>Forwarding</b> ({@link #forward}). The hop's {@code targetAgentId::skill} is appended (or starts the
 *       chain), the result is signed and set for the connector to send as {@code X-Dvara-Delegation}, and written
 *       into the forwarded message's {@code metadata["dvara.delegation"]} for SDKs that copy metadata but not
 *       headers.</li>
 * </ol>
 *
 * <p>With mode {@code off}, or no signing key, neither step runs, and a chain the caller put in the message metadata
 * is taken out rather than passed on: the gateway forwards only chains it minted for the hop.
 *
 * <p>Logs name the reason, the depth and the agents, never the token.
 */
public class A2aDelegation implements com.dvarahq.gateway.core.a2a.DelegationChainReader {

    private static final Logger log = LoggerFactory.getLogger(A2aDelegation.class);

    /** The header a chain travels in, both ways. */
    public static final String HEADER = com.dvarahq.gateway.core.a2a.DelegationChainReader.HEADER;
    /** The message-metadata key a chain also travels in. */
    public static final String METADATA_KEY = A2aDelegationChain.METADATA_KEY;

    public static final String CHAIN_INVALID = A2aAuditEvents.DELEGATION_CHAIN_INVALID;
    /** The target is already in the chain, by the workspace's rule. 409: a retry fails the same way. */
    public static final String CYCLE = A2aAuditEvents.DELEGATION_CYCLE;
    /** The hop would make the chain longer than the workspace's max-depth. */
    public static final String DEPTH_EXCEEDED = A2aAuditEvents.DELEGATION_DEPTH_EXCEEDED;
    /** An agent-bound key sent a hop with no chain, and the workspace requires one. */
    public static final String CHAIN_REQUIRED = A2aAuditEvents.DELEGATION_CHAIN_REQUIRED;
    /**
     * The API key's agent binding could not be read, and the workspace requires chains for agents: the gateway
     * cannot tell whether this key is an agent's, so it cannot apply that rule or the replay check. 503: it may pass
     * once the binding can be read again.
     */
    public static final String BINDING_UNAVAILABLE = A2aAuditEvents.DELEGATION_BINDING_UNAVAILABLE;
    /**
     * The workspace's delegation settings could not be read, and none were read before on this pod. 503: it may
     * pass once they can be read.
     */
    public static final String SETTINGS_UNAVAILABLE = A2aAuditEvents.DELEGATION_SETTINGS_UNAVAILABLE;

    /** The session has used its safety hop budget. 409: a retry fails the same way. */
    public static final String HOP_BUDGET_EXCEEDED = A2aAuditEvents.DELEGATION_HOP_BUDGET_EXCEEDED;
    /** The session hop count could not be read, under the hardened preset. 503: it may pass later. */
    public static final String HOP_BUDGET_UNAVAILABLE = A2aAuditEvents.DELEGATION_HOP_BUDGET_UNAVAILABLE;
    /**
     * The gateways' cluster is below {@code a2a.delegation.hop-budget-min-cluster-size}, under the hardened
     * preset. 503: it may pass once enough gateways are back.
     */
    public static final String HOP_BUDGET_BELOW_QUORUM = A2aAuditEvents.DELEGATION_HOP_BUDGET_BELOW_QUORUM;
    /**
     * A root key sent an onward hop (one that arrived with a chain), and the workspace keeps root keys to
     * starting chains (hardened preset, {@code root-keys-start-only}). 403: the key is the wrong one for this hop.
     */
    public static final String ROOT_KEY_ONWARD = A2aAuditEvents.DELEGATION_ROOT_KEY_ONWARD;
    /**
     * A root key started a new chain with no grant, and the workspace requires one (hardened preset,
     * {@code require-verified-for-roots}). 403: the hop needs a verified {@code DvaraDeleg} chain issued to the key's
     * agent, or a verified agent-call field.
     */
    public static final String ROOT_GRANT_REQUIRED = A2aAuditEvents.DELEGATION_ROOT_GRANT_REQUIRED;
    /** {@code root_grant} on a root key's admitted root hop: the grant was a verified {@code DvaraDeleg} chain. */
    public static final String ROOT_GRANT_DVARA_DELEG = "dvara_deleg";
    /** {@code root_grant} on a root key's admitted root hop: the grant was a verified agent-call field. */
    public static final String ROOT_GRANT_AGENT_CALL = "agent_call";
    /** The exact token minted for the hop was taken out of the peer's answer. */
    public static final String TOKEN_ECHO_REMOVED = A2aAuditEvents.DELEGATION_TOKEN_ECHO_REMOVED;

    private final A2aDelegationSigner signer;
    private final A2aDelegationProperties properties;
    private final A2aAuditWriter auditWriter;
    private final LongSupplier nowEpochSeconds;
    /** The agent an API key acts as; none bound until {@link #setCallerAgents} is called. */
    private A2aCallerAgents callerAgents = A2aCallerAgents.NONE;

    public A2aDelegation(A2aDelegationSigner signer, A2aDelegationProperties properties, A2aAuditWriter auditWriter) {
        this(signer, properties, auditWriter, () -> Instant.now().getEpochSecond());
    }

    A2aDelegation(A2aDelegationSigner signer, A2aDelegationProperties properties, A2aAuditWriter auditWriter,
                  LongSupplier nowEpochSeconds) {
        this.signer = signer;
        this.properties = properties;
        this.auditWriter = auditWriter;
        this.nowEpochSeconds = nowEpochSeconds;
    }

    /**
     * A workspace's own settings over the fleet defaults. Until one is set, every workspace uses the fleet
     * defaults.
     */
    private java.util.function.Function<String, A2aDelegationSettings> workspaceSettings;

    public void setWorkspaceSettings(java.util.function.Function<String, A2aDelegationSettings> workspaceSettings) {
        this.workspaceSettings = workspaceSettings;
    }

    /**
     * Each workspace's settings as last read successfully on this pod. A failed read uses them rather than the
     * fleet defaults, which may be weaker than the workspace's own. They are kept until the next successful read; the
     * settings come from the config bundle, so they are never staler than the bundle this pod runs on.
     */
    private final java.util.concurrent.ConcurrentHashMap<String, A2aDelegationSettings> lastKnown =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The workspace's settings: its own, else the fleet defaults. The mode is {@code off} with no signing key.
     *
     * <p>When the read fails, the settings last read for the workspace on this pod; the fleet defaults only
     * when there are none. A hop does not use this: {@link #admit} refuses one whose settings cannot be read and were
     * never read, and every later step uses the snapshot {@link #admit} took.
     */
    public A2aDelegationSettings settings(String workspaceId) {
        Optional<A2aDelegationSettings> read = read(workspaceId);
        return read.orElseGet(() -> keyless(properties.defaults()));
    }

    /**
     * The workspace's settings, or empty when they cannot be read and were never read on this pod. A workspace
     * that sets none of the keys reads successfully as the fleet defaults.
     */
    private Optional<A2aDelegationSettings> read(String workspaceId) {
        A2aDelegationSettings resolved = null;
        if (workspaceSettings != null && workspaceId != null) {
            try {
                resolved = workspaceSettings.apply(workspaceId);
            } catch (RuntimeException e) {
                A2aDelegationSettings known = lastKnown.get(workspaceId);
                log.warn("Could not read the A2A delegation settings of workspace {}; {}: {}", workspaceId,
                        known != null ? "using the settings last read on this pod" : "none were read before",
                        e.getMessage());
                return Optional.ofNullable(known).map(this::keyless);
            }
        }
        if (resolved == null) {
            resolved = properties.defaults();   // no override: the fleet defaults are the workspace's settings
        }
        if (workspaceId != null) {
            lastKnown.put(workspaceId, resolved);
        }
        return Optional.of(keyless(resolved));
    }

    /** {@code settings} as this pod can run them: with no signing key the mode is {@code off}. */
    private A2aDelegationSettings keyless(A2aDelegationSettings settings) {
        if (!signer.available() && settings.mode() != A2aDelegationMode.OFF) {
            return settings.withMode(A2aDelegationMode.OFF);
        }
        return settings;
    }

    /** The settings the hop was admitted under, or, for a hop {@link #admit} has not seen, a fresh read. */
    private A2aDelegationSettings settingsOf(A2aRequest request) {
        A2aDelegationSettings snapshot = request.getDelegationSettings();
        return snapshot != null ? snapshot : settings(request.getWorkspaceId());
    }

    /** Optional; without one nothing is counted, and the audit events still say everything. */
    private io.micrometer.core.instrument.MeterRegistry meterRegistry;

    public void setMeterRegistry(io.micrometer.core.instrument.MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /** A refusal code as a short reason: {@code A2A_DELEGATION_DEPTH_EXCEEDED} is {@code depth_exceeded}. */
    static String reasonLabel(String code) {
        return code.replace("A2A_DELEGATION_", "").toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * {@code dvara_a2a_delegation_refused_total{workspace, reason, mode}}: one per refusal, or per would-refuse in
     * observe mode. {@code reason} is the code without its {@code A2A_DELEGATION_} prefix, lower case. {@code mode} is
     * what happened, not the workspace's setting: {@code enforce} for a hop that was refused, {@code observe}
     * only for a would-refuse that let the hop through.
     */
    private void countRefusal(String workspaceId, String code, A2aDelegationMode mode) {
        if (meterRegistry == null) {
            return;
        }
        try {
            io.micrometer.core.instrument.Counter.builder("dvara_a2a_delegation_refused_total")
                    .description("A2A hops the delegation guard refused, or would refuse in observe mode")
                    .tag("workspace", workspaceId != null ? workspaceId : "unknown")
                    .tag("reason", reasonLabel(code))
                    .tag("mode", mode.value())
                    .register(meterRegistry)
                    .increment();
        } catch (RuntimeException e) {
            log.warn("Failed to count an A2A delegation refusal: {}", e.getClass().getSimpleName());
        }
    }

    /** {@code dvara_a2a_delegation_depth{workspace}}: the depth each checked hop would reach, 1 to 32. */
    private void recordDepth(String workspaceId, int depth) {
        if (meterRegistry == null) {
            return;
        }
        try {
            io.micrometer.core.instrument.DistributionSummary.builder("dvara_a2a_delegation_depth")
                    .description("Depth each A2A hop reaches in its delegation chain; pick max-depth from it")
                    .tag("workspace", workspaceId != null ? workspaceId : "unknown")
                    .serviceLevelObjectives(1, 2, 3, 4, 5, 6, 8, 10, 12, 16, 24, 32)
                    .register(meterRegistry)
                    .record(depth);
        } catch (RuntimeException e) {
            log.warn("Failed to record an A2A delegation depth: {}", e.getClass().getSimpleName());
        }
    }

    /** Where each session's hop count is kept; none until set, and then no budget is enforced. */
    private volatile com.dvarahq.gateway.core.session.SessionHopBudgetStore hopBudgets;
    private final java.util.concurrent.atomic.AtomicBoolean budgetUnavailableWarned =
            new java.util.concurrent.atomic.AtomicBoolean();

    public void setHopBudgetStore(com.dvarahq.gateway.core.session.SessionHopBudgetStore hopBudgets) {
        this.hopBudgets = hopBudgets;
    }

    /**
     * Takes one place in the session's safety hop budget ({@code a2a.delegation.max-hops-per-session}, or the
     * hardened preset's). Call once the hop has passed the guard and the loop check; give the place back with
     * {@link #releaseHop} if the hop then does not reach its peer.
     *
     * <p>Over budget, the hop is refused with {@code 409 A2A_DELEGATION_HOP_BUDGET_EXCEEDED} (in {@code observe} mode it
     * is recorded as a would-refuse and goes on). When the count cannot be read, the hardened preset refuses with
     * {@code 503 A2A_DELEGATION_HOP_BUDGET_UNAVAILABLE}; every other workspace lets the hop through uncounted, with a
     * WARN and {@code dvara_a2a_hop_budget_unavailable_total}. Billing is not touched: the monthly hop cap counts as
     * before. A hop with no session, a workspace with no budget, or mode {@code off} takes no place.
     *
     * @return the refusal, or empty when the hop may go on
     */
    public Optional<A2aResponse> reserveHop(A2aRequest request) {
        request.setHopBudgetKey(null);
        A2aDelegationSettings settings = settingsOf(request);
        int limit = settings.maxHopsPerSession();
        var store = hopBudgets;
        if (store == null || limit <= 0 || settings.mode() == A2aDelegationMode.OFF
                || request.getSessionId() == null || request.getSessionId().isBlank()) {
            return Optional.empty();
        }
        String key = "a2a-hops|" + com.dvarahq.gateway.core.session.SessionKey.of(request.getWorkspaceId(),
                request.getSessionId());
        com.dvarahq.gateway.core.session.SessionHopBudgetStore.Reservation reservation;
        try {
            reservation = store.reserve(key, limit);
        } catch (RuntimeException e) {
            reservation = com.dvarahq.gateway.core.session.SessionHopBudgetStore.Reservation.unavailable();
        }
        switch (reservation.outcome()) {
            case RESERVED -> {
                request.setHopBudgetKey(key);
                return Optional.empty();
            }
            case BELOW_QUORUM -> {
                // The cluster is smaller than the minimum size set for the count: this side of a split, or a
                // fleet that lost too many gateways. The count may be one side's only, so it is not used.
                countBudgetUnavailable(request.getWorkspaceId(), settings.hardened());
                if (settings.hardened() && settings.mode() == A2aDelegationMode.ENFORCE) {
                    log.warn("A2A hop refused ({}): this gateway's cluster is below the minimum size set for the "
                            + "session hop count, and workspace {} runs the hardened preset; trace_id={}",
                            HOP_BUDGET_BELOW_QUORUM, request.getWorkspaceId(), request.getTraceId());
                    emit(HOP_BUDGET_BELOW_QUORUM, request, budgetPayload(request, settings, -1, false));
                    countRefusal(request.getWorkspaceId(), HOP_BUDGET_BELOW_QUORUM, A2aDelegationMode.ENFORCE);
                    return Optional.of(A2aErrors.error(503, HOP_BUDGET_BELOW_QUORUM, "Session hop budget unavailable: "
                            + "too few gateways are in this gateway's cluster to count this session's hops for the "
                            + "whole fleet, and this workspace refuses a hop it cannot count. Try again."));
                }
                if (budgetUnavailableWarned.compareAndSet(false, true)) {
                    log.warn("The session hop count is below its minimum cluster size; the hop goes on uncounted "
                            + "(workspace={} trace_id={}). Counted on dvara_a2a_hop_budget_unavailable_total; not "
                            + "logged again.", request.getWorkspaceId(), request.getTraceId());
                }
                return Optional.empty();
            }
            case UNAVAILABLE -> {
                countBudgetUnavailable(request.getWorkspaceId(), settings.hardened());
                if (settings.hardened() && settings.mode() == A2aDelegationMode.ENFORCE) {
                    log.warn("A2A hop refused ({}): the session hop count of workspace {} could not be read, and "
                            + "its hardened preset refuses an uncounted hop; trace_id={}", HOP_BUDGET_UNAVAILABLE,
                            request.getWorkspaceId(), request.getTraceId());
                    emit(HOP_BUDGET_UNAVAILABLE, request, budgetPayload(request, settings, -1, false));
                    countRefusal(request.getWorkspaceId(), HOP_BUDGET_UNAVAILABLE, A2aDelegationMode.ENFORCE);
                    return Optional.of(A2aErrors.error(503, HOP_BUDGET_UNAVAILABLE, "Session hop budget unavailable: "
                            + "this session's hop count could not be read, and this workspace refuses a hop it "
                            + "cannot count. Try again."));
                }
                if (budgetUnavailableWarned.compareAndSet(false, true)) {
                    log.warn("The session hop count could not be read; the hop goes on uncounted (workspace={} "
                            + "trace_id={}). Counted on dvara_a2a_hop_budget_unavailable_total; not logged again.",
                            request.getWorkspaceId(), request.getTraceId());
                }
                return Optional.empty();
            }
            default -> {
                boolean observed = settings.mode() == A2aDelegationMode.OBSERVE;
                emit(HOP_BUDGET_EXCEEDED, request, budgetPayload(request, settings, reservation.count(), observed));
                countRefusal(request.getWorkspaceId(), HOP_BUDGET_EXCEEDED, settings.mode());
                if (observed) {
                    if (request.getDelegationWouldRefuse() == null) {
                        request.setDelegationWouldRefuse(reasonLabel(HOP_BUDGET_EXCEEDED));
                    }
                    log.info("A2A session hop budget would refuse (observe mode): session={} hops={} budget={}",
                            request.getSessionId(), reservation.count(), limit);
                    return Optional.empty();
                }
                log.warn("A2A hop refused ({}): session {} has forwarded {} hops, its budget; trace_id={}",
                        HOP_BUDGET_EXCEEDED, request.getSessionId(), reservation.count(), request.getTraceId());
                return Optional.of(A2aErrors.error(409, HOP_BUDGET_EXCEEDED, "Session hop budget used up: session "
                        + request.getSessionId() + " has forwarded " + reservation.count() + " hops, the most this "
                        + "workspace allows. Start a new session, or finish with what you have."));
            }
        }
    }

    /** Gives back the place {@link #reserveHop} took, for a hop that did not reach its peer. */
    public void releaseHop(A2aRequest request) {
        String key = request.getHopBudgetKey();
        var store = hopBudgets;
        if (key != null && store != null) {
            request.setHopBudgetKey(null);
            try {
                store.release(key);
            } catch (RuntimeException e) {
                log.debug("Could not give back a session hop place: {}", e.getClass().getSimpleName());
            }
        }
    }

    private static Map<String, Object> budgetPayload(A2aRequest request, A2aDelegationSettings settings, long hops,
                                                     boolean observed) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("observed", observed);
        payload.put("source_agent_id", request.getSourceAgentId());
        payload.put("target_agent_id", request.getTargetAgentId());
        payload.put("skill", request.getSkill());
        payload.put("hops", hops < 0 ? null : hops);
        payload.put("max_hops_per_session", settings.maxHopsPerSession());
        payload.put("preset", settings.preset().value());
        payload.put("session_id", request.getSessionId());
        payload.put("trace_id", request.getTraceId());
        return payload;
    }

    /** {@code dvara_a2a_hop_budget_unavailable_total{workspace, outcome}}: counts that could not be read. */
    private void countBudgetUnavailable(String workspaceId, boolean refused) {
        if (meterRegistry == null) {
            return;
        }
        try {
            io.micrometer.core.instrument.Counter.builder("dvara_a2a_hop_budget_unavailable_total")
                    .description("A2A hops whose session hop count could not be read")
                    .tag("workspace", workspaceId != null ? workspaceId : "unknown")
                    .tag("outcome", refused ? "refused" : "allowed")
                    .register(meterRegistry)
                    .increment();
        } catch (RuntimeException e) {
            log.warn("Failed to count an unreadable session hop count: {}", e.getClass().getSimpleName());
        }
    }

    /** Resolves the agent an API key is bound to. */
    public void setCallerAgents(A2aCallerAgents callerAgents) {
        this.callerAgents = callerAgents != null ? callerAgents : A2aCallerAgents.NONE;
    }

    /** The workspace's mode; {@code off} whatever the setting when there is no signing key. */
    public A2aDelegationMode mode(String workspaceId) {
        return settings(workspaceId).mode();
    }

    /**
     * A chain a runtime passes on to {@code /mcp} or {@code /v1}: the signature, the workspace, the expiry and,
     * when the calling agent is known, the agent the gateway handed it to. The session is not checked: the other
     * plane's session is the runtime's own, not the hop's. Ignored when the workspace's mode is off.
     */
    @Override
    public Read read(String token, String workspaceId, String agentId) {
        if (token == null || token.isBlank()) {
            return new Ignored();
        }
        Optional<A2aDelegationSettings> settings = read(workspaceId);
        if (settings.isEmpty()) {
            return new Invalid("settings_unavailable");
        }
        if (settings.get().mode() == A2aDelegationMode.OFF) {
            return new Ignored();
        }
        A2aDelegationSigner.Verification verification = signer.verify(token);
        if (!verification.ok()) {
            return new Invalid(verification.reason());
        }
        A2aDelegationChain chain = verification.chain();
        if (chain.entries().isEmpty()) {
            return new Invalid("malformed");
        }
        if (!Objects.equals(chain.workspace(), workspaceId)) {
            return new Invalid("workspace");
        }
        if (nowEpochSeconds.getAsLong() >= chain.expiresAt()) {
            return new Invalid("expired");
        }
        if (agentId != null && !agentId.isBlank() && !agentId.trim().equals(chain.lastAgent())) {
            return new Invalid("agent_binding");
        }
        return new Valid(chain);
    }

    /**
     * The delegation guard: refuses a hop whose target is already in its chain, or that would make the chain
     * longer than the workspace's {@code max-depth}, or that an agent-bound key sent with no chain when the workspace
     * requires one. Checked in that order, before the hop is appended, forwarded, counted or billed.
     *
     * <p>In {@code observe} mode the refusal that would happen is audited with {@code observed: true} and the hop goes
     * on. In {@code off} mode nothing is checked.
     *
     * @return the refusal, or empty when the hop may go on
     */
    public Optional<A2aResponse> guard(A2aRequest request) {
        A2aDelegationSettings settings = settingsOf(request);
        request.setDelegationWouldRefuse(null);
        if (settings.mode() == A2aDelegationMode.OFF) {
            return Optional.empty();
        }
        A2aDelegationChain inbound = request.getDelegation();
        // A root hop from an agent-bound key is checked, and forwarded, with that agent seeded first.
        java.util.List<A2aDelegationChain.Hop> entries = inbound != null ? inbound.entries()
                : request.getBoundAgentId() != null && !request.getBoundAgentId().isBlank()
                ? java.util.List.of(A2aDelegationChain.Hop.of(request.getBoundAgentId(), null)) : java.util.List.of();
        String target = request.getTargetAgentId();
        // Recorded on the hop row, allowed or refused, and measured so an admin can pick max-depth.
        request.setDelegationDepth(entries.size() + 1);
        recordDepth(request.getWorkspaceId(), entries.size() + 1);
        A2aDelegationChain.Hop next = A2aDelegationChain.Hop.of(target, request.getSkill());

        request.setRootGrant(null);
        String code = null;
        int status = 0;
        String message = null;
        boolean repeat = switch (settings.cycleRule()) {
            // Whole agent ids and whole skills: an id or a skill may contain "::".
            case AGENT -> entries.stream().anyMatch(e -> e.agent().equals(target));
            case AGENT_SKILL -> entries.contains(next);
        };
        if (repeat) {
            code = CYCLE;
            status = 409;
            message = settings.cycleRule() == A2aDelegationCycleRule.AGENT
                    ? "Delegation cycle: agent " + target + " is already in chain " + arrows(entries) + "."
                    : "Delegation cycle: " + next.label() + " is already in chain " + arrows(entries) + ".";
        } else if (entries.size() + 1 > settings.maxDepth()) {
            code = DEPTH_EXCEEDED;
            status = 409;
            message = "Delegation too deep: calling " + target + " after chain " + arrows(entries)
                    + " would make it " + (entries.size() + 1) + " long; this workspace allows "
                    + settings.maxDepth() + ".";
        } else if (inbound != null && request.isBoundKeyMayStartChains() && settings.rootKeysStartOnly()) {
            // An onward hop: it arrived with a chain, so it continues work another agent handed on. Under the
            // hardened preset with root-keys-start-only, a root key is kept to starting its agent's own work, so a
            // root key found on an onward path is refused here rather than left able to restart chains there.
            code = ROOT_KEY_ONWARD;
            status = 403;
            message = "Root key on an onward hop: this API key may start delegation chains, and this workspace "
                    + "keeps such keys to starting new work. To pass on work you were handed, use agent "
                    + request.getBoundAgentId() + "'s ordinary key (one not marked \"may start chains\").";
        } else if (rootKeyRootHop(request, inbound) && settings.requireVerifiedForRoots()
                && rootGrant(request) == null) {
            // A root key alone does not start a chain: the hop also carries a fresh grant, so a stolen or
            // misplaced root key cannot start chains on its own. The checks at 430 (the DvaraDeleg chain) and 435 (the
            // agent-call field) already ran; a grant either of them left on the hop was issued to the key's agent.
            code = ROOT_GRANT_REQUIRED;
            status = 403;
            message = "Grant required for a new chain: this API key may start delegation chains for agent "
                    + request.getBoundAgentId() + ", and this workspace requires each new chain to carry a grant. "
                    + "Send a DvaraDeleg chain in X-Dvara-Delegated-Authorization, issued to agent "
                    + request.getBoundAgentId() + " by a trusted issuer and granting this agent and skill, or a "
                    + "verified X-Dvara-Agent-Call field.";
        } else if (inbound == null && request.getBoundAgentId() != null && settings.requireChainForAgents()
                && !request.isBoundKeyMayStartChains()) {
            // A key marked "may start chains" starts its agent's own work: a new root, seeded with the agent.
            code = CHAIN_REQUIRED;
            status = 403;
            message = "Delegation chain required: this API key acts as agent " + request.getBoundAgentId()
                    + ", and this workspace requires agents to return X-Dvara-Delegation on their A2A calls. To start"
                    + " new work, use a key allowed to start chains.";
        }
        if (code == null) {
            if (rootKeyRootHop(request, inbound) && settings.requireVerifiedForRoots()) {
                request.setRootGrant(rootGrant(request));   // Recorded on the hop's events
            }
            return Optional.empty();
        }
        boolean observed = settings.mode() == A2aDelegationMode.OBSERVE;
        emit(code, request, guardPayload(request, entries, settings, observed));
        countRefusal(request.getWorkspaceId(), code, settings.mode());
        if (observed) {
            // Recorded on the hop row, so the hop view can mark what enforce would refuse.
            request.setDelegationWouldRefuse(reasonLabel(code));
            log.info("A2A delegation guard would refuse ({}; observe mode): target={} depth={} agents={}", code,
                    target, entries.size(), agentsOf(entries));
            return Optional.empty();
        }
        log.warn("A2A delegation guard refused ({}): target={} depth={} agents={} trace_id={}", code, target,
                entries.size(), agentsOf(entries), request.getTraceId());
        return Optional.of(A2aErrors.error(status, code, message));
    }

    /**
     * A root hop (no chain) from a root key: an API key bound to an agent and marked "may start chains". A
     * service token that names its calling agent, and a business-task hop, also start chains but are not root keys
     * (owner decision, 9 December 2026), so the grant rule leaves them alone.
     */
    static boolean rootKeyRootHop(A2aRequest request, A2aDelegationChain inbound) {
        return inbound == null && request.isBoundKeyMayStartChains() && request.getBoundAgentId() != null
                && !request.getBoundAgentId().isBlank()
                && (request.getCallingAgent() == null || request.getCallingAgent().isBlank());
    }

    /**
     * The grant a root key's root hop carries, or null: a {@code DvaraDeleg} chain the check at 430 verified
     * (its leaf names the key's agent and admits this target and skill), else an agent-call field the check at 435
     * verified (its agent is the key's agent and its target this hop's).
     */
    static String rootGrant(A2aRequest request) {
        if (request.getVerifiedDelegation() != null) {
            return ROOT_GRANT_DVARA_DELEG;
        }
        if (request.getAgentCall() != null) {
            return ROOT_GRANT_AGENT_CALL;
        }
        return null;
    }

    private static String arrows(java.util.List<A2aDelegationChain.Hop> entries) {
        return entries.isEmpty() ? "(none)" : String.join(" → ", entries.stream().map(A2aDelegationChain.Hop::agent).toList());
    }

    /**
     * The agents a hop row records as the chain the hop was checked against: the verified chain it arrived with, or,
     * for a root hop from an agent-bound key, that agent, or none.
     */
    public static java.util.List<String> recordedChain(A2aRequest request) {
        if (request.getDelegation() != null) {
            return request.getDelegation().agents();
        }
        String bound = request.getBoundAgentId();
        return bound != null && !bound.isBlank() ? java.util.List.of(bound) : java.util.List.of();
    }

    private static java.util.List<String> agentsOf(java.util.List<A2aDelegationChain.Hop> entries) {
        return entries.stream().map(A2aDelegationChain.Hop::agent).toList();
    }

    /** The guard's audit payload: agent ids only, never the token or a skill of an earlier hop. */
    private static Map<String, Object> guardPayload(A2aRequest request, java.util.List<A2aDelegationChain.Hop> entries,
                                                    A2aDelegationSettings settings, boolean observed) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("observed", observed);
        payload.put("source_agent_id", request.getSourceAgentId());
        payload.put("target_agent_id", request.getTargetAgentId());
        payload.put("skill", request.getSkill());
        payload.put("chain", agentsOf(entries));
        payload.put("depth", entries.size() + 1);
        payload.put("rule", settings.cycleRule().value());
        payload.put("preset", settings.preset().value());
        payload.put("max_depth", settings.maxDepth());
        payload.put("session_id", request.getSessionId());
        payload.put("trace_id", request.getTraceId());
        return payload;
    }

    /**
     * Verifies the chain the hop arrived with and sets it on the request. Runs after authentication, so the
     * request's workspace is the caller's.
     *
     * @return the refusal, or empty when the hop may go on
     */
    public Optional<A2aResponse> admit(A2aRequest request) {
        request.setDelegation(null);
        // The agent the key acts as is identity, not the guard: it names the caller in every mode.
        A2aCallerAgents.Lookup lookup = callerAgents.lookup(request.getWorkspaceId(), request.getApiKeyId());
        String bound = lookup.agent();
        boolean mayStart = bound != null && lookup.mayStartChains();
        // A service token names its calling agent per call: that agent is the caller, and, being a
        // runtime's own run, may start a chain.
        if (request.getCallingAgent() != null && !request.getCallingAgent().isBlank()) {
            bound = request.getCallingAgent().trim();
            mayStart = true;
        }
        request.setBoundAgentId(bound);
        request.setBoundKeyMayStartChains(mayStart);
        request.setSourceAgentId(bound);
        // Read once for the whole hop: the guard and the forward use this snapshot.
        Optional<A2aDelegationSettings> read = read(request.getWorkspaceId());
        if (read.isEmpty()) {
            return Optional.of(settingsUnavailable(request));
        }
        A2aDelegationSettings settings = read.get();
        request.setDelegationSettings(settings);
        if (lookup.failed()) {
            // An unreadable binding used to read as "not bound", which silently skipped the
            // require-chain-for-agents rule and the agent_binding replay check.
            countBindingLookupFailure(request.getWorkspaceId());
            if (settings.mode() != A2aDelegationMode.OFF && settings.requireChainForAgents()) {
                return Optional.of(bindingUnavailable(request));
            }
            log.warn("A2A delegation: the agent binding of API key {} could not be read; the hop goes on as an unbound"
                    + " key's (workspace={} trace_id={})", request.getApiKeyId(), request.getWorkspaceId(),
                    request.getTraceId());
        }
        if (settings.mode() == A2aDelegationMode.OFF) {
            return Optional.empty();
        }
        String token = request.getDelegationToken();
        if (token == null || token.isBlank()) {
            return Optional.empty();   // a new root
        }
        A2aDelegationSigner.Verification verification = signer.verify(token);
        if (!verification.ok()) {
            return Optional.of(refuse(request, verification.reason(), null));
        }
        A2aDelegationChain chain = verification.chain();
        String reason = null;
        if (chain.entries().isEmpty()) {
            reason = "malformed";
        } else if (!Objects.equals(chain.workspace(), request.getWorkspaceId())) {
            reason = "workspace";
        } else if (nowEpochSeconds.getAsLong() >= chain.expiresAt()) {
            reason = "expired";
        } else if (!Objects.equals(chain.sessionId(), request.getSessionId())) {
            reason = "session";
        }
        // The gateway handed this chain to its last agent only. A key bound to another agent carrying it is a
        // replay: the chain was passed on.
        if (reason == null && bound != null && !bound.equals(chain.lastAgent())) {
            reason = "agent_binding";
        }
        if (reason != null) {
            return Optional.of(refuse(request, reason, chain));
        }
        // The chain names the caller only through the key's binding, set above. A chain can leak: a peer can
        // echo it back to whoever called it. So an unbound key that brings one keeps it for the cycle and depth rules,
        // but is not taken for the chain's last agent: its source stays null, and policy matches the key's name.
        request.setDelegation(chain);
        return Optional.empty();
    }

    /**
     * Appends this hop to the chain it arrived with (or starts one), signs it, and sets it for the connector and in
     * the forwarded message's metadata. Call once the hop is admitted by every check that can refuse it here.
     */
    public void forward(A2aRequest request) {
        if (settingsOf(request).mode() == A2aDelegationMode.OFF) {
            request.setOutboundDelegation(null);
            writeMetadata(request, null);
            return;
        }
        A2aDelegationChain next = next(request);
        String token = signer.sign(next);
        request.setOutboundDelegation(token);
        writeMetadata(request, token);
        log.debug("A2A delegation chain forwarded: depth={} agents={}", next.depth(), next.agents());
    }

    /**
     * The chain the hop would forward: the one it arrived with plus this hop, or a new root.
     *
     * <p>A root hop from an agent-bound key starts the chain with that agent ({@code planner} with no skill),
     * then this hop. Planner calling Budget used to start {@code [budget/price]}, so Budget calling Planner back was
     * allowed and the loop refused one hop later; now it is {@code [planner/, budget/price]}, and under the
     * {@code agent} rule the first bounce is refused. The seed counts toward {@code max-depth}.
     */
    public A2aDelegationChain next(A2aRequest request) {
        A2aDelegationChain.Hop entry = A2aDelegationChain.Hop.of(request.getTargetAgentId(), request.getSkill());
        A2aDelegationChain inbound = request.getDelegation();
        if (inbound != null) {
            return inbound.append(entry);
        }
        long ttl = properties.getChainTtl() != null ? properties.getChainTtl().toSeconds() : 900L;
        A2aDelegationChain.Caller caller = caller(request);
        if (caller != null && properties.getCallerChainTtl() != null) {
            // BR-002 — a chain that narrows a run to its caller must last as long as the run may.
            ttl = Math.max(ttl, properties.getCallerChainTtl().toSeconds());
        }
        String bound = request.getBoundAgentId();
        if (bound != null && !bound.isBlank()) {
            return A2aDelegationChain.root(request.getWorkspaceId(), request.getSessionId(),
                    A2aDelegationChain.Hop.of(bound, null), nowEpochSeconds.getAsLong(), ttl, caller).append(entry);
        }
        return A2aDelegationChain.root(request.getWorkspaceId(), request.getSessionId(), entry,
                nowEpochSeconds.getAsLong(), ttl, caller);
    }

    /**
     * The person a root hop is made for, as the gateway verified them: the subject, issuer and groups the
     * caller access check read from their identity-provider token. Only a token with an issuer counts, so an agent or
     * a service acting as itself is never recorded as the caller. Null when there is none.
     */
    static A2aDelegationChain.Caller caller(A2aRequest request) {
        if (request.getAuthIssuer() == null || request.getAuthIssuer().isBlank()) {
            return null;
        }
        return A2aDelegationChain.Caller.of(request.getAuthSubject(), request.getAuthIssuer(),
                request.getAuthGroups());
    }

    private A2aResponse refuse(A2aRequest request, String reason, A2aDelegationChain chain) {
        log.warn("A2A delegation chain refused: reason={} depth={} agents={} target={} trace_id={}", reason,
                chain != null ? chain.depth() : null, chain != null ? chain.agents() : null,
                request.getTargetAgentId(), request.getTraceId());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("reason", reason);
        payload.put("observed", false);
        payload.put("source_agent_id", request.getSourceAgentId());
        payload.put("target_agent_id", request.getTargetAgentId());
        payload.put("skill", request.getSkill());
        payload.put("chain", chain != null ? chain.agents() : null);
        payload.put("depth", chain != null ? chain.depth() : null);
        payload.put("session_id", request.getSessionId());
        payload.put("trace_id", request.getTraceId());
        emit(CHAIN_INVALID, request, payload);
        // Labelled by what happened: a bad chain is refused in observe mode too, so it is an enforce refusal.
        // Labelling it with the workspace's mode made a real 403 read as "would refuse", against the audit event.
        countRefusal(request.getWorkspaceId(), CHAIN_INVALID, A2aDelegationMode.ENFORCE);
        return A2aErrors.error(403, CHAIN_INVALID, "Delegation chain refused: " + describe(reason));
    }

    /** The refusal of a hop whose key cannot be placed, in a workspace that requires chains for agents. */
    private A2aResponse bindingUnavailable(A2aRequest request) {
        log.warn("A2A delegation refused ({}): the agent binding of API key {} could not be read, and workspace {} "
                + "requires chains for agents; trace_id={}", BINDING_UNAVAILABLE, request.getApiKeyId(),
                request.getWorkspaceId(), request.getTraceId());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("observed", false);
        payload.put("api_key_id", request.getApiKeyId());
        payload.put("target_agent_id", request.getTargetAgentId());
        payload.put("session_id", request.getSessionId());
        payload.put("trace_id", request.getTraceId());
        emit(BINDING_UNAVAILABLE, request, payload);
        countRefusal(request.getWorkspaceId(), BINDING_UNAVAILABLE, A2aDelegationMode.ENFORCE);
        return A2aErrors.error(503, BINDING_UNAVAILABLE, "Delegation check unavailable: this API key's agent binding "
                + "could not be read, and this workspace requires agents to send their delegation chain. Try again.");
    }

    /**
     * The refusal of a hop whose workspace settings cannot be read and were never read on this pod. The fleet
     * defaults are not used instead: they may be weaker than the workspace's own. 503: it may pass once they can be
     * read.
     */
    private A2aResponse settingsUnavailable(A2aRequest request) {
        log.warn("A2A delegation refused ({}): the delegation settings of workspace {} could not be read, and none "
                + "were read before on this pod; trace_id={}", SETTINGS_UNAVAILABLE, request.getWorkspaceId(),
                request.getTraceId());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("observed", false);
        payload.put("target_agent_id", request.getTargetAgentId());
        payload.put("session_id", request.getSessionId());
        payload.put("trace_id", request.getTraceId());
        emit(SETTINGS_UNAVAILABLE, request, payload);
        countRefusal(request.getWorkspaceId(), SETTINGS_UNAVAILABLE, A2aDelegationMode.ENFORCE);
        return A2aErrors.error(503, SETTINGS_UNAVAILABLE, "Delegation check unavailable: this workspace's delegation "
                + "settings could not be read. Try again.");
    }

    /** {@code dvara_a2a_delegation_binding_lookup_failed_total{workspace}}: bindings that could not be read. */
    private void countBindingLookupFailure(String workspaceId) {
        if (meterRegistry == null) {
            return;
        }
        try {
            io.micrometer.core.instrument.Counter.builder("dvara_a2a_delegation_binding_lookup_failed_total")
                    .description("A2A hops whose API key agent binding could not be read")
                    .tag("workspace", workspaceId != null ? workspaceId : "unknown")
                    .register(meterRegistry)
                    .increment();
        } catch (RuntimeException e) {
            log.warn("Failed to count an A2A binding lookup failure: {}", e.getClass().getSimpleName());
        }
    }

    private static String describe(String reason) {
        return switch (reason) {
            case "signature" -> "its signature does not verify; it was changed, or signed with another key";
            case "workspace" -> "it belongs to another workspace";
            case "expired" -> "it has expired; start a new chain from a root hop";
            case "session" -> "it belongs to another session than this hop's X-Session-Id";
            case "version" -> "its format is not supported";
            case "agent_binding" -> "it was issued to another agent than the one this API key acts as";
            default -> "it could not be read";
        };
    }

    private void emit(String type, A2aRequest request, Map<String, Object> payload) {
        try {
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(), type, payload));
        } catch (Exception e) {
            log.warn("Failed to write A2A audit event {}: {}", type, e.getMessage());
        }
    }

    /** Puts the token in the forwarded message's metadata, or takes any there out when {@code token} is null. */
    @SuppressWarnings("unchecked")
    static void writeMetadata(A2aRequest request, String token) {
        Map<String, Object> params = request.getParams();
        if (params == null || !(params.get("message") instanceof Map<?, ?> original)) {
            return;
        }
        Object existing = original.get("metadata");
        if (token == null && !(existing instanceof Map<?, ?> m && m.containsKey(METADATA_KEY))) {
            return;
        }
        // Copies, not in-place writes: the parsed maps can be shared or read-only.
        Map<String, Object> message = new LinkedHashMap<>((Map<String, Object>) original);
        Map<String, Object> metadata = existing instanceof Map<?, ?> m
                ? new LinkedHashMap<>((Map<String, Object>) m) : new LinkedHashMap<>();
        if (token == null) {
            metadata.remove(METADATA_KEY);
        } else {
            metadata.put(METADATA_KEY, token);
        }
        message.put("metadata", metadata);
        Map<String, Object> copy = new LinkedHashMap<>(params);
        copy.put("message", message);
        request.setParams(copy);
    }

    /**
     * A reply with every {@code dvara.delegation} entry taken out, at any depth: the peer's result, a task's
     * history, a stream event. The gateway put the token in the forwarded message's metadata, and a peer that echoes the
     * message (a task's {@code history} usually does) would hand it back to the caller. The input is not changed.
     *
     * @return {@code body} itself when it holds no token, else a copy without one
     */
    @SuppressWarnings("unchecked")
    public static <T> T withoutToken(T body) {
        return containsToken(body) ? (T) strip(body) : body;
    }

    private static boolean containsToken(Object node) {
        if (node instanceof Map<?, ?> map) {
            if (map.containsKey(METADATA_KEY)) {
                return true;
            }
            for (Object value : map.values()) {
                if (containsToken(value)) {
                    return true;
                }
            }
        } else if (node instanceof java.util.Collection<?> list) {
            for (Object value : list) {
                if (containsToken(value)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Object strip(Object node) {
        if (node instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            map.forEach((key, value) -> {
                if (!METADATA_KEY.equals(key)) {
                    copy.put(key, strip(value));
                }
            });
            return copy;
        }
        if (node instanceof java.util.Collection<?> list) {
            java.util.List<Object> copy = new java.util.ArrayList<>(list.size());
            list.forEach(value -> copy.add(strip(value)));
            return copy;
        }
        return node;
    }

    /**
     * {@link #withoutToken} for one SSE event's JSON data. Data that cannot name the key is returned as it came,
     * so an ordinary event is never re-serialised.
     *
     * <p>The key is matched as a JSON reader decodes it, not as it is spelt. A peer can write the key's dot as
     * a backslash-u escape ({@code u002e}), and every client still reads {@code dvara.delegation}. Only a backslash-u
     * escape can spell one of the key's characters, so data holding neither the literal key nor such an escape
     * cannot name it and is passed on unread. Data that is read and holds no key is also returned as it came.
     *
     * <p>Data that names the key but is not valid JSON has the key's string value blanked. If the key is still there
     * after that (its value is not a plain string, or the text is cut off), the data is replaced by {@code {}}: the
     * event is lost rather than the token passed on.
     */
    public static String eventWithoutToken(String eventData) {
        if (eventData == null || (!eventData.contains(METADATA_KEY) && !eventData.contains("\\u"))) {
            return eventData;
        }
        Object tree;
        try {
            tree = JsonMapper.instance().readValue(eventData, Object.class);
        } catch (Exception e) {
            return unreadableWithoutToken(eventData);
        }
        if (!containsToken(tree)) {
            return eventData;
        }
        try {
            return JsonMapper.instance().writeValueAsString(strip(tree));
        } catch (Exception e) {
            return EMPTY_EVENT;
        }
    }

    /** What a stream event that cannot be cleaned safely is replaced by. */
    static final String EMPTY_EVENT = "{}";

    /** One JSON string key and its string value, each with its escapes as written. */
    private static final java.util.regex.Pattern STRING_PAIR = java.util.regex.Pattern.compile(
            "\"((?:[^\"\\\\]|\\\\.)*)\"(\\s*:\\s*)\"(?:[^\"\\\\]|\\\\.)*\"");

    /** The fail-closed path for data that names the key and is not valid JSON. */
    private static String unreadableWithoutToken(String eventData) {
        if (!decodeUnicodeEscapes(eventData).contains(METADATA_KEY)) {
            return eventData;   // the escape was somewhere else: nothing reserved to take out
        }
        java.util.regex.Matcher m = STRING_PAIR.matcher(eventData);
        StringBuilder out = new StringBuilder(eventData.length());
        while (m.find()) {
            String replacement = METADATA_KEY.equals(decodeUnicodeEscapes(m.group(1)))
                    ? "\"" + m.group(1) + "\"" + m.group(2) + "\"\"" : m.group();
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        m.appendTail(out);
        String blanked = out.toString();
        String rest = BLANKED_KEY.matcher(decodeUnicodeEscapes(blanked)).replaceAll("");
        return rest.contains(METADATA_KEY) ? EMPTY_EVENT : blanked;
    }

    private static final java.util.regex.Pattern BLANKED_KEY = java.util.regex.Pattern.compile(
            "\"" + java.util.regex.Pattern.quote(METADATA_KEY) + "\"\\s*:\\s*\"\"");

    /**
     * {@code text} with each backslash-u escape (four hex digits) replaced by its character; nothing else changes. Used only to ask
     * whether text names the key, so an escaped backslash read as the start of an escape errs towards finding it.
     */
    static String decodeUnicodeEscapes(String text) {
        if (!text.contains("\\u")) {
            return text;
        }
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' && i + 5 < text.length() && text.charAt(i + 1) == 'u' && isHex4(text, i + 2)) {
                out.append((char) Integer.parseInt(text.substring(i + 2, i + 6), 16));
                i += 5;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static boolean isHex4(String text, int from) {
        if (from + 4 > text.length()) {
            return false;
        }
        for (int i = from; i < from + 4; i++) {
            if (Character.digit(text.charAt(i), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Takes the exact token the gateway minted for this hop ({@link A2aRequest#getOutboundDelegation()}) out of
     * the peer's answer, wherever it was copied: a text part, an artifact, any field. {@link #withoutToken} removes the
     * reserved {@code dvara.delegation} entries; this removes the token's text from every other string. A plain string
     * search for the one token, with no patterns, so ordinary content is never touched and the cost is bounded by the
     * answer's size.
     *
     * <p>What it does not cover, by design: a token from another hop (a later {@code tasks/get} or resubscribe mints
     * none, so it has none to look for), a file's {@code bytes}, a token split across two stream events, and a token
     * re-encoded (base64, URL-encoded, or JSON backslash-u escapes). The token holds only base64url characters and
     * dots, so removing it from JSON text never breaks the JSON.
     *
     * <p>Not thread-safe: one per hop, used by the thread that writes the answer.
     */
    public static final class EchoRemover {

        /** A token shorter than this is never searched for: a signed token is far longer. */
        static final int MIN_TOKEN_LENGTH = 32;

        private final String token;
        private int removed;

        EchoRemover(String token) {
            this.token = token != null && token.length() >= MIN_TOKEN_LENGTH ? token : null;
        }

        /** True when there is a token to look for. */
        public boolean active() {
            return token != null;
        }

        /** How many copies were taken out so far. */
        public int removed() {
            return removed;
        }

        /** {@code text} without the token. */
        public String text(String text) {
            if (token == null || text == null) {
                return text;
            }
            int n = occurrences(text);
            if (n == 0) {
                return text;
            }
            removed += n;
            return text.replace(token, "");
        }

        /** One SSE event's data, as raw text: the token cannot be spelt with a character JSON escapes. */
        public String event(String data) {
            return text(data);
        }

        /**
         * {@code body} without the token in any string value or key, at any depth; the input is not changed. A file
         * part's {@code bytes} is left as it is.
         *
         * @return {@code body} itself when it holds no copy, else a copy without them
         */
        @SuppressWarnings("unchecked")
        public <T> T body(T body) {
            return token == null ? body : (T) clean(body, null);
        }

        private Object clean(Object node, Object key) {
            if (node instanceof String text) {
                return "bytes".equals(key) ? text : text(text);
            }
            if (node instanceof Map<?, ?> map) {
                Map<Object, Object> copy = new LinkedHashMap<>();
                boolean changed = false;
                for (Map.Entry<?, ?> e : map.entrySet()) {
                    Object k = e.getKey() instanceof String ks ? text(ks) : e.getKey();
                    Object v = clean(e.getValue(), e.getKey());
                    changed |= k != e.getKey() || v != e.getValue();
                    copy.put(k, v);
                }
                return changed ? copy : map;
            }
            if (node instanceof java.util.List<?> list) {
                java.util.List<Object> copy = new java.util.ArrayList<>(list.size());
                boolean changed = false;
                for (Object value : list) {
                    Object v = clean(value, key);
                    changed |= v != value;
                    copy.add(v);
                }
                return changed ? copy : list;
            }
            return node;
        }

        private int occurrences(String text) {
            int n = 0;
            for (int at = text.indexOf(token); at >= 0; at = text.indexOf(token, at + token.length())) {
                n++;
            }
            return n;
        }
    }

    /** A remover for the token minted for {@code request}; one that does nothing when none was minted. */
    public static EchoRemover echoRemover(A2aRequest request) {
        return new EchoRemover(request != null ? request.getOutboundDelegation() : null);
    }

    /**
     * Records that {@code removed} copies of the hop's token were taken out of the peer's answer: one audit
     * event, {@code A2A_DELEGATION_TOKEN_ECHO_REMOVED}, with the count only, and
     * {@code dvara_a2a_delegation_token_echo_removed_total{workspace}}. Nothing when none were.
     */
    public void recordEchoRemoved(A2aRequest request, int removed) {
        if (removed <= 0) {
            return;
        }
        log.warn("A2A peer answer held this hop's delegation token outside reserved metadata; {} copies removed "
                + "(target={} trace_id={})", removed, request.getTargetAgentId(), request.getTraceId());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("removed", removed);
        payload.put("operation", request.getOperation());
        payload.put("source_agent_id", request.getSourceAgentId());
        payload.put("target_agent_id", request.getTargetAgentId());
        payload.put("skill", request.getSkill());
        payload.put("session_id", request.getSessionId());
        payload.put("trace_id", request.getTraceId());
        emit(TOKEN_ECHO_REMOVED, request, payload);
        if (meterRegistry != null) {
            try {
                io.micrometer.core.instrument.Counter.builder("dvara_a2a_delegation_token_echo_removed_total")
                        .description("Copies of a hop's delegation token taken out of the peer's answer")
                        .tag("workspace", request.getWorkspaceId() != null ? request.getWorkspaceId() : "unknown")
                        .register(meterRegistry)
                        .increment(removed);
            } catch (RuntimeException e) {
                log.warn("Failed to count a removed delegation token: {}", e.getClass().getSimpleName());
            }
        }
    }

    /**
     * The chain a caller sent: {@code X-Dvara-Delegation}, else {@code params.message.metadata["dvara.delegation"]}.
     * Unverified.
     */
    public static String inboundToken(String header, Map<String, Object> params) {
        if (header != null && !header.isBlank()) {
            return header.trim();
        }
        if (params != null && params.get("message") instanceof Map<?, ?> message
                && message.get("metadata") instanceof Map<?, ?> metadata
                && metadata.get(METADATA_KEY) instanceof String token && !token.isBlank()) {
            return token.trim();
        }
        return null;
    }

    /**
     * The session a chain names, read without verifying it, as a hint for a hop that sent no {@code X-Session-Id}
     * (see {@code A2aSessionIds}). {@link #admit} then refuses the hop unless the chain verifies for that session, so
     * a forged chain gains nothing. Null when it cannot be read or fails the id check.
     */
    public static String unverifiedSessionId(String token) {
        if (token == null || token.length() > A2aDelegationSigner.MAX_TOKEN_LENGTH) {
            return null;
        }
        int dot = token.indexOf('.');
        if (dot <= 0) {
            return null;
        }
        try {
            Map<?, ?> body = JsonMapper.instance().readValue(
                    new String(Base64.getUrlDecoder().decode(token.substring(0, dot)), StandardCharsets.UTF_8),
                    Map.class);
            return body.get("sid") instanceof String sid ? RequestIds.checked(sid) : null;
        } catch (Exception e) {
            return null;
        }
    }
}

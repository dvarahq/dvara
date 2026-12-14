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
import com.dvarahq.a2a.core.delegation.block.DelegationCodec;
import com.dvarahq.a2a.core.delegation.block.DelegationFormatException;
import com.dvarahq.a2a.core.delegation.block.DelegationGrant;
import com.dvarahq.a2a.core.delegation.verify.ChainVerifier;
import com.dvarahq.a2a.core.delegation.verify.DelegationKeyResolver;
import com.dvarahq.a2a.core.delegation.verify.DelegationRefusedException;
import com.dvarahq.a2a.core.delegation.verify.VerifiedDelegation;
import com.dvarahq.a2a.core.delegation.verify.VerifyPolicy;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.a2a.A2aSkillResolution;
import com.dvarahq.gateway.core.a2a.A2aVerifiedDelegation;
import com.dvarahq.gateway.core.a2a.A2aVerifiedDelegationSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Checks the verifiable delegation chain a hop arrived with, and stamps the authority it gives
 * (design {@code docs/18_a2a_delegation_crypto_design.md} § 4, § 6, § 8). The filter at 430 runs it for
 * {@code message:send}; the streaming and task services run it at the same point of their own sequences.
 *
 * <p>The chain comes in {@code X-Dvara-Delegated-Authorization: DvaraDeleg <base64url(JSON array of blocks)>}. Any
 * other value of that header is today's on-behalf-of bearer token: it is forwarded unverified, unless the workspace
 * sets {@code a2a.delegation.require-verified}, which refuses it ({@code unverified}). A
 * hop with no header goes on unchanged. A hop with a chain is admitted only when, in this order:
 * <ol>
 *   <li>the header decodes within the bounds ({@code a2a.delegation.max-chain-depth}, {@code max-header-bytes});</li>
 *   <li>{@link ChainVerifier} verifies every block (signature, link, window, narrowing, trusted key, and the lifetime
 *       ceiling: the fleet's {@code a2a.delegation.max-token-lifetime-seconds}, or the workspace's when lower);</li>
 *   <li>the hop's target agent is in the leaf's {@code aud} (design § 6 step 7);</li>
 *   <li>when the workspace sets {@code a2a.delegation.require-workspace-bound}, the chain is {@code ver: 2},
 *       so every block names the hop's workspace (checked by the verifier);</li>
 *   <li>no block's {@code jti}, and no block's issuer, is revoked in the hop's workspace on the revocation deny-list;
 * </li>
 *   <li>when the API key is bound to an agent, the leaf's {@code sub} names that agent, by its registry id or its
 *       {@code workload_identity}. A chain names its holder only through the key's binding, as for the gateway's own
 *       chain ({@code docs/adr/A2A-CALLER-IDENTITY-FROM-A-CHAIN.md}); an unbound key's chain still narrows the hop,
 *       and names nobody;</li>
 *   <li>a leaf grant admits the hop's target and skill (design § 4, the skill table; a task operation by target
 *       only).</li>
 * </ol>
 * Then the grants are stamped on the request ({@link A2aRequest#getVerifiedDelegation()}) and the header is forwarded
 * to the peer unchanged: the gateway mints nothing and appends no block (design § 1). Policy, the skill rules and
 * approvals run later and can only refuse a hop the grants admitted, never admit one they did not.
 *
 * <p><b>The one refusal point.</b> Every refusal goes through {@link #refuse}: it picks the error code by reason
 * ({@link #codeFor}: the codes, the reason in the error's {@code data}) and tells the {@link Listener}
 * (which writes the audit event). Nothing partial is stamped on a refused hop.
 */
public class A2aVerifiedDelegationCheck {

    private static final Logger log = LoggerFactory.getLogger(A2aVerifiedDelegationCheck.class);

    /** The header the chain comes in, and is forwarded to the peer in. */
    public static final String HEADER = "X-Dvara-Delegated-Authorization";

    /** The header scheme of a verifiable chain, with its space. */
    public static final String SCHEME_PREFIX = DelegationCodec.SCHEME + " ";

    /**
     * A chain that is not valid or does not admit the hop: every reason but the two below and
     * {@link #REASON_BINDING_UNAVAILABLE}. 403. The reason is in the error's {@code data} ({@link #DETAIL_REASON}).
     */
    public static final String INVALID = "A2A_DELEGATION_INVALID";
    /** A block grants more than its parent (design § 6 step 4). 403. */
    public static final String SCOPE_WIDENED = "A2A_DELEGATION_SCOPE_WIDENED";
    /** A block is outside its validity window, or lives longer than the ceiling (design § 6 step 2). 403. */
    public static final String EXPIRED = "A2A_DELEGATION_EXPIRED";

    /**
     * The key of the refusal reason in the error the caller reads: {@code data.reason} at 0.3, the
     * {@code ErrorInfo}'s {@code metadata.reason} at 1.0. The code names three groups; the reason names the one check.
     */
    public static final String DETAIL_REASON = "reason";

    /** A hop-level reason: the leaf's {@code sub} is not the agent the API key acts as. */
    public static final String REASON_AGENT_BINDING = "agent-binding";
    /** A hop-level reason: no leaf grant admits the hop's target and skill. */
    public static final String REASON_NOT_GRANTED = "not-granted";
    /** A hop-level reason: the API key's agent binding could not be read, so the leaf's {@code sub} cannot be checked. */
    public static final String REASON_BINDING_UNAVAILABLE = "binding-unavailable";
    /**
     * A hop-level reason: the workspace requires a verified chain ({@code a2a.delegation.require-verified})
     * and the header carried a bearer token, which nothing can verify. 403 {@link #INVALID}.
     */
    public static final String REASON_UNVERIFIED = "unverified";
    /**
     * A hop-level reason: a block of the chain, or a block's issuer, is revoked on the revocation deny-list.
     * Checked after the chain verified, so only an authentic block's {@code jti} and {@code iss} are read. 403
     * {@link #INVALID}.
     */
    public static final String REASON_REVOKED = "revoked";
    /**
     * A hop-level reason: the workspace accepts only chains bound to it
     * ({@code a2a.delegation.require-workspace-bound}), and the chain is {@code ver: 1}, which names no workspace.
     * Checked after the chain verified, so the version read is the one its issuers signed. 403 {@link #INVALID}.
     */
    public static final String REASON_VERSION_NOT_ALLOWED = "version-not-allowed";

    /** One refused hop: the reason, a sentence for logs, and the verified chain when the refusal came after it. */
    public record Refusal(String reason, String detail, VerifiedDelegation verified) {
    }

    /** The seam the audit goes through: told once per hop that brought a chain. */
    public interface Listener {
        void verified(A2aRequest request, VerifiedDelegation verified);

        void refused(A2aRequest request, Refusal refusal);

        Listener NONE = new Listener() {
            @Override
            public void verified(A2aRequest request, VerifiedDelegation verified) {
            }

            @Override
            public void refused(A2aRequest request, Refusal refusal) {
            }
        };
    }

    private final DelegationKeyResolver resolver;
    private final A2aAgentRepository agents;
    private final A2aDelegationProperties properties;
    private A2aCallerAgents callerAgents = A2aCallerAgents.NONE;
    private Listener listener = Listener.NONE;
    private A2aDelegationRevocations revocations = A2aDelegationRevocations.NONE;
    private Clock clock = Clock.systemUTC();
    private Function<String, A2aVerifiedDelegationSettings> workspaceSettings;
    /** Each workspace's settings as last read on this pod, for a read that fails (as the guard's). */
    private final ConcurrentHashMap<String, A2aVerifiedDelegationSettings> lastKnown = new ConcurrentHashMap<>();

    public A2aVerifiedDelegationCheck(DelegationKeyResolver resolver, A2aAgentRepository agents,
                                      A2aDelegationProperties properties) {
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        this.agents = Objects.requireNonNull(agents, "agents");
        this.properties = properties != null ? properties : new A2aDelegationProperties();
    }

    public void setCallerAgents(A2aCallerAgents callerAgents) {
        this.callerAgents = callerAgents != null ? callerAgents : A2aCallerAgents.NONE;
    }

    /** The blocks and issuers withdrawn on the revocation deny-list. Until set, nothing is revoked. */
    public void setRevocations(A2aDelegationRevocations revocations) {
        this.revocations = revocations != null ? revocations : A2aDelegationRevocations.NONE;
    }

    public void setListener(Listener listener) {
        this.listener = listener != null ? listener : Listener.NONE;
    }

    public void setClock(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * A workspace's own {@code a2a.delegation.max-token-lifetime-seconds} and {@code require-verified}
     *. Until one is set, every workspace runs on the fleet's ceiling,
     * forwards a bearer token unverified and accepts a {@code ver: 1} chain.
     */
    public void setWorkspaceSettings(Function<String, A2aVerifiedDelegationSettings> workspaceSettings) {
        this.workspaceSettings = workspaceSettings;
    }

    /**
     * The workspace's settings. When the read fails, the ones last read on this pod; with none, the workspace sets
     * nothing. The settings come from the config bundle, so a failed read is rare, and the guard at 415 already
     * refuses a hop whose workspace settings were never read.
     */
    A2aVerifiedDelegationSettings settings(String workspaceId) {
        if (workspaceSettings == null || workspaceId == null) {
            return A2aVerifiedDelegationSettings.NONE;
        }
        try {
            A2aVerifiedDelegationSettings read = workspaceSettings.apply(workspaceId);
            A2aVerifiedDelegationSettings settings = read != null ? read : A2aVerifiedDelegationSettings.NONE;
            lastKnown.put(workspaceId, settings);
            return settings;
        } catch (RuntimeException e) {
            A2aVerifiedDelegationSettings known = lastKnown.get(workspaceId);
            log.warn("Could not read the verified delegation settings of workspace {}; {}: {}", workspaceId,
                    known != null ? "using the settings last read on this pod" : "none were read before",
                    e.getMessage());
            return known != null ? known : A2aVerifiedDelegationSettings.NONE;
        }
    }

    /**
     * The chain to send the peer in {@link #HEADER}: the caller's header value, unchanged, once it verified and admitted
     * the hop; else null. Design § 3: the header is sent the same way at 0.3 and 1.0 and on both bindings.
     */
    public static String outbound(A2aRequest request) {
        return request.getVerifiedDelegation() != null ? request.getDelegationChainHeader() : null;
    }

    /** True when an {@code X-Dvara-Delegated-Authorization} value is a verifiable chain, not a bearer token. */
    public static boolean isChain(String headerValue) {
        return headerValue != null && headerValue.startsWith(SCHEME_PREFIX);
    }

    /**
     * Checks the hop's chain and stamps its authority. Call after authentication and after the target agent is
     * resolved, before policy.
     *
     * @return the refusal, or empty when the hop may go on (with or without a chain)
     */
    public Optional<A2aResponse> admit(A2aRequest request) {
        request.setVerifiedDelegation(null);
        String header = request.getDelegationChainHeader();
        if (header == null) {
            // A bearer token in the header is refused when the workspace requires a verified chain
            // (design § 8: the legacy branch). No header at all is not a token: unchanged.
            String token = request.getDelegatedToken();
            if (token != null && !token.isBlank() && settings(request.getWorkspaceId()).requireVerified()) {
                return Optional.of(refuse(request, new Refusal(REASON_UNVERIFIED,
                        "the workspace requires a verified delegation chain, and the header carried a bearer token",
                        null)));
            }
            return Optional.empty();   // no chain: today's behaviour
        }
        int maxBlocks = properties.getMaxChainDepth();
        // The workspace's lifetime ceiling, when it is lower than the fleet's.
        long lifetime = settings(request.getWorkspaceId()).lifetimeCeiling(properties.getMaxTokenLifetimeSeconds());
        List<String> compacts;
        VerifiedDelegation verified;
        try {
            compacts = DelegationCodec.decodeHeaderValue(header, maxBlocks, properties.getMaxHeaderBytes());
            verified = ChainVerifier.verify(compacts, resolver, clock.instant(), new VerifyPolicy(
                    request.getWorkspaceId(), maxBlocks, Duration.ofSeconds(lifetime)));
            A2aAgent target = target(request);
            ChainVerifier.requireAudience(verified, request.getTargetAgentId(),
                    target != null ? target.getWorkloadIdentity() : null);
        } catch (DelegationFormatException e) {
            return Optional.of(refuse(request, new Refusal(e.reason().wire(), e.getMessage(), null)));
        } catch (DelegationRefusedException e) {
            return Optional.of(refuse(request, new Refusal(e.reason().wire(), e.getMessage(), null)));
        }

        // A workspace that accepts only chains bound to it refuses a ver 1 chain. The chain verified, so its
        // version is the one its issuers signed; a ver 2 chain already named this workspace on every block.
        if (verified.version() < 2 && settings(request.getWorkspaceId()).requireWorkspaceBound()) {
            return Optional.of(refuse(request, new Refusal(REASON_VERSION_NOT_ALLOWED,
                    "the workspace accepts only chains bound to it (ver 2), and the chain is ver "
                            + verified.version(), verified)));
        }

        // A block or an issuer withdrawn on the revocation deny-list. The chain verified, so these are the
        // claims its issuers signed. Neither the jti nor the issuer goes into the message: it reaches the log.
        String revoked = revokedBlock(verified, request.getWorkspaceId());
        if (revoked != null) {
            return Optional.of(refuse(request, new Refusal(REASON_REVOKED, revoked, verified)));
        }

        // The holder: a bound key's chain must have been given to that key's agent.
        String bound = request.getBoundAgentId();
        if (bound == null) {
            A2aCallerAgents.Lookup lookup = callerAgents.lookup(request.getWorkspaceId(), request.getApiKeyId());
            if (lookup.failed()) {
                return Optional.of(refuse(request, new Refusal(REASON_BINDING_UNAVAILABLE,
                        "the API key's agent binding could not be read", verified)));
            }
            bound = lookup.agent();
        }
        if (bound != null && !names(verified.leafSubject(), bound, request.getWorkspaceId())) {
            return Optional.of(refuse(request, new Refusal(REASON_AGENT_BINDING,
                    "the leaf's sub is not the agent this API key acts as", verified)));
        }

        // Admission by the leaf grants (design § 4).
        boolean admitted = request.getSkillResolution() == A2aSkillResolution.NOT_APPLICABLE
                ? verified.admitsTaskOperation(request.getTargetAgentId())
                : verified.admits(request.getTargetAgentId(), request.getSkillResolution(), request.getSkill());
        if (!admitted) {
            return Optional.of(refuse(request, new Refusal(REASON_NOT_GRANTED,
                    "no grant of the chain admits this target and skill", verified)));
        }

        request.setVerifiedDelegation(stamp(verified));
        listener.verified(request, verified);
        log.debug("A2A delegation chain verified: depth={} target={} trace_id={}", verified.depth(),
                request.getTargetAgentId(), request.getTraceId());
        return Optional.empty();
    }

    /** The first revoked block, root first, as a sentence for the log; null when none is revoked. */
    private String revokedBlock(VerifiedDelegation verified, String workspaceId) {
        List<com.dvarahq.a2a.core.delegation.block.DelegationBlock> blocks = verified.chain().blocks();
        for (int i = 0; i < blocks.size(); i++) {
            var block = blocks.get(i);
            if (revocations.issuerRevoked(workspaceId, block.iss())) {
                return "block " + i + ": its issuer is revoked";
            }
            if (revocations.blockRevoked(workspaceId, block.jti())) {
                return "block " + i + ": the block is revoked";
            }
        }
        return null;
    }

    /**
     * The error code a refusal reason is answered with (design § 6 and § 10): {@code scope-widened} is
     * {@link #SCOPE_WIDENED}, {@code expired} is {@link #EXPIRED}, a binding that cannot be read is the guard's
     * {@code A2A_DELEGATION_BINDING_UNAVAILABLE}, and every other reason is {@link #INVALID}.
     */
    public static String codeFor(String reason) {
        if (reason == null) {
            return INVALID;
        }
        return switch (reason) {
            case "scope-widened" -> SCOPE_WIDENED;
            case "expired" -> EXPIRED;
            case REASON_BINDING_UNAVAILABLE -> A2aDelegation.BINDING_UNAVAILABLE;
            default -> INVALID;
        };
    }

    /** The HTTP status of {@link #codeFor}: 503 when the binding could not be read (a retry may pass), else 403. */
    public static int statusFor(String reason) {
        return REASON_BINDING_UNAVAILABLE.equals(reason) ? 503 : 403;
    }

    /** The one place a hop with a chain is refused. */
    private A2aResponse refuse(A2aRequest request, Refusal refusal) {
        request.setVerifiedDelegation(null);
        log.warn("A2A delegation chain refused: reason={} detail={} target={} trace_id={}", refusal.reason(),
                refusal.detail(), request.getTargetAgentId(), request.getTraceId());
        listener.refused(request, refusal);
        A2aResponse response = A2aErrors.error(statusFor(refusal.reason()), codeFor(refusal.reason()),
                "Delegation chain refused (" + refusal.reason() + "): " + describe(refusal.reason()));
        response.setErrorDetail(java.util.Map.of(DETAIL_REASON, refusal.reason()));
        return response;
    }

    private static String describe(String reason) {
        return switch (reason) {
            case "malformed" -> "it is not a valid delegation chain of a version this gateway reads (ver 1 or 2)";
            case "unsupported" -> "a block carries a claim this gateway cannot check";
            case "unresolved-key" -> "no trusted key was found for a block's issuer";
            case "bad-sig" -> "a block's signature does not verify";
            case "broken-chain" -> "a block is not linked to its parent";
            case "scope-widened" -> "a block grants more than its parent";
            case "expired" -> "a block is outside its validity window or lives too long";
            case "wrong-audience" -> "the chain may not be presented to this agent";
            case "wrong-workspace" -> "the chain was issued for another workspace";
            case REASON_AGENT_BINDING -> "it was issued to another agent than the one this API key acts as";
            case REASON_NOT_GRANTED -> "it does not grant this skill on this agent";
            case REASON_BINDING_UNAVAILABLE -> "this API key's agent binding could not be read. Try again";
            case REASON_UNVERIFIED -> "this workspace requires a verified DvaraDeleg chain, not a bearer token";
            case REASON_REVOKED -> "a block of the chain, or its issuer, has been revoked";
            case REASON_VERSION_NOT_ALLOWED -> "this workspace accepts only chains bound to it (ver 2), and this chain "
                    + "is ver 1";
            default -> "it did not verify";
        };
    }

    private A2aAgent target(A2aRequest request) {
        A2aAgent resolved = request.getResolvedAgent();
        if (resolved != null) {
            return resolved;
        }
        return agents.findByAgentIdAndWorkspaceId(request.getTargetAgentId(), request.getWorkspaceId()).orElse(null);
    }

    /** True when {@code identifier} names agent {@code agentId}: its registry id or its workload identity. */
    private boolean names(String identifier, String agentId, String workspaceId) {
        if (identifier.equals(agentId)) {
            return true;
        }
        return agents.findByAgentIdAndWorkspaceId(agentId, workspaceId)
                .map(A2aAgent::getWorkloadIdentity)
                .filter(identifier::equals)
                .isPresent();
    }

    private static A2aVerifiedDelegation stamp(VerifiedDelegation v) {
        return new A2aVerifiedDelegation(v.leafSubject(), grants(v.effectiveGrants()), v.audience(), v.chainDigest(),
                v.depth(), v.path().stream().map(A2aVerifiedDelegationCheck::grants).toList(), v.chain().root().iss());
    }

    private static List<A2aVerifiedDelegation.Grant> grants(List<DelegationGrant> grants) {
        return grants.stream().map(g -> new A2aVerifiedDelegation.Grant(g.type(), g.target(), g.skill())).toList();
    }
}

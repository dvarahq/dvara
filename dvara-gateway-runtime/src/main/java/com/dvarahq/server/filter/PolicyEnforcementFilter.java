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
package com.dvarahq.server.filter;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.filter.ChatFilter;
import com.dvarahq.core.filter.FilterContext;
import com.dvarahq.core.filter.FilterOrder;
import com.dvarahq.core.id.Ids;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.policy.PolicyContext;
import com.dvarahq.core.policy.PolicyApprovalGate;
import com.dvarahq.core.policy.PolicyDecision;
import com.dvarahq.core.policy.PolicyEngine;
import com.dvarahq.core.region.RegionContext;
import com.dvarahq.core.security.SecurityContext;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

@Component
public class PolicyEnforcementFilter implements ChatFilter {

    private final PolicyEngine policyEngine;
    private final AuditWriter auditWriter;
    private final SecurityContext securityContext;
    private final RegionContext regionContext;
    private final Optional<WorkspaceRepository> workspaceRepository;
    private final Optional<PolicyApprovalGate> approvalGate;

    public PolicyEnforcementFilter(PolicyEngine policyEngine, AuditWriter auditWriter,
                                    SecurityContext securityContext, RegionContext regionContext,
                                    Optional<WorkspaceRepository> workspaceRepository) {
        this(policyEngine, auditWriter, securityContext, regionContext, workspaceRepository, Optional.empty());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PolicyEnforcementFilter(PolicyEngine policyEngine, AuditWriter auditWriter,
                                    SecurityContext securityContext, RegionContext regionContext,
                                    Optional<WorkspaceRepository> workspaceRepository,
                                    Optional<PolicyApprovalGate> approvalGate) {
        this.policyEngine = policyEngine;
        this.auditWriter = auditWriter;
        this.securityContext = securityContext;
        this.regionContext = regionContext;
        this.workspaceRepository = workspaceRepository;
        this.approvalGate = approvalGate;
    }

    /** The code a request held for approval gets when this build has no approval gate. */
    public static final String APPROVAL_UNAVAILABLE = "POLICY_APPROVAL_UNAVAILABLE";

    /** What {@code GlobalExceptionHandler} answers a {@code POLICY_DENIED} with. */
    static final int DENIED_STATUS = 403;

    @Override public int order() { return FilterOrder.POLICY_ENFORCEMENT; }

    /** A request the policy denies is not sent to a provider, even to be counted. */
    @Override public boolean appliesToTokenCount() { return true; }

    @Override
    public ChatRequest preDispatch(ChatRequest request, FilterContext ctx) {
        var attributes = new HashMap<String, Object>();
        // Whatever ran earlier in the pipeline and wants to be visible to a rule leaves it on the
        // context; a filter at a lower order, registered by another module, can contribute an
        // attribute such as `budget.utilization_pct` this way. Nothing here needs to know which
        // attributes exist.
        ctx.getAttributes().forEach((key, value) -> {
            if (!key.startsWith(FilterContext.RESPONSE_HEADER_PREFIX) && value != null) {
                attributes.put(key, value);
            }
        });
        regionContext.currentRegion().ifPresent(r -> attributes.put("region", r));
        resolveWorkspaceRegion(ctx.getWorkspaceId())
                .ifPresent(r -> attributes.put("workspace_region", r));

        String userId = securityContext.currentUserId().orElse(null);
        PolicyContext policyCtx = new PolicyContext(
                ctx.getWorkspaceId(),
                userId,
                ctx.getApiKey(),
                attributes);

        PolicyDecision decision = policyEngine.evaluate(policyCtx, request);
        ctx.setPolicyDecision(decision);
        remember(policyCtx, request.getModel());

        if (decision.approvalRequired()) {
            if (approvalGate.isEmpty()) {
                // No gate: a held request is refused, never let through unapproved.
                auditPolicyDenial(auditWriter, request, policyCtx, decision);
                throw new GatewayException(APPROVAL_UNAVAILABLE, "This request needs a person's approval (policy "
                        + decision.policyId() + ", rule " + decision.ruleId()
                        + "), and this gateway has no approval gate, so it is refused.");
            }
            ChatRequest approved = approvalGate.get().hold(request, ctx, decision);
            rememberApproval(decision);
            // Held, then approved: it runs, and what is recorded says it was allowed after a hold.
            ctx.setPolicyDecision(new PolicyDecision(true, decision.reason(), decision.policyId(), decision.ruleId(),
                    decision.warnings(), true));
            return approved;
        }

        if (!decision.allowed()) {
            auditPolicyDenial(auditWriter, request, policyCtx, decision);
            throw new GatewayException("POLICY_DENIED", decision.reason());
        }

        return request;
    }

    /** Request attribute holding the context this request's policy was evaluated in. */
    public static final String POLICY_CONTEXT_ATTRIBUTE = "dvara.policy.context";

    /** Request attribute holding the model this request's policy was evaluated for. */
    static final String POLICY_MODEL_ATTRIBUTE = "dvara.policy.model";

    /** Request attribute holding the hold a person approved for this request, if one did. */
    static final String APPROVED_HOLD_ATTRIBUTE = "dvara.policy.approved-hold";

    /**
     * Keeps the context and the model on the request, so the model the dispatcher actually sends, and a route
     * fallback to another model, are evaluated against the same policy with the same facts
     * ({@link PolicyPrimaryTargetGuard}, {@link PolicyFallbackTargetGuard}).
     */
    private static void remember(PolicyContext policyCtx, String model) {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            try {
                attrs.setAttribute(POLICY_CONTEXT_ATTRIBUTE, policyCtx, RequestAttributes.SCOPE_REQUEST);
                if (model != null) {
                    attrs.setAttribute(POLICY_MODEL_ATTRIBUTE, model, RequestAttributes.SCOPE_REQUEST);
                }
                // An approval covers the evaluation it was given for, not a later one in the same request.
                attrs.removeAttribute(APPROVED_HOLD_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
            } catch (IllegalStateException requestIsGone) {
                // nothing to keep it on
            }
        }
    }

    private static void rememberApproval(PolicyDecision hold) {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            try {
                attrs.setAttribute(APPROVED_HOLD_ATTRIBUTE, hold, RequestAttributes.SCOPE_REQUEST);
            } catch (IllegalStateException requestIsGone) {
                // nothing to keep it on
            }
        }
    }

    /**
     * Whether the policy's decision for the model a route actually sends, or a fallback, lets this request through.
     * A person approved the rule that held this request, so the same rule holding the routed model asks a question
     * already answered. A denial still refuses, and so does a hold by another rule, which nobody was asked about.
     */
    static boolean permits(PolicyDecision decision) {
        if (decision.allowed()) {
            return true;
        }
        if (!decision.approvalRequired() || decision.ruleId() == null) {
            return false;
        }
        PolicyDecision approved = (PolicyDecision) remembered(APPROVED_HOLD_ATTRIBUTE);
        return approved != null
                && Objects.equals(approved.policyId(), decision.policyId())
                && Objects.equals(approved.ruleId(), decision.ruleId());
    }

    /** The context this request's policy was evaluated in, or null when no policy was evaluated for it. */
    static PolicyContext rememberedContext() {
        return (PolicyContext) remembered(POLICY_CONTEXT_ATTRIBUTE);
    }

    /** The model this request's policy was evaluated for, or null. */
    static String rememberedModel() {
        return (String) remembered(POLICY_MODEL_ATTRIBUTE);
    }

    private static Object remembered(String name) {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs == null) {
            return null;
        }
        try {
            return attrs.getAttribute(name, RequestAttributes.SCOPE_REQUEST);
        } catch (IllegalStateException requestIsGone) {
            return null;
        }
    }

    /**
     * The workspace's own home region, for {@code context.workspace_region} in the CEL policy DSL.
     *
     * <p>Resolved from the repository rather than from {@code ChatRequest.metadata}, which is the
     * caller's own map from the request body: a rule such as {@code context.workspace_region ==
     * "eu"} must not be satisfiable by typing the value into the body.
     *
     * <p>Empty rather than a sentinel when there is no workspace, no repository, or no region on
     * the row, so an {@code == "eu"} rule fails closed and a {@code != "eu"} rule fires.
     */
    private Optional<String> resolveWorkspaceRegion(String workspaceId) {
        if (workspaceId == null || workspaceRepository.isEmpty()) {
            return Optional.empty();
        }
        return workspaceRepository.get().findById(workspaceId)
                .map(Workspace::getRegion)
                .filter(r -> !r.isBlank());
    }

    /**
     * The denial says what was refused as well as why: the model as the client asked for it, and
     * the status the client gets. They were only on the request's GATEWAY_RESPONSE row, so an audit
     * view, report or SIEM subscriber reading denials on their own saw a denial with no subject.
     */
    static void auditPolicyDenial(AuditWriter auditWriter, ChatRequest request, PolicyContext policyCtx,
                                  PolicyDecision decision) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", request.getModel());
        payload.put("status", DENIED_STATUS);
        payload.put("policy_id", decision.policyId());
        payload.put("rule_id", decision.ruleId());
        payload.put("reason", decision.reason());
        payload.put("workspace_id", policyCtx.workspaceId());
        payload.put("api_key", Objects.requireNonNull(policyCtx.apiKey(),
                "a policy denial with no API key id behind it: the request was not authenticated"));   // the key id, not a secret
        payload.put("user_id", policyCtx.userId());

        auditWriter.write(new AuditEvent(
                Ids.newId(), Instant.now(),
                policyCtx.workspaceId(), "POLICY_DENIED", payload));
    }

}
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
package com.dvarahq.a2a.core.audit;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * A2A audit event-type constants and small helpers. The A2A plane owns its own event
 * vocabulary (never reusing the MCP {@code MCP_*} names) so the two planes' audit streams,
 * viewers, SIEM filters, and compliance sections stay independently evolvable.
 */
public final class A2aAuditEvents {

    private A2aAuditEvents() {
    }

    // --- Hop lifecycle (emitted by A2aAuditFilter) ---
    /** Emitted before a governed hop is forwarded to the peer. */
    public static final String HOP_INTENT = "A2A_HOP_INTENT";
    /** Emitted after a hop returns from the peer (success side). */
    public static final String HOP_RESULT = "A2A_HOP_RESULT";
    /** Emitted when a governance filter rejects the hop (policy DENY, PII block, loop, kill). */
    public static final String HOP_DENIED = "A2A_HOP_DENIED";
    /**
     * The hop's delegation record. For a DELEGATED-auth hop with an on-behalf-of bearer token: the token by FINGERPRINT,
     * never raw, with {@code delegation: unverified}. For a hop whose verifiable chain verified: the
     * verified chain digest, with {@code delegation: verified}, written when the chain is verified.
     */
    public static final String DELEGATION_RECORDED = "A2A_DELEGATION_RECORDED";

    // --- Verifiable delegation chain, written by A2aVerifiedDelegationAudit ---
    /** A {@code DvaraDeleg} chain verified and its grants admitted the hop: digest, depth, attenuation path. */
    public static final String DELEGATION_VERIFIED = "A2A_DELEGATION_VERIFIED";
    /** A {@code DvaraDeleg} chain was refused: the reason; never the header, a block or a signature. */
    public static final String DELEGATION_INVALID = "A2A_DELEGATION_INVALID";

    // --- Governance signals (emitted by the individual governance filters) ---
    /** PII detected on a hop's message (request or response side); payload carries the action. */
    public static final String PII_DETECTED = "A2A_PII_DETECTED";

    /** A peer's reply carried a prompt injection: blocked, sanitized or flagged by the workspace's action. */
    public static final String INJECTION_DETECTED = "A2A_INJECTION_DETECTED";
    public static final String INJECTION_SANITIZED = "A2A_INJECTION_SANITIZED";
    public static final String INJECTION_FLAGGED = "A2A_INJECTION_FLAGGED";
    /** A runaway delegation loop was detected and the session killed. */
    public static final String LOOP_DETECTED = "A2A_LOOP_DETECTED";
    /**
     * A message hop named no skill, or named different skills, and a skill-scoped control treated it
     * restrictively (a policy DENY or WARN rule for a skill, a skill approval rule, or the refusal of conflicting
     * skills). Payload: {@code skill_resolution}, {@code skills_named}, {@code controls}, and the outcome.
     */
    public static final String SKILL_UNRESOLVED = "A2A_SKILL_UNRESOLVED";

    /**
     * The payload fields of {@link #SKILL_UNRESOLVED}, added to the hop's own fields. Null when no control acted
     * on the hop's skill, so nothing is written.
     */
    public static java.util.Map<String, Object> skillUnresolvedFields(
            com.dvarahq.gateway.core.a2a.A2aRequest request) {
        java.util.List<String> controls = request.getSkillUnresolvedControls();
        if (controls == null || controls.isEmpty()) {
            return null;
        }
        java.util.Map<String, Object> p = new java.util.LinkedHashMap<>();
        com.dvarahq.a2a.core.A2aSkills.Resolved resolved = com.dvarahq.a2a.core.A2aSkills.resolve(request.getParams());
        p.put("skill_resolution", request.getSkillResolution() != null
                ? request.getSkillResolution().name() : resolved.resolution().name());
        p.put("skills_named", resolved.named());
        p.put("controls", java.util.List.copyOf(controls));
        return p;
    }

    // --- Delegation guard; each payload carries observed: true in observe mode ---
    /** The hop's target is already in its delegation chain, by the workspace's cycle rule. */
    public static final String DELEGATION_CYCLE = "A2A_DELEGATION_CYCLE";
    /** The hop would make its delegation chain longer than the workspace's max-depth. */
    public static final String DELEGATION_DEPTH_EXCEEDED = "A2A_DELEGATION_DEPTH_EXCEEDED";
    /** An agent-bound API key sent a hop with no chain, and the workspace requires one. */
    public static final String DELEGATION_CHAIN_REQUIRED = "A2A_DELEGATION_CHAIN_REQUIRED";
    /** The chain the hop carried is changed, expired, from another workspace or session, or another key's. */
    public static final String DELEGATION_CHAIN_INVALID = "A2A_DELEGATION_CHAIN_INVALID";
    /** The API key's agent binding could not be read, and the workspace requires chains for agents. */
    public static final String DELEGATION_BINDING_UNAVAILABLE = "A2A_DELEGATION_BINDING_UNAVAILABLE";
    /**
     * The workspace's delegation settings could not be read, and this pod has read them successfully never
     * before, so it cannot tell how strict the guard must be.
     */
    public static final String DELEGATION_SETTINGS_UNAVAILABLE = "A2A_DELEGATION_SETTINGS_UNAVAILABLE";
    /** The session has forwarded as many hops as its safety budget allows (409: a retry fails the same way). */
    public static final String DELEGATION_HOP_BUDGET_EXCEEDED = "A2A_DELEGATION_HOP_BUDGET_EXCEEDED";
    /**
     * The session's hop count could not be read, under the hardened preset, which refuses rather than let an
     * uncounted hop through (503: it may pass once the count can be read).
     */
    public static final String DELEGATION_HOP_BUDGET_UNAVAILABLE = "A2A_DELEGATION_HOP_BUDGET_UNAVAILABLE";
    /**
     * The gateways' cluster is smaller than {@code a2a.delegation.hop-budget-min-cluster-size}, so the session
     * hop count is refused by its split-brain protection; under the hardened preset the hop is refused (503: it may
     * pass once enough gateways are back). Payload as {@link #DELEGATION_HOP_BUDGET_UNAVAILABLE}'s.
     */
    public static final String DELEGATION_HOP_BUDGET_BELOW_QUORUM = "A2A_DELEGATION_HOP_BUDGET_BELOW_QUORUM";
    /**
     * A root key (one marked "may start chains") sent an onward hop, one that arrived with a delegation chain,
     * and the workspace runs the hardened preset with {@code root-keys-start-only} ticked.
     */
    public static final String DELEGATION_ROOT_KEY_ONWARD = "A2A_DELEGATION_ROOT_KEY_ONWARD";
    /**
     * A root key (one marked "may start chains") started a new chain with no grant: no verified
     * {@code DvaraDeleg} chain issued to its agent and no verified agent-call field, and the workspace runs the
     * hardened preset with {@code require-verified-for-roots} ticked. In observe mode, {@code observed: true}.
     */
    public static final String DELEGATION_ROOT_GRANT_REQUIRED = "A2A_DELEGATION_ROOT_GRANT_REQUIRED";
    /**
     * The peer's answer held the exact delegation token the gateway minted for the hop, outside the reserved
     * {@code dvara.delegation} metadata, and it was taken out. Payload: {@code removed} (how many copies), the hop's
     * agents, operation, session and trace. Never the token.
     */
    public static final String DELEGATION_TOKEN_ECHO_REMOVED = "A2A_DELEGATION_TOKEN_ECHO_REMOVED";

    // --- Human approval gate ---
    /** A hop matched an approval rule and is paused awaiting a human decision. */
    public static final String APPROVAL_REQUESTED = "A2A_APPROVAL_REQUESTED";
    /** A paused hop was approved by a human reviewer and allowed to proceed. */
    public static final String APPROVAL_GRANTED = "A2A_APPROVAL_GRANTED";
    /** A paused hop was denied at the approval gate: by a reviewer, or automatically when too many approvals are pending. */
    public static final String APPROVAL_DENIED = "A2A_APPROVAL_DENIED";
    /** A paused hop timed out with no decision; the workspace default action was applied. */
    public static final String APPROVAL_TIMEOUT = "A2A_APPROVAL_TIMEOUT";

    /** Nobody decided in time; the hop did not run and its approval waits in the queue. */
    public static final String APPROVAL_PARKED = "A2A_APPROVAL_PARKED";

    /** A retry of a parked hop ran under, or was refused by, the decision a person made later. */
    public static final String APPROVAL_DECISION_USED = "A2A_APPROVAL_DECISION_USED";

    // --- Discovery ---
    /** A caller fetched a peer's Agent Card through the governed discovery endpoint. */
    public static final String CARD_DISCOVERED = "A2A_CARD_DISCOVERED";
    /**
     * A caller read the agent-registry manifest ({@code GET /a2a/.well-known/ard.json}): who (API key or
     * service token), the calling agent a service token names, and how many entries it was shown.
     */
    public static final String ARD_MANIFEST_READ = "A2A_ARD_MANIFEST_READ";
    /**
     * Discovery refused a peer's Agent Card under the agent's trust policy: unsigned or not verified while a
     * key is pinned, or not verified while signed cards are required. Nothing is served to the caller.
     */
    public static final String CARD_REFUSED = "A2A_CARD_REFUSED";
    /**
     * The gateway could not sign the Agent Card it serves (its master password cannot decrypt the active key,
     * or the key cannot be read), so it served the card unsigned. Install-wide (no workspace). Payload: {@code kid},
     * {@code reason}. At most once an hour per key and reason on a pod. Never key material.
     */
    public static final String CARD_SIGNING_FAILED = "A2A_CARD_SIGNING_FAILED";

    // --- Streaming ---
    /** Emitted at the end of a governed {@code message/stream} hop with the enforcement tally. */
    public static final String STREAM_SUMMARY = "A2A_STREAM_SUMMARY";

    // --- Task lifecycle ---
    /** A governed {@code tasks/get} operation. */
    public static final String TASK_GET = "A2A_TASK_GET";
    /** A governed {@code tasks/list} operation. */
    public static final String TASK_LIST = "A2A_TASK_LIST";
    /** A governed {@code tasks/cancel} operation. */
    public static final String TASK_CANCEL = "A2A_TASK_CANCEL";
    /** A governed {@code tasks/resubscribe} (SSE) operation. */
    public static final String TASK_RESUBSCRIBE = "A2A_TASK_RESUBSCRIBE";

    // --- Push-notification config ---
    /** A governed {@code tasks/pushNotificationConfig/set} operation. */
    public static final String PUSH_CONFIG_SET = "A2A_PUSH_CONFIG_SET";
    /** A governed {@code tasks/pushNotificationConfig/get} operation. */
    public static final String PUSH_CONFIG_GET = "A2A_PUSH_CONFIG_GET";
    /** A governed {@code tasks/pushNotificationConfig/list} operation. */
    public static final String PUSH_CONFIG_LIST = "A2A_PUSH_CONFIG_LIST";
    /** A governed {@code tasks/pushNotificationConfig/delete} operation. */
    public static final String PUSH_CONFIG_DELETE = "A2A_PUSH_CONFIG_DELETE";
    /** A push-config {@code set} rejected because its webhook URL failed the SSRF egress check. */
    public static final String PUSH_URL_BLOCKED = "A2A_PUSH_URL_BLOCKED";

    // --- Task lifecycle states ---
    /** A peer parked a task on {@code AUTH_REQUIRED}; the payload carries the workspace policy and whether it was relayed. */
    public static final String TASK_AUTH_REQUIRED = "A2A_TASK_AUTH_REQUIRED";
    /** A peer reported a task again after it reached a terminal state; the report was refused or dropped. */
    public static final String TASK_POST_TERMINAL_UPDATE = "A2A_TASK_POST_TERMINAL_UPDATE";
    /** A caller's message into a task the gateway saw reach a terminal state was refused before the peer. */
    public static final String TASK_TERMINAL_REFUSED = "A2A_TASK_TERMINAL_REFUSED";

    // --- Extensions ---
    /** A caller asked for an extension in {@code A2A-Extensions} that was not activated on the hop. */
    public static final String EXTENSION_DENIED = com.dvarahq.a2a.core.extension.A2aExtensionGovernor.DENIED_EVENT;
    /** An extension URI that is not active was removed from a message's or an artifact's {@code extensions}. */
    public static final String EXTENSION_STRIPPED = com.dvarahq.a2a.core.extension.A2aExtensionGovernor.STRIPPED_EVENT;

    /** Maps a JSON-RPC task / push-config method to its audit event type; null otherwise. */
    public static String forTaskOperation(String operation) {
        if (operation == null) {
            return null;
        }
        return switch (operation) {
            case "tasks/get" -> TASK_GET;
            case "tasks/list" -> TASK_LIST;
            case "tasks/cancel" -> TASK_CANCEL;
            case "tasks/resubscribe" -> TASK_RESUBSCRIBE;
            case "tasks/pushNotificationConfig/set" -> PUSH_CONFIG_SET;
            case "tasks/pushNotificationConfig/get" -> PUSH_CONFIG_GET;
            case "tasks/pushNotificationConfig/list" -> PUSH_CONFIG_LIST;
            case "tasks/pushNotificationConfig/delete" -> PUSH_CONFIG_DELETE;
            default -> null;
        };
    }

    /**
     * Non-reversible fingerprint of a delegated bearer token for the audit trail — {@code sha256:}
     * plus the first 12 hex chars of the SHA-256 digest. Enough to correlate/repudiate a specific
     * OBO token across hops without ever persisting or logging the token itself.
     */
    public static String fingerprint(String token) {
        if (token == null || token.isEmpty()) {
            return "none";
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(12);
            for (int i = 0; i < 6; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return "sha256:" + hex;
        } catch (NoSuchAlgorithmException e) {
            return "unavailable";
        }
    }
}

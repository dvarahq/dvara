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
package com.dvarahq.a2a.core.push;

import com.dvarahq.a2a.core.A2aHopMetrics;
import com.dvarahq.gateway.core.a2a.card.A2aCardSignatureVerifier;
import com.dvarahq.a2a.core.streaming.A2aStreamText;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.id.Ids;
import com.dvarahq.core.pii.PiiEnforcer;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.core.util.TtlLruCache;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aHopRecord;
import com.dvarahq.gateway.core.a2a.A2aHopRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jwt.SignedJWT;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Receives a push notification a peer posts to a gateway callback, and governs it before the workspace sees it.
 * This is the result path of a task that delivers by push; before, it went from the peer straight to the
 * workspace's webhook, unscanned and unrecorded.
 *
 * <p><b>Who sent it.</b> The callback must be one this gateway sealed, for this agent, and not expired. The peer
 * must send back the notification token it was given ({@code X-A2A-Notification-Token}). When the agent has a pinned
 * public key (the key its Agent Card is verified with), the notification must also carry a JWT signed with that key
 * ({@code Authorization: Bearer}), issued within {@code a2a.push.max-notification-age-seconds}, with a {@code jti}
 * the gateway has not seen, and a {@code request_body_sha256} that matches the body when it carries one.</p>
 *
 * <p><b>A repeat</b> of a delivered notification (the same {@code jti}, or with no JWT the same body to the same
 * callback) within that age is answered 200 and not delivered again. The memory is per pod.</p>
 *
 * <p><b>What it may say.</b> The notification's text is PII-enforced as a task read is: redacted, or with BLOCK
 * withheld whole. A withheld notification is answered 200, so the peer does not send it again, and is audited. The
 * agent must still be active.</p>
 *
 * <p><b>Record.</b> Every notification whose workspace is known writes one {@code A2A_PUSH_NOTIFICATION} audit event
 * with its outcome and one {@code a2a_hops} row, operation {@code push/notification}.</p>
 */
public class A2aPushReceiver {

    private static final Logger log = LoggerFactory.getLogger(A2aPushReceiver.class);
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    public static final String EVENT = "A2A_PUSH_NOTIFICATION";
    public static final String OPERATION = "push/notification";

    /** The gateway's answer to the peer. */
    public record Answer(int status, String errorCode, String message) {
        public static Answer ok(String message) {
            return new Answer(200, null, message);
        }
    }

    private final A2aPushCallbacks callbacks;
    private final A2aPushProperties properties;
    private final A2aAgentRepository agents;
    private final PiiEnforcer piiEnforcer;
    private final A2aAuditWriter auditWriter;
    private final A2aHopRepository hops;
    private final A2aPushDelivery delivery;
    private final TtlLruCache<Boolean> seen;
    private MeterRegistry meterRegistry;

    public A2aPushReceiver(A2aPushCallbacks callbacks, A2aPushProperties properties, A2aAgentRepository agents,
                           PiiEnforcer piiEnforcer, A2aAuditWriter auditWriter, A2aHopRepository hops,
                           A2aPushDelivery delivery) {
        this.callbacks = callbacks;
        this.properties = properties;
        this.agents = agents;
        this.piiEnforcer = piiEnforcer;
        this.auditWriter = auditWriter;
        this.hops = hops;
        this.delivery = delivery;
        this.seen = new TtlLruCache<>(100_000, (int) Math.max(1, properties.getMaxNotificationAgeSeconds()));
    }

    /** The largest notification body accepted, {@code a2a.push.max-body-bytes}. */
    public long maxBodyBytes() {
        return properties.getMaxBodyBytes();
    }

    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    public Answer receive(String agentId, String sealed, String notificationToken, String authorization,
                          byte[] rawBody) {
        return receive(agentId, sealed, notificationToken, authorization, rawBody,
                rawBody != null && rawBody.length > properties.getMaxBodyBytes());
    }

    /**
     * @param rawBody   the body as read, which is at most one byte past {@code a2a.push.max-body-bytes}
     * @param overLimit whether the body was larger than that limit: its stated length was, or the read passed it
     */
    public Answer receive(String agentId, String sealed, String notificationToken, String authorization,
                          byte[] rawBody, boolean overLimit) {
        long start = System.currentTimeMillis();
        A2aPushCallbacks.Callback callback = callbacks == null ? null : callbacks.open(sealed);
        if (callback == null || agentId == null || !agentId.equals(callback.agentId())) {
            log.warn("A2A push notification to an unknown callback for agent {}", agentId);
            return new Answer(404, "A2A_PUSH_CALLBACK_UNKNOWN", "No such push callback");
        }
        Record rec = new Record(callback);
        if (Instant.now().isAfter(callback.expiresAt())) {
            return rec.refuse(410, "A2A_PUSH_CALLBACK_EXPIRED", "This push callback has expired; set the push config again");
        }
        if (!callbacks.tokenMatches(sealed, notificationToken)) {
            return rec.refuse(401, "A2A_PUSH_SENDER_INVALID",
                    "The notification token (X-A2A-Notification-Token) is missing or wrong");
        }
        if (overLimit) {
            return rec.refuse(413, "A2A_PUSH_TOO_LARGE",
                    "The notification is larger than " + properties.getMaxBodyBytes() + " bytes");
        }
        if (rawBody == null || rawBody.length == 0) {
            return rec.refuse(400, "A2A_PUSH_INVALID", "The notification has no body");
        }
        if (rawBody.length > properties.getMaxBodyBytes()) {
            return rec.refuse(413, "A2A_PUSH_TOO_LARGE",
                    "The notification is larger than " + properties.getMaxBodyBytes() + " bytes");
        }
        A2aAgent agent = agents.findByAgentIdAndWorkspaceId(callback.agentId(), callback.workspaceId()).orElse(null);
        if (agent == null || agent.getStatus() != A2aAgentStatus.ACTIVE) {
            return rec.refuse(410, "A2A_AGENT_UNAVAILABLE", "The agent is no longer active in this workspace");
        }
        String replayKey;
        String jwt = bearer(authorization);
        if (agent.getAgentPublicKey() != null && !agent.getAgentPublicKey().isBlank()) {
            String problem = verifySigned(jwt, agent.getAgentPublicKey(), rawBody);
            if (problem != null) {
                return rec.refuse(401, "A2A_PUSH_SENDER_INVALID", problem);
            }
            rec.verification = "token+jwt";
            replayKey = "jti:" + callback.id() + ":" + jti(jwt);
        } else {
            rec.verification = "token";
            replayKey = "body:" + callback.id() + ":" + sha256Hex(rawBody);
        }
        if (seen.get(replayKey) != null) {
            rec.outcome = "duplicate";
            rec.audit(null, null);
            return Answer.ok("Already delivered");
        }

        Map<String, Object> body;
        try {
            body = JsonMapper.instance().readValue(new String(rawBody, StandardCharsets.UTF_8), MAP);
        } catch (Exception e) {
            return rec.refuse(400, "A2A_PUSH_INVALID", "The notification is not a JSON object");
        }
        String taskId = taskId(body);
        rec.taskId = taskId != null ? taskId : callback.taskId();
        rec.contextId = contextId(body);
        if (callback.taskId() != null && taskId != null && !callback.taskId().equals(taskId)) {
            return rec.refuse(403, "A2A_PUSH_TASK_MISMATCH",
                    "The notification is for another task than the push config was set for");
        }

        // Read at the agent's version into the one form the scan reads; a shape the gateway does not know is
        // refused, never relayed unscanned. It is delivered at the version of the caller that set the config.
        String peerVersion = callback.peerVersion() != null ? callback.peerVersion()
                : com.dvarahq.a2a.core.A2aProtocolVersions.V0_3;
        String callerVersion = callback.callerVersion() != null ? callback.callerVersion()
                : com.dvarahq.a2a.core.A2aProtocolVersions.V0_3;
        try {
            body = com.dvarahq.a2a.core.wire.A2aWire.decodePush(peerVersion, body);
            com.dvarahq.a2a.core.wire.A2aWire.encodePush(callerVersion, peerVersion,
                    com.dvarahq.a2a.core.wire.A2aWire.decodePush(peerVersion, rawCopy(rawBody)));
        } catch (com.dvarahq.a2a.core.wire.A2aWireException e) {
            return rec.refuse(400, "A2A_PUSH_INVALID", "The notification cannot be read at A2A " + peerVersion
                    + ", or delivered at A2A " + callerVersion + ": " + e.getMessage());
        }

        try {
            boolean text = A2aStreamText.rewrite(body, t -> piiEnforcer.enforceResponseBlob(t, callback.workspaceId()));
            if (A2aStreamText.rewriteData(body, t -> piiEnforcer.enforceResponseBlob(t, callback.workspaceId()))
                    | text) {
                rec.pii = "REDACT";
            }
        } catch (GatewayException e) {
            if (!"PII_DETECTED".equals(e.getCode())) {
                throw e;
            }
            rec.pii = "BLOCK";
            rec.outcome = "withheld";
            // The hop row first: a row the spool cannot keep fails the notification, and the peer's resend
            // must not then be taken for a duplicate.
            rec.hop(400, "A2A_PII_DETECTED", 0, System.currentTimeMillis() - start);
            seen.put(replayKey, Boolean.TRUE);
            rec.audit("A2A_PII_DETECTED", null);
            return Answer.ok("Withheld: PII detected");
        }

        String forwarded;
        try {
            forwarded = JsonMapper.instance().writeValueAsString(
                    com.dvarahq.a2a.core.wire.A2aWire.encodePush(callerVersion, peerVersion, body));
        } catch (Exception e) {
            return rec.refuse(400, "A2A_PUSH_INVALID", "The notification could not be re-encoded");
        }
        A2aPushDelivery.Outcome outcome = delivery.deliver(callback, forwarded);
        rec.delivery = outcome;
        long bytes = forwarded.getBytes(StandardCharsets.UTF_8).length;
        if (outcome.delivered()) {
            rec.outcome = "delivered";
            // As above: a row the spool cannot keep fails the notification, and its resend is delivered again.
            rec.hop(200, null, bytes, System.currentTimeMillis() - start);
            seen.put(replayKey, Boolean.TRUE);
            rec.audit(null, null);
            return Answer.ok("Delivered");
        }
        rec.outcome = "delivery_failed";
        rec.hop(502, "A2A_PUSH_DELIVERY_FAILED", bytes, System.currentTimeMillis() - start);
        rec.audit("A2A_PUSH_DELIVERY_FAILED", outcome.error());
        return new Answer(502, "A2A_PUSH_DELIVERY_FAILED",
                "The workspace's webhook did not take the notification; send it again later");
    }

    /** Why a signed notification is not acceptable, or null. */
    /** A second parse of the body, so the translation check never touches what is scanned and delivered. */
    private static Map<String, Object> rawCopy(byte[] rawBody) throws com.dvarahq.a2a.core.wire.A2aWireException {
        try {
            return JsonMapper.instance().readValue(new String(rawBody, StandardCharsets.UTF_8), MAP);
        } catch (Exception e) {
            throw new com.dvarahq.a2a.core.wire.A2aWireException(
                    com.dvarahq.a2a.core.wire.A2aWireException.Kind.INVALID, "notification", "not a JSON object");
        }
    }

    private String verifySigned(String jwt, String pinnedKey, byte[] rawBody) {
        if (jwt == null) {
            return "This agent has a pinned key, so a notification must carry a JWT signed with it "
                    + "(Authorization: Bearer)";
        }
        try {
            SignedJWT signed = SignedJWT.parse(jwt);
            JWK key = JWK.parse(pinnedKey.trim());
            if (!signed.verify(A2aCardSignatureVerifier.verifierFor(key))) {
                return "The notification JWT is not signed with the agent's pinned key";
            }
            var claims = signed.getJWTClaimsSet();
            Instant issued = claims.getIssueTime() == null ? null : claims.getIssueTime().toInstant();
            Instant now = Instant.now();
            if (issued == null || issued.isBefore(now.minusSeconds(properties.getMaxNotificationAgeSeconds()))
                    || issued.isAfter(now.plusSeconds(60))) {
                return "The notification JWT has no iat, or it is outside "
                        + properties.getMaxNotificationAgeSeconds() + " seconds";
            }
            if (claims.getJWTID() == null || claims.getJWTID().isBlank()) {
                return "The notification JWT has no jti";
            }
            Object bodyHash = claims.getClaim("request_body_sha256");
            if (bodyHash != null && !sha256Hex(rawBody).equalsIgnoreCase(bodyHash.toString())) {
                return "The notification JWT's request_body_sha256 does not match the body";
            }
            return null;
        } catch (Exception e) {
            return "The notification JWT could not be verified: " + e.getClass().getSimpleName();
        }
    }

    private static String jti(String jwt) {
        try {
            return SignedJWT.parse(jwt).getJWTClaimsSet().getJWTID();
        } catch (Exception e) {
            return "?";
        }
    }

    private static String bearer(String authorization) {
        if (authorization == null) {
            return null;
        }
        String a = authorization.trim();
        return a.regionMatches(true, 0, "Bearer ", 0, 7) ? a.substring(7).trim() : null;
    }

    /** The task a notification is about: a Task, a v1.0 stream response, or a status or artifact update. */
    @SuppressWarnings("unchecked")
    static String taskId(Map<String, Object> body) {
        if (body.get("taskId") instanceof String s) {
            return s;
        }
        for (String key : new String[] {"task", "statusUpdate", "artifactUpdate", "result"}) {
            if (body.get(key) instanceof Map<?, ?> inner) {
                String id = taskId((Map<String, Object>) inner);
                if (id != null) {
                    return id;
                }
            }
        }
        return body.get("id") instanceof String s && body.containsKey("status") ? s : null;
    }

    @SuppressWarnings("unchecked")
    static String contextId(Map<String, Object> body) {
        if (body.get("contextId") instanceof String s) {
            return s;
        }
        for (String key : new String[] {"task", "statusUpdate", "artifactUpdate", "result"}) {
            if (body.get(key) instanceof Map<?, ?> inner) {
                String id = contextId((Map<String, Object>) inner);
                if (id != null) {
                    return id;
                }
            }
        }
        return null;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The audit event and hop row for one notification. */
    private final class Record {
        final A2aPushCallbacks.Callback callback;
        String verification;
        String outcome;
        String taskId;
        String contextId;
        String pii;
        A2aPushDelivery.Outcome delivery;

        Record(A2aPushCallbacks.Callback callback) {
            this.callback = callback;
            this.taskId = callback.taskId();
        }

        Answer refuse(int status, String code, String message) {
            log.warn("A2A push notification refused: workspace={} agent={} callback={} code={}",
                    callback.workspaceId(), callback.agentId(), callback.id(), code);
            outcome = "refused";
            hop(status, code, 0, 0);
            audit(code, message);
            return new Answer(status, code, message);
        }

        void audit(String errorCode, String reason) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("target_agent_id", callback.agentId());
            p.put("operation", OPERATION);
            p.put("callback_id", callback.id());
            p.put("task_id", taskId);
            p.put("context_id", contextId);
            p.put("outcome", outcome);
            p.put("sender_verification", verification);
            if (pii != null) {
                p.put("pii_action", pii);
            }
            if (delivery != null) {
                p.put("delivery_status", delivery.status());
                p.put("delivery_attempts", delivery.attempts());
            }
            if (errorCode != null) {
                p.put("error_code", errorCode);
            }
            if (reason != null) {
                p.put("reason", reason);
            }
            try {
                auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), callback.workspaceId(), EVENT, p));
            } catch (Exception e) {
                log.warn("Failed to write {} for callback {}: {}", EVENT, callback.id(), e.getMessage());
            }
        }

        void hop(int status, String errorCode, long bytes, long latencyMs) {
            try {
                A2aHopRecord hop = A2aHopRecord.builder()
                        .id(Ids.newId())
                        .workspaceId(callback.workspaceId())
                        .contextId(contextId)
                        .targetAgentId(callback.agentId())
                        .operation(OPERATION)
                        .httpStatus(status)
                        .latencyMs(latencyMs)
                        .responseBytes(bytes)
                        .error(errorCode != null)
                        .errorCode(errorCode)
                        .piiInResponse(pii != null)
                        // The version the push config was set at, which the notification is read at (0.3 for a
                        // callback from before it was kept); push is not on a binding, so none is recorded.
                        .peerA2aVersion(callback.peerVersion() != null ? callback.peerVersion()
                                : com.dvarahq.a2a.core.A2aProtocolVersions.V0_3)
                        // Counted only once delivery to the workspace's webhook was tried, as a hop is counted
                        // once it reaches its peer; a refused or withheld notification is recorded, not counted.
                        .refusedBeforePeer(delivery == null)
                        .timestamp(Instant.now())
                        .build();
                A2aHopMetrics.hop(meterRegistry, hop);
                hops.save(hop);
            } catch (com.dvarahq.gateway.core.localstore.RecordNotKeptException e) {
                // The notification is not acknowledged when its hop row could not be kept; the peer sends it again.
                throw e;
            } catch (Exception e) {
                log.warn("Failed to record the A2A push notification hop for callback {}: {}", callback.id(),
                        e.getMessage());
            }
        }
    }
}

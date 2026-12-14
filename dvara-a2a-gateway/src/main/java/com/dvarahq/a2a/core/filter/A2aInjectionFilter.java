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
package com.dvarahq.a2a.core.filter;

import com.dvarahq.a2a.core.A2aErrors;
import com.dvarahq.a2a.core.audit.A2aAuditEvents;
import com.dvarahq.a2a.core.streaming.A2aStreamText;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.guardrail.GuardrailDetection;
import com.dvarahq.core.guardrail.GuardrailDetector;
import com.dvarahq.core.guardrail.GuardrailScanResult;
import com.dvarahq.core.id.Ids;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * A peer agent's reply is scanned for prompt injection before the calling agent reads it, with the
 * detector the MCP plane uses for tool results ({@link GuardrailDetector}), so one rule change covers both planes.
 *
 * <p>The workspace's injection settings decide, the same ones MCP tool results use ({@code guardrail.mcp-injection.*},
 * or the typed guardrail row), and {@code guardrail.a2a-injection.enabled}, {@code .action} and
 * {@code .risk-score-threshold} override them for peer replies:
 * <ul>
 *   <li>{@code BLOCK}: the reply is refused with {@code A2A_INJECTION_DETECTED} (HTTP 403), audited as
 *       {@code A2A_INJECTION_DETECTED}, which reaches an {@code INJECTION_DETECTED} webhook.</li>
 *   <li>{@code SANITIZE}: each text part (and data string) holding a detection is replaced, audited as
 *       {@code A2A_INJECTION_SANITIZED}.</li>
 *   <li>{@code FLAG} (the default, as on MCP): the reply passes, audited as {@code A2A_INJECTION_FLAGGED}.</li>
 * </ul>
 * A scan that cannot run refuses the reply unless the action is {@code FLAG}: a scan that could not run is not a scan
 * that found nothing. The scan reads every text part (message, task history, artifacts) and every string in a data
 * part. A streamed reply is not scanned here.
 */
public class A2aInjectionFilter implements A2aFilter {

    private static final Logger log = LoggerFactory.getLogger(A2aInjectionFilter.class);

    /** What a sanitized part reads. */
    static final String REMOVED = "[removed: prompt injection detected in the peer's reply]";

    private final GuardrailDetector detector;
    private final WorkspaceRepository workspaces;
    private final A2aAuditWriter auditWriter;
    private com.dvarahq.core.workspace.settings.GuardrailSettingsRepository guardrailSettings;

    public A2aInjectionFilter(GuardrailDetector detector, WorkspaceRepository workspaces, A2aAuditWriter auditWriter) {
        this.detector = detector;
        this.workspaces = workspaces;
        this.auditWriter = auditWriter;
    }

    public void setGuardrailSettings(com.dvarahq.core.workspace.settings.GuardrailSettingsRepository guardrailSettings) {
        this.guardrailSettings = guardrailSettings;
    }

    @Override
    public A2aResponse filter(A2aRequest request, A2aFilterChain chain) {
        A2aResponse response = chain.doFilter(request);
        if (detector == null) {
            return response;   // a context with no guardrail detector at all, such as a narrow test slice
        }
        if (response == null || response.getHttpStatus() < 200 || response.getHttpStatus() >= 300
                || response.getBody() == null || response.getBody().isEmpty()) {
            return response;
        }
        String action = null;
        try {
            Config config = config(request.getWorkspaceId());
            action = config.action();
            if (!config.enabled()) {
                return response;
            }
            List<GuardrailDetection> detections = new ArrayList<>();
            A2aStreamText.rewrite(response.getBody(), text -> {
                detections.addAll(scan(text, request.getWorkspaceId(), config.threshold()));
                return text;
            });
            A2aStreamText.rewriteData(response.getBody(), text -> {
                detections.addAll(scan(text, request.getWorkspaceId(), config.threshold()));
                return text;
            });
            if (detections.isEmpty()) {
                return response;
            }
            switch (config.action()) {
                case "BLOCK" -> {
                    audit(request, A2aAuditEvents.INJECTION_DETECTED, "BLOCK", detections);
                    return A2aErrors.error(403, "A2A_INJECTION_DETECTED",
                            "Peer reply blocked: prompt injection detected (" + labels(detections) + ")");
                }
                case "SANITIZE" -> {
                    UnaryOpWithFlag sanitizer = new UnaryOpWithFlag(request.getWorkspaceId(), config.threshold());
                    A2aStreamText.rewrite(response.getBody(), sanitizer);
                    A2aStreamText.rewriteData(response.getBody(), sanitizer);
                    audit(request, A2aAuditEvents.INJECTION_SANITIZED, "SANITIZE", detections);
                    return response;
                }
                default -> {
                    audit(request, A2aAuditEvents.INJECTION_FLAGGED, "FLAG", detections);
                    return response;
                }
            }
        } catch (RuntimeException e) {
            log.warn("A2A reply injection scan failed for workspace {}: {}", request.getWorkspaceId(),
                    e.getClass().getSimpleName());
            if ("FLAG".equals(action)) {
                return response;
            }
            return A2aErrors.error(502, "A2A_INJECTION_SCAN_FAILED",
                    "Peer reply withheld: the injection scan could not run");
        }
    }

    @Override
    public int order() {
        // Inside the PII filter (500): its reply-side pass runs after this one, on what this one let through.
        return 505;
    }

    private List<GuardrailDetection> scan(String text, String workspaceId, double threshold) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        GuardrailScanResult result = detector.scan(text, workspaceId);
        if (result == null || !result.hasDetections()) {
            return List.of();
        }
        return result.detections().stream().filter(d -> d.riskScore() >= threshold).toList();
    }

    /** Replaces a text that holds a detection. */
    private final class UnaryOpWithFlag implements java.util.function.UnaryOperator<String> {
        private final String workspaceId;
        private final double threshold;

        UnaryOpWithFlag(String workspaceId, double threshold) {
            this.workspaceId = workspaceId;
            this.threshold = threshold;
        }

        @Override
        public String apply(String text) {
            return scan(text, workspaceId, threshold).isEmpty() ? text : REMOVED;
        }
    }

    private static String labels(List<GuardrailDetection> detections) {
        Set<String> labels = new LinkedHashSet<>();
        for (GuardrailDetection d : detections) {
            labels.add(d.category() != null ? d.category().name() : "INJECTION");
        }
        return String.join(", ", labels);
    }

    /** Best effort: the decision does not depend on the record. Names the peer and the rule, never the reply text. */
    private void audit(A2aRequest request, String type, String action, List<GuardrailDetection> detections) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("action", action);
            payload.put("side", "response");
            payload.put("source_agent_id", request.getSourceAgentId());
            payload.put("target_agent_id", request.getTargetAgentId());
            payload.put("session_id", request.getSessionId());
            payload.put("trace_id", request.getTraceId());
            payload.put("categories", labels(detections));
            List<Map<String, Object>> rules = new ArrayList<>();
            for (GuardrailDetection d : detections) {
                Map<String, Object> rule = new LinkedHashMap<>();
                rule.put("category", d.category() != null ? d.category().name() : null);
                rule.put("rule_id", d.ruleId());
                rule.put("risk_score", d.riskScore());
                rules.add(rule);
            }
            payload.put("detections", rules);
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(), type, payload));
        } catch (RuntimeException e) {
            log.warn("Failed to write {} audit event: {}", type, e.getMessage());
        }
    }

    record Config(boolean enabled, String action, double threshold) {
    }

    /** The MCP injection settings, then the A2A overrides. */
    Config config(String workspaceId) {
        boolean enabled = true;
        String action = "FLAG";
        double threshold = 0.7;
        if (workspaceId != null && guardrailSettings != null) {
            var stored = guardrailSettings.findByWorkspaceId(workspaceId).orElse(null);
            if (stored != null) {
                if (stored.mcpInjectionEnabled() != null) {
                    enabled = stored.mcpInjectionEnabled();
                }
                if (valid(stored.mcpInjectionAction())) {
                    action = stored.mcpInjectionAction();
                }
                if (stored.mcpInjectionRiskThreshold() != null) {
                    threshold = stored.mcpInjectionRiskThreshold();
                }
            }
        }
        Workspace workspace = workspaceId == null || workspaces == null ? null
                : workspaces.findById(workspaceId).orElse(null);
        if (workspace != null) {
            Map<String, Object> meta = workspace.governanceSettings();
            for (String area : List.of("guardrail.mcp-injection.", "guardrail.a2a-injection.")) {
                Object e = meta.get(area + "enabled");
                if (e != null) {
                    enabled = Boolean.parseBoolean(e.toString());
                }
                Object a = meta.get(area + "action");
                if (a != null && valid(a.toString().toUpperCase(Locale.ROOT))) {
                    action = a.toString().toUpperCase(Locale.ROOT);
                }
                Object t = meta.get(area + "risk-score-threshold");
                if (t != null) {
                    try {
                        threshold = Double.parseDouble(t.toString());
                    } catch (NumberFormatException ignored) {
                        log.warn("Invalid {}risk-score-threshold for workspace {}", area, workspaceId);
                    }
                }
            }
        }
        return new Config(enabled, action, threshold);
    }

    private static boolean valid(String action) {
        return "BLOCK".equals(action) || "FLAG".equals(action) || "SANITIZE".equals(action);
    }
}

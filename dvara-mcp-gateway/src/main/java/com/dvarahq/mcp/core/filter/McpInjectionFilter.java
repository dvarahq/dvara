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
package com.dvarahq.mcp.core.filter;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.guardrail.GuardrailDetection;
import com.dvarahq.core.guardrail.GuardrailDetector;
import com.dvarahq.core.guardrail.GuardrailScanResult;
import com.dvarahq.core.id.Ids;
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * MCP filter that scans response bodies for prompt injection patterns.
 * Runs after PII args filter (600) and before audit (700).
 *
 * <p>Lets the chain execute first, then scans response body for injection patterns.
 * Per-workspace action: BLOCK (return 403), FLAG (pass + audit), SANITIZE (strip patterns + audit).</p>
 */
public class McpInjectionFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpInjectionFilter.class);

    private final GuardrailDetector guardrailDetector;
    private final AuditWriter auditWriter;
    private final WorkspaceRepository workspaceRepository;
    private final MeterRegistry meterRegistry;

    public McpInjectionFilter(GuardrailDetector guardrailDetector, AuditWriter auditWriter,
                               WorkspaceRepository workspaceRepository, MeterRegistry meterRegistry) {
        this.guardrailDetector = guardrailDetector;
        this.auditWriter = auditWriter;
        this.workspaceRepository = workspaceRepository;
        this.meterRegistry = meterRegistry;
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        if (request.getProgressListener() != null) {
            // A progress message from the server is upstream text that reaches the caller, as a result is.
            request.setProgressMessageScreen(progressScreen(request));
        }
        // Let the chain execute first
        McpResponse response = chain.doFilter(request);

        String action = null;
        try {
            WorkspaceInjectionConfig config = resolveWorkspaceConfig(request.getWorkspaceId());
            action = config.action;
            if (!config.enabled) {
                return response;
            }

            // Only scan successful responses with body
            if (response.getHttpStatus() < 200 || response.getHttpStatus() >= 300
                    || response.getBody() == null || response.getBody().isEmpty()) {
                return response;
            }

            // Scan response body for injection patterns
            List<GuardrailDetection> detections = scanResponseBody(response.getBody(),
                    request.getWorkspaceId(), config.riskScoreThreshold);

            if (detections.isEmpty()) {
                return response;
            }

            recordMetric(request.getWorkspaceId(), request.getServerId(), config.action);

            switch (config.action) {
                case "BLOCK" -> {
                    writeAuditEvent(request, "MCP_INJECTION_DETECTED", detections, "BLOCK");
                    return McpResponse.builder()
                            .httpStatus(403)
                            .errorCode("MCP_INJECTION_DETECTED")
                            .errorMessage("Response blocked: injection pattern detected ("
                                    + summarizeLabels(detections) + ")")
                            .body(Map.of("error", Map.of(
                                    "message", "Response blocked: injection pattern detected",
                                    "type", "mcp_injection_detected",
                                    "code", "mcp_injection_detected")))
                            .build();
                }
                case "FLAG" -> {
                    writeAuditEvent(request, "MCP_INJECTION_FLAGGED", detections, "FLAG");
                    return response;
                }
                case "SANITIZE" -> {
                    writeAuditEvent(request, "MCP_INJECTION_SANITIZED", detections, "SANITIZE");
                    Map<String, Object> sanitizedBody = sanitizeBody(response.getBody(), detections);
                    response.setBody(sanitizedBody);
                    return response;
                }
                default -> {
                    return response;
                }
            }
        } catch (Exception e) {
            log.error("MCP injection scanning failed for server {}: {}",
                    request.getServerId(), e.getMessage(), e);
            // A scan that could not run is not a scan that found nothing. Only FLAG, which
            // never withholds or changes the response, passes it on; BLOCK, SANITIZE and an action
            // that could not be read refuse, as the A2A plane does.
            if ("FLAG".equals(action)) {
                return response;
            }
            return McpResponse.builder()
                    .httpStatus(503)
                    .errorCode("MCP_INJECTION_SCAN_FAILED")
                    .errorMessage("Response withheld: the injection scan could not run")
                    .body(Map.of("error", Map.of(
                            "message", "Response withheld: the injection scan could not run",
                            "type", "mcp_injection_scan_failed",
                            "code", "mcp_injection_scan_failed")))
                    .build();
        }
    }

    @Override
    public int order() {
        return 650;
    }

    /** A tool call a model asks for in sampling gets this check too, as a {@code tools/call} of that tool would. */
    @Override
    public boolean checksSampledToolCalls() {
        return true;
    }

    /**
     * How a progress message from the upstream server is screened, with the workspace's injection settings, as
     * a tool result is: BLOCK removes a flagged message (the progress values still go), SANITIZE removes what was
     * found, FLAG passes it. A scan that cannot run removes the message unless the action is FLAG. The first
     * finding on a call is recorded with the event a result's finding gets, marked {@code source: progress}; later
     * ones on that call are counted only, so a server cannot flood the audit trail.
     */
    java.util.function.UnaryOperator<String> progressScreen(McpRequest request) {
        java.util.concurrent.atomic.AtomicBoolean audited = new java.util.concurrent.atomic.AtomicBoolean();
        WorkspaceInjectionConfig[] resolved = new WorkspaceInjectionConfig[1];
        return message -> {
            String action = null;
            try {
                WorkspaceInjectionConfig config = resolved[0];
                if (config == null) {
                    config = resolveWorkspaceConfig(request.getWorkspaceId());
                    resolved[0] = config;
                }
                action = config.action;
                if (!config.enabled) {
                    return message;
                }
                List<GuardrailDetection> detections = scanResponseBody(Map.of("message", message),
                        request.getWorkspaceId(), config.riskScoreThreshold);
                if (detections.isEmpty()) {
                    return message;
                }
                recordMetric(request.getWorkspaceId(), request.getServerId(), config.action);
                String eventType = switch (config.action) {
                    case "BLOCK" -> "MCP_INJECTION_DETECTED";
                    case "SANITIZE" -> "MCP_INJECTION_SANITIZED";
                    default -> "MCP_INJECTION_FLAGGED";
                };
                if (audited.compareAndSet(false, true)) {
                    writeAuditEvent(request, eventType, detections, config.action, "progress");
                }
                return switch (config.action) {
                    case "BLOCK" -> null;
                    case "SANITIZE" -> sanitizeText(message, detections);
                    default -> message;
                };
            } catch (Exception e) {
                log.warn("MCP injection scan of a progress message failed for server {}: {}",
                        request.getServerId(), e.getMessage());
                return "FLAG".equals(action) ? message : null;
            }
        };
    }

    private List<GuardrailDetection> scanResponseBody(Map<String, Object> body,
                                                        String workspaceId, double threshold) {
        List<String> texts = extractStrings(body);
        List<GuardrailDetection> allDetections = new ArrayList<>();
        for (String text : texts) {
            GuardrailScanResult result = guardrailDetector.scan(text, workspaceId);
            if (result.hasDetections()) {
                for (GuardrailDetection detection : result.detections()) {
                    if (detection.riskScore() >= threshold) {
                        allDetections.add(detection);
                    }
                }
            }
        }
        return allDetections;
    }

    @SuppressWarnings("unchecked")
    private List<String> extractStrings(Map<String, Object> map) {
        List<String> result = new ArrayList<>();
        for (Object value : map.values()) {
            if (value instanceof String s && !s.isEmpty()) {
                result.add(s);
            } else if (value instanceof Map<?, ?> nested) {
                result.addAll(extractStrings((Map<String, Object>) nested));
            } else if (value instanceof List<?> list) {
                extractStringsFromList(list, result);
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private void extractStringsFromList(List<?> list, List<String> result) {
        for (Object item : list) {
            if (item instanceof String s && !s.isEmpty()) {
                result.add(s);
            } else if (item instanceof Map<?, ?> nested) {
                result.addAll(extractStrings((Map<String, Object>) nested));
            } else if (item instanceof List<?> nestedList) {
                extractStringsFromList(nestedList, result);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> sanitizeBody(Map<String, Object> body,
                                               List<GuardrailDetection> detections) {
        Map<String, Object> sanitized = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : body.entrySet()) {
            Object value = entry.getValue();
            if (value instanceof String s) {
                sanitized.put(entry.getKey(), sanitizeText(s, detections));
            } else if (value instanceof Map<?, ?> nested) {
                sanitized.put(entry.getKey(), sanitizeBody((Map<String, Object>) nested, detections));
            } else if (value instanceof List<?> list) {
                sanitized.put(entry.getKey(), sanitizeList(list, detections));
            } else {
                sanitized.put(entry.getKey(), value);
            }
        }
        return sanitized;
    }

    @SuppressWarnings("unchecked")
    private List<Object> sanitizeList(List<?> list, List<GuardrailDetection> detections) {
        List<Object> result = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof String s) {
                result.add(sanitizeText(s, detections));
            } else if (item instanceof Map<?, ?> nested) {
                result.add(sanitizeBody((Map<String, Object>) nested, detections));
            } else if (item instanceof List<?> nestedList) {
                result.add(sanitizeList(nestedList, detections));
            } else {
                result.add(item);
            }
        }
        return result;
    }

    private String sanitizeText(String text, List<GuardrailDetection> detections) {
        String sanitized = text;
        for (GuardrailDetection detection : detections) {
            if (detection.matchedText() != null && !detection.matchedText().isEmpty()) {
                sanitized = sanitized.replace(detection.matchedText(), "[INJECTION_REMOVED]");
            }
        }
        return sanitized;
    }

    private void recordMetric(String workspaceId, String serverId, String action) {
        if (meterRegistry != null) {
            Counter.builder("gateway_mcp_injection_detections_total")
                    .description("Total MCP injection detections")
                    .tag("workspace", workspaceId != null ? workspaceId : "unknown")
                    .tag("server_id", serverId != null ? serverId : "unknown")
                    .tag("action", action)
                    .register(meterRegistry)
                    .increment();
        }
    }

    private void writeAuditEvent(McpRequest request, String eventType,
                                   List<GuardrailDetection> detections, String action) {
        writeAuditEvent(request, eventType, detections, action, null);
    }

    /** {@code source} is {@code progress} for a server's progress message; absent for a result. */
    private void writeAuditEvent(McpRequest request, String eventType,
                                   List<GuardrailDetection> detections, String action, String source) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("server_id", request.getServerId());
            if (request.getToolName() != null) {
                payload.put("tool_name", request.getToolName());
            }
            payload.put("action", action);
            payload.put("detection_count", detections.size());
            payload.put("detections", detections.stream()
                    .map(d -> Map.of(
                            "category", d.category().name(),
                            "label", d.label(),
                            "risk_score", d.riskScore(),
                            "rule_id", d.ruleId()))
                    .toList());
            payload.put("trace_id", request.getTraceId());
            if (source != null) {
                payload.put("source", source);
            }

            auditWriter.write(new AuditEvent(
                    Ids.newId(),
                    Instant.now(),
                    request.getWorkspaceId(),
                    eventType,
                    payload));
        } catch (Exception e) {
            log.warn("Failed to write {} audit event: {}", eventType, e.getMessage());
        }
    }

    private String summarizeLabels(List<GuardrailDetection> detections) {
        return detections.stream()
                .map(GuardrailDetection::label)
                .distinct()
                .collect(Collectors.joining(", "));
    }

    /** The typed guardrail store, or null to read the legacy metadata keys. */
    private com.dvarahq.core.workspace.settings.GuardrailSettingsRepository guardrailSettings;

    public void setGuardrailSettings(com.dvarahq.core.workspace.settings.GuardrailSettingsRepository guardrailSettings) {
        this.guardrailSettings = guardrailSettings;
    }

    private WorkspaceInjectionConfig resolveWorkspaceConfig(String workspaceId) {
        boolean enabled = true;
        String action = "FLAG";
        double riskScoreThreshold = 0.7;

        // Typed row first. The action set was already validated on read (BLOCK/FLAG/
        // SANITIZE only), which is the tell that it should have been validated on WRITE: an
        // unrecognised value silently became FLAG, so a workspace asking to BLOCK and misspelling it
        // got the weaker action with nothing said.
        if (workspaceId != null && guardrailSettings != null) {
            var stored = guardrailSettings.findByWorkspaceId(workspaceId).orElse(null);
            if (stored != null) {
                if (stored.mcpInjectionEnabled() != null) {
                    enabled = stored.mcpInjectionEnabled();
                }
                String storedAction = stored.mcpInjectionAction();
                if (storedAction != null && ("BLOCK".equals(storedAction)
                        || "FLAG".equals(storedAction) || "SANITIZE".equals(storedAction))) {
                    action = storedAction;
                }
                if (stored.mcpInjectionRiskThreshold() != null) {
                    riskScoreThreshold = stored.mcpInjectionRiskThreshold();
                }
                return new WorkspaceInjectionConfig(enabled, action, riskScoreThreshold);
            }
        }

        if (workspaceId != null) {
            Workspace workspace = workspaceRepository.findById(workspaceId).orElse(null);
            if (workspace != null) {
                Map<String, Object> meta = workspace.governanceSettings();

                Object mcpEnabled = meta.get("guardrail.mcp-injection.enabled");
                if (mcpEnabled != null) {
                    enabled = Boolean.parseBoolean(mcpEnabled.toString());
                }

                Object mcpAction = meta.get("guardrail.mcp-injection.action");
                if (mcpAction != null) {
                    String val = mcpAction.toString().toUpperCase();
                    if ("BLOCK".equals(val) || "FLAG".equals(val) || "SANITIZE".equals(val)) {
                        action = val;
                    }
                }

                Object threshold = meta.get("guardrail.mcp-injection.risk-score-threshold");
                if (threshold != null) {
                    try {
                        riskScoreThreshold = Double.parseDouble(threshold.toString());
                    } catch (NumberFormatException e) {
                        log.warn("Invalid guardrail.mcp-injection.risk-score-threshold for workspace {}",
                                workspaceId);
                    }
                }
            }
        }

        return new WorkspaceInjectionConfig(enabled, action, riskScoreThreshold);
    }

    private record WorkspaceInjectionConfig(boolean enabled, String action, double riskScoreThreshold) {
    }
}

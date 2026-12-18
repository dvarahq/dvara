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
import com.dvarahq.core.id.Ids;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.mcp.core.schema.McpToolSchemaDecisions;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Refuses a {@code tools/call} whose arguments carry shell, path or null-byte injection (OWASP MCP05).
 *
 * <p>The server belongs to someone else, so its own input validation and sandboxing are out of our reach.
 * What a proxy can do is not deliver an argument that has no business being delivered, for every server a
 * workspace registers. {@link CommandInjectionScanner} decides, per argument, from the tool's pinned
 * {@code inputSchema}; see it for the rules and the false-positive posture.</p>
 *
 * <p><b>Per workspace</b>, in the governance settings:</p>
 * <ul>
 *   <li>{@code guardrail.mcp-command-injection.enabled} — default {@code true}</li>
 *   <li>{@code guardrail.mcp-command-injection.action} — {@code BLOCK} (default), {@code FLAG} or {@code LOG}.
 *       BLOCK refuses with 400 {@code MCP_COMMAND_INJECTION_DETECTED} before the upstream is called; FLAG
 *       delivers and writes {@code MCP_COMMAND_INJECTION_FLAGGED}; LOG delivers and only logs and counts.</li>
 *   <li>{@code guardrail.mcp-command-injection.exempt-arguments} — {@code tool.argument} entries (a list or a
 *       comma-separated string; {@code tool.*} for every argument of a tool) that are not checked, for the
 *       free-text argument the name rules did not recognise.</li>
 * </ul>
 *
 * <p>After the input-schema check (480), so an argument is already known to be the declared shape, and
 * before policy (500) and everything that reaches the upstream. The audit payload names the argument, the
 * rule and the decoding; it never carries the argument's value, which may be a secret.</p>
 */
public class McpCommandInjectionFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpCommandInjectionFilter.class);

    public static final String DETECTED = "MCP_COMMAND_INJECTION_DETECTED";
    public static final String FLAGGED = "MCP_COMMAND_INJECTION_FLAGGED";
    public static final String SCAN_FAILED = "MCP_COMMAND_INJECTION_SCAN_FAILED";

    static final String PREFIX = "guardrail.mcp-command-injection.";

    private final AuditWriter auditWriter;
    private final WorkspaceRepository workspaceRepository;
    private final MeterRegistry meterRegistry;

    public McpCommandInjectionFilter(AuditWriter auditWriter, WorkspaceRepository workspaceRepository,
                                     MeterRegistry meterRegistry) {
        this.auditWriter = auditWriter;
        this.workspaceRepository = workspaceRepository;
        this.meterRegistry = meterRegistry;
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        if (!"tools/call".equals(request.getOperation())) {
            return chain.doFilter(request);
        }
        Config config = null;
        List<CommandInjectionScanner.Finding> findings;
        try {
            config = resolve(request.getWorkspaceId());
            if (!config.enabled) {
                return chain.doFilter(request);
            }
            Map<String, Object> schema = McpToolSchemaDecisions.toolOf(request)
                    .map(McpToolDefinition::getInputSchema).orElse(null);
            findings = CommandInjectionScanner.scan(McpToolInputSchemaFilter.arguments(request), schema,
                    exemptFor(config.exempt, request.getToolName()));
        } catch (RuntimeException e) {
            // A check that could not run is not a check that found nothing. Only FLAG and LOG, which
            // deliver either way, pass the call on.
            log.error("MCP command-injection check failed for server {} tool {}: {}", request.getServerId(),
                    request.getToolName(), e.getMessage(), e);
            if (config != null && !"BLOCK".equals(config.action)) {
                return chain.doFilter(request);
            }
            return refusal(503, SCAN_FAILED, "Request withheld: the command-injection check could not run");
        }

        if (findings.isEmpty()) {
            return chain.doFilter(request);
        }
        count(request, config.action);
        switch (config.action) {
            case "BLOCK" -> {
                audit(request, DETECTED, "BLOCK", findings);
                log.info("MCP tool call refused for command injection: server={} tool={} arguments={} trace_id={}",
                        request.getServerId(), request.getToolName(),
                        findings.stream().map(CommandInjectionScanner.Finding::argument).toList(),
                        request.getTraceId());
                return refusal(400, DETECTED, "Request blocked: argument '" + findings.getFirst().argument()
                        + "' of tool '" + request.getToolName() + "' contains " + findings.getFirst().label());
            }
            case "FLAG" -> audit(request, FLAGGED, "FLAG", findings);
            default -> log.info("MCP command-injection shape in arguments (LOG): server={} tool={} arguments={}",
                    request.getServerId(), request.getToolName(),
                    findings.stream().map(CommandInjectionScanner.Finding::argument).toList());
        }
        return chain.doFilter(request);
    }

    @Override
    public int order() {
        // After the input-schema check (480); before policy (500) and the PII argument scan (600).
        return 490;
    }

    /** A tool call a model asks for in sampling gets this check too, as a {@code tools/call} of that tool would. */
    @Override
    public boolean checksSampledToolCalls() {
        return true;
    }

    private static McpResponse refusal(int status, String code, String message) {
        return McpResponse.builder()
                .httpStatus(status)
                .errorCode(code)
                .errorMessage(message)
                .body(Map.of("error", Map.of(
                        "message", message,
                        "type", "mcp_command_injection",
                        "code", code.toLowerCase(Locale.ROOT))))
                .build();
    }

    private void count(McpRequest request, String action) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("gateway_mcp_command_injection_detections_total")
                .description("MCP tool calls whose arguments carried a command-injection shape")
                .tag("workspace", request.getWorkspaceId() != null ? request.getWorkspaceId() : "unknown")
                .tag("server_id", request.getServerId() != null ? request.getServerId() : "unknown")
                .tag("action", action)
                .register(meterRegistry)
                .increment();
    }

    private void audit(McpRequest request, String type, String action, List<CommandInjectionScanner.Finding> findings) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("server_id", request.getServerId());
            if (request.getToolName() != null) {
                payload.put("tool_name", request.getToolName());
            }
            payload.put("action", action);
            payload.put("finding_count", findings.size());
            payload.put("findings", findings.stream().map(f -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("argument", f.argument());
                m.put("sensitivity", f.sensitivity().name());
                m.put("rule_id", f.ruleId());
                m.put("label", f.label());
                if (f.via() != null) {
                    m.put("via", f.via());
                }
                return m;
            }).toList());
            payload.put("trace_id", request.getTraceId());
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(), type, payload));
        } catch (Exception e) {
            log.warn("Failed to write {} audit event: {}", type, e.getMessage());
        }
    }

    private record Config(boolean enabled, String action, Set<String> exempt) {
    }

    private Config resolve(String workspaceId) {
        boolean enabled = true;
        String action = "BLOCK";
        Set<String> exempt = Set.of();
        Workspace workspace = workspaceId != null && workspaceRepository != null
                ? workspaceRepository.findById(workspaceId).orElse(null) : null;
        if (workspace != null) {
            Map<String, Object> settings = workspace.governanceSettings();
            Object on = settings.get(PREFIX + "enabled");
            if (on != null) {
                enabled = !"false".equalsIgnoreCase(on.toString().trim())
                        && !"no".equalsIgnoreCase(on.toString().trim())
                        && !"off".equalsIgnoreCase(on.toString().trim());
            }
            Object act = settings.get(PREFIX + "action");
            if (act != null) {
                String v = act.toString().trim().toUpperCase(Locale.ROOT);
                if ("BLOCK".equals(v) || "FLAG".equals(v) || "LOG".equals(v)) {
                    action = v;
                } else {
                    // Fail toward enforcement: a misspelt action keeps BLOCK rather than becoming a weaker one.
                    log.warn("Unrecognised {}action '{}' for workspace {}; using BLOCK", PREFIX, act, workspaceId);
                }
            }
            exempt = parseList(settings.get(PREFIX + "exempt-arguments"));
        }
        return new Config(enabled, action, exempt);
    }

    private static Set<String> parseList(Object raw) {
        Set<String> out = new HashSet<>();
        if (raw instanceof Collection<?> c) {
            c.forEach(v -> addTrimmed(out, String.valueOf(v)));
        } else if (raw != null) {
            for (String part : raw.toString().split(",")) {
                addTrimmed(out, part);
            }
        }
        return out;
    }

    private static void addTrimmed(Set<String> out, String v) {
        String t = v.trim();
        if (!t.isEmpty()) {
            out.add(t);
        }
    }

    /** The argument names exempted for this tool: {@code tool.arg}, or every argument for {@code tool.*}. */
    private static Set<String> exemptFor(Set<String> entries, String tool) {
        if (entries.isEmpty() || tool == null) {
            return Set.of();
        }
        Set<String> out = new HashSet<>();
        for (String e : entries) {
            if (e.startsWith(tool + ".")) {
                out.add(e.substring(tool.length() + 1));
            }
        }
        return out;
    }
}

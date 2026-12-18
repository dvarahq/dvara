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
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpPiiTokens;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.core.pii.PiiAction;
import com.dvarahq.core.pii.PiiTokenizationUnavailableException;
import com.dvarahq.core.pii.PiiDetector;
import com.dvarahq.core.pii.PiiEntity;
import com.dvarahq.core.pii.PiiEntityType;
import com.dvarahq.core.pii.PiiScanResult;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.mcp.core.McpPiiProperties;
import com.dvarahq.core.workspace.settings.SettingsBooleans;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Personal data in the caller's arguments and in the server's answer, by the workspace's {@code pii.action}.
 *
 * <p>{@code TOKENIZE} asks the installed {@link McpPiiTokens} for reversible tokens. With none installed it is
 * {@link McpPiiTokens#UNAVAILABLE}, as on the LLM plane with no token vault: the call is refused with
 * {@code MCP_PII_TOKENIZE_UNAVAILABLE} and recorded as {@code MCP_PII_REDACT_DEGRADED}, and the server is not called.
 */
public class McpPiiArgsFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpPiiArgsFilter.class);

    private final PiiDetector piiDetector;
    private final McpPiiTokens tokens;
    private final AuditWriter auditWriter;
    private final WorkspaceRepository workspaceRepository;
    private final McpPiiProperties properties;
    private final ObservationRegistry observationRegistry;

    /**
     * @param tokens reversible tokens for {@code TOKENIZE}, and how a found entity is named;
     *               {@link McpPiiTokens#UNAVAILABLE} when null
     */
    public McpPiiArgsFilter(PiiDetector piiDetector, McpPiiTokens tokens,
                            AuditWriter auditWriter, WorkspaceRepository workspaceRepository,
                            McpPiiProperties properties, ObservationRegistry observationRegistry) {
        this.piiDetector = piiDetector;
        this.tokens = tokens != null ? tokens : McpPiiTokens.UNAVAILABLE;
        this.auditWriter = auditWriter;
        this.workspaceRepository = workspaceRepository;
        this.properties = properties;
        this.observationRegistry = observationRegistry;
        this.settingsResolver = new com.dvarahq.core.workspace.settings.PiiSettingsResolver(null, workspaceRepository);
    }

    /**
     * The typed PII store the workspace pages Data Protection page writes. Without it the filter reads the metadata
     * map alone, exactly as before; with it the typed row wins, as on the LLM plane.
     */
    private volatile com.dvarahq.core.workspace.settings.PiiSettingsResolver settingsResolver;

    public void setPiiSettings(com.dvarahq.core.workspace.settings.PiiSettingsRepository piiSettings) {
        this.settingsResolver = new com.dvarahq.core.workspace.settings.PiiSettingsResolver(piiSettings, workspaceRepository);
    }

    /** The tokens {@code TOKENIZE} asks for, and how found entities are named. */
    public McpPiiTokens tokens() {
        return tokens;
    }

    /** The operations whose request body carries the caller's data to the server, and so is scanned. */
    static final java.util.Set<String> CALLER_DATA_OPERATIONS =
            java.util.Set.of("tools/call", "prompts/get", "completion/complete");

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        try {
            WorkspacePiiConfig config = resolveWorkspaceConfig(request.getWorkspaceId());

            if (!config.enabled) {
                return chain.doFilter(request);
            }

            // Scan the caller's data: a tool call's arguments, and a prompt's arguments and a completion's
            // argument value, which reach the server the same way.
            if (CALLER_DATA_OPERATIONS.contains(request.getOperation()) && request.getBody() != null && !request.getBody().isEmpty()) {
                Observation argsObs = Observation.createNotStarted("mcp.filter.pii_args", observationRegistry);
                argsObs.start();
                try {
                    List<PiiEntity> entities = scanMap(request.getBody(), config.customPatterns);

                    if (!entities.isEmpty()) {
                        argsObs.lowCardinalityKeyValue("action", config.action.name());
                        switch (config.action) {
                            case BLOCK -> {
                                writeAuditEvent(request, "MCP_PII_DETECTED", entities, "request", config.action);
                                return McpResponse.builder()
                                        .httpStatus(400)
                                        .errorCode("MCP_PII_DETECTED")
                                        .errorMessage("Request blocked: PII detected (" + summarizeEntityTypes(entities) + ")")
                                        .body(Map.of("error", Map.of(
                                                "message", "Request blocked: PII detected (" + summarizeEntityTypes(entities) + ")",
                                                "type", "mcp_pii_detected",
                                                "code", "mcp_pii_detected")))
                                        .build();
                            }
                            case REDACT -> {
                                Map<String, Object> redactedBody = redactMap(request.getBody(),
                                        request.getWorkspaceId(), config.customPatterns, PiiAction.REDACT);
                                request.setBody(redactedBody);
                                request.setPiiAction("REDACT");
                                writeAuditEvent(request, "MCP_PII_REDACTED", entities, "request", config.action);
                            }
                            case TOKENIZE -> {
                                try {
                                    Map<String, Object> tokenizedBody = redactMap(request.getBody(),
                                            request.getWorkspaceId(), config.customPatterns, PiiAction.TOKENIZE);
                                    request.setBody(tokenizedBody);
                                    request.setPiiAction("TOKENIZE");
                                    writeAuditEvent(request, "MCP_PII_TOKENIZED", entities, "request", config.action);
                                } catch (PiiTokenizationUnavailableException e) {
                                    // The MCP plane refuses rather than serving, which is the DEFAULT
                                    // degraded action and not the whole policy: the LLM plane
                                    // also honours a workspace's pii.degraded-action=LOG opt-out, and
                                    // this plane does not offer it. Narrowing to the safe half is
                                    // deliberate — forwarding personal data to a tool because a key
                                    // was unreachable inverts what the workspace asked for at the one
                                    // moment they cannot see it happen.
                                    writeAuditEvent(request, "MCP_PII_REDACT_DEGRADED", entities, "request", config.action);
                                    return McpResponse.builder()
                                            .httpStatus(403)
                                            .errorCode("MCP_PII_TOKENIZE_UNAVAILABLE")
                                            .errorMessage("Request refused: pii.action=TOKENIZE needs a reversible "
                                                    + "token store and none is available (" + e.getMessage() + ")")
                                            .body(Map.of("error", Map.of(
                                                    "message", "Request refused: pii.action=TOKENIZE needs a "
                                                            + "reversible token store and none is available",
                                                    "type", "mcp_pii_error",
                                                    "code", "mcp_pii_tokenize_unavailable")))
                                            .build();
                                }
                            }
                            case LOG -> {
                                request.setPiiAction("LOG");
                                writeAuditEvent(request, "MCP_PII_DETECTED", entities, "request", config.action);
                            }
                        }
                    } else {
                        argsObs.lowCardinalityKeyValue("action", "none");
                    }
                } catch (Exception e) {
                    argsObs.error(e);
                    throw e;
                } finally {
                    argsObs.stop();
                }
            }

            McpResponse response = chain.doFilter(request);

            // Scan response body for PII output leaks
            if (config.scanResponses && response.getHttpStatus() >= 200 && response.getHttpStatus() < 300
                    && response.getBody() != null && !response.getBody().isEmpty()) {
                Observation respObs = Observation.createNotStarted("mcp.filter.pii_response", observationRegistry);
                respObs.start();
                try {
                    List<PiiEntity> responseEntities = scanMap(response.getBody(), config.customPatterns);

                    if (!responseEntities.isEmpty()) {
                        // Nothing on this plane set it, so pii_in_response was false in every row.
                        response.setPiiInResponse(true);
                        respObs.lowCardinalityKeyValue("action", config.action.name());
                        writeAuditEvent(request, "MCP_PII_OUTPUT_LEAK", responseEntities, "response", config.action);

                        if (config.action == PiiAction.BLOCK) {
                            // BLOCK returned the peer's successful response with the personal data
                            // in it, having just written MCP_PII_OUTPUT_LEAK about it. The
                            // strictest setting was the only one that did not act: REDACT and
                            // TOKENIZE both rewrote the body and BLOCK passed it through.
                            return McpResponse.builder()
                                    .httpStatus(403)
                                    .piiInResponse(true)
                                    .errorCode("MCP_PII_DETECTED")
                                    .errorMessage("Response blocked: PII detected ("
                                            + summarizeEntityTypes(responseEntities) + ")")
                                    .body(Map.of("error", Map.of(
                                            "message", "Response blocked: PII detected ("
                                                    + summarizeEntityTypes(responseEntities) + ")",
                                            "type", "mcp_pii_detected",
                                            "code", "mcp_pii_detected")))
                                    .build();
                        }
                        if (config.action == PiiAction.REDACT || config.action == PiiAction.TOKENIZE) {
                            // Always irreversible on the way out, matching the LLM plane: a token in a
                            // RESPONSE would be a value the caller never sent and cannot resolve.
                            Map<String, Object> redactedBody = redactMap(response.getBody(),
                                    request.getWorkspaceId(), config.customPatterns, PiiAction.REDACT);
                            response.setBody(redactedBody);
                        }
                    } else {
                        respObs.lowCardinalityKeyValue("action", "none");
                    }
                } catch (Exception e) {
                    respObs.error(e);
                    throw e;
                } finally {
                    respObs.stop();
                }
            }

            return response;
        } catch (com.dvarahq.core.exception.GatewayException e) {
            // A deliberate governance decision, raised by a filter DOWNSTREAM of this one.
            //
            // This filter is order 600 and its catch wraps chain.doFilter, so everything after it
            // passes through here on the way out: injection (650), audit-pre (700), session
            // recording (750 — SESSION_KILLED) and routing (800). Without this branch every one of
            // their refusals was converted into `500 MCP_PII_ERROR "PII scanning failed"`.
            //
            // Two harms, and the second is worse. A 403 became a 500, so a killed session read as
            // a broken gateway — the operator who hit the kill switch could not tell it had
            // worked. And it was MISLABELLED: the message named PII, sending anyone debugging it
            // into the wrong subsystem entirely.
            //
            // A GatewayException here is always someone's decision, never a scanning failure, so
            // it is re-thrown untouched and keeps its own status.
            throw e;
        } catch (Exception e) {
            log.error("PII scanning failed for MCP request to server {}: {}",
                    request.getServerId(), e.getMessage(), e);
            return McpResponse.builder()
                    .httpStatus(500)
                    .errorCode("MCP_PII_ERROR")
                    .errorMessage("PII scanning failed")
                    .body(Map.of("error", Map.of(
                            "message", "PII scanning failed",
                            "type", "mcp_error",
                            "code", "mcp_pii_error")))
                    .build();
        }
    }

    @Override
    public int order() {
        return 600;
    }

    /** A tool call a model asks for in sampling gets this check too, as a {@code tools/call} of that tool would. */
    @Override
    public boolean checksSampledToolCalls() {
        return true;
    }

    private List<PiiEntity> scanMap(Map<String, Object> map, Map<String, String> customPatterns) {
        List<StringLocation> strings = extractStrings(map, "");
        List<PiiEntity> allEntities = new ArrayList<>();
        for (StringLocation loc : strings) {
            PiiScanResult result = piiDetector.scan(loc.value, customPatterns);
            if (result.hasPii()) {
                allEntities.addAll(result.entities());
            }
        }
        return allEntities;
    }

    @SuppressWarnings("unchecked")
    private List<StringLocation> extractStrings(Map<String, Object> map, String prefix) {
        List<StringLocation> result = new ArrayList<>();
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            String path = prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey();
            Object value = entry.getValue();
            if (value instanceof String s && !s.isEmpty()) {
                result.add(new StringLocation(path, s));
            } else if (value instanceof Map<?, ?> nested) {
                result.addAll(extractStrings((Map<String, Object>) nested, path));
            } else if (value instanceof List<?> list) {
                extractStringsFromList(list, path, result);
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private void extractStringsFromList(List<?> list, String path, List<StringLocation> result) {
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (item instanceof String s && !s.isEmpty()) {
                result.add(new StringLocation(path + "[" + i + "]", s));
            } else if (item instanceof Map<?, ?> nested) {
                result.addAll(extractStrings((Map<String, Object>) nested, path + "[" + i + "]"));
            } else if (item instanceof List<?> nestedList) {
                extractStringsFromList(nestedList, path + "[" + i + "]", result);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> redactMap(Map<String, Object> map, String workspaceId, Map<String, String> customPatterns, PiiAction mode) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            Object value = entry.getValue();
            if (value instanceof String s && !s.isEmpty()) {
                PiiScanResult scan = piiDetector.scan(s, customPatterns);
                if (scan.hasPii()) {
                    result.put(entry.getKey(), redactText(s, scan.entities(), workspaceId, mode));
                } else {
                    result.put(entry.getKey(), s);
                }
            } else if (value instanceof Map<?, ?> nested) {
                result.put(entry.getKey(), redactMap((Map<String, Object>) nested, workspaceId, customPatterns, mode));
            } else if (value instanceof List<?> list) {
                result.put(entry.getKey(), redactList(list, workspaceId, customPatterns, mode));
            } else {
                result.put(entry.getKey(), value);
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private List<Object> redactList(List<?> list, String workspaceId, Map<String, String> customPatterns, PiiAction mode) {
        List<Object> result = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof String s && !s.isEmpty()) {
                PiiScanResult scan = piiDetector.scan(s, customPatterns);
                if (scan.hasPii()) {
                    result.add(redactText(s, scan.entities(), workspaceId, mode));
                } else {
                    result.add(s);
                }
            } else if (item instanceof Map<?, ?> nested) {
                result.add(redactMap((Map<String, Object>) nested, workspaceId, customPatterns, mode));
            } else if (item instanceof List<?> nestedList) {
                result.add(redactList(nestedList, workspaceId, customPatterns, mode));
            } else {
                result.add(item);
            }
        }
        return result;
    }

    /**
     * Replaces each detected value, irreversibly under REDACT and reversibly under TOKENIZE.
     *
     * <p>This used to mint a token unconditionally and was reached only from REDACT, so the MCP
     * plane's REDACT stayed reversible pseudonymisation after the LLM plane's had become
     * irreversible removal. The same word meaning two different things depending on which port the
     * caller reached is worse than either meaning alone, because a workspace sets {@code pii.action}
     * once and it governs both planes.</p>
     */
    private String redactText(String text, List<PiiEntity> entities, String workspaceId, PiiAction mode) {
        if (mode != PiiAction.TOKENIZE) {
            // Irreversible: each span becomes [REDACTED_TYPE]. Nothing is stored, so this needs no
            // key material and cannot fail.
            return piiDetector.redact(text, entities);
        }

        // The installed tokens own the token format.
        return tokens.tokenize(text, entities, workspaceId);
    }

    private void writeAuditEvent(McpRequest request, String eventType, List<PiiEntity> entities,
                                  String source, PiiAction action) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("server_id", request.getServerId());
            if (request.getToolName() != null) {
                payload.put("tool_name", request.getToolName());
            }
            payload.put("source", source);
            payload.put("entity_count", entities.size());
            payload.put("entity_types", summarizeEntityTypes(entities));
            payload.put("action", action.name());
            payload.put("trace_id", request.getTraceId());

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

    /**
     * The entity types found, for the audit record and the error message, as the installed {@link McpPiiTokens}
     * names them: with a credential detector installed, a credential is named by its class, {@code CREDENTIAL_AWS_ACCESS_KEY_ID},
     * not by the {@code CUSTOM} type it travels under. Never a value.
     */
    private String summarizeEntityTypes(List<PiiEntity> entities) {
        return entities.stream()
                .map(tokens::typeName)
                .distinct()
                .sorted()
                .collect(Collectors.joining(", "));
    }

    @SuppressWarnings("unchecked")
    private WorkspacePiiConfig resolveWorkspaceConfig(String workspaceId) {
        boolean enabled = properties.isEnabled();
        PiiAction action = properties.getDefaultAction();
        boolean scanResponses = properties.isScanResponses();
        Map<String, String> customPatterns = Map.of();

        if (workspaceId != null) {
            // Typed settings first, the metadata map second, through the resolver the LLM plane uses. The
            // map read here used Boolean.parseBoolean for pii.scan-responses, so "yes" meant no; the resolver reads
            // YAML 1.1 and an unreadable value inherits.
            com.dvarahq.core.workspace.settings.PiiSettings stored = settingsResolver.resolve(workspaceId);
            if (stored.enabled() != null) {
                enabled = stored.enabled();
            }
            if (stored.action() != null) {
                action = stored.action();
            }
            if (stored.scanResponses() != null) {
                scanResponses = stored.scanResponses();
            }
            if (stored.customPatterns() != null && !stored.customPatterns().isEmpty()) {
                customPatterns = stored.customPatterns();
            }
        }

        return new WorkspacePiiConfig(enabled, action, scanResponses, customPatterns);
    }

    private record WorkspacePiiConfig(boolean enabled, PiiAction action, boolean scanResponses,
                                    Map<String, String> customPatterns) {}

    private record StringLocation(String path, String value) {}
}

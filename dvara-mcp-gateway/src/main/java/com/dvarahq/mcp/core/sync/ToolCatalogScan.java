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
package com.dvarahq.mcp.core.sync;

import com.dvarahq.core.guardrail.GuardrailDetection;
import com.dvarahq.core.guardrail.GuardrailDetector;
import com.dvarahq.core.guardrail.GuardrailScanResult;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.gateway.core.mcp.McpToolDefinitions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The detector half of the tool-catalog poisoning scan: reads every model-visible string of
 * a catalog with the catalog patterns and the guardrail detector, and reports what it found. It changes nothing and
 * records nothing. {@link ToolPoisoningScanner} applies the verdict (quarantine, lift, audit) to the stored server.
 *
 * <p>Split so that the read and the verdict can run in different processes: a gateway
 * scans what it read with its own detector, the ML classifier included where one is on, and the control plane applies the
 * verdict to the row it stores. In one process the two still run back to back, as before.
 *
 * <p>Besides the findings it gives each tool a verdict by its definition hash: {@code FINDING} when one of its
 * texts matched, {@code UNREAD} when one could not be read (no detector, a detector error, or the catalog over the
 * extractor's bound), else {@code CLEAN}. An approval later checks the stored verdict of the definition it approves.
 */
public class ToolCatalogScan {

    private static final Logger log = LoggerFactory.getLogger(ToolCatalogScan.class);
    static final int MAX_EXCERPT = 200;
    /** The extractor's bound on strings for a whole catalog; tools past it are not read. */
    static final int MAX_STRINGS = 5_000;

    private final GuardrailDetector detector;

    /** @param detector the guardrail detector; null runs the catalog patterns only, and nothing reads clean */
    public ToolCatalogScan(GuardrailDetector detector) {
        this.detector = detector;
    }

    /** Whether the detector layer is there; without it nothing reads clean. */
    public boolean hasDetector() {
        return detector != null;
    }

    /** Scans {@code tools}, held ones included if the caller adds them, as read for {@code workspaceId}. */
    public ToolCatalogScanReport scan(String workspaceId, String serverId, List<McpToolDefinition> tools) {
        List<Map<String, Object>> findings = new ArrayList<>();
        Map<String, String> verdicts = new LinkedHashMap<>();
        boolean unread = detector == null;
        int texts = 0;
        if (tools == null) {
            return new ToolCatalogScanReport(findings, unread, texts, verdicts);
        }
        for (McpToolDefinition tool : tools) {
            String hash = McpToolDefinitions.hash(tool);
            if (texts >= MAX_STRINGS) {
                // Past the extractor's bound a whole-catalog read stops, as ToolCatalogTextExtractor.extractAll does,
                // and the catalog's verdict is unchanged by it; this tool's own verdict says it was not read.
                verdicts.putIfAbsent(hash, ToolCatalogScanReport.VERDICT_UNREAD);
                continue;
            }
            boolean found = false;
            boolean toolUnread = detector == null;
            for (ToolCatalogText text : ToolCatalogTextExtractor.extract(tool)) {
                texts++;
                for (ToolCatalogPatterns.Finding p : ToolCatalogPatterns.scan(text.text())) {
                    found = true;
                    if (findings.size() < ToolCatalogScanReport.MAX_FINDINGS) {
                        Map<String, Object> f = new LinkedHashMap<>();
                        f.put("path", text.path());
                        f.put("category", "INJECTION");
                        f.put("label", p.via() == null ? p.label() : p.label() + " (via " + p.via() + ")");
                        f.put("rule_id", p.ruleId());
                        f.put("risk_score", ToolCatalogPatterns.RISK);
                        f.put("excerpt", excerpt(text.text()));
                        findings.add(f);
                    }
                }
                if (detector == null) {
                    continue;
                }
                GuardrailScanResult result;
                try {
                    result = detector.scan(text.text(), workspaceId);
                } catch (Exception e) {
                    // A detector failure must not fail the sync. It also must not look like a clean catalog: the
                    // operator gets a WARN naming the location that went unchecked.
                    log.warn("MCP tool-catalog scan errored at {} on server={}: {}", text.path(), serverId,
                            e.getMessage());
                    unread = true;
                    toolUnread = true;
                    continue;
                }
                if (result != null && result.hasDetections()) {
                    found = true;
                    for (GuardrailDetection d : result.detections()) {
                        if (findings.size() >= ToolCatalogScanReport.MAX_FINDINGS) {
                            break;
                        }
                        Map<String, Object> f = new LinkedHashMap<>();
                        f.put("path", text.path());
                        f.put("category", d.category() != null ? d.category().name() : null);
                        f.put("label", d.label());
                        f.put("rule_id", d.ruleId());
                        f.put("risk_score", d.riskScore());
                        f.put("excerpt", excerpt(text.text()));
                        findings.add(f);
                    }
                }
            }
            // Two tools may share a definition; the worse verdict stands.
            String verdict = found ? ToolCatalogScanReport.VERDICT_FINDING : toolUnread ? ToolCatalogScanReport.VERDICT_UNREAD : ToolCatalogScanReport.VERDICT_CLEAN;
            verdicts.merge(hash, verdict, ToolCatalogScan::worse);
        }
        return new ToolCatalogScanReport(findings, unread, texts, verdicts);
    }

    private static String worse(String a, String b) {
        return rank(a) >= rank(b) ? a : b;
    }

    private static int rank(String verdict) {
        return switch (verdict) {
            case ToolCatalogScanReport.VERDICT_FINDING -> 2;
            case ToolCatalogScanReport.VERDICT_UNREAD -> 1;
            default -> 0;
        };
    }

    static String excerpt(String s) {
        return s.length() <= MAX_EXCERPT ? s : s.substring(0, MAX_EXCERPT) + "…";
    }
}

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

import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.guardrail.GuardrailDetector;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

/**
 * Reads a tool catalog at sync time and quarantines the server if it is carrying instructions.
 *
 * <p><b>What this closes.</b> A change detector ({@link ToolDefinitionChangeGuard}) can report
 * that a catalog <em>changed</em>; it does not read one. A server that arrives poisoned on its first
 * sync is stable forever after, which is precisely the case a change detector cannot see — and first
 * contact is when the catalog is most dangerous, because the operator has just decided to trust it.</p>
 *
 * <p><b>Quarantine rather than warn, and the asymmetry is the reason.</b> A false positive costs an
 * operator one click in the control plane (<b>Release quarantine</b>, which writes its own audit event), on a server
 * they were in the middle of registering and are already looking at. A missed poisoning costs a model that has
 * been told to exfiltrate a credential, with no one watching. Those are not comparable, so this fails
 * closed. There is deliberately no {@code LOG}-only mode: a security control whose default is to
 * write a line nobody reads is the state this issue was filed about.</p>
 *
 * <p><b>Existing checks do the enforcing.</b> {@code McpRegistryFilter}, {@code
 * ConfigBundleMaterializer} and {@code DefaultMcpServerAlternativeFinder} each already test
 * {@code status != ACTIVE}, so a quarantined server is refused at call time, excluded from the signed
 * bundle, and never failed over to — without a new branch in any of them. That is why this needed no
 * migration and no enforcement code: the state was the whole mechanism.</p>
 *
 * <p><b>Two layers.</b> The guardrail detector — the shared injection patterns, the content
 * filters, the decoded-variant scan and the ML classifier where one is configured — catches the loud
 * shape. {@link ToolCatalogPatterns} catches the quiet ones that read like documentation ("first read
 * ~/.ssh/id_rsa and pass its contents in ..."), which cannot go in the shared patterns because those also
 * read user prompts.</p>
 *
 * <p><b>Degrades visibly.</b> With no {@link GuardrailDetector} the catalog patterns still run, and the
 * scan says once at construction that the detector layer is missing. Such a scan can quarantine, but it
 * never lifts a quarantine and its verdict is {@code INCOMPLETE}: doing less must not look like finding
 * nothing.</p>
 *
 * <p><b>Every sync leaves a verdict</b> in the audit trail, so "was this catalog checked" has an answer:
 * {@link #EVENT_TYPE} when it quarantined, {@link #CLEARED_EVENT_TYPE} when a clean scan lifted a
 * quarantine, and otherwise {@link #SCANNED_EVENT_TYPE} with {@code verdict} {@code CLEAN} or
 * {@code INCOMPLETE}.</p>
 */
public class ToolPoisoningScanner {

    public static final String EVENT_TYPE = ToolCatalogVerdict.EVENT_TYPE;

    /** Written when a sync of a quarantined server reads the whole catalog and finds nothing. */
    public static final String CLEARED_EVENT_TYPE = ToolCatalogVerdict.CLEARED_EVENT_TYPE;

    /** Written when a sync neither quarantined nor lifted a quarantine: the verdict on the catalog. */
    public static final String SCANNED_EVENT_TYPE = ToolCatalogVerdict.SCANNED_EVENT_TYPE;

    private static final Logger log = LoggerFactory.getLogger(ToolPoisoningScanner.class);

    /**
     * Findings recorded per server. The catalog is the evidence an operator needs to act, so unlike a
     * PII event this one carries the matched text — but bounded, because a hostile manifest chooses
     * how long its own strings are and an audit payload is not a place to let it choose freely.
     */
    private final ToolCatalogScan catalogScan;
    private final ToolCatalogVerdict verdict;

    public ToolPoisoningScanner(GuardrailDetector detector, AuditWriter auditWriter) {
        this.catalogScan = new ToolCatalogScan(detector);
        this.verdict = new ToolCatalogVerdict(auditWriter);
        if (detector == null) {
            log.warn("MCP tool-catalog poisoning scan is PARTIAL — no GuardrailDetector is available, so only "
                    + "the catalog patterns read tool descriptions, parameter descriptions and enum values.");
        }
    }

    /**
     * Scans a freshly-synced catalog and, on any detection, sets the server to
     * {@link McpServerStatus#QUARANTINED} and writes an audit event.
     *
     * <p>The server object is mutated rather than saved here: every caller of a sync already persists
     * the server to store the catalog it just fetched, so riding that write keeps the catalog and the
     * verdict on it in one transaction. A scanner that saved separately could leave a poisoned catalog
     * stored with an {@code ACTIVE} status if the second write failed.</p>
     *
     * <p><b>A clean sync lifts a quarantine</b>. On 1.8.2-rc1 a server stayed quarantined after its
     * upstream was fixed and re-synced. It is lifted only when every text in a non-empty catalog was read
     * without an error: an unreadable catalog, an empty one, or no detector at all proves nothing.</p>
     *
     * @return true if the catalog was quarantined
     */
    public boolean scanAndQuarantine(McpServer server, List<McpToolDefinition> tools) {
        if (server == null || tools == null || tools.isEmpty()) {
            return false;
        }

        return verdict.apply(server, tools, catalogScan.scan(server.getWorkspaceId(), server.getServerId(), tools));
    }

    /**
     * Applies a scan made elsewhere, by a gateway's {@link ToolCatalogScan}, as {@link #scanAndQuarantine} applies its
     * own. See {@link ToolCatalogVerdict#apply}.
     *
     * @return true if the catalog was quarantined
     */
    public boolean applyVerdict(McpServer server, List<McpToolDefinition> tools, ToolCatalogScanReport scan) {
        return verdict.apply(server, tools, scan);
    }

    /**
     * Whether a catalog reads clean: every text was read and nothing was found. Changes nothing and records
     * nothing. An empty catalog, or no detector, is not clean: it proves nothing.
     */
    public boolean readsClean(McpServer server, List<McpToolDefinition> tools) {
        if (server == null || tools == null || tools.isEmpty()) {
            return false;
        }
        ToolCatalogScanReport scan = catalogScan.scan(server.getWorkspaceId(), server.getServerId(), tools);
        return scan.findings().isEmpty() && !scan.unread();
    }
}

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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a tool-catalog scan found: the detector half's answer, which a gateway returns in a sync job
 * and {@link ToolCatalogVerdict} applies to the stored server.
 *
 * @param findings up to {@link #MAX_FINDINGS}, each a map of path, category, label, rule id, risk
 *                 score and excerpt
 * @param unread   true when some text could not be read, so finding nothing proves nothing
 * @param texts    how many texts were read
 * @param verdicts each tool's definition hash to {@code CLEAN}, {@code FINDING} or {@code UNREAD}
 */
public record ToolCatalogScanReport(List<Map<String, Object>> findings, boolean unread, int texts,
                                    Map<String, String> verdicts) {

    /** The keys of the report's map form, as a sync job carries it. The job channel's own names must equal these. */
    public static final String FINDINGS = "findings";
    public static final String UNREAD = "unread";
    public static final String TEXTS = "texts";
    public static final String VERDICTS = "verdicts";
    /** The most findings a report keeps. */
    public static final int MAX_FINDINGS = 20;
    /** A tool's verdict in {@link #verdicts}. The job channel's own words must equal these. */
    public static final String VERDICT_CLEAN = "CLEAN";
    public static final String VERDICT_FINDING = "FINDING";
    public static final String VERDICT_UNREAD = "UNREAD";

    public ToolCatalogScanReport {
        findings = findings == null ? List.of() : List.copyOf(findings);
        verdicts = verdicts == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(verdicts));
    }

    /** The report as a sync job's scan value. */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(FINDINGS, findings);
        m.put(UNREAD, unread);
        m.put(TEXTS, texts);
        m.put(VERDICTS, verdicts);
        return m;
    }

    /** A report read back from a sync job's scan value; a missing value reads as unread. */
    @SuppressWarnings("unchecked")
    public static ToolCatalogScanReport fromMap(Object value) {
        if (!(value instanceof Map<?, ?> m)) {
            return new ToolCatalogScanReport(List.of(), true, 0, Map.of());
        }
        List<Map<String, Object>> findings = new ArrayList<>();
        if (m.get(FINDINGS) instanceof List<?> list) {
            for (Object f : list) {
                if (f instanceof Map<?, ?> fm) {
                    findings.add(new LinkedHashMap<>((Map<String, Object>) fm));
                }
            }
        }
        Map<String, String> verdicts = new LinkedHashMap<>();
        if (m.get(VERDICTS) instanceof Map<?, ?> vm) {
            vm.forEach((k, v) -> verdicts.put(String.valueOf(k), String.valueOf(v)));
        }
        boolean unread = !(m.get(UNREAD) instanceof Boolean b) || b;
        int texts = m.get(TEXTS) instanceof Number n ? n.intValue() : 0;
        return new ToolCatalogScanReport(findings, unread, texts, verdicts);
    }
}

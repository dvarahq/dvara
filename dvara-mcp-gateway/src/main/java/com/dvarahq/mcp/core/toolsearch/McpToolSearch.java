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
package com.dvarahq.mcp.core.toolsearch;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.workspace.Workspace;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.cache.EmbeddingService;
import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import com.dvarahq.gateway.core.mcp.McpToolDefinitions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tool search and relevance filtering on the MCP plane.
 *
 * <p>An agent connected to many servers gets every tool definition in its context. Past a few dozen tools its choice
 * gets worse and each turn costs more. With a workspace's {@value McpToolSearchSettings#MODE_KEY} on, the gateway
 * offers a synthetic tool, {@value #TOOL_NAME}: the agent describes its task and gets back the definitions of the
 * tools that match it best. In {@code filter} mode {@code tools/list} itself offers only the best matches for the
 * session's task.</p>
 *
 * <p><b>Three rules hold everywhere.</b></p>
 * <ol>
 *   <li><b>Only what the caller is already offered is ranked.</b> The candidates are the tools {@code tools/list}
 *       would give this caller: ACTIVE servers, the virtual server's allow-list, the caller's token, allowed users and
 *       policy, MCP Apps visibility, and the injection scan. Ranking can drop a tool from that list; it can never add
 *       one.</li>
 *   <li><b>Ranking changes what is offered, never what may be called.</b> A {@code tools/call} is governed exactly as
 *       before; a tool that a filtered list left out is still callable by name.</li>
 *   <li><b>Only a definition that passes its integrity check is ranked</b> ({@link #indexable}). A tool whose stored
 *       description or schemas no longer match its pinned hash is never indexed, so a tampered description
 *       cannot be found by search or win a place in a filtered list.</li>
 * </ol>
 *
 * <p><b>Rankers.</b> When the gateway has an in-process embedder whose vectors carry meaning
 * ({@link EmbeddingService#supportsSemanticSimilarity()}, the ONNX model), tools are ranked by cosine similarity, and
 * each tool's vector is kept by its pinned hash so it is computed once. Otherwise, and whenever
 * {@code dvara.mcp-gateway.tool-search.ranker} is {@code keyword}, BM25 over names and descriptions
 * ({@link KeywordToolRanker}). Nothing leaves the gateway: there is no provider call.</p>
 *
 * <p><b>The session's task.</b> A {@code tools/list} names it in {@code _meta["dvara/task"]}. Without one, the last
 * {@value #TOOL_NAME} query of the session ({@code X-Session-Id}) is used, kept on this pod for
 * {@link #SESSION_TTL}. Without either a filtered list is not narrowed.</p>
 *
 * <p><b>Audit.</b> Each search, and each {@code tools/list} that ranking narrowed, is recorded as
 * {@value #OFFERED_EVENT}: counts and tool names, never a definition or the task's text. Calls are recorded as before
 * ({@code MCP_TOOL_INTENT}), with the same {@code session_id}, so what was offered can be set beside what was
 * called.</p>
 */
public class McpToolSearch {

    private static final Logger log = LoggerFactory.getLogger(McpToolSearch.class);

    /** The synthetic tool's name. It has no {@code __}, so it can never be a server's namespaced tool. */
    public static final String TOOL_NAME = "search_tools";
    /** The audit event of a search, and of a {@code tools/list} that ranking narrowed. */
    public static final String OFFERED_EVENT = "MCP_TOOLS_OFFERED";
    /** The {@code _meta} key a {@code tools/list} names the session's task in. */
    public static final String TASK_META = "dvara/task";
    /** The longest query or task read; the rest is ignored. */
    public static final int MAX_QUERY_CHARS = 1000;
    /** How long a session's last query is kept on this pod. */
    public static final Duration SESSION_TTL = Duration.ofMinutes(30);
    static final int MAX_SESSIONS = 10_000;
    static final int MAX_VECTORS = 20_000;
    /** At most this many names of tools left out by the integrity check are recorded. */
    static final int MAX_RECORDED_NOT_INDEXED = 20;

    public static final String RANKER_KEYWORD = "keyword";
    public static final String RANKER_EMBEDDING = "embedding";

    /** One tool the caller is offered: its name as listed, and the stored definition in force. */
    public record Candidate(String name, McpToolDefinition definition) {
    }

    /**
     * What a ranking gave: the indexes of the candidates kept, best first; the ranker that ranked them; how many
     * candidates were indexed; and the names of those the integrity check left out.
     */
    public record Ranking(List<Integer> order, String ranker, int indexed, List<String> notIndexed) {
    }

    private final WorkspaceRepository workspaces;
    private final EmbeddingService embeddings;
    private final AuditWriter auditWriter;
    private final Clock clock;
    private final Map<String, float[]> vectors = boundedMap(MAX_VECTORS);
    private final Map<String, SessionTask> sessions = boundedMap(MAX_SESSIONS);

    private record SessionTask(String task, Instant at) {
    }

    /**
     * @param embeddings the in-process embedder, or null; used only when it is semantic and {@code ranker} is not
     *                   {@value #RANKER_KEYWORD}
     * @param ranker     {@code auto} (also null) or {@value #RANKER_KEYWORD}
     */
    public McpToolSearch(WorkspaceRepository workspaces, EmbeddingService embeddings, String ranker,
                         AuditWriter auditWriter, Clock clock) {
        this.workspaces = workspaces;
        this.embeddings = embeddings != null && embeddings.isAvailable() && embeddings.supportsSemanticSimilarity()
                && !RANKER_KEYWORD.equalsIgnoreCase(ranker != null ? ranker.trim() : "") ? embeddings : null;
        this.auditWriter = auditWriter;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    /** The ranker this gateway uses. */
    public String ranker() {
        return embeddings != null ? RANKER_EMBEDDING : RANKER_KEYWORD;
    }

    /** A workspace's settings; empty when it is unknown or cannot be read (so the feature is off). */
    public Map<String, Object> settings(String workspaceId) {
        if (workspaces == null || workspaceId == null) {
            return Map.of();
        }
        try {
            return workspaces.findById(workspaceId).map(Workspace::governanceSettings).orElse(Map.of());
        } catch (RuntimeException e) {
            log.warn("Could not read the tool search settings of workspace {}: {}", workspaceId, e.toString());
            return Map.of();
        }
    }

    /**
     * Whether a stored definition may be indexed: its description and schemas still hash to the pin taken when it was
     * approved. A catalog synced before pinning carries no pin and is indexed as it is.
     */
    public static boolean indexable(McpToolDefinition definition) {
        if (definition == null) {
            return false;
        }
        String pinned = definition.getDefinitionHash();
        return pinned == null || pinned.equals(McpToolDefinitions.hash(definition));
    }

    /** Ranks the candidates against a query and keeps at most {@code k}. */
    public Ranking rank(List<Candidate> candidates, String query, int k) {
        List<Integer> indexed = new ArrayList<>();
        List<String> notIndexed = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            if (indexable(candidates.get(i).definition())) {
                indexed.add(i);
            } else {
                notIndexed.add(candidates.get(i).name());
            }
        }
        if (!notIndexed.isEmpty()) {
            log.warn("Tool search: {} tool(s) not indexed, their definition does not match its pin: {}",
                    notIndexed.size(), notIndexed.subList(0, Math.min(notIndexed.size(), MAX_RECORDED_NOT_INDEXED)));
        }
        String text = clip(query);
        List<Integer> order = List.of();
        String used = RANKER_KEYWORD;
        if (text != null && !indexed.isEmpty()) {
            if (embeddings != null) {
                try {
                    order = byEmbedding(candidates, indexed, text, k);
                    used = RANKER_EMBEDDING;
                } catch (RuntimeException e) {
                    log.warn("Tool search: the embedder failed ({}); ranking by keyword", e.toString());
                    order = byKeyword(candidates, indexed, text, k);
                }
            } else {
                order = byKeyword(candidates, indexed, text, k);
            }
        }
        return new Ranking(order, used, indexed.size(), notIndexed);
    }

    private static List<Integer> byKeyword(List<Candidate> candidates, List<Integer> indexed, String query, int k) {
        List<String> documents = new ArrayList<>(indexed.size());
        for (int i : indexed) {
            documents.add(document(candidates.get(i)));
        }
        List<Integer> order = new ArrayList<>();
        for (int position : KeywordToolRanker.rank(documents, query, k)) {
            order.add(indexed.get(position));
        }
        return order;
    }

    private List<Integer> byEmbedding(List<Candidate> candidates, List<Integer> indexed, String query, int k) {
        float[] q = embeddings.embed(query);
        List<double[]> scored = new ArrayList<>();
        for (int i : indexed) {
            Candidate c = candidates.get(i);
            String key = c.name() + "\u0000" + McpToolDefinitions.pinned(c.definition());
            float[] v;
            synchronized (vectors) {
                v = vectors.get(key);
            }
            if (v == null) {
                v = embeddings.embed(document(c));
                synchronized (vectors) {
                    vectors.put(key, v);
                }
            }
            scored.add(new double[] {cosine(q, v), i});
        }
        scored.sort(Comparator.<double[]>comparingDouble(s -> -s[0]).thenComparingDouble(s -> s[1]));
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < scored.size() && order.size() < k; i++) {
            order.add((int) scored.get(i)[1]);
        }
        return order;
    }

    /** What a tool is indexed on: its listed name and its description. */
    static String document(Candidate c) {
        String description = c.definition().getDescription();
        return c.name() + " " + (description != null ? description : "");
    }

    static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) {
            return 0;
        }
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        return na == 0 || nb == 0 ? 0 : dot / (Math.sqrt(na) * Math.sqrt(nb));
    }

    /** Keeps a session's last query, so a later {@code tools/list} in it can be filtered for that task. */
    public void remember(String workspaceId, String sessionId, String query) {
        String text = clip(query);
        if (workspaceId == null || sessionId == null || sessionId.isBlank() || text == null) {
            return;
        }
        synchronized (sessions) {
            sessions.put(workspaceId + "\u0000" + sessionId, new SessionTask(text, clock.instant()));
        }
    }

    /** A session's last query, or null when there is none or it is older than {@link #SESSION_TTL}. */
    public String sessionTask(String workspaceId, String sessionId) {
        if (workspaceId == null || sessionId == null || sessionId.isBlank()) {
            return null;
        }
        SessionTask task;
        synchronized (sessions) {
            task = sessions.get(workspaceId + "\u0000" + sessionId);
        }
        return task != null && task.at().plus(SESSION_TTL).isAfter(clock.instant()) ? task.task() : null;
    }

    /** A query as the search reads it: trimmed, at most {@value #MAX_QUERY_CHARS} characters; null when blank. */
    public static String clip(String query) {
        if (query == null || query.isBlank()) {
            return null;
        }
        String trimmed = query.trim();
        return trimmed.length() > MAX_QUERY_CHARS ? trimmed.substring(0, MAX_QUERY_CHARS) : trimmed;
    }

    /** What one offer was, for {@link #recordOffer}. */
    public record Offer(String workspaceId, String source, McpToolSearchSettings.Mode mode, String taskSource,
                        int taskChars, int entitled, Ranking ranking, List<String> offered, String virtualServer,
                        String sessionId, String traceId) {
    }

    /** Records {@value #OFFERED_EVENT}. A failed write never fails the request. */
    public void recordOffer(Offer offer) {
        if (auditWriter == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("surface", "native");
        payload.put("source", offer.source());
        payload.put("mode", offer.mode().value());
        payload.put("ranker", offer.ranking().ranker());
        if (offer.taskSource() != null) {
            payload.put("task_source", offer.taskSource());
        }
        payload.put("task_chars", offer.taskChars());
        payload.put("tools_entitled", offer.entitled());
        payload.put("tools_indexed", offer.ranking().indexed());
        payload.put("tools_offered", offer.offered().size());
        payload.put("tools_offered_names", List.copyOf(offer.offered()));
        List<String> notIndexed = offer.ranking().notIndexed();
        if (!notIndexed.isEmpty()) {
            payload.put("tools_not_indexed", notIndexed.size());
            payload.put("tools_not_indexed_names",
                    List.copyOf(notIndexed.subList(0, Math.min(notIndexed.size(), MAX_RECORDED_NOT_INDEXED))));
        }
        putIfPresent(payload, "virtual_server", offer.virtualServer());
        putIfPresent(payload, "session_id", offer.sessionId());
        putIfPresent(payload, "trace_id", offer.traceId());
        try {
            auditWriter.write(new AuditEvent(com.dvarahq.core.id.Ids.newId(), clock.instant(), offer.workspaceId(),
                    OFFERED_EVENT, payload));
        } catch (RuntimeException e) {
            log.warn("Could not record {} for workspace {}: {}", OFFERED_EVENT, offer.workspaceId(), e.toString());
        }
    }

    private static void putIfPresent(Map<String, Object> payload, String key, String value) {
        if (value != null && !value.isBlank()) {
            payload.put(key, value);
        }
    }

    /** The {@code dvara/task} a request's {@code _meta} names, or null. */
    public static String metaTask(Object params) {
        if (params instanceof Map<?, ?> p && p.get("_meta") instanceof Map<?, ?> meta
                && meta.get(TASK_META) instanceof String task) {
            return clip(task);
        }
        return null;
    }

    /** The synthetic tool as {@code tools/list} shows it, its {@code limit} capped at {@code topK}. */
    public static Map<String, Object> inputSchema(int topK) {
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("type", "string");
        query.put("description", "What you want to do, in a few words or a sentence.");
        query.put("minLength", 1);
        query.put("maxLength", MAX_QUERY_CHARS);
        Map<String, Object> limit = new LinkedHashMap<>();
        limit.put("type", "integer");
        limit.put("description", "How many tools to return at most.");
        limit.put("minimum", 1);
        limit.put("maximum", topK);
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("query", query);
        properties.put("limit", limit);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("query"));
        schema.put("additionalProperties", false);
        return schema;
    }

    /** The synthetic tool's output schema: the matching tools, each a tool definition as {@code tools/list} gives. */
    public static Map<String, Object> outputSchema() {
        Map<String, Object> tools = new LinkedHashMap<>();
        tools.put("type", "array");
        tools.put("items", Map.of("type", "object"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of("tools", tools));
        schema.put("required", List.of("tools"));
        return schema;
    }

    public static final String DESCRIPTION = "Search the tools you can use through this gateway. Describe your task; "
            + "the answer lists the tools that match it best, best first, each with its full definition. Then call "
            + "a tool by its name. Use this when the tool you need is not in your tool list.";

    /** Reads {@code limit}: a whole number from 1 to {@code topK}; {@code topK} when absent; -1 when invalid. */
    public static int limit(Object value, int topK) {
        if (value == null) {
            return topK;
        }
        if (value instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())
                && n.intValue() >= 1 && n.intValue() <= topK) {
            return n.intValue();
        }
        return -1;
    }

    private static <V> Map<String, V> boundedMap(int max) {
        return new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, V> eldest) {
                return size() > max;
            }
        };
    }
}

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
package com.dvarahq.mcp.server.web;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.id.Ids;
import com.dvarahq.mcp.core.McpDiscovery;
import com.dvarahq.mcp.core.McpGatewayProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@code subscriptions/listen} on {@code /mcp}, MCP 2026-07-28.
 *
 * <p>The revision replaced {@code resources/subscribe} and the HTTP GET stream with one long-lived request: the client
 * names the change notifications it wants, the server acknowledges the subset it will honour, and the answer stays
 * open as an event stream. The gateway keeps nothing between requests, so the stream's state lives in the one request
 * that holds it, on one pod.
 *
 * <p><b>Tool-list changes.</b> The stream compares the tool list {@code tools/list} would give this caller (its
 * workspace, its virtual server, active servers only, poisoned descriptions dropped, approval marks) every
 * {@code poll-interval}, and sends {@code notifications/tools/list_changed} when it differs.
 *
 * <p><b>Prompt-list, resource-list and resource changes.</b> These live on the upstream servers. The gateway
 * does not hold a connection to each one; the stream re-reads, as its caller, what {@code prompts/list},
 * {@code resources/list} and {@code resources/read} would give it, every {@code upstream-poll-interval}, through the
 * same governed chain, and sends {@code notifications/prompts/list_changed}, {@code notifications/resources/list_changed}
 * or {@code notifications/resources/updated} when the digest differs. So a notification is filtered exactly as the
 * list or read it describes, and a caller never hears of what it cannot see. Streams of one caller on one pod share
 * each read ({@link McpUpstreamReads}). {@code promptsListChanged} and {@code resourcesListChanged} are acknowledged
 * when one of the caller's servers answers that list; each URI of {@code resourceSubscriptions} when the caller can
 * read it now, at most {@code max-resource-subscriptions}. The rest is left out of the acknowledgment, as the
 * specification allows ("Notification types the server does not support are omitted").
 *
 * <p><b>Task status.</b> {@code taskIds} are honoured for a caller that declared the Tasks extension
 * ({@code io.modelcontextprotocol/tasks}), was granted it, and whose key covers {@code mcp:call}. Each id is polled
 * once through the governed chain before the acknowledgment: only the tasks that answer (the caller created them,
 * and they are live) are acknowledged. The stream then sends their current state, and polls them every
 * {@code poll-interval}, sending {@code notifications/tasks} when a status changes, until each one ends. Each poll is
 * a governed {@code tasks/get}, counted as the caller's own would be. At most {@value #MAX_TASKS} tasks per stream.
 *
 * <p><b>Governance.</b> The stream is a read, like {@code tools/list}: the key was authenticated, its workspace found
 * not suspended and its scopes found to cover {@code mcp:read} before the request reached here. Every poll checks the
 * credential and the workspace again, so a revoked key, an expired token or a suspended workspace ends the stream
 * with an error. Streams are bounded per pod, per workspace and in time, and each opening, refusal and end is audited.
 */
public class McpSubscriptions {

    private static final Logger log = LoggerFactory.getLogger(McpSubscriptions.class);

    public static final String METHOD = "subscriptions/listen";
    public static final String ACKNOWLEDGED = "notifications/subscriptions/acknowledged";
    public static final String TOOLS_LIST_CHANGED = "notifications/tools/list_changed";
    /** The upstream list and resource changes. */
    public static final String PROMPTS_LIST_CHANGED = "notifications/prompts/list_changed";
    public static final String RESOURCES_LIST_CHANGED = "notifications/resources/list_changed";
    public static final String RESOURCES_UPDATED = "notifications/resources/updated";
    /** The item key of a subscribed resource in {@link McpUpstreamReads}, before its URI. */
    private static final String READ_ITEM = McpSchema.METHOD_RESOURCES_READ + " ";
    /** The Tasks extension's status notification. */
    public static final String TASKS = "notifications/tasks";
    /** The most tasks one stream watches. */
    static final int MAX_TASKS = 16;
    public static final String SUBSCRIPTION_ID_META = "io.modelcontextprotocol/subscriptionId";

    public static final String OPENED_EVENT = "MCP_SUBSCRIPTION_OPENED";
    public static final String CLOSED_EVENT = "MCP_SUBSCRIPTION_CLOSED";
    public static final String REFUSED_EVENT = "MCP_SUBSCRIPTION_REFUSED";

    /** The filter fields MCP 2026-07-28 defines, in its order, and the Tasks extension's taskIds. */
    static final List<String> FILTER_FIELDS = List.of("toolsListChanged", "promptsListChanged",
            "resourcesListChanged", "resourceSubscriptions", "taskIds");

    /**
     * Checks the caller again during a stream. Returns {@code null} while it may still read, else the
     * {@code dvara_code} that ends the stream ({@code MCP_AUTH_REVOKED}, {@code MCP_AUTH_EXPIRED}, {@code MCP_WORKSPACE_SUSPENDED}).
     */
    @FunctionalInterface
    public interface CallerCheck {
        String refusal(String rawCredential, String workspaceId);
    }

    /** Why a stream ended, as recorded. A fixed set, so the metric has few series. */
    enum EndReason {
        CLIENT_CLOSED("client_closed"), MAX_LIFETIME("max_lifetime"), CREDENTIAL_REFUSED("credential_refused"),
        WORKSPACE_SUSPENDED("workspace_suspended"), SHUTDOWN("shutdown"), ERROR("error");

        final String label;

        EndReason(String label) {
            this.label = label;
        }
    }

    private final DvaraNativeMcpHandler handler;
    private final McpJsonMapper json;
    private final McpGatewayProperties.Subscriptions properties;
    private final CallerCheck callerCheck;
    private final AuditWriter auditWriter;
    private final MeterRegistry meterRegistry;

    private final AtomicInteger open = new AtomicInteger();
    private final ConcurrentHashMap<String, AtomicInteger> openByWorkspace = new ConcurrentHashMap<>();
    /** Counted down once, when the pod stops: every stream then ends with its completion result. */
    private final CountDownLatch shutdown = new CountDownLatch(1);
    /** The upstream reads of this pod's streams, shared by the streams of one caller. */
    private final McpUpstreamReads upstreamReads;

    public McpSubscriptions(DvaraNativeMcpHandler handler, McpJsonMapper json,
                            McpGatewayProperties.Subscriptions properties, CallerCheck callerCheck,
                            AuditWriter auditWriter, MeterRegistry meterRegistry) {
        this(handler, json, properties, callerCheck, auditWriter, meterRegistry, new McpUpstreamReads());
    }

    McpSubscriptions(DvaraNativeMcpHandler handler, McpJsonMapper json, McpGatewayProperties.Subscriptions properties,
                     CallerCheck callerCheck, AuditWriter auditWriter, MeterRegistry meterRegistry,
                     McpUpstreamReads upstreamReads) {
        this.upstreamReads = upstreamReads;
        this.handler = handler;
        this.json = json;
        this.properties = properties;
        this.callerCheck = callerCheck;
        this.auditWriter = auditWriter;
        this.meterRegistry = meterRegistry;
        if (meterRegistry != null) {
            Gauge.builder("mcp_subscription_streams_open", open, AtomicInteger::get)
                    .description("subscriptions/listen streams open on this pod (MCP 2026-07-28)")
                    .register(meterRegistry);
        }
    }

    /** Streams open on this pod. */
    public int openStreams() {
        return open.get();
    }

    /** Ends every open stream with its completion result; no new stream is opened after it. */
    public void shutdown() {
        shutdown.countDown();
    }

    /**
     * Serves one {@code subscriptions/listen} request on 2026-07-28, until the client closes it, its lifetime ends,
     * the caller is refused, or the pod stops. Blocks the calling thread (a virtual thread in the gateway).
     */
    public void listen(McpSchema.JSONRPCRequest call, McpTransportContext context, HttpServletResponse response)
            throws IOException {
        Object id = call.id();
        String workspaceId = str(context.get(DvaraNativeMcpHandler.WORKSPACE_KEY));
        String traceId = str(context.get(DvaraNativeMcpHandler.TRACE_KEY));
        Map<?, ?> filter = call.params() instanceof Map<?, ?> p && p.get("notifications") instanceof Map<?, ?> f
                ? f : null;
        if (filter == null) {
            // MCP 2026-07-28: params.notifications is required. A request without it is malformed.
            writeError(response, 400, id, McpStatelessCore.INVALID_PARAMS,
                    "subscriptions/listen needs params.notifications: the change notifications the client wants.",
                    "MCP_SUBSCRIPTION_INVALID", traceId);
            return;
        }
        @SuppressWarnings("unchecked")
        List<String> scopes = context.get(DvaraNativeMcpHandler.SCOPES_KEY) instanceof List<?> l
                ? (List<String>) l : List.of();
        if (!com.dvarahq.gateway.core.apikey.PlaneApiKeyScope.permits(scopes,
                com.dvarahq.gateway.core.apikey.PlaneApiKeyScope.forMcpOperation(METHOD))) {
            // McpHeaderGate refuses it first; checked here too, as tools/list checks its own scope.
            writeError(response, 403, id, -32001, "This API key's scopes do not cover " + METHOD
                    + ". It needs mcp:read.", McpHeaderGate.SCOPE_DENIED, traceId);
            return;
        }
        if (filter.get("taskIds") instanceof List<?> taskIds && !taskIds.isEmpty() && !declaresTasks(call.params())) {
            // The Tasks extension: "If a client requests task status notifications but does not declare the
            // io.modelcontextprotocol/tasks extension capability, the server MUST return" -32021. A client that
            // declares it is acknowledged the tasks it may watch.
            response.setStatus(400);
            response.setContentType("application/json");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            Map<String, Object> data = new LinkedHashMap<>(com.dvarahq.mcp.core.tasks.McpTasks.REQUIRED_CAPABILITIES);
            data.put("dvara_code", "MCP_SUBSCRIPTION_INVALID");
            data.put("trace_id", traceId != null ? traceId : "");
            response.getWriter().write(json.writeValueAsString(McpSchema.JSONRPCResponse.error(id,
                    new McpSchema.JSONRPCResponse.JSONRPCError(com.dvarahq.mcp.core.tasks.McpTasks.MISSING_CAPABILITY,
                            "Missing required client capability", data))));
            return;
        }
        List<String> requested = requested(filter);
        if (shutdown.getCount() == 0) {
            refuse(response, id, workspaceId, traceId, requested, "shutdown", 503,
                    "This gateway is stopping; open the subscription again.");
            return;
        }
        if (!reserve(workspaceId)) {
            boolean podFull = open.get() >= properties.getMaxStreams();
            refuse(response, id, workspaceId, traceId, requested, podFull ? "limit_pod" : "limit_workspace", 429,
                    podFull ? "Too many subscription streams are open on this gateway; try again later."
                            : "This workspace has too many subscription streams open; close one first.");
            return;
        }
        long started = System.nanoTime();
        int sent = 0;
        EndReason reason = EndReason.ERROR;
        try {
            Map<String, Object> honoured = new LinkedHashMap<>();
            boolean tools = Boolean.TRUE.equals(filter.get("toolsListChanged"));
            if (tools) {
                honoured.put("toolsListChanged", true);
            }
            // The upstream lists and resources this caller may watch, each with its digest now.
            // A server's own address sees that server only, so its reads are its own.
            String server = DvaraNativeMcpHandler.scoped(context);
            String virtual = str(context.get(DvaraNativeMcpHandler.VIRTUAL_KEY));
            String caller = McpUpstreamReads.caller(workspaceId, str(context.get(DvaraNativeMcpHandler.API_KEY_KEY)),
                    server != null ? "server:" + server : virtual);
            Map<String, String> upstream = new LinkedHashMap<>();
            for (String[] list : new String[][] {{"promptsListChanged", McpSchema.METHOD_PROMPT_LIST},
                    {"resourcesListChanged", McpSchema.METHOD_RESOURCES_LIST}}) {
                if (Boolean.TRUE.equals(filter.get(list[0]))) {
                    McpUpstreamReads.Result now = upstream(caller, list[1], context, call.params());
                    if (now.offered()) {
                        honoured.put(list[0], true);
                        upstream.put(list[1], now.digest());
                    }
                }
            }
            List<String> resources = new ArrayList<>();
            if (filter.get("resourceSubscriptions") instanceof List<?> uris) {
                for (Object uri : uris) {
                    if (resources.size() == properties.getMaxResourceSubscriptions()) {
                        break;
                    }
                    if (uri instanceof String u && !u.isBlank() && !resources.contains(u)) {
                        McpUpstreamReads.Result now = upstream(caller, READ_ITEM + u, context, call.params());
                        if (now.offered() && now.digest() != null) {
                            resources.add(u);
                            upstream.put(READ_ITEM + u, now.digest());
                        }
                    }
                }
            }
            if (!resources.isEmpty()) {
                honoured.put("resourceSubscriptions", List.copyOf(resources));
            }
            // The tasks this caller may watch, each with the state it has now.
            Map<String, Map<String, Object>> watched = watchable(filter, call.params(), context, scopes);
            if (!watched.isEmpty()) {
                honoured.put("taskIds", List.copyOf(watched.keySet()));
            }
            response.setStatus(HttpServletResponse.SC_OK);
            response.setContentType("text/event-stream");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setHeader("Cache-Control", "no-cache");
            // MCP 2026-07-28 (transports): servers SHOULD send it on an event stream, so proxies do not buffer it.
            response.setHeader("X-Accel-Buffering", "no");
            PrintWriter writer = response.getWriter();
            // The acknowledgment is the first message, and nothing is sent before it.
            Map<String, Object> ackParams = new LinkedHashMap<>();
            ackParams.put("_meta", Map.of(SUBSCRIPTION_ID_META, id));
            ackParams.put("notifications", honoured);
            event(writer, notification(ACKNOWLEDGED, ackParams));
            String fingerprint = tools ? fingerprint(context) : null;
            audit(OPENED_EVENT, workspaceId, opened(id, context, requested, honoured, traceId));
            Map<String, String> lastStatus = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, Object>> task : watched.entrySet()) {
                // The state now, so a client that subscribes after a change has not missed it.
                event(writer, taskNotification(id, task.getValue()));
                sent++;
                count("mcp_subscription_notifications_total", "type", "tasks");
                lastStatus.put(task.getKey(), String.valueOf(task.getValue().get("status")));
            }
            lastStatus.values().removeIf(com.dvarahq.gateway.core.mcp.task.McpTaskRecord::terminal);
            if (writer.checkError()) {
                reason = EndReason.CLIENT_CLOSED;
                return;
            }
            long lifetime = properties.getMaxLifetime().toNanos();
            long poll = Math.max(1, properties.getPollInterval().toMillis());
            while (true) {
                long left = lifetime - (System.nanoTime() - started);
                if (left <= 0) {
                    reason = EndReason.MAX_LIFETIME;
                    break;
                }
                if (shutdown.await(Math.min(poll, Math.max(1, TimeUnit.NANOSECONDS.toMillis(left))),
                        TimeUnit.MILLISECONDS)) {
                    reason = EndReason.SHUTDOWN;
                    break;
                }
                String refusal = callerCheck != null
                        ? callerCheck.refusal(str(context.get(DvaraNativeMcpHandler.API_KEY_KEY)), workspaceId) : null;
                if (refusal != null) {
                    reason = "MCP_WORKSPACE_SUSPENDED".equals(refusal)
                            ? EndReason.WORKSPACE_SUSPENDED : EndReason.CREDENTIAL_REFUSED;
                    event(writer, json.writeValueAsString(errorAnswer(id, -32001, reason == EndReason.WORKSPACE_SUSPENDED
                            ? "The workspace is suspended; the subscription has ended."
                            : "The credential is no longer valid; the subscription has ended.", refusal, traceId)));
                    return;
                }
                if (System.nanoTime() - started >= lifetime) {
                    reason = EndReason.MAX_LIFETIME;
                    break;
                }
                String now = tools ? fingerprint(context) : null;
                boolean said = false;
                if (tools && now != null && !now.equals(fingerprint)) {
                    fingerprint = now;
                    event(writer, notification(TOOLS_LIST_CHANGED, Map.of("_meta", Map.of(SUBSCRIPTION_ID_META, id))));
                    sent++;
                    said = true;
                    count("mcp_subscription_notifications_total", "type", "tools_list_changed");
                }
                for (Map.Entry<String, String> item : upstream.entrySet()) {
                    String was = item.getValue();
                    String read = upstream(caller, item.getKey(), context, call.params()).digest();
                    if (read == null || read.equals(was)) {
                        continue;   // not read this time, or unchanged: never taken for a change
                    }
                    item.setValue(read);
                    if (was == null) {
                        continue;   // the first whole read since the stream opened: nothing to compare with
                    }
                    String method = changeOf(item.getKey());
                    Map<String, Object> params = new LinkedHashMap<>();
                    if (RESOURCES_UPDATED.equals(method)) {
                        params.put("uri", item.getKey().substring(READ_ITEM.length()));
                    }
                    params.put("_meta", Map.of(SUBSCRIPTION_ID_META, id));
                    event(writer, notification(method, params));
                    sent++;
                    said = true;
                    count("mcp_subscription_notifications_total", "type",
                            method.substring("notifications/".length()).replace('/', '_'));
                }
                for (String taskId : List.copyOf(lastStatus.keySet())) {
                    Map<String, Object> task = handler.pollTaskForStream(context, call.params(), taskId);
                    if (task == null) {
                        lastStatus.remove(taskId);   // refused or gone: no longer watched
                        continue;
                    }
                    String status = String.valueOf(task.get("status"));
                    if (!status.equals(lastStatus.get(taskId))) {
                        event(writer, taskNotification(id, task));
                        sent++;
                        said = true;
                        count("mcp_subscription_notifications_total", "type", "tasks");
                        lastStatus.put(taskId, status);
                    }
                    if (com.dvarahq.gateway.core.mcp.task.McpTaskRecord.terminal(status)) {
                        lastStatus.remove(taskId);
                    }
                }
                if (!said) {
                    // MCP 2026-07-28 (transports): a comment line keeps a quiet stream from being closed on the way.
                    writer.write(":\n\n");
                    writer.flush();
                }
                if (writer.checkError()) {
                    reason = EndReason.CLIENT_CLOSED;
                    return;
                }
            }
            // The server ends it: a completion result to the listen request says it ended cleanly.
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put(SUBSCRIPTION_ID_META, id);
            meta.put(McpDiscovery.SERVER_INFO_META, Map.of("name", McpDiscovery.SERVER_NAME,
                    "version", handler.serverVersion()));
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("resultType", "complete");
            result.put("_meta", meta);
            event(writer, json.writeValueAsString(McpSchema.JSONRPCResponse.result(id, result)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            reason = EndReason.SHUTDOWN;
        } catch (IOException | RuntimeException e) {
            log.warn("MCP subscription {} for workspace {} failed: {}", id, workspaceId, e.toString());
            reason = EndReason.ERROR;
        } finally {
            release(workspaceId);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("surface", "native");
            payload.put("subscription_id", String.valueOf(id));
            payload.put("reason", reason.label);
            payload.put("duration_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            payload.put("notifications_sent", sent);
            putIfPresent(payload, "trace_id", traceId);
            audit(CLOSED_EVENT, workspaceId, payload);
            count("mcp_subscription_closed_total", "reason", reason.label);
        }
    }

    /**
     * The tasks of {@code filter.taskIds} this caller may watch, each with its state now. None unless the caller
     * declared Tasks and its key covers {@code mcp:call}; a task the governed poll refuses (another key's, another
     * workspace's, expired, or Tasks not granted) is left out, as the specification allows.
     */
    private Map<String, Map<String, Object>> watchable(Map<?, ?> filter, Object params, McpTransportContext context,
                                                       List<String> scopes) {
        Map<String, Map<String, Object>> watched = new LinkedHashMap<>();
        if (!(filter.get("taskIds") instanceof List<?> ids) || ids.isEmpty() || !declaresTasks(params)
                || !com.dvarahq.gateway.core.apikey.PlaneApiKeyScope.permits(scopes,
                        com.dvarahq.gateway.core.apikey.PlaneApiKeyScope.forMcpOperation(
                                com.dvarahq.mcp.core.tasks.McpTasks.GET))) {
            return watched;
        }
        for (Object id : ids) {
            if (watched.size() == MAX_TASKS) {
                break;
            }
            if (id instanceof String taskId && !taskId.isBlank() && !watched.containsKey(taskId)) {
                Map<String, Object> task = handler.pollTaskForStream(context, params, taskId);
                if (task != null) {
                    watched.put(taskId, task);
                }
            }
        }
        return watched;
    }

    /**
     * The shared read of one item for this caller: a list method or {@code resources/read <uri>}, digested.
     */
    private McpUpstreamReads.Result upstream(String caller, String item, McpTransportContext context, Object params) {
        return upstreamReads.read(caller, item, properties.getUpstreamPollInterval(), () -> {
            DvaraNativeMcpHandler.StreamView view = item.startsWith(READ_ITEM)
                    ? handler.readForStream(context, params, item.substring(READ_ITEM.length()))
                    : handler.listForStream(context, params, item);
            return new McpUpstreamReads.Result(digest(view.content()), view.offered());
        });
    }

    /** The notification a change of an upstream item is sent as. */
    private static String changeOf(String item) {
        if (item.startsWith(READ_ITEM)) {
            return RESOURCES_UPDATED;
        }
        return McpSchema.METHOD_PROMPT_LIST.equals(item) ? PROMPTS_LIST_CHANGED : RESOURCES_LIST_CHANGED;
    }

    /** A SHA-256 of what was read, or {@code null} when nothing whole was read. */
    private String digest(Object content) {
        if (content == null) {
            return null;
        }
        try {
            return McpUpstreamReads.sha256(json.writeValueAsString(content));
        } catch (IOException | RuntimeException e) {
            log.debug("Could not digest an upstream read for a subscription: {}", e.toString());
            return null;
        }
    }

    /** {@code notifications/tasks}: the task as {@code tasks/get} gives it, without its result type. */
    private String taskNotification(Object subscriptionId, Map<String, Object> task) throws IOException {
        Map<String, Object> params = new LinkedHashMap<>(task);
        params.remove("resultType");
        params.put("_meta", Map.of(SUBSCRIPTION_ID_META, subscriptionId));
        return notification(TASKS, params);
    }

    /** The filter fields the client asked for, by name; a resource subscription is counted, never its URIs. */
    /** Whether the request's {@code _meta} clientCapabilities declare the Tasks extension. */
    static boolean declaresTasks(Object params) {
        return params instanceof Map<?, ?> p && p.get("_meta") instanceof Map<?, ?> meta
                && meta.get("io.modelcontextprotocol/clientCapabilities") instanceof Map<?, ?> capabilities
                && capabilities.get("extensions") instanceof Map<?, ?> extensions
                && extensions.containsKey(com.dvarahq.mcp.core.tasks.McpTasks.EXTENSION_ID);
    }

    static List<String> requested(Map<?, ?> filter) {
        List<String> names = new ArrayList<>();
        for (String field : FILTER_FIELDS) {
            Object value = filter.get(field);
            if (Boolean.TRUE.equals(value) || value instanceof List<?> l && !l.isEmpty()) {
                names.add(field);
            }
        }
        return names;
    }

    private boolean reserve(String workspaceId) {
        if (open.incrementAndGet() > properties.getMaxStreams()) {
            open.decrementAndGet();
            return false;
        }
        String key = workspaceId != null ? workspaceId : "";
        AtomicInteger mine = openByWorkspace.computeIfAbsent(key, k -> new AtomicInteger());
        if (mine.incrementAndGet() > properties.getMaxStreamsPerWorkspace()) {
            mine.decrementAndGet();
            open.decrementAndGet();
            return false;
        }
        return true;
    }

    private void release(String workspaceId) {
        open.decrementAndGet();
        openByWorkspace.computeIfPresent(workspaceId != null ? workspaceId : "",
                (k, n) -> n.decrementAndGet() <= 0 ? null : n);
    }

    /**
     * A digest of the caller's tool list as {@code tools/list} would give it; {@code null} when it cannot be computed
     * this time, so a failed read is never taken for a change.
     */
    private String fingerprint(McpTransportContext context) {
        try {
            byte[] listed = json.writeValueAsString(handler.listedTools(context)).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(listed));
        } catch (IOException | RuntimeException | NoSuchAlgorithmException e) {
            log.debug("Could not read the tool list for a subscription: {}", e.toString());
            return null;
        }
    }

    private Map<String, Object> opened(Object id, McpTransportContext context, List<String> requested,
                                       Map<String, Object> honoured, String traceId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("surface", "native");
        payload.put("subscription_id", String.valueOf(id));
        payload.put("requested", requested);
        payload.put("honoured", List.copyOf(honoured.keySet()));
        putIfPresent(payload, "virtual_server", str(context.get(DvaraNativeMcpHandler.VIRTUAL_KEY)));
        putIfPresent(payload, "mcp_protocol_version", str(context.get(DvaraNativeMcpHandler.PROTOCOL_KEY)));
        putIfPresent(payload, "trace_id", traceId);
        return payload;
    }

    private void refuse(HttpServletResponse response, Object id, String workspaceId, String traceId,
                        List<String> requested, String reason, int status, String message) throws IOException {
        log.warn("MCP subscription refused for workspace {}: {}", workspaceId, reason);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("surface", "native");
        payload.put("subscription_id", String.valueOf(id));
        payload.put("requested", requested);
        payload.put("reason", reason);
        putIfPresent(payload, "trace_id", traceId);
        audit(REFUSED_EVENT, workspaceId, payload);
        count("mcp_subscription_refused_total", "reason", reason);
        writeError(response, status, id, -32000, message,
                "shutdown".equals(reason) ? "MCP_SUBSCRIPTION_UNAVAILABLE" : "MCP_SUBSCRIPTION_LIMIT", traceId);
    }

    private void writeError(HttpServletResponse response, int status, Object id, int code, String message,
                            String dvaraCode, String traceId) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(json.writeValueAsString(errorAnswer(id, code, message, dvaraCode, traceId)));
    }

    private static McpSchema.JSONRPCResponse errorAnswer(Object id, int code, String message, String dvaraCode,
                                                         String traceId) {
        return McpSchema.JSONRPCResponse.error(id, new McpSchema.JSONRPCResponse.JSONRPCError(code, message,
                Map.of("dvara_code", dvaraCode, "trace_id", traceId != null ? traceId : "")));
    }

    private String notification(String method, Map<String, Object> params) throws IOException {
        return json.writeValueAsString(new McpSchema.JSONRPCNotification(McpSchema.JSONRPC_VERSION, method, params));
    }

    private static void event(PrintWriter writer, String data) {
        writer.write("event: message\n");
        writer.write("data: " + data + "\n\n");
        writer.flush();
    }

    private void audit(String type, String workspaceId, Map<String, Object> payload) {
        if (auditWriter == null) {
            return;
        }
        try {
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), workspaceId, type, payload));
        } catch (RuntimeException e) {
            // A stream is a read; a failed audit write does not end it.
            log.warn("Could not record {} for workspace {}: {}", type, workspaceId, e.toString());
        }
    }

    private void count(String name, String tag, String value) {
        if (meterRegistry != null) {
            meterRegistry.counter(name, tag, value).increment();
        }
    }

    private static void putIfPresent(Map<String, Object> payload, String key, String value) {
        if (value != null && !value.isBlank()) {
            payload.put(key, value);
        }
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }
}

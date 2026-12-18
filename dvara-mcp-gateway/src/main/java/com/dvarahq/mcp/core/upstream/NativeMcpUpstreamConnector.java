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
package com.dvarahq.mcp.core.upstream;

import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpTransport;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientSseClientTransport;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.ServerParameters;
import com.dvarahq.gateway.core.mcp.McpStdioFingerprint;
import io.modelcontextprotocol.client.transport.customizer.McpSyncHttpClientRequestCustomizer;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import com.dvarahq.gateway.core.net.ResponseLimitResolver;
import com.dvarahq.gateway.core.net.ResponseLimits;
import com.dvarahq.gateway.core.net.ResponseTooLargeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Native-MCP upstream connector. Speaks real MCP (JSON-RPC over
 * Streamable HTTP / SSE / stdio) to upstream servers via the official MCP Java SDK
 * client, so DVARA can finally govern actual MCP servers.
 *
 * <p>Maintains a per-{@code serverId} pool of lazily-{@code initialize()}d
 * {@link McpSyncClient}s (one MCP session per upstream, reused across requests). The
 * governance filter chain still runs <i>before</i> this terminal connector; here we
 * translate the already-approved {@link McpRequest} into the SDK call and map the
 * {@code CallToolResult}/{@code ListToolsResult} back into the transport-agnostic
 * {@link McpResponse} the rest of the proxy expects.
 *
 * <p>Credentials are injected per upstream via the transport's request customizer
 * (Bearer). The client is keyed by serverId; {@link #evict(String)} closes + drops it on
 * config change / credential rotation. STDIO clients are pod-local subprocesses
 * (single-pod / sidecar only).
 *
 * <p>A server that speaks MCP {@code 2026-07-28} is called on it with no handshake: over Streamable HTTP by
 * {@link StatelessMcpClient}, and over STDIO by {@link StatelessStdioClient} on one process per server. The
 * revision is learned with {@code server/discover}; a server that does not answer it as a 2026-07-28 server does is
 * called through the SDK and {@code initialize}, as before.
 */
public class NativeMcpUpstreamConnector implements McpUpstreamConnector {

    private static final Logger log = LoggerFactory.getLogger(NativeMcpUpstreamConnector.class);
    private static final McpJsonMapper JSON = new JacksonMcpJsonMapperSupplier().get();
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    /** How long one request may wait for the upstream MCP server. */
    private final Duration requestTimeout;

    /**
     * One client per server, remembered with the fingerprint of the settings and credential it was
     * built from. A client whose fingerprint no longer matches is closed and rebuilt, so a
     * rotated credential, a changed URL, endpoint path, transport or STDIO command takes effect on the
     * next call. Before, nothing evicted on a config change and the first client stayed forever.
     */
    private final ConcurrentHashMap<String, Pooled> pool = new ConcurrentHashMap<>();

    private record Pooled(String fingerprint, Session session) {
        McpSyncClient client() {
            return session.client;
        }
    }

    /**
     * One client, and the refusal of an answer it read. The SDK does not always pass that failure on to the
     * waiting call, so the session is ended, which fails the call at once, and a call that fails with it is told the
     * answer was too large. A call sharing the pooled session at that moment fails with it, and is told the same.
     */
    static final class Session {
        volatile McpSyncClient client;
        /** The extensions the server declared in its {@code initialize} result; null until it answered. */
        volatile Map<String, Object> declaredExtensions;
        final java.util.concurrent.atomic.AtomicReference<ResponseTooLargeException> refused =
                new java.util.concurrent.atomic.AtomicReference<>();
        /**
         * Set when a STDIO server's process ended by itself. The session is then ended, which fails a waiting
         * call at once, and that call is told the server is gone, so it reads as unavailable, not as a timeout.
         */
        volatile StatelessStdioClient.ServerGone gone;
        /**
         * Set when the server answered this session's id with "unknown session" (404, as after a restart). The
         * SDK then ends the session and fails each waiting call with a plain "session terminated", so the call itself
         * no longer says why; this does.
         */
        volatile boolean unknownToServer;
        /**
         * The calls on this session that asked for progress, by the token the gateway sent the server. The
         * session is shared by every caller, so a notification reaches only the call whose token it names, and only
         * while that call runs; the server never sees a caller's own token.
         */
        final ConcurrentHashMap<String, com.dvarahq.gateway.core.mcp.McpProgressListener> progress =
                new ConcurrentHashMap<>();

        /** The failure, carrying the refusal when there was one. */
        RuntimeException explain(RuntimeException failure) {
            ResponseTooLargeException refusal = refused.get();
            if (refusal != null && ResponseTooLargeException.find(failure) == null) {
                failure.addSuppressed(new ResponseTooLargeException(refusal.limitBytes(), refusal.streamed()));
                return failure;
            }
            StatelessStdioClient.ServerGone ended = gone;
            if (refusal == null && ended != null) {
                return new java.io.UncheckedIOException(ended.getMessage(),
                        new StatelessStdioClient.ServerGone(ended.getMessage(), failure));
            }
            return failure;
        }
    }

    /** The plane's response limits by workspace. */
    private final ResponseLimitResolver limits;

    /** The extensions the gateway relays, for the result types they add. */
    private com.dvarahq.mcp.core.extension.McpExtensionRelays relays =
            com.dvarahq.mcp.core.extension.McpExtensionRelays.NONE;

    public void setRelays(com.dvarahq.mcp.core.extension.McpExtensionRelays relays) {
        this.relays = relays != null ? relays : com.dvarahq.mcp.core.extension.McpExtensionRelays.NONE;
    }

    /** A connector that holds answers to the default response limits. */
    public NativeMcpUpstreamConnector() {
        this(null);
    }

    /** @param limits the plane's response limits by workspace; null uses the defaults */
    public NativeMcpUpstreamConnector(ResponseLimitResolver limits) {
        this(limits, com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.STANDARD);
    }

    /**
     * @param limits the plane's response limits by workspace; null uses the defaults
     * @param egress the address check for every connection to an MCP server over HTTP
     */
    public NativeMcpUpstreamConnector(ResponseLimitResolver limits,
                                      com.dvarahq.gateway.core.net.RegisteredUpstreamEgress egress) {
        this(limits, egress, DEFAULT_TIMEOUT);
    }

    /**
     * @param limits the plane's response limits by workspace; null uses the defaults
     * @param egress the address check for every connection to an MCP server over HTTP
     * @param requestTimeout how long one upstream MCP request may wait for its answer
     */
    public NativeMcpUpstreamConnector(ResponseLimitResolver limits,
                                      com.dvarahq.gateway.core.net.RegisteredUpstreamEgress egress,
                                      Duration requestTimeout) {
        this.limits = McpResponseTooLarge.orDefaults(limits);
        this.clients = new GuardedJdkHttpClient.Clients(egress);
        if (requestTimeout == null || requestTimeout.isZero() || requestTimeout.isNegative()) {
            throw new IllegalArgumentException("requestTimeout must be positive");
        }
        this.requestTimeout = requestTimeout;
    }

    Duration requestTimeout() {
        return requestTimeout;
    }

    /** The HTTP clients the SDK's transports send through, which check the address connected to. */
    private final GuardedJdkHttpClient.Clients clients;

    /** Whether this gateway starts STDIO MCP servers ({@value StdioSwitch#PROPERTY}); on by default. */
    private volatile boolean stdioEnabled = true;

    public void setStdioEnabled(boolean enabled) {
        this.stdioEnabled = enabled;
    }

    /** True when STDIO is turned off. Named for the off state, so a mock connector reads as on. */
    public boolean stdioDisabled() {
        return !stdioEnabled;
    }

    @Override
    public McpResponse forward(McpRequest request) {
        McpServer server = request.getResolvedServer();
        if (!stdioEnabled && StdioSwitch.covers(server)) {
            return StdioSwitch.refusal(server);   // nothing is started
        }
        long start = System.currentTimeMillis();
        String requested = request.getOperation();
        if (!OPERATIONS.contains(requested)) {
            // A gateway limit, answered as one. It was 502 mcp_upstream_error, blaming the upstream.
            String message = "Operation '" + requested + "' is not supported on native MCP transports in this "
                    + "release; register the server with transport=REST for it.";
            return McpResponse.builder()
                    .httpStatus(501)
                    .body(Map.of("error", Map.of("message", message, "type", "mcp_error",
                            "code", "mcp_operation_not_supported")))
                    .latencyMs(0)
                    .responseBytes(0)
                    .errorCode("mcp_operation_not_supported")
                    .errorMessage(message)
                    .build();
        }
        if ("tools/call".equals(requested) && (request.getToolName() == null || request.getToolName().isBlank())) {
            // A request mistake, found after the governance chain has run. It reached the upstream client
            // and came back as 502 mcp_upstream_error "name must not be null", blaming the upstream.
            String message = "tools/call needs a JSON body with the tool's \"name\" (and \"arguments\").";
            return McpResponse.builder()
                    .httpStatus(400)
                    .body(Map.of("error", Map.of("message", message, "type", "invalid_request_error",
                            "code", "invalid_request")))
                    .latencyMs(0).responseBytes(0)
                    .errorCode("invalid_request").errorMessage(message)
                    .build();
        }
        Object sdkRequest;
        try {
            sdkRequest = sdkRequest(requested, bodyOf(request));
        } catch (RuntimeException e) {
            // The body is not the operation's request (no uri, no prompt name). The caller's mistake, found
            // before the upstream is asked. The library's text is not passed on.
            String message = requested + " needs a JSON body with " + switch (requested) {
                case McpSchema.METHOD_RESOURCES_READ -> "the resource's \"uri\".";
                case McpSchema.METHOD_PROMPT_GET -> "the prompt's \"name\" (and \"arguments\").";
                default -> "a \"ref\" and an \"argument\" with its \"name\" and \"value\".";
            };
            return McpResponse.builder()
                    .httpStatus(400)
                    .body(Map.of("error", Map.of("message", message, "type", "invalid_request_error",
                            "code", "invalid_request")))
                    .latencyMs(0).responseBytes(0)
                    .errorCode("invalid_request").errorMessage(message)
                    .build();
        }
        try {
            refuseIfUnpinned(server);
            String op = request.getOperation();
            // A server that speaks 2026-07-28 is called on it, with no handshake. Anything else is called on
            // the revision its initialize agrees, through the SDK, as before.
            if (statelessEligible(server)) {
                McpResponse stateless = forwardStateless(request, server, start);
                if (stateless != null) {
                    return stateless;
                }
            }
            if (com.dvarahq.mcp.core.tasks.McpTasks.METHODS.contains(op)) {
                // A task was created on 2026-07-28, and the server no longer speaks it (or is not a server
                // that can). A handshake revision has no Tasks extension to continue it on.
                return tasksNotNegotiated(op, System.currentTimeMillis() - start,
                        "is no longer on MCP 2026-07-28, where the task was created.");
            }
            Object result = withSession(server, request.getResolvedCredential(), session -> {
                McpSyncClient client = session.client;
                request.setUpstreamProtocolVersion(negotiated(client));
                // What the server declared is recorded. Nothing is negotiated on a handshake revision: the
                // session is shared by every caller, so the gateway declares no extension in its initialize.
                request.setUpstreamExtensions(session.declaredExtensions);
                request.setNegotiatedExtensions(java.util.Set.of());
                // A server that does not offer the feature is not asked. The SDK checks some features and not
                // others, so the gateway checks them all, and says so in its own words.
                String missing = missingCapability(op, client.getServerCapabilities());
                if (missing != null) {
                    throw new CapabilityNotOffered(missing);
                }
                return switch (op) {
                    case "tools/call" -> callTool(session, request);
                    case "tools/list" -> client.listTools();
                    case McpSchema.METHOD_RESOURCES_LIST -> client.listResources();
                    case McpSchema.METHOD_RESOURCES_TEMPLATES_LIST -> client.listResourceTemplates();
                    case McpSchema.METHOD_RESOURCES_READ -> client.readResource(
                            (McpSchema.ReadResourceRequest) sdkRequest);
                    case McpSchema.METHOD_PROMPT_LIST -> client.listPrompts();
                    case McpSchema.METHOD_PROMPT_GET -> client.getPrompt((McpSchema.GetPromptRequest) sdkRequest);
                    case McpSchema.METHOD_COMPLETION_COMPLETE -> client.completeCompletion(
                            (McpSchema.CompleteRequest) sdkRequest);
                    default -> throw new UnsupportedOperationException(
                            "Operation '" + op + "' is not yet supported on native MCP transports; "
                                    + "register the server with transport=REST for this operation.");
                };
            });
            Map<String, Object> body = JSON.convertValue(result, Map.class);
            long latencyMs = System.currentTimeMillis() - start;
            return resultResponse(body, latencyMs);
        } catch (NoSharedRevision e) {
            String message = "The MCP server supports no protocol revision this gateway speaks (it lists "
                    + e.getMessage() + ").";
            log.warn("MCP server shares no protocol revision with the gateway: server={} supported={}",
                    server.getServerId(), e.getMessage());
            return McpResponse.builder()
                    .httpStatus(502)
                    .body(Map.of("error", Map.of("message", message, "type", "mcp_error",
                            "code", NO_SHARED_REVISION)))
                    .latencyMs(System.currentTimeMillis() - start)
                    .responseBytes(0)
                    .errorCode(NO_SHARED_REVISION)
                    .errorMessage(message)
                    .build();
        } catch (CapabilityNotOffered e) {
            String message = "The MCP server does not offer " + e.getMessage() + ".";
            return McpResponse.builder()
                    .httpStatus(404)
                    .body(Map.of("error", Map.of("message", message, "type", "mcp_error",
                            "code", CAPABILITY_NOT_OFFERED)))
                    .latencyMs(System.currentTimeMillis() - start)
                    .responseBytes(0)
                    .errorCode(CAPABILITY_NOT_OFFERED)
                    .errorMessage(message)
                    .build();
        } catch (Exception e) {
            long latencyMs = System.currentTimeMillis() - start;
            if (StdioSwitch.StdioDisabled.find(e) != null) {
                return StdioSwitch.refusal(server);   // the backstop; nothing was started
            }
            McpServerPinMismatch mismatch = pinMismatch(server, e);
            if (mismatch != null) {
                evict(poolKey(server));
                return pinMismatchResponse(server, mismatch, latencyMs);
            }
            McpServerNotPinned notPinned = McpServerNotPinned.find(e);
            if (notPinned != null) {
                return notPinnedResponse(server, notPinned, latencyMs);   // nothing was started
            }
            UnpinnedServerRefusal.Refused unpinnedRefused = UnpinnedServerRefusal.Refused.find(e);
            if (unpinnedRefused != null) {
                return UnpinnedServerRefusal.response(server, unpinnedRefused.reason());   // nothing was started
            }
            ResponseTooLargeException tooLarge = ResponseTooLargeException.find(e);
            if (tooLarge != null) {
                // The answer was refused as it was read. The session may hold part of it, so it is dropped.
                log.warn("MCP server answer refused, larger than {} bytes: server={} op={} tool={}",
                        tooLarge.limitBytes(), server.getServerId(), requested, request.getToolName());
                evict(poolKey(server));
                return McpResponseTooLarge.response(tooLarge, latencyMs);
            }
            McpSchema.JSONRPCResponse.JSONRPCError answer = upstreamAnswer(e);
            if (answer != null) {
                // The server was reached and answered the call with an error, such as an unknown tool. The
                // session is healthy, so it stays pooled, and the caller gets the server's error, not "unavailable".
                log.info("MCP server answered with a JSON-RPC error: server={} op={} tool={} code={}",
                        server.getServerId(), requested, request.getToolName(), answer.code());
                return upstreamErrorResponse(answer, latencyMs);
            }
            log.warn("Native MCP upstream error: server={} transport={} op={} error={}",
                    server.getServerId(), server.getTransport(), request.getOperation(), e.getMessage());
            // A broken session shouldn't poison the pool — drop it so the next call re-initializes.
            evict(poolKey(server));
            // A server that is down, or whose session never started, is unavailable, the documented code;
            // and the reason is our sentence, never the library's text (which can name an internal address).
            String reason = UpstreamFailureReason.describe(e);
            String code = unavailable(reason) ? "mcp_server_unavailable" : "mcp_upstream_error";
            String message = "MCP call failed: " + reason;
            return McpResponse.builder()
                    .httpStatus(502)
                    .body(Map.of("error", Map.of(
                            "message", message,
                            "type", "mcp_error",
                            "code", code)))
                    .latencyMs(latencyMs)
                    .responseBytes(0)
                    .errorCode(code)
                    .errorMessage(message)
                    .build();
        }
    }

    /**
     * The operations this connector forwards: tools, and since 2025-11-25 support on {@code /mcp}, resources,
     * resource templates, prompts and completions. Subscriptions are not forwarded: the gateway's {@code /mcp} is
     * stateless and could not deliver an update.
     */
    public static final java.util.Set<String> OPERATIONS = java.util.Set.of("tools/call", "tools/list",
            McpSchema.METHOD_RESOURCES_LIST, McpSchema.METHOD_RESOURCES_TEMPLATES_LIST, McpSchema.METHOD_RESOURCES_READ,
            McpSchema.METHOD_PROMPT_LIST, McpSchema.METHOD_PROMPT_GET, McpSchema.METHOD_COMPLETION_COMPLETE,
            // The Tasks extension's methods, on a 2026-07-28 server that negotiated it only.
            com.dvarahq.mcp.core.tasks.McpTasks.GET, com.dvarahq.mcp.core.tasks.McpTasks.UPDATE,
            com.dvarahq.mcp.core.tasks.McpTasks.CANCEL);

    /** The code for an operation whose feature the server did not declare in {@code initialize}. */
    public static final String CAPABILITY_NOT_OFFERED = "mcp_capability_not_offered";

    /** The feature an operation needs that the server did not declare, or {@code null} when it declared it. */
    static String missingCapability(String operation, McpSchema.ServerCapabilities capabilities) {
        if (operation.startsWith("resources/")) {
            return capabilities == null || capabilities.resources() == null ? "resources" : null;
        }
        if (operation.startsWith("prompts/")) {
            return capabilities == null || capabilities.prompts() == null ? "prompts" : null;
        }
        if (operation.startsWith("completion/")) {
            return capabilities == null || capabilities.completions() == null ? "completions" : null;
        }
        return null;
    }

    /** The same, from a 2026-07-28 server's {@code server/discover} capabilities. */
    static String missingCapability(String operation, Map<String, Object> capabilities) {
        String feature = operation.startsWith("resources/") ? "resources"
                : operation.startsWith("prompts/") ? "prompts"
                : operation.startsWith("completion/") ? "completions" : null;
        return feature != null && !(capabilities.get(feature) instanceof Map) ? feature : null;
    }

    /** The server did not declare the feature an operation needs. Its message is the feature's name. */
    static final class CapabilityNotOffered extends RuntimeException {
        CapabilityNotOffered(String feature) {
            super(feature, null, false, false);
        }
    }

    /** The SDK request an operation with a body takes, read from the body; {@code null} for one that takes none. */
    static Object sdkRequest(String operation, Map<String, Object> body) {
        // The SDK's readers do not all refuse a missing field, so the fields the server needs are checked here.
        String needed = switch (operation) {
            case McpSchema.METHOD_RESOURCES_READ -> "uri";
            case McpSchema.METHOD_PROMPT_GET -> "name";
            case McpSchema.METHOD_COMPLETION_COMPLETE -> "ref";
            default -> null;
        };
        if (needed != null && (body.get(needed) == null || body.get(needed) instanceof String v && v.isBlank()
                || McpSchema.METHOD_COMPLETION_COMPLETE.equals(operation) && !(body.get("argument") instanceof Map))) {
            throw new IllegalArgumentException("missing " + needed);
        }
        return switch (operation) {
            case McpSchema.METHOD_RESOURCES_READ -> JSON.convertValue(body, McpSchema.ReadResourceRequest.class);
            case McpSchema.METHOD_PROMPT_GET -> JSON.convertValue(body, McpSchema.GetPromptRequest.class);
            case McpSchema.METHOD_COMPLETION_COMPLETE -> JSON.convertValue(body, McpSchema.CompleteRequest.class);
            default -> null;
        };
    }

    private static Map<String, Object> bodyOf(McpRequest request) {
        return request.getBody() != null ? request.getBody() : Map.of();
    }

    /** The longest upstream error message passed back; a longer one is cut. */
    private static final int MAX_UPSTREAM_MESSAGE = 1000;

    /**
     * The JSON-RPC error the upstream answered the call with, or {@code null} when the call got no answer.
     * A failed {@code initialize} is the session not starting, not an answer to the call, so it stays unavailable.
     */
    static McpSchema.JSONRPCResponse.JSONRPCError upstreamAnswer(Throwable failure) {
        java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        McpSchema.JSONRPCResponse.JSONRPCError found = null;
        int depth = 0;
        for (Throwable t = failure; t != null && depth < 16 && seen.add(t); t = t.getCause(), depth++) {
            String message = t.getMessage();
            if (message != null && message.toLowerCase(java.util.Locale.ROOT).contains("failed to initialize")) {
                return null;
            }
            if (found == null && t instanceof io.modelcontextprotocol.spec.McpError mcpError
                    && mcpError.getJsonRpcError() != null) {
                found = mcpError.getJsonRpcError();
            }
        }
        return found;
    }

    /**
     * The response for a JSON-RPC error the upstream answered with. An invalid request, unknown method or
     * invalid params (an unknown tool is one) is the caller's mistake: 400 {@code mcp_upstream_rejected}. Any other
     * code is the upstream failing the call: 502 {@code mcp_upstream_error}. Both carry the upstream's error as
     * {@code upstream_error} (code, message and data), so the native {@code /mcp} path can pass it back as it came.
     */
    static McpResponse upstreamErrorResponse(McpSchema.JSONRPCResponse.JSONRPCError answer, long latencyMs) {
        int rpcCode = answer.code();
        boolean callersMistake = rpcCode == McpSchema.ErrorCodes.INVALID_REQUEST
                || rpcCode == McpSchema.ErrorCodes.METHOD_NOT_FOUND
                || rpcCode == McpSchema.ErrorCodes.INVALID_PARAMS;
        int status = callersMistake ? 400 : 502;
        String code = callersMistake ? "mcp_upstream_rejected" : "mcp_upstream_error";
        String upstreamMessage = answer.message() == null ? "" : answer.message();
        if (upstreamMessage.length() > MAX_UPSTREAM_MESSAGE) {
            upstreamMessage = upstreamMessage.substring(0, MAX_UPSTREAM_MESSAGE);
        }
        Map<String, Object> upstreamError = new java.util.LinkedHashMap<>();
        upstreamError.put("code", rpcCode);
        upstreamError.put("message", upstreamMessage);
        if (answer.data() != null) {
            upstreamError.put("data", answer.data());
        }
        String message = "The MCP server answered with an error: " + upstreamMessage;
        Map<String, Object> error = new java.util.LinkedHashMap<>();
        error.put("message", message);
        error.put("type", "mcp_error");
        error.put("code", code);
        error.put(UPSTREAM_ERROR, upstreamError);
        return McpResponse.builder()
                .httpStatus(status)
                .body(Map.of("error", error))
                .latencyMs(latencyMs)
                .responseBytes(0)
                .errorCode(code)
                .errorMessage(message)
                .errorMessageQuotesContent(true)
                .build();
    }

    /** The key, inside a refusal's {@code error}, of the JSON-RPC error the upstream answered with. */
    public static final String UPSTREAM_ERROR = "upstream_error";

    /** The server could not be reached, or its session could not start: unavailable rather than failing. */
    static boolean unavailable(String reason) {
        return reason.contains("refused") || reason.contains("could not be resolved")
                || reason.contains("did not answer in time") || reason.contains("could not start")
                || reason.contains("could not be reached") || reason.contains("closed its event stream");
    }

    /**
     * The response for a result the upstream returned.
     *
     * <p>A {@code CallToolResult} with {@code isError=true} is a normal tool result in MCP: its text is for the
     * model to read and recover from. It was turned into a 502 with {@code mcp_tool_error}, so the native handler
     * answered with a JSON-RPC error, the model never saw the tool's message, and the call counted as an upstream
     * failure in audit, metrics and {@code mcp_tool_calls}. It is served as a result now, flag included.
     * {@code responseBytes} was always 0 and is the size of the serialized result.
     */
    static McpResponse resultResponse(Map<String, Object> body, long latencyMs) {
        int bytes;
        try {
            bytes = JSON.writeValueAsString(body).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        } catch (Exception e) {
            bytes = 0;
        }
        return McpResponse.builder()
                .httpStatus(200)
                .body(body)
                .latencyMs(latencyMs)
                .responseBytes(bytes)
                .build();
    }

    /**
     * Native health probe — initialize (if needed) + {@code ping}. A server on 2026-07-28, which removed
     * {@code ping}, is asked {@code server/discover} instead.
     */
    public boolean ping(McpServer server, String credential) {
        try {
            if (statelessEligible(server)) {
                Era era = era(server, credential, false);
                if (era.modern()) {
                    return probe(server, credential, era.version()).result() != null;
                }
            }
            withClient(server, credential, client -> {
                client.ping();
                return Boolean.TRUE;
            });
            return true;
        } catch (Exception e) {
            log.debug("Native MCP ping failed for {}: {}", server.getServerId(), e.getMessage());
            evict(poolKey(server));
            return false;
        }
    }

    /**
     * Native tool catalog fetch — {@code tools/list} over the live session. A server on 2026-07-28 is asked on that
     * revision, every page, and a tool whose {@code x-mcp-header} breaks the rules is left out.
     */
    public McpSchema.ListToolsResult listTools(McpServer server, String credential) {
        return listToolsWithCacheHints(server, credential).result();
    }

    /**
     * A server's tool list and the caching hints it sent with it. Tool sync records the hints and does not
     * use them: the catalog is kept until the next sync, whatever the server says.
     *
     * @param result     the tools, every page
     * @param ttlMs      the smallest {@code ttlMs} of the pages, a page without one counting as {@code 0};
     *                   {@code null} when no page had one (a handshake-era server never does)
     * @param cacheScope the {@code cacheScope} of the first page that had one, as sent, or {@code null}
     * @param extensions the extensions the server declares: its {@code server/discover} capabilities on
     *                   2026-07-28, else its {@code initialize} result; empty when it declares none, {@code null}
     *                   when that is not known
     * @param identity   the {@code serverInfo} name and version the server reported: in its
     *                   {@code server/discover} result on 2026-07-28, else in its {@code initialize} result; null when
     *                   it reported none
     * @param negotiated the extensions the gateway declared on the list request and the server declares too:
     *                   only on 2026-07-28, so the tools carry what each of them adds; empty otherwise
     */
    public record ToolList(McpSchema.ListToolsResult result, Long ttlMs, String cacheScope,
                           Map<String, Object> extensions,
                           com.dvarahq.gateway.core.mcp.McpServerIdentity identity,
                           java.util.Set<String> negotiated) {

        public ToolList {
            negotiated = negotiated != null ? java.util.Set.copyOf(negotiated) : java.util.Set.of();
        }

        public ToolList(McpSchema.ListToolsResult result, Long ttlMs, String cacheScope,
                        Map<String, Object> extensions,
                        com.dvarahq.gateway.core.mcp.McpServerIdentity identity) {
            this(result, ttlMs, cacheScope, extensions, identity, null);
        }

        public ToolList(McpSchema.ListToolsResult result, Long ttlMs, String cacheScope) {
            this(result, ttlMs, cacheScope, null, null);
        }

        public ToolList(McpSchema.ListToolsResult result, Long ttlMs, String cacheScope,
                        Map<String, Object> extensions) {
            this(result, ttlMs, cacheScope, extensions, null);
        }
    }

    /** {@link #listTools} with the caching hints the server sent. */
    public ToolList listToolsWithCacheHints(McpServer server, String credential) {
        return listToolsWithCacheHints(server, credential, Map.of());
    }

    /**
     * The same, declaring extensions to the server. On 2026-07-28 each offered extension the server declares
     * too is declared on the list request, with the settings given, so the server can describe its tools for it (MCP
     * Apps: "Servers SHOULD check client capabilities before registering UI-enabled tools"). A handshake server's
     * shared session declares none.
     */
    public ToolList listToolsWithCacheHints(McpServer server, String credential, Map<String, Object> offer) {
        if (statelessEligible(server)) {
            try {
                Era era = era(server, credential, false);
                if (era.modern()) {
                    return statelessTools(server, credential, era, offer);
                }
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
        return withSession(server, credential, session -> new ToolList(session.client.listTools(), null, null,
                session.declaredExtensions, identityOf(session.client.getServerInfo())));
    }

    /**
     * The pool key: the server's row id, or its workspace and server id when it has none. A gateway
     * serving from a bundle published by a 1.8.1 the control plane receives servers without a row id,
     * and a null key made every native call fail.
     */
    static String poolKey(McpServer server) {
        return server.getId() != null ? server.getId() : server.getWorkspaceId() + "/" + server.getServerId();
    }

    /** Drop (and close) the pooled client for a server — on config change / rotation. */
    public void evict(String serverId) {
        if (serverId == null) {
            return;
        }
        eras.remove(serverId);
        closeStdio(serverId);
        Pooled pooled = pool.remove(serverId);
        if (pooled != null) {
            close(serverId, pooled.client());
        }
    }

    public void evictAll() {
        pool.keySet().forEach(this::evict);
        stdioClients.keySet().forEach(this::closeStdio);
        eras.clear();
    }

    /**
     * Runs one call against a client for this server and credential.
     *
     * <p>A DELEGATED server is never pooled: its credential is the caller's own on-behalf-of
     * token, fixed into the transport when the client is built, so a pooled client sent the first
     * caller's token for every later caller and the upstream applied that caller's permissions to
     * everyone. Each such call gets its own client, closed afterwards.
     */
    private <T> T withClient(McpServer server, String credential, java.util.function.Function<McpSyncClient, T> call) {
        return withSession(server, credential, session -> call.apply(session.client));
    }

    /** {@link #withClient} with the session, which also holds what the server declared in {@code initialize}. */
    private <T> T withSession(McpServer server, String credential, java.util.function.Function<Session, T> call) {
        ResponseLimits workspaceLimits = limits.limitsFor(server.getWorkspaceId());
        // A server whose headers differ by caller (a template, a forwarded header) is not pooled either.
        if (server.getAuthMode() == com.dvarahq.gateway.core.mcp.McpAuthMode.DELEGATED
                || McpUpstreamAuthHeaders.perCaller(server)) {
            Session oneShot = new Session();
            try {
                newClient(server, credential, workspaceLimits, oneShot, null);
                return call.apply(oneShot);
            } catch (RuntimeException e) {
                throw oneShot.explain(e);
            } finally {
                if (oneShot.client != null) {
                    close(server.getServerId(), oneShot.client);
                }
            }
        }
        Session session = pooledSession(server, credential, workspaceLimits);
        try {
            return call.apply(session);
        } catch (RuntimeException e) {
            if (!session.unknownToServer && !sessionNotFound(e)) {
                throw session.explain(e);
            }
            // The server no longer knows the pooled session, as after a restart: it answered 404 (or 400) to
            // the session id, so it refused the request before running anything. The session is dropped, a new one is
            // started, and the call is sent once more. Only for this answer, and only once: after a timeout or any
            // other failure the server may have run the call, and a tool call is not always safe to repeat. If the new
            // session cannot start, that failure is the answer (unavailable), with no further retry.
            log.info("MCP server {} no longer knows the gateway's session (restarted?); starting a new session and "
                    + "sending the request once more", server.getServerId());
            endSession(server.getServerId(), poolKey(server), session);
            Session fresh = pooledSession(server, credential, workspaceLimits);
            try {
                return call.apply(fresh);
            } catch (RuntimeException again) {
                throw fresh.explain(again);
            }
        }
    }

    /** Whether a failure is the server saying it does not know the session id the request carried. */
    static boolean sessionNotFound(Throwable e) {
        int depth = 0;
        for (Throwable t = e; t != null && depth < 16; t = t.getCause(), depth++) {
            if (t instanceof io.modelcontextprotocol.spec.McpTransportSessionNotFoundException) {
                return true;
            }
        }
        return false;
    }

    private Session pooledSession(McpServer server, String credential, ResponseLimits workspaceLimits) {
        String fingerprint = fingerprint(server, credential, workspaceLimits);
        String key = poolKey(server);
        Session[] created = new Session[1];
        try {
            return pool.compute(key, (k, existing) -> {
                if (existing != null && existing.fingerprint().equals(fingerprint)) {
                    return existing;
                }
                if (existing != null) {
                    close(server.getServerId(), existing.client());
                }
                Session fresh = new Session();
                created[0] = fresh;
                newClient(server, credential, workspaceLimits, fresh, key);
                return new Pooled(fingerprint, fresh);
            }).session();
        } catch (RuntimeException e) {
            throw created[0] != null ? created[0].explain(e) : e;
        }
    }

    private void newClient(McpServer server, String credential, ResponseLimits workspaceLimits,
                           Session session, String poolKey) {
        java.util.function.Consumer<ResponseTooLargeException> onRefusal = refusal -> {
            session.refused.compareAndSet(null, refusal);
            // Ended off the HTTP client's thread: closing waits on the session, and a waiting call then fails.
            Thread.ofVirtual().start(() -> endSession(server.getServerId(), poolKey, session));
        };
        McpClientTransport built = buildTransport(server, credential, workspaceLimits, onRefusal);
        if (built instanceof BoundedStdioClientTransport stdio) {
            // The SDK's session does not fail its waiting calls when the server's output ends, so a process
            // that exited left the call until its request timeout. The session is ended at once instead, as after a
            // refusal. A refusal stops the process too; that call is told about the refusal, not this. When the
            // gateway closed the session itself, ending it again changes nothing.
            stdio.onEnd(() -> {
                if (session.refused.get() == null && session.gone == null) {
                    session.gone = new StatelessStdioClient.ServerGone("the STDIO MCP server exited", null);
                    Thread.ofVirtual().start(() -> endSession(server.getServerId(), poolKey, session));
                }
            });
        }
        // A server's progress goes to the call that sent its token, as it is read; any other is dropped.
        McpClientTransport transport = new ProgressRelayTransport(built,
                notification -> relayProgress(session, notification),
                failure -> {
                    if (failure instanceof io.modelcontextprotocol.spec.McpTransportSessionNotFoundException) {
                        session.unknownToServer = true;
                    }
                });
        McpSyncClient client = McpClient.sync(transport)
                .requestTimeout(requestTimeout)
                // Read on the calling thread for each call, so a shared session sends each call's own trace
                .transportContextProvider(McpUpstreamTracing::transportContext)
                .build();
        session.client = client;
        try {
            client.initialize();
        } catch (RuntimeException e) {
            close(server.getServerId(), client);
            session.client = null;
            throw e;
        }
        session.declaredExtensions = declaredIn(client.getServerCapabilities());
    }

    /**
     * The extensions a server declared in its {@code initialize} capabilities, or an empty map. Read from the
     * SDK's own type since SDK 2.1.0 kept the field; before, it was read from the raw result.
     */
    static Map<String, Object> declaredIn(McpSchema.ServerCapabilities capabilities) {
        Map<String, Object> declared = new java.util.LinkedHashMap<>();
        if (capabilities != null && capabilities.extensions() != null) {
            capabilities.extensions().forEach((id, settings) -> declared.put(id, settings != null ? settings : Map.of()));
        }
        return declared;
    }

    /**
     * Drops a session whose answer was refused, or whose STDIO process exited, so a call waiting on it fails
     * now rather than at its timeout.
     */
    private void endSession(String serverId, String poolKey, Session session) {
        if (poolKey != null) {
            pool.computeIfPresent(poolKey, (k, pooled) -> pooled.session() == session ? null : pooled);
        }
        McpSyncClient client = session.client;
        if (client != null) {
            close(serverId, client);
        }
    }

    private static void close(String serverId, McpSyncClient client) {
        try {
            client.closeGracefully();
        } catch (Exception e) {
            log.debug("Error closing MCP client for {}: {}", serverId, e.getMessage());
        }
    }

    /** Everything a client is built from, hashed, so the credential never sits in the map in plain form. */
    static String fingerprint(McpServer server, String credential) {
        return fingerprint(server, credential, null);
    }

    /** With the response limits, so a changed limit rebuilds the client that enforces it. */
    static String fingerprint(McpServer server, String credential, ResponseLimits limits) {
        String material = String.join(" ", String.valueOf(limits),
                String.valueOf(server.getTransport()), String.valueOf(server.getUrl()),
                String.valueOf(server.getEndpointPath()), String.valueOf(server.getCommand()),
                String.valueOf(server.getArgs()), String.valueOf(server.getEnv() == null ? null
                        : new java.util.TreeMap<>(server.getEnv())),
                String.valueOf(credential),
                // The placement and the resolved headers, so a changed setting or rotated secret rebuilds it
                McpUpstreamAuthHeaders.fingerprintMaterial(server),
                // A changed pin rebuilds the client or process, so the new pin is checked
                String.valueOf(server.getPins() == null ? null
                        : server.getPins().getTlsKeySha256() + " " + server.getPins().getStdio()));
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private McpClientTransport buildTransport(McpServer server, String credential, ResponseLimits limits,
                                                     java.util.function.Consumer<ResponseTooLargeException> onRefusal) {
        refuseIfUnpinned(server);
        McpTransport transport = server.getTransport() != null ? server.getTransport() : McpTransport.STREAMABLE_HTTP;
        // A SigV4 server's every request is signed by the HTTP client below, last; one that cannot be signed
        // opens no session.
        com.dvarahq.gateway.core.aws.UpstreamSigV4Signer signer = transport == McpTransport.STDIO ? null
                : McpUpstreamSigV4.signer(server, credential, clockSkew);
        return switch (transport) {
            case STREAMABLE_HTTP -> HttpClientStreamableHttpTransport.builder(server.getUrl())
                    .clientBuilder(limitedClient(server, limits, onRefusal, signer))
                    .endpoint(server.getEndpointPath() != null ? server.getEndpointPath() : "/mcp")
                    .jsonMapper(JSON)
                    .httpRequestCustomizer(McpUpstreamTracing.customizer(auth(server, credential)))
                    .maxResponseSize(sdkMessageLimit(limits))
                    .build();
            // The SDK's legacy SSE transport only logs a failed event stream and leaves the call waiting for its
            // 20-second session timeout; wrapped, the call fails at once with the stream's failure.
            case SSE -> new FailFastSseClientTransport(streamFailed -> HttpClientSseClientTransport.builder(
                            server.getUrl())
                    .clientBuilder(ResponseLimitedHttpClient.builder(clients.builder(tlsKeyPin(server), signer), limits,
                            onRefusal, streamFailed))
                    .jsonMapper(JSON)
                    .httpRequestCustomizer(McpUpstreamTracing.customizer(auth(server, credential)))
                    .maxResponseSize(sdkMessageLimit(limits))
                    .build(), requestTimeout);
            // The gateway's own STDIO transport. The SDK's stops reading at the limit but leaves the call
            // waiting for its request timeout; this one refuses the message at once and tells onRefusal.
            case STDIO -> new BoundedStdioClientTransport(stdioParams(server), JSON, sdkMessageLimit(limits),
                    onRefusal);
            default -> throw new IllegalStateException(
                    "Transport " + transport + " is not a native MCP transport (use RestMcpUpstreamConnector)");
        };
    }

    /**
     * One message's limit as the SDK takes it: {@code max-body-bytes}, the same bound the HTTP client below
     * holds one answer or one event to. Since SDK 2.0.1 every client transport bounds one message; left alone it
     * would be the SDK's 16 MiB. Over HTTP the client below refuses first, with {@code MCP_RESPONSE_TOO_LARGE}, so
     * this is a second line. A STDIO server's message is held to it by {@link BoundedStdioClientTransport}, which
     * refuses it with {@code MCP_RESPONSE_TOO_LARGE} as soon as it passes the limit. Off, or over
     * {@code Integer.MAX_VALUE}, is {@code Integer.MAX_VALUE}.
     */
    static int sdkMessageLimit(ResponseLimits limits) {
        long body = limits.maxBodyBytes();
        return body <= 0 || body > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) body;
    }

    /**
     * HTTP/1.1 through the guarded client, which checks the address it connects to, with every answer held to
     * the limits. A STDIO server is a local process, not an HTTP answer; its messages are held by
     * {@link BoundedStdioClientTransport} instead ({@link #sdkMessageLimit}).
     */
    private java.net.http.HttpClient.Builder limitedClient(McpServer server, ResponseLimits limits,
            java.util.function.Consumer<ResponseTooLargeException> onRefusal,
            com.dvarahq.gateway.core.aws.UpstreamSigV4Signer signer) {
        refuseIfUnpinned(server);
        return ResponseLimitedHttpClient.builder(clients.builder(tlsKeyPin(server), signer), limits, onRefusal);
    }

    /** Each host's clock skew, shared by every SigV4 server this connector signs for. */
    private com.dvarahq.gateway.core.aws.AwsClockSkew clockSkew = new com.dvarahq.gateway.core.aws.AwsClockSkew();

    public void setClockSkew(com.dvarahq.gateway.core.aws.AwsClockSkew clockSkew) {
        if (clockSkew != null) {
            this.clockSkew = clockSkew;
        }
    }

    /** The TLS key an HTTP server must present, or null when none is pinned. */
    static String tlsKeyPin(McpServer server) {
        return server.getTransport() != McpTransport.STDIO && server.getPins() != null
                ? server.getPins().getTlsKeySha256() : null;
    }

    /** For tests: the trust a pinned connection starts from, so a test server's own certificate authority is trusted. */
    void baseTrustForTests(javax.net.ssl.X509TrustManager trust) {
        clients.baseTrustForTests(trust);
    }

    /**
     * OWASP MCP04: before a STDIO server's process starts, what its command runs is read again and compared
     * with its pin. A pin taken for another command or other arguments does not apply: the command was edited since,
     * and the control plane pins it again. A mismatch, or nothing readable where a pin exists, starts nothing.
     *
     * <p>A command that runs a script or an executable has no host-free pin, so the control plane does not take one;
     * the first gateway sync takes it here, before its start. Until a pin is held for the command, such a server is
     * not started ({@link McpServerNotPinned}), so nothing runs unchecked before that sync. A package or an image with
     * no pin (a tag, no exact version) starts as before: no file on any host would pin it.
     *
     * <p>Public so a test whose JVM cannot start a STDIO process (the control plane's marker is on its class path) still runs
     * the check every start runs.
     *
     * @throws McpServerPinMismatch when the command no longer runs what it is pinned to
     * @throws McpServerNotPinned   when a script or an executable has no pin yet
     */
    public static void checkStdioPin(McpServer server) {
        McpStdioFingerprint pinned = server.getPins() != null ? server.getPins().getStdio() : null;
        if (pinned == null || !pinned.takenFor(server.getCommand(), server.getArgs())) {
            if (StdioFingerprints.hostDependent(server)) {
                throw McpServerNotPinned.of(server,
                        server.getPins() != null ? server.getPins().getStdioUnpinned() : null);
            }
            return;
        }
        StdioFingerprints.Observation seen = StdioFingerprints.observe(server);
        if (seen.fingerprint() == null || !pinned.sameAs(seen.fingerprint())) {
            throw McpServerPinMismatch.stdio(server, pinned, seen.fingerprint(), seen.unpinned());
        }
    }

    /**
     * The pin mismatch behind a failure: a STDIO start that was refused, or an HTTPS handshake that found
     * another TLS key. Null for any other failure.
     */
    public McpServerPinMismatch pinMismatch(McpServer server, Throwable failure) {
        McpServerPinMismatch direct = McpServerPinMismatch.find(failure);
        if (direct != null) {
            return direct;
        }
        String pin = tlsKeyPin(server);
        if (pin == null) {
            return null;
        }
        TlsKeyPinTrustManager.Mismatch tls = TlsKeyPinTrustManager.find(failure);
        // A host with several addresses fails with its last address's error, which may hide the handshake that found
        // another key; that finding is kept by the client until a handshake finds the pinned key again.
        String found = tls != null ? tls.found : clients.lastMismatch(pin);
        return found != null ? McpServerPinMismatch.tlsKey(server, pin, found) : null;
    }

    /** Told of each call refused for a pin mismatch, on the gateway, to record it. */
    private volatile java.util.function.BiConsumer<McpServer, McpServerPinMismatch> pinMismatchListener;

    public void setPinMismatchListener(java.util.function.BiConsumer<McpServer, McpServerPinMismatch> listener) {
        this.pinMismatchListener = listener;
    }

    /** Refuses a server that is not pinned where its workspace asks; absent, none is refused for that. */
    private volatile UnpinnedServerRefusal unpinnedRefusal;

    public void setUnpinnedRefusal(UnpinnedServerRefusal unpinnedRefusal) {
        this.unpinnedRefusal = unpinnedRefusal;
    }

    /**
     * Refuses before a process starts or a connection opens. Asked where a call begins, where a session's transport
     * is built, where a STDIO process's parameters are built and where an HTTP client is built, so a call, a tool
     * list, a probe and a sync on either revision all ask.
     */
    private void refuseIfUnpinned(McpServer server) {
        String unpinned = refusesUnpinned(server);
        if (unpinned != null) {
            throw new UnpinnedServerRefusal.Refused(server, unpinned);
        }
    }

    /** Why the server is refused as not pinned, or null; the routing step and the tool sync ask before they reach it. */
    public String refusesUnpinned(McpServer server) {
        UnpinnedServerRefusal refusal = unpinnedRefusal;
        return refusal != null ? refusal.refuses(server) : null;
    }

    /** Told of each start refused because a script or an executable has no pin yet, on the gateway. */
    private volatile java.util.function.BiConsumer<McpServer, McpServerNotPinned> notPinnedListener;

    public void setNotPinnedListener(java.util.function.BiConsumer<McpServer, McpServerNotPinned> listener) {
        this.notPinnedListener = listener;
    }

    /**
     * The answer to a call whose STDIO server was not started because its script or executable has no pin yet:
     * 503, since a gateway sync takes the pin and the server then starts. Nothing was started.
     */
    private McpResponse notPinnedResponse(McpServer server, McpServerNotPinned refusal, long latencyMs) {
        log.warn("MCP call refused, the STDIO server has no pin yet: server={} command={} reason={}. Run Sync Tools for "
                + "it; the gateway that syncs it takes the pin.", server.getServerId(), server.getCommand(),
                refusal.reason());
        var listener = notPinnedListener;
        if (listener != null) {
            try {
                listener.accept(server, refusal);
            } catch (RuntimeException e) {
                log.error("Could not record the unpinned start of MCP server {}: {}", server.getServerId(),
                        e.getMessage());
            }
        }
        String message = refusal.getMessage();
        return McpResponse.builder()
                .httpStatus(503)
                .body(Map.of("error", Map.of("message", message, "type", "mcp_error",
                        "code", McpServerNotPinned.ERROR_CODE)))
                .latencyMs(latencyMs)
                .responseBytes(0)
                .errorCode(McpServerNotPinned.ERROR_CODE)
                .errorMessage(message)
                .build();
    }

    private McpResponse pinMismatchResponse(McpServer server, McpServerPinMismatch mismatch, long latencyMs) {
        log.warn("MCP call refused, the server is not what it is pinned to: server={} pin={} pinned={} found={}",
                server.getServerId(), mismatch.pin(), mismatch.pinned(), mismatch.foundText());
        var listener = pinMismatchListener;
        if (listener != null) {
            try {
                listener.accept(server, mismatch);
            } catch (RuntimeException e) {
                log.error("Could not record the pin mismatch of MCP server {}: {}", server.getServerId(),
                        e.getMessage());
            }
        }
        String message = "MCP server '" + server.getServerId() + "' was not called: "
                + ("tls_key".equals(mismatch.pin()) ? "its TLS key is not the pinned one."
                        : "its command no longer runs what it is pinned to.")
                + " An operator must approve the change.";
        return McpResponse.builder()
                .httpStatus(502)
                .body(Map.of("error", Map.of("message", message, "type", "mcp_error",
                        "code", McpServerPinMismatch.ERROR_CODE)))
                .latencyMs(latencyMs)
                .responseBytes(0)
                .errorCode(McpServerPinMismatch.ERROR_CODE)
                .errorMessage(message)
                .build();
    }

    private ServerParameters stdioParams(McpServer server) {
        StdioHost.check(server.getServerId());   // the control plane starts no STDIO server, before the pin is even read
        if (!stdioEnabled) {
            // The operator turned STDIO off. Every STDIO start, on both revisions and for a call, a tool list, a
            // probe or a sync, builds its parameters here, so none starts.
            throw new StdioSwitch.StdioDisabled(server.getServerId());
        }
        checkStdioPin(server);   // every process start, on both revisions, comes through here
        refuseIfUnpinned(server);
        ServerParameters.Builder b = ServerParameters.builder(server.getCommand());
        if (server.getArgs() != null) {
            b.args(server.getArgs());
        }
        if (server.getEnv() != null) {
            b.env(server.getEnv());
        }
        return b.build();
    }

    /**
     * Adds the credential, where the server puts it, and the call's extra headers to every outbound MCP HTTP request.
     * This was always {@code Authorization: Bearer <credential>}, which is still the default.
     */
    private static McpSyncHttpClientRequestCustomizer auth(McpServer server, String credential) {
        Map<String, String> headers = McpUpstreamAuthHeaders.headers(server, credential);
        return (builder, method, uri, body, context) -> headers.forEach(builder::header);
    }

    /**
     * A tool call on a handshake revision. When the caller asked for progress, the server is sent a token of
     * the gateway's own, registered on the session for as long as the call runs.
     */
    private static McpSchema.CallToolResult callTool(Session session, McpRequest request) {
        McpSchema.CallToolRequest call = toCallToolRequest(request);
        com.dvarahq.gateway.core.mcp.McpProgressListener listener = request.getProgressListener();
        if (listener == null) {
            return session.client.callTool(call);
        }
        String token = progressToken();
        session.progress.put(token, listener);
        try {
            return session.client.callTool(McpSchema.CallToolRequest.builder()
                    .name(call.name()).arguments(call.arguments()).progressToken(token).build());
        } finally {
            session.progress.remove(token);
        }
    }

    /** One server notification to the call that sent its token; a token no running call sent is dropped. */
    static void relayProgress(Session session, McpSchema.ProgressNotification notification) {
        com.dvarahq.gateway.core.mcp.McpProgressListener listener =
                notification.progressToken() instanceof String token ? session.progress.get(token) : null;
        if (listener == null || notification.progress() == null) {
            log.debug("Dropped an MCP progress notification for a token no running call sent");
            return;
        }
        try {
            listener.onProgress(notification.progress(), notification.total(), notification.message());
        } catch (RuntimeException e) {
            log.debug("Could not pass on an MCP progress notification: {}", e.toString());
        }
    }

    private static final java.security.SecureRandom TOKENS = new java.security.SecureRandom();

    /**
     * A progress token for one upstream call: random, so no server can name another call's, and never the
     * caller's own. "Progress tokens ... MUST be unique across all active requests."
     */
    static String progressToken() {
        byte[] bytes = new byte[16];
        TOKENS.nextBytes(bytes);
        return "dvara-progress-" + java.util.HexFormat.of().formatHex(bytes);
    }

    private static McpSchema.CallToolRequest toCallToolRequest(McpRequest request) {
        Map<String, Object> body = request.getBody() != null ? request.getBody() : Map.of();
        String name = request.getToolName() != null ? request.getToolName() : (String) body.get("name");
        @SuppressWarnings("unchecked")
        Map<String, Object> args = body.get("arguments") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();
        return new McpSchema.CallToolRequest(name, args);
    }

    // --- MCP 2026-07-28 to the upstream server ---------------------------------------------------------

    /** The stateless revisions this connector speaks, newest first. */
    static final List<String> STATELESS_VERSIONS = List.of(com.dvarahq.mcp.core.McpDiscovery.STATELESS_PROTOCOL_VERSION);

    /**
     * How long a server's revision is kept before it is asked again. The specification lets a client keep it for the
     * life of the origin, re-asking when it stops holding; a fixed bound also notices a server that was upgraded.
     */
    static final Duration ERA_TTL = Duration.ofMinutes(15);

    /** The code for a server that lists no revision the gateway speaks. */
    public static final String NO_SHARED_REVISION = "mcp_protocol_version_unsupported";

    /** The requests on which a 2026-07-28 server may answer {@code input_required} (MRTR). */
    static final java.util.Set<String> INPUT_REQUIRED_METHODS = java.util.Set.of(McpSchema.METHOD_TOOLS_CALL,
            McpSchema.METHOD_RESOURCES_READ, McpSchema.METHOD_PROMPT_GET);

    /** The most {@code tools/list} pages a sync reads from one server. */
    static final int MAX_TOOL_PAGES = 100;

    /**
     * The client capabilities a caller may have declared that the gateway passes on. Never {@code sampling}: that one
     * is the gateway's own, declared only when it answers sampling itself.
     */
    static final List<String> RELAYED_CAPABILITIES = List.of("elicitation", "roots");

    /**
     * What the connector knows of a server's revision: {@code version} is the stateless revision both sides speak, or
     * {@code null} for a server on a handshake revision, reached through the SDK. {@code capabilities} is what its
     * {@code server/discover} offered, or {@code null} when it was not read.
     */
    record Era(String fingerprint, String version, Map<String, Object> capabilities, long expiresAtNanos,
               boolean keep, com.dvarahq.gateway.core.mcp.McpServerIdentity identity) {

        Era(String fingerprint, String version, Map<String, Object> capabilities, long expiresAtNanos, boolean keep) {
            this(fingerprint, version, capabilities, expiresAtNanos, keep, null);
        }

        boolean modern() {
            return version != null;
        }
    }

    /** The name and version in an SDK {@code serverInfo}, or null when the server sent none. */
    static com.dvarahq.gateway.core.mcp.McpServerIdentity identityOf(McpSchema.Implementation info) {
        return info == null ? null : com.dvarahq.gateway.core.mcp.McpServerIdentity.of(info.name(), info.version());
    }

    /** The {@code serverInfo} a {@code server/discover} result carries in its {@code _meta}, or null. */
    static com.dvarahq.gateway.core.mcp.McpServerIdentity identityOf(Map<String, Object> discoverResult) {
        if (discoverResult == null || !(discoverResult.get("_meta") instanceof Map<?, ?> meta)
                || !(meta.get(StatelessMcpClient.META_SERVER_INFO) instanceof Map<?, ?> info)) {
            return null;
        }
        return com.dvarahq.gateway.core.mcp.McpServerIdentity.of(
                info.get("name") instanceof String n ? n : null,
                info.get("version") instanceof String v ? v : null);
    }

    /** The revision each server was found on, by pool key. */
    private final ConcurrentHashMap<String, Era> eras = new ConcurrentHashMap<>();

    /** The server lists only revisions the gateway does not speak. Its message is the list. */
    static final class NoSharedRevision extends RuntimeException {
        NoSharedRevision(String supported) {
            super(supported, null, false, false);
        }
    }

    /**
     * Whether a server can be on 2026-07-28 here: Streamable HTTP, and STDIO. The deprecated SSE transport
     * stays on the SDK; it is being retired ({@link LegacyTransportSunset}).
     */
    static boolean statelessEligible(McpServer server) {
        return server.getTransport() == null || server.getTransport() == McpTransport.STREAMABLE_HTTP
                || stdio(server);
    }

    private static boolean stdio(McpServer server) {
        return server.getTransport() == McpTransport.STDIO;
    }

    /** The revision a handshake agreed, as the SDK client holds it. */
    private static String negotiated(McpSyncClient client) {
        McpSchema.InitializeResult init = client.getCurrentInitializationResult();
        return init != null ? init.protocolVersion() : null;
    }

    /**
     * The revision to call a server on: the kept one, or, when there is none, it expired, its settings or
     * credential changed, or {@code refresh} is set, the one a fresh {@code server/discover} finds.
     */
    Era era(McpServer server, String credential, boolean refresh) throws java.io.IOException {
        String key = poolKey(server);
        // A DELEGATED server's credential is each caller's own; the revision is the server's, so it is kept once.
        String fingerprint = fingerprint(server,
                server.getAuthMode() == com.dvarahq.gateway.core.mcp.McpAuthMode.DELEGATED ? null : credential,
                limits.limitsFor(server.getWorkspaceId()));
        Era kept = eras.get(key);
        if (!refresh && kept != null && kept.fingerprint().equals(fingerprint)
                && System.nanoTime() - kept.expiresAtNanos() < 0
                && (!kept.modern() || !stdio(server) || stdioAlive(key))) {
            return kept;
        }
        Era found = discover(server, credential, fingerprint);
        if (found.keep()) {
            eras.put(key, found);
        } else {
            eras.remove(key);
        }
        if (stdio(server) && !found.modern()) {
            // A STDIO server on a handshake revision gets a fresh process from the SDK path, which opens it
            // with initialize. The process the probe ran on is stopped, off the caller's thread.
            PooledStdio probed = stdioClients.remove(key);
            if (probed != null) {
                Thread.ofVirtual().start(() -> probed.client().close());
            }
        }
        log.debug("MCP server revision: server={} revision={}", server.getServerId(),
                found.modern() ? found.version() : "handshake");
        return found;
    }

    /**
     * Learns a server's revision the way the specification's Streamable HTTP binding describes: "attempt a modern
     * request and inspect the body of a {@code 400 Bad Request} before falling back". The request is
     * {@code server/discover}, which every 2026-07-28 server "MUST implement".
     * <ul>
     *   <li>A result: the newest revision both sides list (BR-001). A list with only handshake revisions is a
     *       handshake server.</li>
     *   <li>{@code -32022}: the server is modern; the revision is chosen from its {@code data.supported}.</li>
     *   <li>{@code -32020} or {@code -32021}: the server is modern and took the version sent.</li>
     *   <li>Anything else is "a legacy server": the call goes through {@code initialize}, as before (BR-002). A 401 or
     *       403 says nothing about the revision, so that answer is used once and not kept.</li>
     * </ul>
     */
    private Era discover(McpServer server, String credential, String fingerprint) throws java.io.IOException {
        // A STDIO server's revision is kept for the life of its process, as the specification says a client
        // SHOULD; the process ending, a changed command and a refused revision each ask again.
        long expires = System.nanoTime() + (stdio(server) ? STDIO_ERA_TTL : ERA_TTL).toNanos();
        StatelessMcpClient.Answer answer;
        try {
            answer = probe(server, credential, STATELESS_VERSIONS.getFirst());
        } catch (java.io.IOException e) {
            if (!stdio(server) || ResponseTooLargeException.find(e) != null) {
                throw e;
            }
            // On STDIO: "The server returns any other error, or does not respond within a reasonable timeout:
            // the server is legacy. Fall back to the initialize handshake." A server that exits on a request before
            // initialize, or does not start, is left to the handshake path, which reports it as before.
            log.debug("STDIO MCP server gave no 2026-07-28 answer; using the handshake: server={} reason={}",
                    server.getServerId(), e.getMessage());
            return new Era(fingerprint, null, null, expires, true);
        }
        if (answer.result() != null) {
            Object supported = answer.result().get("supportedVersions");
            if (!(supported instanceof List<?> list)) {
                return new Era(fingerprint, null, null, expires, true);
            }
            String version = choose(list);
            Map<String, Object> discovered = answer.result();
            if (version != null && !version.equals(STATELESS_VERSIONS.getFirst())) {
                discovered = probe(server, credential, version).result();
            }
            return new Era(fingerprint, version, capabilitiesOf(discovered), expires, true, identityOf(discovered));
        }
        if (answer.error() != null && answer.error().code() == StatelessMcpClient.UNSUPPORTED_PROTOCOL_VERSION) {
            Object supported = answer.error().data() instanceof Map<?, ?> data ? data.get("supported") : null;
            String version = choose(supported instanceof List<?> list ? list : List.of());
            if (version == null) {
                return new Era(fingerprint, null, null, expires, true);
            }
            StatelessMcpClient.Answer again = probe(server, credential, version);
            return new Era(fingerprint, version, again.result() != null ? capabilitiesOf(again.result()) : null,
                    expires, true, identityOf(again.result()));
        }
        if (answer.modernError()) {
            return new Era(fingerprint, STATELESS_VERSIONS.getFirst(), null, expires, true);
        }
        boolean authRefusal = answer.status() == 401 || answer.status() == 403;
        return new Era(fingerprint, null, null, expires, !authRefusal);
    }

    /**
     * The newest stateless revision in a server's list, or {@code null} when the list has a handshake revision and no
     * stateless one we speak. A list with neither is refused: the connector never uses a revision the server did not
     * list (BR-001).
     */
    static String choose(List<?> supported) {
        for (String version : STATELESS_VERSIONS) {
            if (supported.contains(version)) {
                return version;
            }
        }
        for (Object listed : supported) {
            // Dates compare as text; a revision before the stateless one is a handshake revision.
            if (listed instanceof String v && v.compareTo(STATELESS_VERSIONS.getLast()) < 0) {
                return null;
            }
        }
        throw new NoSharedRevision(String.valueOf(supported));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> capabilitiesOf(Map<String, Object> discoverResult) {
        return discoverResult != null && discoverResult.get("capabilities") instanceof Map<?, ?> c
                ? (Map<String, Object>) c : Map.of();
    }

    /**
     * {@code server/discover} on one revision. On STDIO a legacy server may never answer it, so the probe waits
     * {@link #STDIO_PROBE_TIMEOUT}, not a call's full timeout.
     */
    private StatelessMcpClient.Answer probe(McpServer server, String credential, String version)
            throws java.io.IOException {
        if (stdio(server)) {
            return stdioClient(server).send(version, com.dvarahq.mcp.core.McpDiscovery.METHOD, Map.of(), Map.of(),
                    null, stdioProbeTimeout);
        }
        return statelessClient(server, credential).send(version, com.dvarahq.mcp.core.McpDiscovery.METHOD, Map.of(), Map.of(),
                credential, Map.of(), null);
    }

    /**
     * How long a STDIO server has to answer the {@code server/discover} probe before it is taken to be on a handshake
     * revision. The specification leaves it to the client: "does not respond within a reasonable timeout".
     * It also covers a server's start-up, so it is not short.
     */
    static final Duration STDIO_PROBE_TIMEOUT = Duration.ofSeconds(10);

    private volatile Duration stdioProbeTimeout = STDIO_PROBE_TIMEOUT;

    /** A shorter probe wait, for a test of a server that never answers it. */
    void stdioProbeTimeoutForTests(Duration timeout) {
        this.stdioProbeTimeout = timeout;
    }

    /**
     * Starts the server's 2026-07-28 STDIO process now, so a test can wait until it is reading before the probe's
     * shorter wait starts to count. The next call uses this process.
     */
    void startStdioForTests(McpServer server) throws java.io.IOException {
        stdioClient(server);
    }

    /**
     * How long a STDIO server's revision is kept: for the life of its process. The bound only keeps the clock
     * arithmetic safe; the process ending is what asks again.
     */
    static final Duration STDIO_ERA_TTL = Duration.ofDays(365);

    /**
     * The 2026-07-28 client of each STDIO server, by pool key: one process per server per pod, shared by every
     * caller, as the handshake path's pooled process is. Rebuilt when the command, arguments, environment or limits
     * change, or when the process has ended. There is no credential to fingerprint: a STDIO server reads its own from
     * its environment.
     */
    private final ConcurrentHashMap<String, PooledStdio> stdioClients = new ConcurrentHashMap<>();

    private record PooledStdio(String fingerprint, StatelessStdioClient client) {
    }

    /** The server's running 2026-07-28 STDIO client, started when there is none or it has ended. */
    private StatelessStdioClient stdioClient(McpServer server) throws java.io.IOException {
        ResponseLimits workspaceLimits = limits.limitsFor(server.getWorkspaceId());
        String fingerprint = fingerprint(server, null, workspaceLimits);
        java.io.IOException[] failed = new java.io.IOException[1];
        PooledStdio pooled = stdioClients.compute(poolKey(server), (k, existing) -> {
            if (existing != null && existing.fingerprint().equals(fingerprint) && existing.client().alive()) {
                return existing;
            }
            if (existing != null) {
                existing.client().close();
            }
            try {
                return new PooledStdio(fingerprint, new StatelessStdioClient(stdioParams(server), JSON,
                        sdkMessageLimit(workspaceLimits), requestTimeout, CLIENT_INFO));
            } catch (java.io.IOException e) {
                failed[0] = e;
                return null;
            }
        });
        if (pooled == null) {
            throw failed[0];
        }
        return pooled.client();
    }

    /** Whether the server's 2026-07-28 STDIO process is still running. */
    private boolean stdioAlive(String key) {
        PooledStdio pooled = stdioClients.get(key);
        return pooled != null && pooled.client().alive();
    }

    /** Stops a server's 2026-07-28 STDIO process, if it has one. */
    private void closeStdio(String key) {
        PooledStdio pooled = stdioClients.remove(key);
        if (pooled != null) {
            pooled.client().close();
        }
    }

    /**
     * A 2026-07-28 client for one call: the server's STDIO process, or one through the guarded, size-limited
     * HTTP client.
     */
    private StatelessMcpChannel statelessClient(McpServer server, String credential) throws java.io.IOException {
        if (stdio(server)) {
            return stdioClient(server);
        }
        ResponseLimits workspaceLimits = limits.limitsFor(server.getWorkspaceId());
        java.net.http.HttpClient http = limitedClient(server, workspaceLimits, refusal -> { },
                        McpUpstreamSigV4.signer(server, credential, clockSkew))
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
        return new StatelessMcpClient(http, endpointOf(server), JSON, requestTimeout, CLIENT_INFO,
                sent -> McpUpstreamAuthHeaders.headers(server, sent));
    }

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    /** The gateway as the client it says it is, in each request's {@code _meta}. */
    static final Map<String, Object> CLIENT_INFO = Map.of("name", com.dvarahq.mcp.core.McpDiscovery.SERVER_NAME,
            "version", java.util.Objects.requireNonNullElse(
                    NativeMcpUpstreamConnector.class.getPackage().getImplementationVersion(), "dev"));

    /** The server's MCP endpoint, as the SDK transport builds it: the endpoint path resolved against the URL. */
    static java.net.URI endpointOf(McpServer server) {
        String path = server.getEndpointPath() != null ? server.getEndpointPath() : "/mcp";
        return java.net.URI.create(server.getUrl()).resolve(path);
    }

    /**
     * One governed call on 2026-07-28, or {@code null} when the server is on a handshake revision and the SDK path
     * should take it. A {@code -32022}, or a refusal with no modern error in it, on a kept revision means the kept
     * revision no longer holds: it is dropped, the server is asked again once and the call is sent once more.
     */
    private McpResponse forwardStateless(McpRequest request, McpServer server, long start)
            throws java.io.IOException {
        String credential = request.getResolvedCredential();
        Era era = era(server, credential, false);
        if (!era.modern()) {
            return null;
        }
        String op = request.getOperation();
        String missing = era.capabilities() == null ? null : missingCapability(op, era.capabilities());
        if (missing != null) {
            throw new CapabilityNotOffered(missing);
        }
        if (com.dvarahq.mcp.core.tasks.McpTasks.METHODS.contains(op) && !negotiate(request.getGrantedExtensions(),
                extensionsOf(era.capabilities())).contains(com.dvarahq.mcp.core.tasks.McpTasks.EXTENSION_ID)) {
            // The Tasks extension: servers "MUST return" -32021 to a client that did not declare it. The
            // gateway does not send a task method a server would refuse that way, and says why instead.
            return tasksNotNegotiated(op, System.currentTimeMillis() - start,
                    "no longer declares the Tasks extension (" + com.dvarahq.mcp.core.tasks.McpTasks.EXTENSION_ID
                            + ").");
        }
        StatelessMcpClient.Answer answer = sendStateless(request, server, era);
        if (staleEra(answer)) {
            log.info("MCP server refused its kept revision; asking it again: server={} status={} code={}",
                    server.getServerId(), answer.status(), answer.error() != null ? answer.error().code() : null);
            era = era(server, credential, true);
            if (!era.modern()) {
                return null;
            }
            answer = sendStateless(request, server, era);
        }
        request.setUpstreamProtocolVersion(era.version());
        long latencyMs = System.currentTimeMillis() - start;
        if (answer.error() != null) {
            return statelessErrorResponse(answer.error(), latencyMs);
        }
        if (answer.result() == null) {
            throw new StatelessMcpClient.HttpStatusException(answer.status());
        }
        Map<String, Object> result = answer.result();
        Object resultType = result.get("resultType");
        // "include any additional values of supported extensions that are advertised via capabilities": a
        // result type an extension adds is known only on a call where that extension is in use.
        // A task is a result only of a request the extension lets a server augment: "A client that receives
        // CreateTaskResult in response to an unsupported request type MUST interpret this as an invalid response".
        boolean task = com.dvarahq.mcp.core.tasks.McpTasks.RESULT_TYPE.equals(resultType);
        boolean known = resultType == null || "complete".equals(resultType)
                || "input_required".equals(resultType) && INPUT_REQUIRED_METHODS.contains(op)
                || resultType instanceof String type
                        && relays.resultTypes(request.getNegotiatedExtensions()).contains(type)
                        && (!task || com.dvarahq.mcp.core.tasks.McpTasks.AUGMENTED_METHODS.contains(op));
        if (!known) {
            // "A resultType of any value unrecognized by the client MUST be considered invalid."
            String message = "The MCP server answered " + op + " with a result type the gateway does not accept.";
            log.warn("MCP server answered with an unknown resultType: server={} op={}", server.getServerId(), op);
            Map<String, Object> error = new java.util.LinkedHashMap<>();
            error.put("message", message);
            error.put("type", "mcp_error");
            error.put("code", "mcp_upstream_error");
            if (resultType instanceof String type) {
                // Which type, so McpTaskFilter can record a task the call did not negotiate. Server text: cut.
                error.put("result_type", type.length() > 64 ? type.substring(0, 64) : type);
            }
            return McpResponse.builder()
                    .httpStatus(502)
                    .body(Map.of("error", error))
                    .latencyMs(latencyMs).responseBytes(0)
                    .errorCode("mcp_upstream_error").errorMessage(message)
                    .build();
        }
        if (McpSchema.METHOD_TOOLS_LIST.equals(op)) {
            result.put("tools", validTools(server, result.get("tools")));
        }
        // A task's ttlMs is how long the server keeps the task, not a cache hint, so it goes to the caller.
        boolean taskShaped = task || com.dvarahq.mcp.core.tasks.McpTasks.METHODS.contains(op);
        McpResponse served = resultResponse(asServed(result, taskShaped), latencyMs);
        if (!taskShaped && (resultType == null || "complete".equals(resultType))) {
            // Kept beside the result, not in it. The gateway's own hint to its caller is bounded by these.
            served.setUpstreamTtlMs(ttlOf(result.get("ttlMs")));
            served.setUpstreamCacheScope(result.get("cacheScope") instanceof String scope ? scope : null);
        }
        return served;
    }

    /** A task method the gateway does not send: the task cannot be continued on this server as it is now. */
    private static McpResponse tasksNotNegotiated(String op, long latencyMs, String why) {
        String message = "The MCP server " + why + " " + op + " was not sent.";
        return McpResponse.builder()
                .httpStatus(502)
                .body(Map.of("error", Map.of("message", message, "type", "mcp_error",
                        "code", "mcp_tasks_not_negotiated")))
                .latencyMs(latencyMs).responseBytes(0)
                .errorCode("mcp_tasks_not_negotiated").errorMessage(message)
                .build();
    }

    /**
     * A server's {@code ttlMs} as the specification tells a client to read it: a number, with a negative one
     * treated as {@code 0}. {@code null} when it is absent or not a number, which a client also treats as {@code 0}.
     */
    public static Long ttlOf(Object value) {
        if (!(value instanceof Number number) || Double.isNaN(number.doubleValue())
                || Double.isInfinite(number.doubleValue())) {
            return null;
        }
        return Math.max(0L, number.longValue());
    }

    /**
     * The kept revision no longer holds: the server named other versions ({@code -32022}), or refused with a 400, 404
     * or 405 that carries no modern error. "If the body is empty or is not a recognized modern JSON-RPC error, fall
     * back"; a 404 with {@code -32601} is a modern server's "method not found", and stands.
     */
    static boolean staleEra(StatelessMcpClient.Answer answer) {
        if (answer.error() != null && answer.error().code() == StatelessMcpClient.UNSUPPORTED_PROTOCOL_VERSION) {
            return true;
        }
        if (answer.result() != null || answer.modernError()) {
            return false;
        }
        return switch (answer.status()) {
            case 400, 405 -> true;
            case 404 -> answer.error() == null || answer.error().code() != McpSchema.ErrorCodes.METHOD_NOT_FOUND;
            default -> false;
        };
    }

    private StatelessMcpClient.Answer sendStateless(McpRequest request, McpServer server, Era era)
            throws java.io.IOException {
        String op = request.getOperation();
        // An extension is declared to the server only when the caller was granted it and the server declares
        // it. The server's data for any other is removed on the way back (McpExtensionRelayFilter).
        Map<String, Object> upstream = extensionsOf(era.capabilities());
        request.setUpstreamExtensions(upstream);
        request.setNegotiatedExtensions(negotiate(request.getGrantedExtensions(), upstream));
        Map<String, Object> params = statelessParams(request);
        // On STDIO "There is no header layer", so no Mcp-Param-* headers either.
        Map<String, String> paramHeaders = McpSchema.METHOD_TOOLS_CALL.equals(op) && !stdio(server)
                ? McpParamHeaders.forCall(inputSchemaOf(server, request.getToolName()),
                        params.get("arguments") instanceof Map<?, ?> a ? a : Map.of())
                : Map.of();
        // A tool call whose caller asked for progress asks the server for it, under a token of the gateway's own.
        StatelessMcpClient.Progress progress = McpSchema.METHOD_TOOLS_CALL.equals(op)
                && request.getProgressListener() != null
                ? new StatelessMcpClient.Progress(progressToken(), request.getProgressListener()) : null;
        return statelessClient(server, request.getResolvedCredential()).send(era.version(), op, params,
                clientCapabilities(request),
                request.getResolvedCredential(), paramHeaders, progress);
    }

    /**
     * The params a call sends on 2026-07-28. A tool call carries its name and arguments, and on an MRTR retry the
     * caller's {@code inputResponses} and {@code requestState} unchanged: the revision says the client "MUST echo back
     * the exact value" of the state. Other operations send their body. The caller's own {@code _meta} is not sent;
     * the gateway is the client here.
     */
    static Map<String, Object> statelessParams(McpRequest request) {
        Map<String, Object> body = bodyOf(request);
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        if (McpSchema.METHOD_TOOLS_CALL.equals(request.getOperation())) {
            params.put("name", request.getToolName() != null ? request.getToolName() : body.get("name"));
            params.put("arguments", body.get("arguments") instanceof Map<?, ?> a ? a : Map.of());
        } else {
            params.putAll(body);
        }
        for (String field : List.of("inputResponses", "requestState")) {
            if (body.containsKey(field) && INPUT_REQUIRED_METHODS.contains(request.getOperation())) {
                params.put(field, body.get(field));
            }
        }
        params.remove("_meta");
        return params;
    }

    /**
     * The capabilities declared for one call: {@code elicitation} and {@code roots} when the caller declared them and
     * its surface can carry a round trip back. "Servers MUST NOT send an inputRequests that the client has not
     * declared support for", so a server is never invited to ask for what the caller cannot answer. {@code sampling}
     * is declared, as an empty object, only when the gateway itself answers sampling on this call through the LLM plane
     * ({@link McpRequest#isSamplingByGateway()}), never because the caller declared it. {@code sampling.tools} is
     * declared only when the workspace also lets the model use the server's tools
     * ({@link McpRequest#isSamplingToolsByGateway()}); {@code sampling.context} never is, so a server must not ask
     * for other servers' context.
     */
    static Map<String, Object> clientCapabilities(McpRequest request) {
        Map<String, Object> capabilities = new java.util.LinkedHashMap<>();
        if (request.isInputRequestsRelayable() && request.getMcpClientCapabilities() != null) {
            for (String name : RELAYED_CAPABILITIES) {
                if (request.getMcpClientCapabilities().contains(name)) {
                    capabilities.put(name, Map.of());
                }
            }
        }
        if (request.isSamplingByGateway()) {
            capabilities.put("sampling", request.isSamplingToolsByGateway() ? Map.of("tools", Map.of()) : Map.of());
        }
        // The extensions negotiated for this call, each with the settings the caller sent.
        if (request.getNegotiatedExtensions() != null && !request.getNegotiatedExtensions().isEmpty()
                && request.getGrantedExtensions() != null) {
            Map<String, Object> extensions = new java.util.LinkedHashMap<>();
            for (String id : request.getNegotiatedExtensions()) {
                Object settings = request.getGrantedExtensions().get(id);
                extensions.put(id, settings != null ? settings : Map.of());
            }
            capabilities.put("extensions", extensions);
        }
        return capabilities;
    }

    /**
     * The {@code extensions} a server's capabilities declare: empty when they declare none, {@code null} when
     * the capabilities were not read.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> extensionsOf(Map<String, Object> capabilities) {
        if (capabilities == null) {
            return null;
        }
        return capabilities.get("extensions") instanceof Map<?, ?> e
                ? new java.util.LinkedHashMap<>((Map<String, Object>) e) : Map.of();
    }

    /**
     * The extensions in use on one call: those granted to the caller that the server declares. MCP
     * 2026-07-28: "Extensions are advertised in the {@code extensions} field of capabilities"; one is in use only when
     * both sides advertise it.
     */
    static java.util.Set<String> negotiate(Map<String, Object> granted, Map<String, Object> upstream) {
        if (granted == null || granted.isEmpty() || upstream == null || upstream.isEmpty()) {
            return java.util.Set.of();
        }
        java.util.Set<String> negotiated = new java.util.LinkedHashSet<>();
        for (String id : granted.keySet()) {
            if (upstream.containsKey(id)) {
                negotiated.add(id);
            }
        }
        return java.util.Collections.unmodifiableSet(negotiated);
    }

    /** The input schema of a tool in the server's synced catalog, or {@code null}. */
    private static Map<String, Object> inputSchemaOf(McpServer server, String toolName) {
        if (server.getToolCatalog() == null || toolName == null) {
            return null;
        }
        return server.getToolCatalog().stream()
                .filter(t -> toolName.equals(t.getName()))
                .findFirst()
                .map(com.dvarahq.gateway.core.mcp.McpToolDefinition::getInputSchema)
                .orElse(null);
    }

    /**
     * The tools of a {@code tools/list} result without those whose {@code x-mcp-header} breaks the rules: an HTTP
     * client "MUST exclude the invalid tool from the result of tools/list", and "SHOULD log a warning".
     */
    private static List<Object> validTools(McpServer server, Object tools) {
        List<Object> valid = new java.util.ArrayList<>();
        if (!(tools instanceof List<?> list)) {
            return valid;
        }
        for (Object tool : list) {
            String reason = tool instanceof Map<?, ?> t && t.get("inputSchema") instanceof Map<?, ?> schema
                    ? McpParamHeaders.invalid(schema) : null;
            if (reason != null) {
                log.warn("MCP tool left out: server={} tool={} reason={}", server.getServerId(),
                        ((Map<?, ?>) tool).get("name"), reason);
                continue;
            }
            valid.add(tool);
        }
        return valid;
    }

    /**
     * A 2026-07-28 result as the gateway passes it on: without the server's caching hints and identity. The gateway
     * is the server to its own caller and sets its own hints ({@code McpStatelessCore}); a REST caller gets neither.
     */
    static Map<String, Object> asServed(Map<String, Object> result) {
        return asServed(result, false);
    }

    /** The same; a task result ({@code task}) keeps its {@code ttlMs}, which is the task's lifetime. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> asServed(Map<String, Object> result, boolean task) {
        Map<String, Object> served = new java.util.LinkedHashMap<>(result);
        if (!task) {
            served.remove("ttlMs");
        }
        served.remove("cacheScope");
        if (served.get("_meta") instanceof Map<?, ?> meta) {
            Map<String, Object> kept = new java.util.LinkedHashMap<>((Map<String, Object>) meta);
            kept.remove(StatelessMcpClient.META_SERVER_INFO);
            if (kept.isEmpty()) {
                served.remove("_meta");
            } else {
                served.put("_meta", kept);
            }
        }
        return served;
    }

    /**
     * A JSON-RPC error from a 2026-07-28 server. {@code -32020} and {@code -32022} are about the gateway's own request
     * to the server, not the caller's, so they are the upstream failing (502) and are not passed on as the server
     * sent them: the caller's revision was fine. Any other error is mapped as on the handshake path.
     */
    static McpResponse statelessErrorResponse(McpSchema.JSONRPCResponse.JSONRPCError error, long latencyMs) {
        if (error.code() == StatelessMcpClient.HEADER_MISMATCH
                || error.code() == StatelessMcpClient.UNSUPPORTED_PROTOCOL_VERSION) {
            String message = "The MCP server refused the gateway's request ("
                    + (error.code() == StatelessMcpClient.HEADER_MISMATCH ? "header mismatch" : "protocol version")
                    + ").";
            return McpResponse.builder()
                    .httpStatus(502)
                    .body(Map.of("error", Map.of("message", message, "type", "mcp_error",
                            "code", "mcp_upstream_error")))
                    .latencyMs(latencyMs).responseBytes(0)
                    .errorCode("mcp_upstream_error").errorMessage(message)
                    .build();
        }
        return upstreamErrorResponse(error, latencyMs);
    }

    /** Every tool of a 2026-07-28 server, page by page, without the invalid ones. */
    /**
     * A resource read at tool sync, declaring the offered extensions the server declares too. Only on
     * 2026-07-28; {@code null} for a handshake server or a server that cannot be read, which the caller records.
     */
    public Map<String, Object> readResourceForSync(McpServer server, String credential, String uri,
                                                   Map<String, Object> offer) throws java.io.IOException {
        if (!statelessEligible(server)) {
            return null;
        }
        Era era = era(server, credential, false);
        if (!era.modern()) {
            return null;
        }
        StatelessMcpClient.Answer answer = statelessClient(server, credential).send(era.version(),
                McpSchema.METHOD_RESOURCES_READ, Map.of("uri", uri), declared(offer, era), credential, Map.of(), null);
        if (answer.error() != null || answer.result() == null) {
            return null;
        }
        return answer.result();
    }

    /** The {@code clientCapabilities} that declare the offered extensions a server declares too. */
    private static Map<String, Object> declared(Map<String, Object> offer, Era era) {
        java.util.Set<String> negotiated = negotiate(offer, extensionsOf(era.capabilities()));
        if (negotiated.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> extensions = new java.util.LinkedHashMap<>();
        for (String id : negotiated) {
            extensions.put(id, offer.get(id) != null ? offer.get(id) : Map.of());
        }
        return Map.of("extensions", extensions);
    }

    private ToolList statelessTools(McpServer server, String credential, Era era, Map<String, Object> offer)
            throws java.io.IOException {
        Map<String, Object> capabilities = declared(offer, era);
        List<Object> tools = new java.util.ArrayList<>();
        Long ttlMs = null;
        boolean pageWithoutTtl = false;
        String cacheScope = null;
        String cursor = null;
        // Every 2026-07-28 result names the server in its _meta. The first page's is read now, so a server
        // replaced since its revision was learned is heard at this sync; the discover result's is the fallback.
        com.dvarahq.gateway.core.mcp.McpServerIdentity identity = null;
        for (int page = 0; page < MAX_TOOL_PAGES; page++) {
            Map<String, Object> params = cursor != null ? Map.of("cursor", cursor) : Map.of();
            StatelessMcpClient.Answer answer = statelessClient(server, credential).send(era.version(),
                    McpSchema.METHOD_TOOLS_LIST, params, capabilities, credential, Map.of(), null);
            if (answer.error() != null) {
                throw new io.modelcontextprotocol.spec.McpError(answer.error());
            }
            if (answer.result() == null) {
                throw new StatelessMcpClient.HttpStatusException(answer.status());
            }
            tools.addAll(validTools(server, answer.result().get("tools")));
            if (identity == null) {
                identity = identityOf(answer.result());
            }
            Long pageTtl = ttlOf(answer.result().get("ttlMs"));
            if (pageTtl == null) {
                pageWithoutTtl = true;
            } else {
                ttlMs = ttlMs == null ? pageTtl : Math.min(ttlMs, pageTtl);
            }
            if (cacheScope == null && answer.result().get("cacheScope") instanceof String scope) {
                cacheScope = scope;
            }
            cursor = answer.result().get("nextCursor") instanceof String next && !next.isBlank() ? next : null;
            if (cursor == null) {
                break;
            }
        }
        if (ttlMs != null && pageWithoutTtl) {
            ttlMs = 0L;
        }
        return new ToolList(JSON.convertValue(Map.of("tools", tools), McpSchema.ListToolsResult.class),
                ttlMs, cacheScope, extensionsOf(era.capabilities()), identity != null ? identity : era.identity(),
                negotiate(offer, extensionsOf(era.capabilities())));
    }

    /** Transports that this connector handles (everything except the legacy REST shape). */
    public static boolean handles(McpTransport transport) {
        return transport == McpTransport.STREAMABLE_HTTP
                || transport == McpTransport.SSE
                || transport == McpTransport.STDIO;
    }

    // Visible for tests.
    List<String> pooledServerIds() {
        return List.copyOf(pool.keySet());
    }
}

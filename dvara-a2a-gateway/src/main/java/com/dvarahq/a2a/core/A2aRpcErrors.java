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
package com.dvarahq.a2a.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The one place an A2A refusal is turned into the error a caller reads. Every refusal on {@code /a2a} goes
 * through here: the governance chain's, the controller's, the exception handlers', the version filter's and the
 * stream's own error events. See {@code docs/adr/A2A-ERROR-MODEL.md}.
 *
 * <p><b>The JSON-RPC binding.</b> {@code error.code} is always a number, {@code error.message} a sentence, and
 * {@code error.data} carries the detail (JSON-RPC 2.0 § 5.1; A2A v0.3.0 § 8; A2A v1.0.1 § 9.5). Which number:</p>
 * <ul>
 *   <li>a refusal the A2A spec names gets the spec's code (v1.0.1 § 5.4: {@code -32001} to {@code -32009});</li>
 *   <li>a refusal JSON-RPC names gets its code ({@code -32700}, {@code -32600} to {@code -32603});</li>
 *   <li>every other refusal is the gateway's own decision, such as a policy denial, and gets {@code -32000}, the one
 *       server-error code the A2A range ({@code -32001} to {@code -32099}) leaves free.</li>
 * </ul>
 *
 * <p><b>{@code data} by the caller's version.</b> At 1.0 it is the array § 9.5 requires, holding one
 * {@code google.rpc.ErrorInfo}. A refusal the spec names has the spec's {@code reason} and the domain
 * {@code a2a-protocol.org}; a gateway refusal has the gateway's code, upper case, as its {@code reason} and the domain
 * {@value #DVARA_DOMAIN}, so a caller can tell a governance refusal from a protocol or peer error. At 0.3, where
 * {@code data} is free-form, it is an object. Both carry the gateway's own code in lower case ({@code metadata.code}
 * at 1.0, {@code data.code} at 0.3), so a client can branch on it at either version.</p>
 */
public final class A2aRpcErrors {

    private A2aRpcErrors() {
    }

    /** The {@code @type} of a {@code google.rpc.ErrorInfo} in ProtoJSON {@code Any} form (v1.0.1 § 9.5). */
    public static final String ERROR_INFO_TYPE = "type.googleapis.com/google.rpc.ErrorInfo";
    /** The domain of an error the A2A spec defines (v1.0.1 § 11.6). */
    public static final String A2A_DOMAIN = "a2a-protocol.org";
    /** The domain of a refusal the gateway decides: the spec has no reason for it. */
    public static final String DVARA_DOMAIN = "dvarahq.com";

    // JSON-RPC 2.0 § 5.1.
    public static final int PARSE_ERROR = -32700;
    public static final int INVALID_REQUEST = -32600;
    public static final int METHOD_NOT_FOUND = -32601;
    public static final int INVALID_PARAMS = -32602;
    public static final int INTERNAL_ERROR = -32603;
    /** A refusal the gateway decides (governance, limits, its own upstream failures). */
    public static final int GATEWAY_REFUSAL = -32000;
    // A2A v1.0.1 § 5.4 (and v0.3.0 § 8.2 for -32001 to -32007).
    public static final int TASK_NOT_FOUND = -32001;
    public static final int TASK_NOT_CANCELABLE = -32002;
    public static final int PUSH_NOTIFICATION_NOT_SUPPORTED = -32003;
    public static final int UNSUPPORTED_OPERATION = -32004;
    public static final int CONTENT_TYPE_NOT_SUPPORTED = -32005;
    public static final int INVALID_AGENT_RESPONSE = -32006;
    public static final int EXTENDED_CARD_NOT_CONFIGURED = -32007;
    public static final int EXTENSION_SUPPORT_REQUIRED = -32008;
    public static final int VERSION_NOT_SUPPORTED = -32009;

    /** The event a stream sends when even its error could not be written: a bare JSON-RPC internal error. */
    public static final String INTERNAL_ERROR_EVENT =
            "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32603,\"message\":\"Internal error\"}}";

    /** The spec's name for each code it defines: {@code data.type} at 0.3, the {@code reason} at 1.0. */
    private static final Map<Integer, String> SPEC_NAMES = Map.ofEntries(
            Map.entry(PARSE_ERROR, "JSONParseError"),
            Map.entry(INVALID_REQUEST, "InvalidRequestError"),
            Map.entry(METHOD_NOT_FOUND, "MethodNotFoundError"),
            Map.entry(INVALID_PARAMS, "InvalidParamsError"),
            Map.entry(INTERNAL_ERROR, "InternalError"),
            Map.entry(TASK_NOT_FOUND, "TaskNotFoundError"),
            Map.entry(TASK_NOT_CANCELABLE, "TaskNotCancelableError"),
            Map.entry(PUSH_NOTIFICATION_NOT_SUPPORTED, "PushNotificationNotSupportedError"),
            Map.entry(UNSUPPORTED_OPERATION, "UnsupportedOperationError"),
            Map.entry(CONTENT_TYPE_NOT_SUPPORTED, "ContentTypeNotSupportedError"),
            Map.entry(INVALID_AGENT_RESPONSE, "InvalidAgentResponseError"),
            Map.entry(EXTENDED_CARD_NOT_CONFIGURED, "ExtendedAgentCardNotConfiguredError"),
            Map.entry(EXTENSION_SUPPORT_REQUIRED, "ExtensionSupportRequiredError"),
            Map.entry(VERSION_NOT_SUPPORTED, "VersionNotSupportedError"));

    /** One refusal: the HTTP status the plane answers it with, and its JSON-RPC code. */
    public record Refusal(int httpStatus, int rpcCode) {
    }

    private static Map.Entry<String, Refusal> r(String code, int status, int rpc) {
        return Map.entry(code, new Refusal(status, rpc));
    }

    /**
     * Every refusal code the plane emits, with its status and JSON-RPC code. {@code A2aRpcErrorsGuardTest} fails when
     * a code appears in the plane's sources and not here (or in its list of codes that are not refusals). The status
     * is the one a {@code GatewayException} with that code is answered with; a refusal the chain returns keeps the
     * status it was built with.
     */
    static final Map<String, Refusal> REFUSALS = Map.ofEntries(
            // JSON-RPC's own.
            r("A2A_PARSE_ERROR", 400, PARSE_ERROR),
            r("A2A_INVALID_REQUEST", 400, INVALID_REQUEST),
            r("A2A_METHOD_NOT_ALLOWED", 405, INVALID_REQUEST),
            r("A2A_UNSUPPORTED_MEDIA_TYPE", 415, INVALID_REQUEST),
            r("A2A_NOT_ACCEPTABLE", 406, INVALID_REQUEST),
            r("A2A_PAYLOAD_TOO_LARGE", 413, INVALID_REQUEST),
            r("A2A_BAD_REQUEST", 400, INVALID_REQUEST),
            r("A2A_METHOD_NOT_FOUND", 404, METHOD_NOT_FOUND),
            r("A2A_NOT_FOUND", 404, METHOD_NOT_FOUND),
            r("A2A_INVALID_PARAMS", 400, INVALID_PARAMS),
            r("A2A_INTERNAL_ERROR", 500, INTERNAL_ERROR),
            r("A2A_UNKNOWN_ERROR", 502, INTERNAL_ERROR),
            r("A2A_ERROR", 502, INTERNAL_ERROR),
            r("A2A_AGENT_UNRESOLVED", 500, INTERNAL_ERROR),
            // The A2A spec's own (v1.0.1 § 5.4).
            r("A2A_PUSH_NOT_AVAILABLE", 503, PUSH_NOTIFICATION_NOT_SUPPORTED),
            r("A2A_UNSUPPORTED_OPERATION", 400, UNSUPPORTED_OPERATION),
            r("A2A_UNTRANSLATABLE", 400, UNSUPPORTED_OPERATION),
            r("A2A_STREAMING_DISABLED", 400, UNSUPPORTED_OPERATION),
            // A message to, or a subscription on, a terminal task (§ 3.1.1, § 3.1.6); a cancel is -32002, below.
            r("A2A_TASK_TERMINAL", 409, UNSUPPORTED_OPERATION),
            r("A2A_UPSTREAM_UNTRANSLATABLE", 502, UNSUPPORTED_OPERATION),
            r("A2A_UPSTREAM_INVALID_RESPONSE", 502, INVALID_AGENT_RESPONSE),
            r("A2A_UPSTREAM_CONTENT_TYPE", 502, INVALID_AGENT_RESPONSE),
            r("A2A_UPSTREAM_REDIRECT", 502, INVALID_AGENT_RESPONSE),
            r("A2A_UPSTREAM_TRUNCATED", 502, INVALID_AGENT_RESPONSE),
            r("A2A_TASK_POST_TERMINAL_UPDATE", 502, INVALID_AGENT_RESPONSE),
            r("A2A_VERSION_NOT_SUPPORTED", 400, VERSION_NOT_SUPPORTED),
            // The peer's card requires an extension the workspace allows and the caller did not ask for.
            r("A2A_EXTENSION_SUPPORT_REQUIRED", 400, EXTENSION_SUPPORT_REQUIRED),
            // The gateway's own decisions: -32000, reason under the gateway's domain.
            r("A2A_NOT_AVAILABLE", 400, GATEWAY_REFUSAL),
            r("A2A_AGENT_ID_INVALID", 400, GATEWAY_REFUSAL),
            r("A2A_AGENT_NOT_FOUND", 404, GATEWAY_REFUSAL),
            r("A2A_AGENT_UNAVAILABLE", 503, GATEWAY_REFUSAL),
            // An agent served by several agent runtimes: no runtime takes a new task, the one holding the
            // task no longer serves the agent, or no record names the task's runtime.
            r("A2A_NO_RUNTIME", 503, GATEWAY_REFUSAL),
            r("A2A_RUNTIME_GONE", 409, GATEWAY_REFUSAL),
            r("A2A_TASK_NOT_FOUND", 404, TASK_NOT_FOUND),
            r("A2A_TASK_RUNTIME_UNKNOWN", 503, GATEWAY_REFUSAL),
            r("A2A_TASKS_LIST_NOT_ROUTED", 400, UNSUPPORTED_OPERATION),
            // A budget cap on the hop's end user or tag is spent.
            r("A2A_BUDGET_CAP_HARD", 402, GATEWAY_REFUSAL),
            r("A2A_AUTH_REQUIRED", 401, GATEWAY_REFUSAL),
            r("A2A_AUTH_INVALID", 401, GATEWAY_REFUSAL),
            r("A2A_AUTH_REVOKED", 401, GATEWAY_REFUSAL),
            r("A2A_AUTH_EXPIRED", 401, GATEWAY_REFUSAL),
            r("A2A_DELEGATED_TOKEN_REQUIRED", 401, GATEWAY_REFUSAL),
            r("MCP_DELEGATED_TOKEN_REQUIRED", 401, GATEWAY_REFUSAL),
            r("A2A_SCOPE_DENIED", 403, GATEWAY_REFUSAL),
            r("A2A_BUSINESS_AUTHORITY_REQUIRED", 403, GATEWAY_REFUSAL),
            r("A2A_WORKSPACE_UNAVAILABLE", 403, GATEWAY_REFUSAL),
            r("A2A_WORKSPACE_SUSPENDED", 403, GATEWAY_REFUSAL),
            r("A2A_POLICY_DENIED", 403, GATEWAY_REFUSAL),
            r("A2A_CALLER_NOT_ALLOWED", 403, GATEWAY_REFUSAL),
            r("A2A_RECORDED_CALLER_NOT_ALLOWED", 403, GATEWAY_REFUSAL),
            r("A2A_AGENT_CALL_REFUSED", 403, GATEWAY_REFUSAL),
            r("USER_TOKEN_WRONG_AUDIENCE", 401, GATEWAY_REFUSAL),
            r("USER_TOKEN_WRONG_WORKSPACE", 403, GATEWAY_REFUSAL),
            r("A2A_POLICY_ERROR", 403, GATEWAY_REFUSAL),
            r("A2A_PII_DETECTED", 400, GATEWAY_REFUSAL),
            r("PII_DETECTED", 400, GATEWAY_REFUSAL),
            r("A2A_PII_ENFORCEMENT_FAILED", 502, GATEWAY_REFUSAL),
            // A peer's reply carried a prompt injection, or the scan could not run.
            r("A2A_INJECTION_DETECTED", 403, GATEWAY_REFUSAL),
            r("A2A_INJECTION_SCAN_FAILED", 502, GATEWAY_REFUSAL),
            r("A2A_STREAM_UNSCANNABLE", 502, GATEWAY_REFUSAL),
            r("A2A_APPROVAL_DENIED", 403, GATEWAY_REFUSAL),
            r("MCP_APPROVAL_DENIED", 403, GATEWAY_REFUSAL),
            r("A2A_APPROVAL_TIMEOUT", 408, GATEWAY_REFUSAL),
            // Nobody decided in time; the approval id is in data. The same hop runs once it is approved.
            r("A2A_APPROVAL_PARKED", 409, GATEWAY_REFUSAL),
            r("A2A_APPROVAL_UNAVAILABLE", 403, GATEWAY_REFUSAL),
            r("A2A_LOOP_DETECTED", 429, GATEWAY_REFUSAL),
            r("AGENT_LOOP_DETECTED", 429, GATEWAY_REFUSAL),
            r("A2A_SESSION_RATE_LIMITED", 429, GATEWAY_REFUSAL),
            r("A2A_SESSION_KILLED", 403, GATEWAY_REFUSAL),
            r("SESSION_KILLED", 403, GATEWAY_REFUSAL),
            r("A2A_CAP_EXCEEDED", 402, GATEWAY_REFUSAL),
            r("A2A_MESSAGE_TOO_LARGE", 413, GATEWAY_REFUSAL),
            r("A2A_RESPONSE_TOO_LARGE", 502, GATEWAY_REFUSAL),
            r("A2A_PUSH_URL_BLOCKED", 400, GATEWAY_REFUSAL),
            r("A2A_TASK_AUTH_REQUIRED_DENIED", 403, GATEWAY_REFUSAL),
            r("A2A_DELEGATION_CHAIN_INVALID", 403, GATEWAY_REFUSAL),
            // A verifiable chain (DvaraDeleg) refused: a block grants more than its parent,
            // a block is out of its window, or any other reason (the reason is in data). An unreadable binding is 503.
            r("A2A_DELEGATION_INVALID", 403, GATEWAY_REFUSAL),
            r("A2A_DELEGATION_SCOPE_WIDENED", 403, GATEWAY_REFUSAL),
            r("A2A_DELEGATION_EXPIRED", 403, GATEWAY_REFUSAL),
            r("A2A_DELEGATION_CHAIN_REQUIRED", 403, GATEWAY_REFUSAL),
            r("A2A_DELEGATION_BINDING_UNAVAILABLE", 503, GATEWAY_REFUSAL),
            r("A2A_DELEGATION_SETTINGS_UNAVAILABLE", 503, GATEWAY_REFUSAL),
            r("A2A_DELEGATION_HOP_BUDGET_UNAVAILABLE", 503, GATEWAY_REFUSAL),
            r("A2A_DELEGATION_HOP_BUDGET_BELOW_QUORUM", 503, GATEWAY_REFUSAL),
            r("A2A_DELEGATION_ROOT_KEY_ONWARD", 403, GATEWAY_REFUSAL),
            r("A2A_DELEGATION_ROOT_GRANT_REQUIRED", 403, GATEWAY_REFUSAL),
            r("A2A_DELEGATION_CYCLE", 409, GATEWAY_REFUSAL),
            r("A2A_DELEGATION_DEPTH_EXCEEDED", 409, GATEWAY_REFUSAL),
            r("A2A_DELEGATION_HOP_BUDGET_EXCEEDED", 409, GATEWAY_REFUSAL),
            r("A2A_CARD_UNAVAILABLE", 502, GATEWAY_REFUSAL),
            r("A2A_CARD_SIGNATURE_INVALID", 502, GATEWAY_REFUSAL),
            r("A2A_CARD_SECURITY_SCHEME_INVALID", 502, GATEWAY_REFUSAL),
            r("A2A_AUTH_CONFIG_INVALID", 502, GATEWAY_REFUSAL),
            // No OAuth token could be obtained for the peer; the hop is refused, never sent another way.
            r("A2A_UPSTREAM_OAUTH_FAILED", 502, GATEWAY_REFUSAL),
            // The authorization server refused the caller's token in a token exchange; the caller can fix it.
            r("A2A_TOKEN_EXCHANGE_DENIED", 403, GATEWAY_REFUSAL),
            // An agent AgentRun runs whose setting names no identity provider: the gateway never asks
            // the control plane's exchange for a credential, so the hop is refused and nothing is sent.
            r("A2A_IDENTITY_PROVIDER_REQUIRED", 502, GATEWAY_REFUSAL),
            // The caller's own API key in X-Dvara-Delegated-Authorization; never sent to a peer.
            r("A2A_TOKEN_PASSTHROUGH", 400, GATEWAY_REFUSAL),
            // A caller signed in with its own token sent another in the delegated header.
            r("A2A_DELEGATED_TOKEN_CONFLICT", 400, GATEWAY_REFUSAL),
            // The hop to an AWS_SIGV4 peer could not be signed; it is refused, never sent unsigned.
            r("A2A_UPSTREAM_SIGV4_FAILED", 502, GATEWAY_REFUSAL),
            // A runtime agent this gateway may not call: runtimes are off here, or the agent's setting breaks a
            // rule. Nothing was sent.
            r("A2A_RUNTIME_DISABLED", 502, GATEWAY_REFUSAL),
            r("A2A_RUNTIME_CONFIG_INVALID", 502, GATEWAY_REFUSAL),
            // The peer needs a client certificate the agent does not have, or the one it has cannot be used.
            r("A2A_CLIENT_CERT_REQUIRED", 502, GATEWAY_REFUSAL),
            r("A2A_CLIENT_CERT_INVALID", 502, GATEWAY_REFUSAL),
            r("A2A_ENDPOINT_NOT_HTTPS", 502, GATEWAY_REFUSAL),
            // The gateway could not reach or use the peer. The caller's own version is served, so not -32009.
            r("A2A_PEER_VERSION_NOT_SUPPORTED", 502, GATEWAY_REFUSAL),
            r("A2A_PEER_PROTOCOL_UNSUPPORTED", 502, GATEWAY_REFUSAL),
            // The URL of the peer's chosen card interface failed a check; nothing was sent.
            r("A2A_PEER_URL_REFUSED", 502, GATEWAY_REFUSAL),
            // The peer's card requires an extension the workspace does not allow: not reachable from it.
            r("A2A_EXTENSION_NOT_ALLOWED", 403, GATEWAY_REFUSAL),
            r("A2A_UPSTREAM_ERROR", 502, GATEWAY_REFUSAL),
            r("A2A_UPSTREAM_UNREACHABLE", 502, GATEWAY_REFUSAL));

    /** The status a {@code GatewayException} with this code is answered with; 502 for a code the plane does not know. */
    public static int httpStatus(String code) {
        Refusal refusal = code != null ? REFUSALS.get(normalise(code)) : null;
        return refusal != null ? refusal.httpStatus() : 502;
    }

    /**
     * The JSON-RPC code of a refusal. {@code operation} is the internal (v0.3) operation name, or null; it decides
     * the one code whose number depends on the method: a cancel of a terminal task is {@code TaskNotCancelableError}.
     */
    public static int rpcCode(String code, String operation) {
        if (code == null) {
            return INTERNAL_ERROR;
        }
        String key = normalise(code);
        if ("A2A_TASK_TERMINAL".equals(key) && "tasks/cancel".equals(operation)) {
            return TASK_NOT_CANCELABLE;
        }
        Refusal refusal = REFUSALS.get(key);
        return refusal != null ? refusal.rpcCode() : GATEWAY_REFUSAL;
    }

    /**
     * A JSON-RPC code a peer answers about the request it was sent, passed on as the peer's: {@code -32600}
     * invalid request, {@code -32601} method not found, {@code -32602} invalid params, {@code -32603} internal error.
     * The caller sent those params; through the gateway it reads what the peer said, as without it (the A2A 0.3 TCK
     * checks {@code -32602}). Not {@code -32700}: the gateway wrote the JSON the peer could not parse.
     */
    static boolean isPeerRequestCode(int rpcCode) {
        return rpcCode <= INVALID_REQUEST && rpcCode >= INTERNAL_ERROR;
    }

    /** True for a code the A2A spec defines; its error then has the spec's reason and domain. */
    public static boolean isSpecCode(int rpcCode) {
        return rpcCode <= TASK_NOT_FOUND && rpcCode >= VERSION_NOT_SUPPORTED;
    }

    /** The spec's name for a code ({@code TaskNotFoundError}), or {@code a2a_error} for the gateway's own. */
    public static String specName(int rpcCode) {
        return SPEC_NAMES.getOrDefault(rpcCode, "a2a_error");
    }

    /**
     * The name {@code data.type} carries at 0.3: the spec's name, except -32007, which A2A 0.3 named for the
     * card it had ({@code AuthenticatedExtendedCardNotConfiguredError}); 1.0 renamed it with the card.
     */
    static String specName03(int rpcCode) {
        return rpcCode == EXTENDED_CARD_NOT_CONFIGURED ? "AuthenticatedExtendedCardNotConfiguredError"
                : specName(rpcCode);
    }

    /**
     * The {@code ErrorInfo} reason of a spec code: its name in UPPER_SNAKE_CASE without {@code Error} (v1.0.1 § 11.6),
     * so {@code TaskNotFoundError} is {@code TASK_NOT_FOUND}.
     */
    public static String specReason(int rpcCode) {
        String name = SPEC_NAMES.get(rpcCode);
        if (name == null) {
            return null;
        }
        String base = name.endsWith("Error") ? name.substring(0, name.length() - 5) : name;
        return base.replaceAll("([a-z])([A-Z])", "$1_$2").toUpperCase(Locale.ROOT);
    }

    /** The gateway's code in upper case, the {@code A2A_} prefix added when it has none. */
    public static String normalise(String code) {
        String upper = code.toUpperCase(Locale.ROOT);
        return upper.startsWith("A2A_") || REFUSALS.containsKey(upper) ? upper : "A2A_" + upper;
    }

    /** The gateway's code as the body carries it: lower case, {@code a2a_} prefixed. */
    public static String wireCode(String code) {
        if (code == null) {
            return "a2a_error";
        }
        String lower = code.toLowerCase(Locale.ROOT);
        return lower.startsWith("a2a_") ? lower : "a2a_" + lower;
    }

    /** True when the caller's version reads {@code data} as the 1.0 array: any version that is not {@code 0.x}. */
    public static boolean v1(String version) {
        return version == null || !version.startsWith("0.");
    }

    /** {@link #error(String, int, String, String, String, Map)} with the code's own JSON-RPC number. */
    public static Map<String, Object> error(String version, String code, String operation, String message,
                                            String traceId) {
        return error(version, rpcCode(code, operation), code, message, traceId, null);
    }

    /**
     * {@link #error(String, String, String, String, String)} with detail the caller may branch on (such as a
     * delegation chain's {@code reason}): members of {@code data} at 0.3, {@code metadata} entries at 1.0.
     */
    public static Map<String, Object> error(String version, String code, String operation, String message,
                                            String traceId, Map<String, ?> extra) {
        return error(version, rpcCode(code, operation), code, message, traceId, extra);
    }

    /**
     * The JSON-RPC {@code error} object of a refusal, at the caller's version: {@code code}, {@code message} and
     * {@code data}, and nothing else (JSON-RPC 2.0 § 5.1). {@code extra} adds detail: members of {@code data} at 0.3,
     * {@code metadata} entries at 1.0 (as strings: {@code ErrorInfo.metadata} is a string map).
     */
    public static Map<String, Object> error(String version, int rpcCode, String code, String message, String traceId,
                                            Map<String, ?> extra) {
        String wire = wireCode(code);
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", rpcCode);
        error.put("message", message != null && !message.isBlank() ? message : specMessage(rpcCode));
        if (v1(version)) {
            boolean spec = isSpecCode(rpcCode);
            error.put("data", List.of(errorInfo(spec ? specReason(rpcCode) : wire.toUpperCase(Locale.ROOT),
                    spec ? A2A_DOMAIN : DVARA_DOMAIN, wire, traceId, extra)));
        } else {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("type", specName03(rpcCode));
            data.put("code", wire);
            data.put("trace_id", traceId != null ? traceId : "");
            if (extra != null) {
                extra.forEach(data::putIfAbsent);
            }
            error.put("data", data);
        }
        return error;
    }

    /**
     * The error of a hop the peer answered with a JSON-RPC error. A code the A2A spec defines (such as
     * {@code -32001 TaskNotFoundError}) is passed on with its reason, under the A2A domain, so a client handles it as
     * it would from the peer itself; so is JSON-RPC's own error about the request ({@code -32600} to {@code -32603},
     * {@link #isPeerRequestCode}); any other is {@code -32000}. Only the peer's code, reason and domain are kept: its
     * {@code data} is the peer's own text and is not relayed. The gateway's code ({@code a2a_upstream_error}) is in the
     * metadata either way.
     */
    public static Map<String, Object> peerError(String version, Map<?, ?> peerError, String code, String message,
                                                String traceId) {
        Integer peerCode = peerError != null && peerError.get("code") instanceof Number n ? n.intValue() : null;
        ErrorReason peerReason = peerError != null ? reasonOf(peerError) : null;
        Map<String, Object> extra = new LinkedHashMap<>();
        if (peerCode != null) {
            extra.put("upstreamCode", String.valueOf(peerCode));
        }
        if (peerReason != null) {
            extra.put("upstreamReason", peerReason.reason());
        }
        // Stack finding: a peer's own problem code (an agent runtime's RUNTIME_DRAINING) and, with it, its message reach the
        // caller. A peer error with no such code keeps the earlier rule: its own text is not relayed.
        String problem = peerProblem(peerError);
        if (problem != null) {
            extra.put("upstreamProblem", problem);
            String peerMessage = peerMessage(peerError);
            if (peerMessage != null) {
                extra.put("upstreamMessage", peerMessage);
            }
        }
        if ((peerCode == null || peerCode > 0) && peerReason != null) {
            // A google.rpc.Status (§ 11.6) carries the HTTP status, not a JSON-RPC code; its A2A reason names
            // the error, so a REST peer's TASK_NOT_FOUND reaches a JSON-RPC caller as -32001, as from a JSON-RPC peer.
            Integer byReason = specCodeOf(peerReason);
            if (byReason != null) {
                peerCode = byReason;
            }
        }
        if (peerCode == null || !(isSpecCode(peerCode) || isPeerRequestCode(peerCode))) {
            return error(version, GATEWAY_REFUSAL, code, message, traceId, extra);
        }
        Map<String, Object> error = error(version, peerCode, code, message, traceId, extra);
        if (v1(version) && peerReason != null && error.get("data") instanceof List<?> data
                && data.getFirst() instanceof Map<?, ?> info) {
            // The peer's own reason and domain, when it sent them, rather than the one the code implies.
            @SuppressWarnings("unchecked")
            Map<String, Object> first = (Map<String, Object>) info;
            first.put("reason", peerReason.reason());
            if (peerReason.domain() != null) {
                first.put("domain", peerReason.domain());
            }
        }
        return error;
    }

    private static final java.util.regex.Pattern PROBLEM_CODE = java.util.regex.Pattern.compile("[A-Z][A-Z0-9_]{1,63}");

    /**
     * A peer's own problem code, such as an agent runtime's {@code RUNTIME_DRAINING}: its error's {@code data.code}, or the
     * error's {@code code} when that is text (a problem document). Upper-case words only; anything else is null.
     */
    public static String peerProblem(Map<?, ?> peerError) {
        if (peerError == null) {
            return null;
        }
        Object code = peerError.get("data") instanceof Map<?, ?> data ? data.get("code") : null;
        if (!(code instanceof String)) {
            code = peerError.get("code");
        }
        return code instanceof String text && PROBLEM_CODE.matcher(text.trim()).matches() ? text.trim() : null;
    }

    /** A peer error's {@code message} (or a problem's {@code detail}), at most 300 characters; null for none. */
    public static String peerMessage(Map<?, ?> peerError) {
        if (peerError == null) {
            return null;
        }
        Object message = peerError.get("message") instanceof String m ? m : peerError.get("detail");
        if (!(message instanceof String text) || text.isBlank()) {
            return null;
        }
        String t = text.strip().replaceAll("\\s+", " ");
        return t.length() > 300 ? t.substring(0, 300) : t;
    }

    /**
     * The JSON-RPC code a hop's refusal is answered with: the peer's spec code when the peer refused it (see
     * {@link #peerError}), else the code of the gateway's own. For the audit record, which keeps the refusal's class
     * now that a JSON-RPC error is answered with HTTP 200.
     */
    public static int rpcCodeOf(com.dvarahq.gateway.core.a2a.A2aResponse response, String code, String operation) {
        if (response != null && response.getUpstreamError() != null) {
            return ((Number) peerError(A2aProtocolVersions.V1_0, response.getUpstreamError(), code, null, null)
                    .get("code")).intValue();
        }
        return rpcCode(code != null ? code : "A2A_ERROR", operation);
    }

    /** The spec code of an A2A reason under the A2A domain (or none), such as {@code TASK_NOT_FOUND}; else null. */
    static Integer specCodeOf(ErrorReason reason) {
        if (reason.domain() != null && !A2A_DOMAIN.equals(reason.domain())) {
            return null;
        }
        for (int c = TASK_NOT_FOUND; c >= VERSION_NOT_SUPPORTED; c--) {
            if (reason.reason().equals(specReason(c))) {
                return c;
            }
        }
        return null;
    }

    /** A JSON-RPC 2.0 error response. */
    public static Map<String, Object> response(Object id, Map<String, Object> error) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("jsonrpc", "2.0");
        envelope.put("id", id);
        envelope.put("error", error);
        return envelope;
    }

    /**
     * The error body of a request that is not a JSON-RPC call: the Agent Card {@code GET}, or a path or method no route
     * serves. At 1.0 it is the {@code google.rpc.Status} JSON the HTTP binding uses (v1.0.1 § 11.6): the status as
     * {@code code}, its canonical name, the message and an {@code ErrorInfo}. At 0.3, which defines none, it keeps the
     * plane's {@code {"error": {"message", "type", "code", "trace_id"}}}.
     */
    public static Map<String, Object> httpError(String version, int status, String code, String message,
                                                String traceId) {
        String wire = wireCode(code);
        Map<String, Object> error = new LinkedHashMap<>();
        if (v1(version)) {
            error.put("code", status);
            error.put("status", canonicalStatus(status));
            error.put("message", message);
            error.put("details", List.of(errorInfo(wire.toUpperCase(Locale.ROOT), DVARA_DOMAIN, wire, traceId,
                    null)));
        } else {
            error.put("message", message);
            error.put("type", "a2a_error");
            error.put("code", wire);
            error.put("trace_id", traceId != null ? traceId : "");
        }
        return Map.of("error", error);
    }

    /** The {@code google.rpc.Code} name of an HTTP status, as {@code google.rpc.Status.status} carries it. */
    static String canonicalStatus(int status) {
        return switch (status) {
            case 400, 405, 406, 413, 415 -> "INVALID_ARGUMENT";
            case 401 -> "UNAUTHENTICATED";
            case 402, 429 -> "RESOURCE_EXHAUSTED";
            case 403 -> "PERMISSION_DENIED";
            case 404 -> "NOT_FOUND";
            case 408, 504 -> "DEADLINE_EXCEEDED";
            case 409 -> "ABORTED";
            case 501 -> "UNIMPLEMENTED";
            case 502, 503 -> "UNAVAILABLE";
            default -> status >= 500 ? "INTERNAL" : "FAILED_PRECONDITION";
        };
    }

    private static Map<String, Object> errorInfo(String reason, String domain, String wire, String traceId,
                                                 Map<String, ?> extra) {
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("code", wire);
        metadata.put("traceId", traceId != null ? traceId : "");
        if (extra != null) {
            extra.forEach((k, v) -> metadata.putIfAbsent(k, v instanceof java.util.Collection<?> c
                    ? String.join(",", c.stream().map(String::valueOf).toList()) : String.valueOf(v)));
        }
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("@type", ERROR_INFO_TYPE);
        info.put("reason", reason);
        info.put("domain", domain);
        info.put("metadata", metadata);
        return info;
    }

    private static String specMessage(int rpcCode) {
        return switch (rpcCode) {
            case PARSE_ERROR -> "Invalid JSON payload";
            case INVALID_REQUEST -> "Request payload validation error";
            case METHOD_NOT_FOUND -> "Method not found";
            case INVALID_PARAMS -> "Invalid parameters";
            case INTERNAL_ERROR -> "Internal error";
            default -> "The A2A request was refused";
        };
    }

    /** An {@code ErrorInfo}'s reason and domain. */
    public record ErrorReason(String reason, String domain) {
    }

    /**
     * The first {@code google.rpc.ErrorInfo} in an error a peer sent: in a JSON-RPC error's {@code data} array
     * (v1.0.1 § 9.5) or a {@code google.rpc.Status}'s {@code details} array (§ 11.6). Accepts the error object itself
     * or a body that holds it under {@code error}. Null when there is none, as from a 0.3 peer.
     */
    public static ErrorReason reasonOf(Map<?, ?> errorOrBody) {
        if (errorOrBody == null) {
            return null;
        }
        Map<?, ?> error = errorOrBody.get("error") instanceof Map<?, ?> e ? e : errorOrBody;
        List<Object> details = new ArrayList<>();
        if (error.get("data") instanceof List<?> data) {
            details.addAll(data);
        }
        if (error.get("details") instanceof List<?> more) {
            details.addAll(more);
        }
        for (Object detail : details) {
            if (detail instanceof Map<?, ?> info && ERROR_INFO_TYPE.equals(info.get("@type"))
                    && info.get("reason") instanceof String reason && !reason.isBlank()) {
                return new ErrorReason(reason, info.get("domain") instanceof String d ? d : null);
            }
        }
        return null;
    }

    /**
     * The reason of an error object this class built: its {@code ErrorInfo}'s {@code reason} at 1.0; at 0.3,
     * whose {@code data} has none, the same reason worked out from the code (the spec's reason for a spec code, the
     * gateway's code in upper case for its own). Null for an object with neither. The access log records it, because a
     * JSON-RPC error is answered with HTTP 200 by default and its status no longer says what was refused.
     */
    public static String reason(Map<?, ?> error) {
        if (error == null) {
            return null;
        }
        ErrorReason info = reasonOf(error);
        if (info != null) {
            return info.reason();
        }
        Integer code = error.get("code") instanceof Number n ? n.intValue() : null;
        if (code != null && isSpecCode(code)) {
            return specReason(code);
        }
        if (error.get("data") instanceof Map<?, ?> data && data.get("code") instanceof String wire && !wire.isBlank()) {
            return wire.toUpperCase(Locale.ROOT);
        }
        return code != null ? specReason(code) : null;
    }

    /** True when a peer's error names the spec's {@code reason} under the A2A domain. */
    public static boolean hasA2aReason(Map<?, ?> errorOrBody, String reason) {
        ErrorReason found = reasonOf(errorOrBody);
        return found != null && reason.equals(found.reason())
                && (found.domain() == null || A2A_DOMAIN.equals(found.domain()));
    }
}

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

import java.util.EnumSet;
import java.util.Set;

/**
 * The A2A JSON-RPC method names at each protocol version: the one table the gateway translates with.
 *
 * <p>A2A v1.0 renamed every JSON-RPC method (v1.0.1 §5.3 and §9.4; v0.3.0 §3.5.6). The gateway keeps one
 * version-neutral id per method, its {@link Method#operation() operation}: the name the plane has used since it first
 * shipped ({@code message/send}, {@code tasks/get}, …). Every stored hop row, audit event, API-key scope and metric
 * label uses that id, so it means the same thing for a 0.3 and a 1.0 caller. The names on the wire come from this
 * table: the caller's name is read with the caller's version, and the name sent to a peer is written with the peer's.
 *
 * <p>A 1.0 method is served once its 1.0 shape is read and written: since
 * then every JSON-RPC method is in {@link #SERVED_AT_V1}. A method not in it is recognised and refused with
 * {@code UnsupportedOperationError} ({@code -32004}) and the reason, never read with 0.3 rules. A name from the other
 * version is {@code MethodNotFoundError} ({@code -32601}). See {@code docs/adr/A2A-VERSION-POLICY.md} § 9 and
 * {@code docs/adr/A2A-V1-DATA-MODEL.md}.
 */
public final class A2aMethods {

    /** JSON-RPC {@code MethodNotFoundError}. */
    public static final int METHOD_NOT_FOUND = -32601;
    /** JSON-RPC {@code InvalidRequestError}: no method, or a body that is not a request object. */
    public static final int INVALID_REQUEST = -32600;
    /** A2A {@code UnsupportedOperationError} (§5.4). */
    public static final int UNSUPPORTED_OPERATION = -32004;

    /** The plane's own codes for the three refusals: the access log, {@code a2a_requests_total} and {@code data.code}. */
    public static final String NOT_FOUND_CODE = "a2a_method_not_found";
    public static final String INVALID_REQUEST_CODE = "a2a_invalid_request";
    public static final String UNSUPPORTED_CODE = "a2a_unsupported_operation";

    private static final int MAX_ECHO = 64;

    /** Every A2A JSON-RPC method, with its v0.3 and v1.0 names. */
    public enum Method {
        SEND_MESSAGE("message/send", "SendMessage",
                "at 1.0 a message's parts and role, and the result (a task or a message, wrapped), have a new shape"),
        SEND_STREAMING_MESSAGE("message/stream", "SendStreamingMessage",
                "at 1.0 each stream event is a wrapped StreamResponse with new task states and no final flag"),
        GET_TASK("tasks/get", "GetTask",
                "at 1.0 a task's states, parts and fields have a new shape"),
        LIST_TASKS("tasks/list", "ListTasks",
                "at 1.0 tasks are listed by page token and returned as a page"),
        CANCEL_TASK("tasks/cancel", "CancelTask",
                "at 1.0 a task's states, parts and fields have a new shape"),
        SUBSCRIBE_TO_TASK("tasks/resubscribe", "SubscribeToTask",
                "at 1.0 each stream event is a wrapped StreamResponse with new task states and no final flag"),
        CREATE_PUSH_CONFIG("tasks/pushNotificationConfig/set", "CreateTaskPushNotificationConfig",
                "at 1.0 a push config is flat (taskId, url, token) and the gateway's URL check reads the 0.3 shape"),
        GET_PUSH_CONFIG("tasks/pushNotificationConfig/get", "GetTaskPushNotificationConfig",
                "at 1.0 the request names taskId and id, and the config is flat"),
        LIST_PUSH_CONFIGS("tasks/pushNotificationConfig/list", "ListTaskPushNotificationConfigs",
                "at 1.0 configs are listed by page token, and each config is flat"),
        DELETE_PUSH_CONFIG("tasks/pushNotificationConfig/delete", "DeleteTaskPushNotificationConfig",
                "at 1.0 the request names taskId and id"),
        /** Not dispatched on the JSON-RPC endpoint at either version: the card is {@code GET .well-known/agent-card.json}. */
        GET_EXTENDED_AGENT_CARD("agent/getAuthenticatedExtendedCard", "GetExtendedAgentCard", null);

        private final String v03;
        private final String v1;
        private final String v1Gap;

        Method(String v03, String v1, String v1Gap) {
            this.v03 = v03;
            this.v1 = v1;
            this.v1Gap = v1Gap;
        }

        /** The version-neutral id: the operation recorded on the hop, its audit events, scopes and metrics. */
        public String operation() {
            return v03;
        }

        public String v03Name() {
            return v03;
        }

        public String v1Name() {
            return v1;
        }

        /** The name at a version: the 1.0 name at {@code 1.0}, else the 0.3 name. */
        public String wireName(String version) {
            return A2aProtocolVersions.V1_0.equals(version) ? v1 : v03;
        }

        /** The plane's route doorway for the method ({@code message:send}, {@code pushConfig:set}, …); null for the card. */
        public String route() {
            if (this == GET_EXTENDED_AGENT_CARD) {
                return null;
            }
            String push = "tasks/pushNotificationConfig/";
            return v03.startsWith(push) ? "pushConfig:" + v03.substring(push.length()) : v03.replace('/', ':');
        }

        /**
         * What changed in the method's shape at 1.0, the reason given if the method is not served at 1.0; null for
         * the card method, which the endpoint never dispatches.
         */
        public String v1Gap() {
            return v1Gap;
        }
    }

    /** What a caller's method resolved to. */
    public enum Outcome { SERVED, NOT_FOUND, UNSUPPORTED }

    /**
     * @param method   the method, or null when the name is not an A2A method at any version
     * @param outcome  served, not found (-32601) or unsupported (-32004)
     * @param message  the refusal's message; null when served
     */
    public record Resolution(Method method, Outcome outcome, String message) {
        public boolean served() {
            return outcome == Outcome.SERVED;
        }
    }

    /**
     * The 1.0 methods served: every JSON-RPC method, since their 1.0 shapes are read and written. The card
     * method is not dispatched on the endpoint at either version. A method is in this set only when its request,
     * its answer and, for a stream, its events are translated both ways and governed in the internal form.
     */
    static final Set<Method> SERVED_AT_V1 = EnumSet.of(Method.SEND_MESSAGE, Method.SEND_STREAMING_MESSAGE,
            Method.GET_TASK, Method.LIST_TASKS, Method.CANCEL_TASK, Method.SUBSCRIBE_TO_TASK, Method.CREATE_PUSH_CONFIG,
            Method.GET_PUSH_CONFIG, Method.LIST_PUSH_CONFIGS, Method.DELETE_PUSH_CONFIG);

    private A2aMethods() {
    }

    /** The method an operation id names, or null for an operation that is not an A2A method. */
    public static Method byOperation(String operation) {
        if (operation == null) {
            return null;
        }
        for (Method m : Method.values()) {
            if (m.v03.equals(operation)) {
                return m;
            }
        }
        return null;
    }

    /**
     * The name to send to a peer for an operation, at the peer's version. An operation that is not in the table is
     * sent as it is.
     */
    public static String wireName(String operation, String version) {
        Method m = byOperation(operation);
        return m != null ? m.wireName(version) : operation;
    }

    /** Resolves a caller's JSON-RPC method at the request's version, with the 1.0 methods served today. */
    public static Resolution resolve(String name, String version) {
        return resolve(name, version, SERVED_AT_V1);
    }

    /**
     * Resolves a caller's JSON-RPC method at the request's version. Names are matched exactly (JSON-RPC names are
     * case-sensitive). A 0.3 name is served at 0.3 only and a 1.0 name at 1.0 only; the other version's name is
     * {@code MethodNotFoundError}, with a message that names the right one. A 1.0 method not in {@code servedAtV1}
     * is {@code UnsupportedOperationError} with the reason.
     */
    static Resolution resolve(String name, String version, Set<Method> servedAtV1) {
        boolean v1 = A2aProtocolVersions.V1_0.equals(version);
        String at = v1 ? A2aProtocolVersions.V1_0 : A2aProtocolVersions.V0_3;
        for (Method m : Method.values()) {
            if (m.wireName(at).equals(name)) {
                if (m == Method.GET_EXTENDED_AGENT_CARD) {
                    return new Resolution(m, Outcome.UNSUPPORTED, name + " is not served on this endpoint. Read the "
                            + "agent's card with GET /a2a/{agentId}/.well-known/agent-card.json");
                }
                if (v1 && !servedAtV1.contains(m)) {
                    return new Resolution(m, Outcome.UNSUPPORTED, name + " is not served at A2A 1.0 yet: " + m.v1Gap
                            + ". Call " + m.v03 + " with A2A-Version 0.3");
                }
                return new Resolution(m, Outcome.SERVED, null);
            }
            String other = m.wireName(v1 ? A2aProtocolVersions.V0_3 : A2aProtocolVersions.V1_0);
            if (other.equals(name)) {
                String otherVersion = v1 ? A2aProtocolVersions.V0_3 : A2aProtocolVersions.V1_0;
                return new Resolution(m, Outcome.NOT_FOUND, "Method not found: " + name + " is the A2A "
                        + otherVersion + " name, and this request is A2A " + at + ", where the method is "
                        + m.wireName(at));
            }
        }
        return new Resolution(null, Outcome.NOT_FOUND, "Method not found: " + echo(name) + " is not an A2A "
                + at + " method");
    }

    /** The caller's text, safe to return and log: printable ASCII only, at most {@value #MAX_ECHO} characters. */
    static String echo(String raw) {
        if (raw == null) {
            return "(none)";
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < raw.length() && out.length() < MAX_ECHO; i++) {
            char c = raw.charAt(i);
            out.append(c >= 0x20 && c < 0x7f ? c : '?');
        }
        return out.toString();
    }
}

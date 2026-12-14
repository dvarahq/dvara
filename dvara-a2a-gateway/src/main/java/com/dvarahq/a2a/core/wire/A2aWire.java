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
package com.dvarahq.a2a.core.wire;

import com.dvarahq.a2a.core.A2aMethods.Method;
import com.dvarahq.a2a.core.A2aProtocolVersions;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.dvarahq.a2a.core.wire.A2aWireObjects.bool;
import static com.dvarahq.a2a.core.wire.A2aWireObjects.list;
import static com.dvarahq.a2a.core.wire.A2aWireObjects.metadata;
import static com.dvarahq.a2a.core.wire.A2aWireObjects.requiredString;
import static com.dvarahq.a2a.core.wire.A2aWireObjects.stringList;
import static com.dvarahq.a2a.core.wire.A2aWireParts.object;
import static com.dvarahq.a2a.core.wire.A2aWireParts.optionalString;
import static com.dvarahq.a2a.core.wire.A2aWireParts.putIfNotNull;
import static com.dvarahq.a2a.core.wire.A2aWireParts.unknownMembers;

/**
 * The A2A bodies at both versions, method by method: what the gateway reads from a caller and a peer, and
 * what it writes to each. See {@code docs/adr/A2A-V1-DATA-MODEL.md}.
 *
 * <p><b>One internal form.</b> Everything the gateway governs is in the v0.3 shape it has always governed: the PII
 * scan, the stream guard, the task lifecycle check, the push URL check and the push receiver read nothing
 * else. A v1.0 body is read into it by a strict reader, and written back out of it by a strict writer. A v0.3 body
 * already is it; its parts are checked on the way in.</p>
 *
 * <p><b>Six crossings</b>, each named for its direction: {@link #decodeParams} (caller to internal),
 * {@link #encodeParams} (internal to peer), {@link #decodeResult} (peer to internal), {@link #encodeResult}
 * (internal to caller), and the same pair for stream events ({@link #decodeEvent}, {@link #encodeEvent}) and push
 * notifications ({@link #decodePush}, {@link #encodePush}). When caller and peer are both v0.3, nothing is
 * translated: the body passes as it did, with its parts checked.</p>
 *
 * <p><b>Fail closed.</b> An unknown part member, enum value or stream wrapper throws
 * {@link A2aWireException.Kind#INVALID}. Content the other version cannot carry throws
 * {@link A2aWireException.Kind#UNTRANSLATABLE}. Neither is ever dropped or skipped.</p>
 */
public final class A2aWire {

    /** The gateway's own hint, read before the hop ({@code params.skill}); no v1.0 field carries it to a peer. */
    private static final String SKILL = "skill";

    private A2aWire() {
    }

    static boolean isV1(String version) {
        return A2aProtocolVersions.V1_0.equals(version);
    }

    // ====================================================================== requests

    /** A caller's params, read at the caller's version, in the internal form. */
    public static Map<String, Object> decodeParams(Method method, String callerVersion, Map<String, Object> params) {
        Map<String, Object> p = params == null ? new LinkedHashMap<>() : params;
        if (!isV1(callerVersion)) {
            A2aWireParts.check03Tree(p, "params");
            return p;
        }
        p = protoFieldNames(p, "params");
        return switch (method) {
            case SEND_MESSAGE, SEND_STREAMING_MESSAGE -> sendFromV1(p);
            case GET_TASK -> idParams(p, Set.of("tenant", "id", "historyLength"), false);
            case CANCEL_TASK -> idParams(p, Set.of("tenant", "id", "metadata"), false);
            case SUBSCRIBE_TO_TASK -> idParams(p, Set.of("tenant", "id"), false);
            case LIST_TASKS -> listTasksParams(p, true);
            case CREATE_PUSH_CONFIG -> A2aWireObjects.taskPushFromV1(p, "params", true);
            case GET_PUSH_CONFIG, DELETE_PUSH_CONFIG -> {
                unknownMembers(p, Set.of("tenant", "taskId", "id"), "params");
                Map<String, Object> out = new LinkedHashMap<>();
                putIfNotNull(out, "tenant", optionalString(p, "tenant", "params"));
                out.put("id", requiredString(p, "taskId", "params"));
                out.put("pushNotificationConfigId", requiredString(p, "id", "params"));
                yield out;
            }
            case LIST_PUSH_CONFIGS -> {
                unknownMembers(p, Set.of("tenant", "taskId", "pageSize", "pageToken"), "params");
                Map<String, Object> out = new LinkedHashMap<>();
                putIfNotNull(out, "tenant", optionalString(p, "tenant", "params"));
                out.put("id", requiredString(p, "taskId", "params"));
                putIfNotNull(out, "pageSize", integer(p.get("pageSize"), "params.pageSize", 0, Integer.MAX_VALUE));
                putIfNotNull(out, "pageToken", optionalString(p, "pageToken", "params"));
                yield out;
            }
            case GET_EXTENDED_AGENT_CARD -> p;
        };
    }

    /**
     * A v1.0 body is ProtoJSON, and a ProtoJSON reader accepts a field by its proto name ({@code task_id}) as
     * well as its JSON name ({@code taskId}). The A2A TCK's client sends proto names; the official SDKs accept them.
     * This renames each proto name to its JSON name, at every level, before the strict reader runs, so the reader
     * still refuses a name that is neither. The values of {@code metadata} and of a part's {@code data} are the
     * caller's own JSON ({@code google.protobuf.Struct} and {@code Value}) and are left as they are. A field sent
     * under both names is refused, as a ProtoJSON reader refuses it.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> protoFieldNames(Map<String, Object> object, String path) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : object.entrySet()) {
            String name = jsonName(e.getKey());
            if (out.containsKey(name)) {
                throw A2aWireException.invalid(path, "member " + A2aWireException.echo(name)
                        + " is sent twice, by its JSON name and its proto name");
            }
            Object value = e.getValue();
            if (!"metadata".equals(name) && !"data".equals(name)) {
                value = protoFieldNamesIn(value, path + "." + name);
            }
            out.put(name, value);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Object protoFieldNamesIn(Object value, String path) {
        if (value instanceof Map<?, ?> map) {
            return protoFieldNames((Map<String, Object>) map, path);
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (int i = 0; i < list.size(); i++) {
                out.add(protoFieldNamesIn(list.get(i), path + "[" + i + "]"));
            }
            return out;
        }
        return value;
    }

    /** {@code task_id} to {@code taskId}; a name with no underscore is returned as it is. */
    static String jsonName(String name) {
        if (name.indexOf('_') < 0) {
            return name;
        }
        StringBuilder out = new StringBuilder(name.length());
        boolean upper = false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '_') {
                upper = true;
            } else {
                out.append(upper ? Character.toUpperCase(c) : c);
                upper = false;
            }
        }
        return out.toString();
    }

    /** The internal params, written at the peer's version. The internal params are not changed. */
    public static Map<String, Object> encodeParams(Method method, String peerVersion, String callerVersion,
                                                   Map<String, Object> internal) {
        Map<String, Object> p = internal == null ? new LinkedHashMap<>() : internal;
        if (!isV1(peerVersion)) {
            if (!isV1(callerVersion)) {
                return p;   // 0.3 to 0.3: as it came, parts checked on the way in
            }
            return paramsTo03(method, copy(p));
        }
        return switch (method) {
            case SEND_MESSAGE, SEND_STREAMING_MESSAGE -> sendToV1(p);
            case GET_TASK -> idParams(withoutSkill(p), Set.of("tenant", "id", "historyLength"), true);
            case CANCEL_TASK -> idParams(withoutSkill(p), Set.of("tenant", "id", "metadata"), true);
            case SUBSCRIBE_TO_TASK -> idParams(withoutSkill(p), Set.of("tenant", "id"), true);
            case LIST_TASKS -> listTasksParams(withoutSkill(p), false);
            case CREATE_PUSH_CONFIG -> A2aWireObjects.taskPushToV1(withoutSkill(p), "params");
            case GET_PUSH_CONFIG, DELETE_PUSH_CONFIG -> {
                Map<String, Object> q = withoutSkill(p);
                untranslatableMembers(q, Set.of("tenant", "id", "pushNotificationConfigId"), "params");
                Map<String, Object> out = new LinkedHashMap<>();
                putIfNotNull(out, "tenant", optionalString(q, "tenant", "params"));
                out.put("taskId", requiredString(q, "id", "params"));
                if (q.get("pushNotificationConfigId") == null) {
                    throw A2aWireException.untranslatable("params.pushNotificationConfigId",
                            "A2A 1.0 needs the push config's id; name it in pushNotificationConfigId");
                }
                out.put("id", requiredString(q, "pushNotificationConfigId", "params"));
                yield out;
            }
            case LIST_PUSH_CONFIGS -> {
                Map<String, Object> q = withoutSkill(p);
                untranslatableMembers(q, Set.of("tenant", "id", "pageSize", "pageToken"), "params");
                Map<String, Object> out = new LinkedHashMap<>();
                putIfNotNull(out, "tenant", optionalString(q, "tenant", "params"));
                out.put("taskId", requiredString(q, "id", "params"));
                putIfNotNull(out, "pageSize", q.get("pageSize"));
                putIfNotNull(out, "pageToken", q.get("pageToken"));
                yield out;
            }
            case GET_EXTENDED_AGENT_CARD -> p;
        };
    }

    /** Internal params that came from a v1.0 caller, made to fit a v0.3 peer. */
    private static Map<String, Object> paramsTo03(Method method, Map<String, Object> p) {
        switch (method) {
            case SEND_MESSAGE, SEND_STREAMING_MESSAGE -> A2aWireParts.fit03Tree(p, "params");
            case LIST_TASKS -> throw A2aWireException.untranslatable("method", "the peer speaks A2A 0.3, whose "
                    + "JSON-RPC binding has no tasks/list, so ListTasks cannot be sent to it");
            case LIST_PUSH_CONFIGS -> {
                // A 0.3 peer lists every config in one answer, so the page is cut from it by the gateway
                // (peerAnswer). Neither member goes to the peer; a token the gateway did not give is refused here.
                p.remove("pageSize");
                if (p.remove("pageToken") instanceof String token && !token.isEmpty()) {
                    pushPageOffset(token);
                }
            }
            default -> {
                // the other methods' internal params are the 0.3 params
            }
        }
        return p;
    }

    // ---------------------------------------------------------------------- SendMessage params

    private static Map<String, Object> sendFromV1(Map<String, Object> p) {
        unknownMembers(p, Set.of("tenant", "message", "configuration", "metadata", SKILL), "params");
        Map<String, Object> out = new LinkedHashMap<>();
        String tenant = optionalString(p, "tenant", "params");
        putIfNotNull(out, "tenant", tenant);
        Map<String, Object> message = A2aWireObjects.messageFromV1(
                A2aWireObjects.required(p, "message", "params"), "params.message");
        out.put("message", message);
        if (p.get("configuration") != null) {
            Map<String, Object> c = object(p.get("configuration"), "params.configuration",
                    "configuration must be an object");
            unknownMembers(c, Set.of("acceptedOutputModes", "taskPushNotificationConfig", "historyLength",
                    "returnImmediately"), "params.configuration");
            Map<String, Object> c03 = new LinkedHashMap<>();
            putIfNotNull(c03, "acceptedOutputModes",
                    stringList(c.get("acceptedOutputModes"), "params.configuration.acceptedOutputModes"));
            putIfNotNull(c03, "historyLength",
                    integer(c.get("historyLength"), "params.configuration.historyLength", 0, Integer.MAX_VALUE));
            Boolean returnImmediately = bool(c.get("returnImmediately"), "params.configuration.returnImmediately");
            if (returnImmediately != null) {
                // v1.0 returnImmediately is v0.3 blocking turned round; both default to waiting.
                c03.put("blocking", !returnImmediately);
            }
            if (c.get("taskPushNotificationConfig") != null) {
                String at = "params.configuration.taskPushNotificationConfig";
                Map<String, Object> push = A2aWireObjects.taskPushFromV1(c.get("taskPushNotificationConfig"), at, false);
                Object taskId = push.get("taskId");
                if (taskId != null && !taskId.equals(message.get("taskId"))) {
                    throw A2aWireException.invalid(at + ".taskId", "must be empty in SendMessage, or the message's "
                            + "taskId");
                }
                Object pushTenant = push.get("tenant");
                if (pushTenant != null && !((String) pushTenant).isEmpty() && !pushTenant.equals(tenant)) {
                    throw A2aWireException.invalid(at + ".tenant", "must be empty, or the request's tenant");
                }
                c03.put("pushNotificationConfig", push.get("pushNotificationConfig"));
            }
            out.put("configuration", c03);
        }
        putIfNotNull(out, "metadata", metadata(p.get("metadata"), "params.metadata"));
        putIfNotNull(out, SKILL, optionalString(p, SKILL, "params"));
        return out;
    }

    private static Map<String, Object> sendToV1(Map<String, Object> internal) {
        Map<String, Object> p = withoutSkill(internal);
        untranslatableMembers(p, Set.of("tenant", "message", "configuration", "metadata"), "params");
        Map<String, Object> out = new LinkedHashMap<>();
        putIfNotNull(out, "tenant", optionalString(p, "tenant", "params"));
        out.put("message", A2aWireObjects.messageToV1(A2aWireObjects.required(p, "message", "params"),
                "params.message"));
        if (p.get("configuration") != null) {
            Map<String, Object> c = object(p.get("configuration"), "params.configuration",
                    "configuration must be an object");
            untranslatableMembers(c, Set.of("acceptedOutputModes", "pushNotificationConfig", "historyLength",
                    "blocking"), "params.configuration");
            Map<String, Object> c1 = new LinkedHashMap<>();
            putIfNotNull(c1, "acceptedOutputModes",
                    stringList(c.get("acceptedOutputModes"), "params.configuration.acceptedOutputModes"));
            if (c.get("pushNotificationConfig") != null) {
                c1.put("taskPushNotificationConfig", A2aWireObjects.pushConfigToV1(c.get("pushNotificationConfig"),
                        "params.configuration.pushNotificationConfig"));
            }
            putIfNotNull(c1, "historyLength",
                    integer(c.get("historyLength"), "params.configuration.historyLength", 0, Integer.MAX_VALUE));
            Boolean blocking = bool(c.get("blocking"), "params.configuration.blocking");
            if (blocking != null) {
                c1.put("returnImmediately", !blocking);
            }
            out.put("configuration", c1);
        }
        putIfNotNull(out, "metadata", metadata(p.get("metadata"), "params.metadata"));
        return out;
    }

    // ---------------------------------------------------------------------- task params

    /** GetTask, CancelTask, SubscribeToTask: the same members at both versions; the id is a literal string. */
    private static Map<String, Object> idParams(Map<String, Object> p, Set<String> members, boolean toPeer) {
        if (toPeer) {
            untranslatableMembers(p, members, "params");
        } else {
            unknownMembers(p, members, "params");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        putIfNotNull(out, "tenant", optionalString(p, "tenant", "params"));
        out.put("id", requiredString(p, "id", "params"));
        if (members.contains("historyLength")) {
            putIfNotNull(out, "historyLength", integer(p.get("historyLength"), "params.historyLength", 0,
                    Integer.MAX_VALUE));
        }
        if (members.contains("metadata")) {
            putIfNotNull(out, "metadata", metadata(p.get("metadata"), "params.metadata"));
        }
        return out;
    }

    /**
     * ListTasks (§3.1.4): filters and cursor paging. {@code pageSize} is 1 to 100; {@code status} is a task state,
     * read at v1.0 from a caller and written at v1.0 to a peer.
     */
    private static Map<String, Object> listTasksParams(Map<String, Object> p, boolean fromV1) {
        Set<String> members = Set.of("tenant", "contextId", "status", "pageSize", "pageToken", "historyLength",
                "statusTimestampAfter", "includeArtifacts");
        if (fromV1) {
            unknownMembers(p, members, "params");
        } else {
            untranslatableMembers(p, members, "params");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        putIfNotNull(out, "tenant", optionalString(p, "tenant", "params"));
        putIfNotNull(out, "contextId", optionalString(p, "contextId", "params"));
        if (p.get("status") != null) {
            out.put("status", fromV1 ? A2aWireObjects.stateFromV1(p.get("status"), "params.status")
                    : A2aWireObjects.stateToV1(p.get("status"), "params.status"));
        }
        putIfNotNull(out, "pageSize", integer(p.get("pageSize"), "params.pageSize", 1, 100));
        putIfNotNull(out, "pageToken", optionalString(p, "pageToken", "params"));
        putIfNotNull(out, "historyLength", integer(p.get("historyLength"), "params.historyLength", 0,
                Integer.MAX_VALUE));
        if (p.get("statusTimestampAfter") != null) {
            out.put("statusTimestampAfter", A2aWireObjects.timestamp(p.get("statusTimestampAfter"),
                    "params.statusTimestampAfter"));
        }
        putIfNotNull(out, "includeArtifacts", bool(p.get("includeArtifacts"), "params.includeArtifacts"));
        return out;
    }

    // ====================================================================== answers

    /**
     * A peer's JSON-RPC {@code result}, read at the peer's version, in the internal form (always an object). A v0.3
     * push-config list (an array) becomes {@code {"configs": […]}}, and a v0.3 delete ({@code null}) becomes
     * {@code {}}, so the answer the caller gets is the spec's answer, not the peer's whole envelope.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> decodeResult(Method method, String peerVersion, Object result) {
        if (!isV1(peerVersion)) {
            if (method == Method.LIST_PUSH_CONFIGS) {
                if (!(result instanceof List<?> configs)) {
                    throw A2aWireException.invalid("result", "an A2A 0.3 push config list must be an array");
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("configs", configs);
                return out;
            }
            if (method == Method.DELETE_PUSH_CONFIG && result == null) {
                return new LinkedHashMap<>();
            }
            Map<String, Object> r = object(result, "result", "the answer must be an object");
            A2aWireParts.check03Tree(r, "result");
            return r;
        }
        return switch (method) {
            case SEND_MESSAGE, SEND_STREAMING_MESSAGE -> A2aWireObjects.streamFromV1(result, "result", false);
            case GET_TASK, CANCEL_TASK, SUBSCRIBE_TO_TASK -> A2aWireObjects.taskFromV1(result, "result");
            case LIST_TASKS -> {
                Map<String, Object> r = object(result, "result", "the answer must be an object");
                unknownMembers(r, Set.of("tasks", "nextPageToken", "pageSize", "totalSize"), "result");
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("tasks", list(A2aWireObjects.required(r, "tasks", "result"), "result.tasks",
                        A2aWireObjects::taskFromV1));
                out.put("nextPageToken", r.get("nextPageToken") == null ? ""
                        : A2aWireParts.string(r.get("nextPageToken"), "result.nextPageToken"));
                putIfNotNull(out, "pageSize", integer(r.get("pageSize"), "result.pageSize", 0, Integer.MAX_VALUE));
                putIfNotNull(out, "totalSize", integer(r.get("totalSize"), "result.totalSize", 0, Integer.MAX_VALUE));
                yield out;
            }
            case CREATE_PUSH_CONFIG, GET_PUSH_CONFIG -> A2aWireObjects.taskPushFromV1(result, "result", false);
            case LIST_PUSH_CONFIGS -> {
                Map<String, Object> r = object(result, "result", "the answer must be an object");
                unknownMembers(r, Set.of("configs", "nextPageToken"), "result");
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("configs", r.get("configs") == null ? new ArrayList<>()
                        : list(r.get("configs"), "result.configs", (raw, at) -> A2aWireObjects.taskPushFromV1(raw,
                        at, false)));
                out.put("nextPageToken", r.get("nextPageToken") == null ? ""
                        : A2aWireParts.string(r.get("nextPageToken"), "result.nextPageToken"));
                yield out;
            }
            case DELETE_PUSH_CONFIG -> {
                if (result != null && !(result instanceof Map<?, ?> m && m.isEmpty())) {
                    throw A2aWireException.invalid("result", "DeleteTaskPushNotificationConfig answers an empty "
                            + "object");
                }
                yield new LinkedHashMap<>();
            }
            case GET_EXTENDED_AGENT_CARD -> (Map<String, Object>) object(result, "result", "must be an object");
        };
    }

    /**
     * The internal answer, written at the caller's version: what goes in the JSON-RPC {@code result}. It is an
     * object, except a v0.3 push-config list (an array) and a v0.3 delete ({@code null}).
     */
    @SuppressWarnings("unchecked")
    public static Object encodeResult(Method method, String callerVersion, String peerVersion,
                                      Map<String, Object> internal) {
        if (!isV1(callerVersion)) {
            Map<String, Object> r = isV1(peerVersion) ? copy(internal) : internal;
            if (isV1(peerVersion)) {
                A2aWireParts.fit03Tree(r, "result");
                withoutTenant(r);
            }
            if (method == Method.LIST_PUSH_CONFIGS && r.get("configs") instanceof List<?> configs) {
                if (r.get("nextPageToken") instanceof String next && !next.isEmpty()) {
                    throw A2aWireException.untranslatable("result.nextPageToken", "the peer answered one page of "
                            + "several, and an A2A 0.3 caller cannot ask for the next");
                }
                return configs;
            }
            if (method == Method.DELETE_PUSH_CONFIG && r.isEmpty()) {
                return null;
            }
            return r;
        }
        return switch (method) {
            case SEND_MESSAGE, SEND_STREAMING_MESSAGE -> A2aWireObjects.streamToV1(internal, "result", false);
            case GET_TASK, CANCEL_TASK, SUBSCRIBE_TO_TASK -> A2aWireObjects.taskToV1(internal, "result");
            case LIST_TASKS -> {
                untranslatableMembers(internal, Set.of("tasks", "nextPageToken", "pageSize", "totalSize"), "result");
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("tasks", list(A2aWireObjects.required(internal, "tasks", "result"), "result.tasks",
                        A2aWireObjects::taskToV1));
                // §3.1.4: nextPageToken MUST always be present, "" on the last page.
                out.put("nextPageToken", internal.get("nextPageToken") instanceof String s ? s : "");
                putIfNotNull(out, "pageSize", internal.get("pageSize"));
                putIfNotNull(out, "totalSize", internal.get("totalSize"));
                yield out;
            }
            case CREATE_PUSH_CONFIG, GET_PUSH_CONFIG -> A2aWireObjects.taskPushToV1(internal, "result");
            case LIST_PUSH_CONFIGS -> {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("configs", list(internal.get("configs") == null ? List.of() : internal.get("configs"),
                        "result.configs", A2aWireObjects::taskPushToV1));
                out.put("nextPageToken", internal.get("nextPageToken") instanceof String s ? s : "");
                yield out;
            }
            case DELETE_PUSH_CONFIG -> new LinkedHashMap<String, Object>();
            case GET_EXTENDED_AGENT_CARD -> internal;
        };
    }

    // ====================================================================== stream events

    /**
     * One event from a peer's stream, read at the peer's version, in the internal form. The event keeps its JSON-RPC
     * envelope if it had one. A peer's error event is passed as it came: the stream guard reads it as one.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> decodeEvent(String peerVersion, Map<String, Object> event) {
        if (isPeerError(event)) {
            return event;
        }
        boolean enveloped = event.containsKey("jsonrpc") || event.containsKey("result");
        Object payload = enveloped ? event.get("result") : event;
        if (!isV1(peerVersion)) {
            A2aWireParts.check03Tree(payload, "result");
            return event;
        }
        Map<String, Object> internal = A2aWireObjects.streamFromV1(payload, "result", true);
        return enveloped ? rewrap(event, internal) : internal;
    }

    /** One internal event, written at the caller's version. A peer's or the gateway's error event passes as it is. */
    public static Map<String, Object> encodeEvent(String callerVersion, String peerVersion, Map<String, Object> event) {
        if (isPeerError(event)) {
            return event;
        }
        boolean enveloped = event.containsKey("jsonrpc") || event.containsKey("result");
        Object payload = enveloped ? event.get("result") : event;
        if (!isV1(callerVersion)) {
            if (!isV1(peerVersion)) {
                return event;
            }
            Map<String, Object> r = copy(object(payload, "result", "a stream event must be an object"));
            A2aWireParts.fit03Tree(r, "result");
            return enveloped ? rewrap(event, r) : r;
        }
        Map<String, Object> wrapped = A2aWireObjects.streamToV1(payload, "result", true);
        return enveloped ? rewrap(event, wrapped) : wrapped;
    }

    // ====================================================================== push notifications

    /**
     * A push notification a peer posted, read at the peer's version (v1.0 §4.3.3: a {@code StreamResponse}; v0.3: a
     * Task or an update event), in the internal form.
     */
    public static Map<String, Object> decodePush(String peerVersion, Map<String, Object> body) {
        if (!isV1(peerVersion)) {
            A2aWireParts.check03Tree(body, "notification");
            return body;
        }
        return A2aWireObjects.streamFromV1(body, "notification", true);
    }

    /** An internal push notification, written at the version of the caller that set the push config. */
    public static Map<String, Object> encodePush(String callerVersion, String peerVersion, Map<String, Object> body) {
        if (!isV1(callerVersion)) {
            if (!isV1(peerVersion)) {
                return body;
            }
            Map<String, Object> r = copy(body);
            A2aWireParts.fit03Tree(r, "notification");
            return r;
        }
        return A2aWireObjects.streamToV1(body, "notification", true);
    }

    // ====================================================================== the parts the governance reads

    /** Every part of the request's message, internal form, in order; an empty list when there is no message. */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> messageParts(Map<String, Object> internalParams) {
        if (internalParams != null && internalParams.get("message") instanceof Map<?, ?> message
                && ((Map<String, Object>) message).get("parts") instanceof List<?> parts) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object p : parts) {
                out.add((Map<String, Object>) p);   // checked on the way in: every element is an object
            }
            return out;
        }
        return List.of();
    }

    /** The kind of an internal part: its {@code kind}, or the content member it has. */
    public static String kindOf(Map<String, Object> part) {
        if (part.get("kind") instanceof String k) {
            return k;
        }
        if (part.get("text") != null) {
            return A2aWireParts.KIND_TEXT;
        }
        return part.get("file") != null ? A2aWireParts.KIND_FILE : A2aWireParts.KIND_DATA;
    }

    // ====================================================================== a hop's two versions

    /** The method a hop runs, from its version-neutral operation; null for an operation not in the table. */
    public static Method method(com.dvarahq.gateway.core.a2a.A2aRequest request, String fallbackOperation) {
        String operation = request.getOperation() != null ? request.getOperation() : fallbackOperation;
        return com.dvarahq.a2a.core.A2aMethods.byOperation(operation);
    }

    /** The version the caller's request is served in; {@code 0.3} for a request the gateway built itself. */
    public static String callerVersion(com.dvarahq.gateway.core.a2a.A2aRequest request) {
        return isV1(request.getProtocolVersion()) ? A2aProtocolVersions.V1_0 : A2aProtocolVersions.V0_3;
    }

    /** The version chosen for the hop's peer. */
    public static String peerVersion(com.dvarahq.gateway.core.a2a.A2aRequest request) {
        return isV1(A2aProtocolVersions.peerVersion(request.getResolvedAgent()))
                ? A2aProtocolVersions.V1_0 : A2aProtocolVersions.V0_3;
    }

    /**
     * The params a connector sends the peer: the hop's internal params, with the tenant the registry decides,
     * written at the peer's version.
     */
    public static Map<String, Object> peerParams(com.dvarahq.gateway.core.a2a.A2aRequest request,
                                                 String fallbackOperation) {
        Map<String, Object> forwarded = com.dvarahq.gateway.core.a2a.A2aTenants.forwardedParams(request);
        Method method = method(request, fallbackOperation);
        return method == null ? forwarded
                : encodeParams(method, peerVersion(request), callerVersion(request), forwarded);
    }

    /**
     * A peer's unary answer for a hop, in the internal form, checked that the caller's version can carry it. The
     * check is here, before governance and the hop row, so a failure is the peer's and is recorded as one.
     */
    public static Map<String, Object> peerAnswer(com.dvarahq.gateway.core.a2a.A2aRequest request,
                                                 String fallbackOperation, Object result) {
        Method method = method(request, fallbackOperation);
        if (method == null) {
            return object(result, "result", "the answer must be an object");
        }
        Map<String, Object> internal = decodeResult(method, peerVersion(request), result);
        if (method == Method.LIST_PUSH_CONFIGS && !isV1(peerVersion(request)) && isV1(callerVersion(request))) {
            internal = pushPage(internal, request.getParams());
        }
        encodeResult(method, callerVersion(request), peerVersion(request), copy(internal));
        return internal;
    }

    /** The prefix of a push-config page token the gateway gives for a 0.3 peer's list. */
    private static final String PUSH_PAGE_TOKEN = "dvara-a2a03-push-page:";

    /**
     * One page of a 0.3 peer's whole push-config list, for a 1.0 caller. A 0.3 peer has no paging, so the
     * gateway pages its answer: {@code pageSize} configs from the offset the {@code pageToken} names (all of them when
     * the caller sets no size, or 0), and a {@code nextPageToken} for the rest, {@code ""} on the last page, as a 1.0
     * list answer has it. The token is the gateway's own; each page asks the peer for the whole list again.
     */
    static Map<String, Object> pushPage(Map<String, Object> internal, Map<String, Object> params) {
        List<?> configs = internal.get("configs") instanceof List<?> l ? l : List.of();
        int offset = params != null && params.get("pageToken") instanceof String t && !t.isEmpty()
                ? pushPageOffset(t) : 0;
        int size = params != null && params.get("pageSize") instanceof Number n && n.intValue() > 0
                ? n.intValue() : Integer.MAX_VALUE;
        int from = Math.min(offset, configs.size());
        int to = (int) Math.min((long) from + size, configs.size());
        Map<String, Object> out = new LinkedHashMap<>(internal);
        out.put("configs", new ArrayList<>(configs.subList(from, to)));
        out.put("nextPageToken", to < configs.size() ? java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString((PUSH_PAGE_TOKEN + to).getBytes(java.nio.charset.StandardCharsets.UTF_8)) : "");
        return out;
    }

    /** The offset a push-config page token names; a token the gateway did not give is invalid params. */
    static int pushPageOffset(String token) {
        try {
            String decoded = new String(java.util.Base64.getUrlDecoder().decode(token),
                    java.nio.charset.StandardCharsets.UTF_8);
            if (decoded.startsWith(PUSH_PAGE_TOKEN)) {
                int offset = Integer.parseInt(decoded.substring(PUSH_PAGE_TOKEN.length()));
                if (offset >= 0) {
                    return offset;
                }
            }
        } catch (IllegalArgumentException e) {
            // not base64, or not a number: not a token this gateway gave
        }
        throw A2aWireException.invalid("params.pageToken", "not a page token this gateway gave for this list");
    }

    // ====================================================================== helpers

    private static boolean isPeerError(Map<String, Object> event) {
        return event.containsKey("error") && !event.containsKey("result");
    }

    private static Map<String, Object> rewrap(Map<String, Object> envelope, Map<String, Object> result) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jsonrpc", envelope.getOrDefault("jsonrpc", "2.0"));
        if (envelope.containsKey("id")) {
            out.put("id", envelope.get("id"));
        }
        out.put("result", result);
        return out;
    }

    private static Map<String, Object> withoutSkill(Map<String, Object> p) {
        if (!p.containsKey(SKILL)) {
            return p;
        }
        Map<String, Object> out = new LinkedHashMap<>(p);
        out.remove(SKILL);
        return out;
    }

    /** A v1.0 config's tenant names the peer's routing; v0.3 has no field for it, and it carries no content. */
    @SuppressWarnings("unchecked")
    private static void withoutTenant(Map<String, Object> r) {
        r.remove("tenant");
        if (r.get("configs") instanceof List<?> configs) {
            for (Object c : configs) {
                if (c instanceof Map<?, ?> m) {
                    ((Map<String, Object>) m).remove("tenant");
                }
            }
        }
    }

    /** Like an unknown member, but on the way to a peer: the internal form has it, the peer's version has no field. */
    private static void untranslatableMembers(Map<String, Object> o, Set<String> known, String path) {
        for (String key : o.keySet()) {
            if (!known.contains(key)) {
                throw A2aWireException.untranslatable(path, "A2A 1.0 has no field for "
                        + A2aWireException.echo(key));
            }
        }
    }

    private static Integer integer(Object raw, String path, int min, int max) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue())) {
            throw A2aWireException.invalid(path, "must be a whole number");
        }
        long v = n.longValue();
        if (v < min || v > max) {
            throw A2aWireException.invalid(path, "must be from " + min + " to " + max);
        }
        return (int) v;
    }

    /** A deep copy of a JSON tree, so a translation never changes the internal form governance holds. */
    @SuppressWarnings("unchecked")
    static <T> T copy(T node) {
        if (node instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            ((Map<String, Object>) map).forEach((k, v) -> out.put(k, copy(v)));
            return (T) out;
        }
        if (node instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object v : list) {
                out.add(copy(v));
            }
            return (T) out;
        }
        return node;
    }
}

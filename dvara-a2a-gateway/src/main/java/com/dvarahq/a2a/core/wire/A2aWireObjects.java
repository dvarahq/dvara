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

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.dvarahq.a2a.core.wire.A2aWireParts.object;
import static com.dvarahq.a2a.core.wire.A2aWireParts.optionalString;
import static com.dvarahq.a2a.core.wire.A2aWireParts.putIfNotNull;
import static com.dvarahq.a2a.core.wire.A2aWireParts.string;
import static com.dvarahq.a2a.core.wire.A2aWireParts.unknownMembers;

/**
 * The A2A objects that carry parts, states and roles, at both versions: Message, Task, TaskStatus, Artifact,
 * the two task update events, the stream answer and the push config.
 *
 * <p>{@code fromV1…} reads a v1.0 object into the internal form (the v0.3 shape, with {@code kind}). {@code toV1…}
 * writes the internal form at v1.0. Both are exhaustive: an unknown member, an unknown enum value or an unknown stream
 * wrapper is {@link A2aWireException.Kind#INVALID}. Quoted from v1.0.1 {@code a2a.proto}:</p>
 * <ul>
 *   <li>{@code enum Role}: {@code ROLE_UNSPECIFIED}, {@code ROLE_USER}, {@code ROLE_AGENT}. v0.3: {@code user},
 *       {@code agent}. {@code ROLE_UNSPECIFIED} has no v0.3 value and is refused.</li>
 *   <li>{@code enum TaskState}: {@code TASK_STATE_UNSPECIFIED}, {@code _SUBMITTED}, {@code _WORKING},
 *       {@code _COMPLETED}, {@code _FAILED}, {@code _CANCELED}, {@code _INPUT_REQUIRED}, {@code _REJECTED},
 *       {@code _AUTH_REQUIRED}. v0.3: the same in kebab case, and {@code unknown} for unspecified.</li>
 *   <li>{@code message StreamResponse { oneof payload { Task task; Message message; TaskStatusUpdateEvent
 *       status_update; TaskArtifactUpdateEvent artifact_update; } }}: discriminated by the member present. v0.3
 *       discriminates on {@code kind} and has a {@code final} flag on a status update, which v1.0 dropped.</li>
 *   <li>{@code TaskStatus.timestamp} is a {@code google.protobuf.Timestamp}: ISO 8601, UTC, {@code Z}, millisecond
 *       precision (§5.6.1). Every timestamp is written that way.</li>
 * </ul>
 */
final class A2aWireObjects {

    private static final Set<String> MESSAGE_V1 = Set.of("messageId", "contextId", "taskId", "role", "parts",
            "metadata", "extensions", "referenceTaskIds");
    private static final Set<String> MESSAGE_INTERNAL = with(MESSAGE_V1, "kind");
    private static final Set<String> TASK_V1 = Set.of("id", "contextId", "status", "artifacts", "history",
            "metadata");
    private static final Set<String> TASK_INTERNAL = with(TASK_V1, "kind");
    private static final Set<String> STATUS = Set.of("state", "message", "timestamp");
    private static final Set<String> ARTIFACT = Set.of("artifactId", "name", "description", "parts", "metadata",
            "extensions");
    private static final Set<String> STATUS_UPDATE_V1 = Set.of("taskId", "contextId", "status", "metadata");
    private static final Set<String> STATUS_UPDATE_INTERNAL = with(STATUS_UPDATE_V1, "kind", "final");
    private static final Set<String> ARTIFACT_UPDATE_V1 = Set.of("taskId", "contextId", "artifact", "append",
            "lastChunk", "metadata");
    private static final Set<String> ARTIFACT_UPDATE_INTERNAL = with(ARTIFACT_UPDATE_V1, "kind");
    private static final Set<String> PUSH_V1 = Set.of("tenant", "id", "taskId", "url", "token", "authentication");
    private static final Set<String> PUSH_CONFIG_03 = Set.of("id", "url", "token", "authentication");
    private static final Set<String> TASK_PUSH_03 = Set.of("taskId", "pushNotificationConfig", "tenant");

    /** v1.0 state -> v0.3 state. */
    private static final Map<String, String> STATE_FROM_V1 = Map.of(
            "TASK_STATE_UNSPECIFIED", "unknown",
            "TASK_STATE_SUBMITTED", "submitted",
            "TASK_STATE_WORKING", "working",
            "TASK_STATE_COMPLETED", "completed",
            "TASK_STATE_FAILED", "failed",
            "TASK_STATE_CANCELED", "canceled",
            "TASK_STATE_INPUT_REQUIRED", "input-required",
            "TASK_STATE_REJECTED", "rejected",
            "TASK_STATE_AUTH_REQUIRED", "auth-required");
    private static final Map<String, String> STATE_TO_V1 = invert(STATE_FROM_V1);
    private static final Map<String, String> ROLE_FROM_V1 = Map.of("ROLE_USER", "user", "ROLE_AGENT", "agent");
    private static final Map<String, String> ROLE_TO_V1 = invert(ROLE_FROM_V1);
    /** The v0.3 states after which a stream ends: terminal, and the two interrupted ones. */
    private static final Set<String> STREAM_ENDS = Set.of("completed", "failed", "canceled", "rejected",
            "input-required", "auth-required");

    private static final DateTimeFormatter MILLIS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneOffset.UTC);

    private A2aWireObjects() {
    }

    // ------------------------------------------------------------------ enums

    static String stateFromV1(Object raw, String path) {
        String mapped = raw instanceof String s ? STATE_FROM_V1.get(s) : null;
        if (mapped == null) {
            throw A2aWireException.invalid(path, "not an A2A 1.0 task state: "
                    + A2aWireException.echo(String.valueOf(raw)));
        }
        return mapped;
    }

    static String stateToV1(Object raw, String path) {
        String mapped = raw instanceof String s ? STATE_TO_V1.get(s) : null;
        if (mapped == null) {
            throw A2aWireException.invalid(path, "not an A2A 0.3 task state: "
                    + A2aWireException.echo(String.valueOf(raw)));
        }
        return mapped;
    }

    /** Whether a v0.3 state ends a stream: terminal or interrupted. What v0.3's {@code final} said. */
    static boolean endsStream(Object state03) {
        return state03 instanceof String s && STREAM_ENDS.contains(s);
    }

    private static String roleFromV1(Object raw, String path) {
        String mapped = raw instanceof String s ? ROLE_FROM_V1.get(s) : null;
        if (mapped == null) {
            throw A2aWireException.invalid(path, "not an A2A 1.0 role (ROLE_USER or ROLE_AGENT): "
                    + A2aWireException.echo(String.valueOf(raw)));
        }
        return mapped;
    }

    private static String roleToV1(Object raw, String path) {
        String mapped = raw instanceof String s ? ROLE_TO_V1.get(s) : null;
        if (mapped == null) {
            throw A2aWireException.invalid(path, "not an A2A 0.3 role (user or agent): "
                    + A2aWireException.echo(String.valueOf(raw)));
        }
        return mapped;
    }

    // ------------------------------------------------------------------ timestamps

    /** An ISO 8601 instant, written in UTC with milliseconds, as v1.0 §5.6.1 asks. */
    static String timestamp(Object raw, String path) {
        String s = string(raw, path);
        Instant instant;
        try {
            instant = Instant.parse(s);
        } catch (DateTimeParseException notInstant) {
            try {
                instant = OffsetDateTime.parse(s).toInstant();
            } catch (DateTimeParseException notOffset) {
                throw A2aWireException.invalid(path, "must be an ISO 8601 timestamp");
            }
        }
        return MILLIS.format(instant);
    }

    // ------------------------------------------------------------------ Message

    static Map<String, Object> messageFromV1(Object raw, String path) {
        Map<String, Object> m = object(raw, path, "a message must be an object");
        unknownMembers(m, MESSAGE_V1, path);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", "message");
        out.put("messageId", requiredString(m, "messageId", path));
        out.put("role", roleFromV1(m.get("role"), path + ".role"));
        out.put("parts", partsFromV1(m.get("parts"), path + ".parts"));
        copyMessageExtras(m, out, path);
        return out;
    }

    static Map<String, Object> messageToV1(Object raw, String path) {
        Map<String, Object> m = object(raw, path, "a message must be an object");
        unknownMembers(m, MESSAGE_INTERNAL, path);
        expectKind(m, "message", path);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("messageId", requiredString(m, "messageId", path));
        out.put("role", roleToV1(m.get("role"), path + ".role"));
        out.put("parts", partsToV1(m.get("parts"), path + ".parts"));
        copyMessageExtras(m, out, path);
        return out;
    }

    private static void copyMessageExtras(Map<String, Object> m, Map<String, Object> out, String path) {
        putIfNotNull(out, "contextId", optionalString(m, "contextId", path));
        putIfNotNull(out, "taskId", optionalString(m, "taskId", path));
        putIfNotNull(out, "referenceTaskIds", stringList(m.get("referenceTaskIds"), path + ".referenceTaskIds"));
        putIfNotNull(out, "extensions", stringList(m.get("extensions"), path + ".extensions"));
        putIfNotNull(out, "metadata", metadata(m.get("metadata"), path + ".metadata"));
    }

    // ------------------------------------------------------------------ Task, TaskStatus, Artifact

    static Map<String, Object> taskFromV1(Object raw, String path) {
        Map<String, Object> t = object(raw, path, "a task must be an object");
        unknownMembers(t, TASK_V1, path);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", "task");
        out.put("id", requiredString(t, "id", path));
        putIfNotNull(out, "contextId", optionalString(t, "contextId", path));
        out.put("status", statusFromV1(required(t, "status", path), path + ".status"));
        if (t.get("artifacts") != null) {
            out.put("artifacts", list(t.get("artifacts"), path + ".artifacts", A2aWireObjects::artifactFromV1));
        }
        if (t.get("history") != null) {
            out.put("history", list(t.get("history"), path + ".history", A2aWireObjects::messageFromV1));
        }
        putIfNotNull(out, "metadata", metadata(t.get("metadata"), path + ".metadata"));
        return out;
    }

    static Map<String, Object> taskToV1(Object raw, String path) {
        Map<String, Object> t = object(raw, path, "a task must be an object");
        unknownMembers(t, TASK_INTERNAL, path);
        expectKind(t, "task", path);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", requiredString(t, "id", path));
        putIfNotNull(out, "contextId", optionalString(t, "contextId", path));
        out.put("status", statusToV1(required(t, "status", path), path + ".status"));
        if (t.get("artifacts") != null) {
            out.put("artifacts", list(t.get("artifacts"), path + ".artifacts", A2aWireObjects::artifactToV1));
        }
        if (t.get("history") != null) {
            out.put("history", list(t.get("history"), path + ".history", A2aWireObjects::messageToV1));
        }
        putIfNotNull(out, "metadata", metadata(t.get("metadata"), path + ".metadata"));
        return out;
    }

    private static Map<String, Object> statusFromV1(Object raw, String path) {
        Map<String, Object> s = object(raw, path, "a status must be an object");
        unknownMembers(s, STATUS, path);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("state", stateFromV1(s.get("state"), path + ".state"));
        if (s.get("message") != null) {
            out.put("message", messageFromV1(s.get("message"), path + ".message"));
        }
        if (s.get("timestamp") != null) {
            out.put("timestamp", timestamp(s.get("timestamp"), path + ".timestamp"));
        }
        return out;
    }

    private static Map<String, Object> statusToV1(Object raw, String path) {
        Map<String, Object> s = object(raw, path, "a status must be an object");
        unknownMembers(s, STATUS, path);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("state", stateToV1(s.get("state"), path + ".state"));
        if (s.get("message") != null) {
            out.put("message", messageToV1(s.get("message"), path + ".message"));
        }
        if (s.get("timestamp") != null) {
            out.put("timestamp", timestamp(s.get("timestamp"), path + ".timestamp"));
        }
        return out;
    }

    private static Map<String, Object> artifactFromV1(Object raw, String path) {
        return artifact(raw, path, true);
    }

    private static Map<String, Object> artifactToV1(Object raw, String path) {
        return artifact(raw, path, false);
    }

    private static Map<String, Object> artifact(Object raw, String path, boolean fromV1) {
        Map<String, Object> a = object(raw, path, "an artifact must be an object");
        unknownMembers(a, ARTIFACT, path);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("artifactId", requiredString(a, "artifactId", path));
        putIfNotNull(out, "name", optionalString(a, "name", path));
        putIfNotNull(out, "description", optionalString(a, "description", path));
        out.put("parts", fromV1 ? partsFromV1(a.get("parts"), path + ".parts")
                : partsToV1(a.get("parts"), path + ".parts"));
        putIfNotNull(out, "extensions", stringList(a.get("extensions"), path + ".extensions"));
        putIfNotNull(out, "metadata", metadata(a.get("metadata"), path + ".metadata"));
        return out;
    }

    // ------------------------------------------------------------------ the two update events

    static Map<String, Object> statusUpdateFromV1(Object raw, String path) {
        Map<String, Object> e = object(raw, path, "a status update must be an object");
        unknownMembers(e, STATUS_UPDATE_V1, path);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", "status-update");
        out.put("taskId", requiredString(e, "taskId", path));
        putIfNotNull(out, "contextId", optionalString(e, "contextId", path));
        Map<String, Object> status = statusFromV1(required(e, "status", path), path + ".status");
        out.put("status", status);
        // v1.0 has no final flag: a stream closes when the task is terminal (§3.1.2), and v0.3 also ended it on an
        // interrupted state. The flag a v0.3 caller reads is derived from the state, never from the event's position.
        out.put("final", endsStream(status.get("state")));
        putIfNotNull(out, "metadata", metadata(e.get("metadata"), path + ".metadata"));
        return out;
    }

    static Map<String, Object> statusUpdateToV1(Object raw, String path) {
        Map<String, Object> e = object(raw, path, "a status update must be an object");
        unknownMembers(e, STATUS_UPDATE_INTERNAL, path);
        expectKind(e, "status-update", path);
        if (e.get("final") != null && !(e.get("final") instanceof Boolean)) {
            throw A2aWireException.invalid(path + ".final", "must be true or false");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", requiredString(e, "taskId", path));
        putIfNotNull(out, "contextId", optionalString(e, "contextId", path));
        out.put("status", statusToV1(required(e, "status", path), path + ".status"));
        putIfNotNull(out, "metadata", metadata(e.get("metadata"), path + ".metadata"));
        return out;
    }

    static Map<String, Object> artifactUpdateFromV1(Object raw, String path) {
        return artifactUpdate(raw, path, true);
    }

    static Map<String, Object> artifactUpdateToV1(Object raw, String path) {
        return artifactUpdate(raw, path, false);
    }

    private static Map<String, Object> artifactUpdate(Object raw, String path, boolean fromV1) {
        Map<String, Object> e = object(raw, path, "an artifact update must be an object");
        unknownMembers(e, fromV1 ? ARTIFACT_UPDATE_V1 : ARTIFACT_UPDATE_INTERNAL, path);
        if (!fromV1) {
            expectKind(e, "artifact-update", path);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (fromV1) {
            out.put("kind", "artifact-update");
        }
        out.put("taskId", requiredString(e, "taskId", path));
        putIfNotNull(out, "contextId", optionalString(e, "contextId", path));
        out.put("artifact", artifact(required(e, "artifact", path), path + ".artifact", fromV1));
        putIfNotNull(out, "append", bool(e.get("append"), path + ".append"));
        putIfNotNull(out, "lastChunk", bool(e.get("lastChunk"), path + ".lastChunk"));
        putIfNotNull(out, "metadata", metadata(e.get("metadata"), path + ".metadata"));
        return out;
    }

    // ------------------------------------------------------------------ the stream answer and SendMessage's answer

    /**
     * A v1.0 {@code StreamResponse} (exactly one of {@code task}, {@code message}, {@code statusUpdate},
     * {@code artifactUpdate}) as the v0.3 object with its {@code kind}. Any other member, or two, is refused.
     */
    static Map<String, Object> streamFromV1(Object raw, String path, boolean eventsAllowed) {
        Map<String, Object> w = object(raw, path, "the answer must be an object");
        List<String> allowed = eventsAllowed ? List.of("task", "message", "statusUpdate", "artifactUpdate")
                : List.of("task", "message");
        for (String key : w.keySet()) {
            if (!allowed.contains(key)) {
                throw A2aWireException.invalid(path, "unknown " + (eventsAllowed ? "stream event" : "answer")
                        + " member " + A2aWireException.echo(key) + "; expected one of " + String.join(", ", allowed));
            }
        }
        if (w.size() != 1) {
            throw A2aWireException.invalid(path, "must have exactly one of " + String.join(", ", allowed));
        }
        String member = w.keySet().iterator().next();
        String at = path + "." + member;
        return switch (member) {
            case "task" -> taskFromV1(w.get(member), at);
            case "message" -> messageFromV1(w.get(member), at);
            case "statusUpdate" -> statusUpdateFromV1(w.get(member), at);
            default -> artifactUpdateFromV1(w.get(member), at);
        };
    }

    /** The internal answer or event, wrapped for v1.0. A v0.3 object with no {@code kind} is read by its members. */
    static Map<String, Object> streamToV1(Object raw, String path, boolean eventsAllowed) {
        Map<String, Object> o = object(raw, path, "the answer must be an object");
        String kind = kind03(o, path, eventsAllowed);
        Map<String, Object> out = new LinkedHashMap<>();
        switch (kind) {
            case "task" -> out.put("task", taskToV1(o, path));
            case "message" -> out.put("message", messageToV1(o, path));
            case "status-update" -> out.put("statusUpdate", statusUpdateToV1(o, path));
            default -> out.put("artifactUpdate", artifactUpdateToV1(o, path));
        }
        return out;
    }

    /** What a v0.3 answer is: its {@code kind}, or, with none, the members that only one kind has. */
    static String kind03(Map<String, Object> o, String path, boolean eventsAllowed) {
        Object kind = o.get("kind");
        List<String> kinds = eventsAllowed ? List.of("task", "message", "status-update", "artifact-update")
                : List.of("task", "message");
        if (kind != null) {
            if (!(kind instanceof String k) || !kinds.contains(k)) {
                throw A2aWireException.invalid(path + ".kind", "must be one of " + String.join(", ", kinds) + ", not "
                        + A2aWireException.echo(String.valueOf(kind)));
            }
            return (String) kind;
        }
        if (o.containsKey("messageId") || o.containsKey("role")) {
            return "message";
        }
        if (o.containsKey("id") && o.containsKey("status")) {
            return "task";
        }
        if (eventsAllowed && o.containsKey("taskId") && o.containsKey("artifact")) {
            return "artifact-update";
        }
        if (eventsAllowed && o.containsKey("taskId") && o.containsKey("status")) {
            return "status-update";
        }
        throw A2aWireException.invalid(path, "not a recognisable A2A " + (eventsAllowed ? "stream event" : "answer")
                + ": it has no kind, and its members match none");
    }

    // ------------------------------------------------------------------ push configs

    /** A v1.0 flat {@code TaskPushNotificationConfig} as the v0.3 {@code TaskPushNotificationConfig}. */
    static Map<String, Object> taskPushFromV1(Object raw, String path, boolean taskIdRequired) {
        Map<String, Object> c = object(raw, path, "a push config must be an object");
        unknownMembers(c, PUSH_V1, path);
        Map<String, Object> config = new LinkedHashMap<>();
        putIfNotNull(config, "id", optionalString(c, "id", path));
        config.put("url", requiredString(c, "url", path));
        putIfNotNull(config, "token", optionalString(c, "token", path));
        if (c.get("authentication") != null) {
            Map<String, Object> auth = object(c.get("authentication"), path + ".authentication",
                    "authentication must be an object");
            unknownMembers(auth, Set.of("scheme", "credentials"), path + ".authentication");
            Map<String, Object> a03 = new LinkedHashMap<>();
            a03.put("schemes", List.of(requiredString(auth, "scheme", path + ".authentication")));
            putIfNotNull(a03, "credentials", optionalString(auth, "credentials", path + ".authentication"));
            config.put("authentication", a03);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        String taskId = taskIdRequired ? requiredString(c, "taskId", path) : optionalString(c, "taskId", path);
        if (taskId != null && !taskId.isEmpty()) {
            out.put("taskId", taskId);
        }
        putIfNotNull(out, "tenant", optionalString(c, "tenant", path));
        out.put("pushNotificationConfig", config);
        return out;
    }

    /** The v0.3 {@code TaskPushNotificationConfig} (internal) flattened for v1.0. */
    static Map<String, Object> taskPushToV1(Object raw, String path) {
        Map<String, Object> c = object(raw, path, "a push config must be an object");
        unknownMembers(c, TASK_PUSH_03, path);
        Map<String, Object> out = new LinkedHashMap<>();
        putIfNotNull(out, "tenant", optionalString(c, "tenant", path));
        putIfNotNull(out, "taskId", optionalString(c, "taskId", path));
        out.putAll(pushConfigToV1(required(c, "pushNotificationConfig", path), path + ".pushNotificationConfig"));
        return out;
    }

    /** A v0.3 {@code PushNotificationConfig} as the flat v1.0 members (no task id). */
    static Map<String, Object> pushConfigToV1(Object raw, String path) {
        Map<String, Object> c = object(raw, path, "a push config must be an object");
        unknownMembers(c, PUSH_CONFIG_03, path);
        Map<String, Object> out = new LinkedHashMap<>();
        putIfNotNull(out, "id", optionalString(c, "id", path));
        out.put("url", requiredString(c, "url", path));
        putIfNotNull(out, "token", optionalString(c, "token", path));
        if (c.get("authentication") != null) {
            Map<String, Object> auth = object(c.get("authentication"), path + ".authentication",
                    "authentication must be an object");
            unknownMembers(auth, Set.of("schemes", "credentials"), path + ".authentication");
            List<String> schemes = stringList(auth.get("schemes"), path + ".authentication.schemes");
            if (schemes == null || schemes.size() != 1) {
                throw A2aWireException.untranslatable(path + ".authentication.schemes",
                        "A2A 1.0 names one authentication scheme, and this config names "
                                + (schemes == null ? 0 : schemes.size()));
            }
            Map<String, Object> a1 = new LinkedHashMap<>();
            a1.put("scheme", schemes.get(0));
            putIfNotNull(a1, "credentials", optionalString(auth, "credentials", path + ".authentication"));
            out.put("authentication", a1);
        }
        return out;
    }

    // ------------------------------------------------------------------ small readers

    private static List<Object> partsFromV1(Object raw, String path) {
        return list(raw, path, A2aWireParts::fromV1);
    }

    private static List<Object> partsToV1(Object raw, String path) {
        return list(raw, path, A2aWireParts::toV1);
    }

    @FunctionalInterface
    interface Reader {
        Map<String, Object> read(Object raw, String path);
    }

    static List<Object> list(Object raw, String path, Reader reader) {
        if (!(raw instanceof List<?> items)) {
            throw A2aWireException.invalid(path, "must be an array");
        }
        List<Object> out = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            out.add(reader.read(items.get(i), path + "[" + i + "]"));
        }
        return out;
    }

    static Object required(Map<String, Object> o, String key, String path) {
        Object v = o.get(key);
        if (v == null) {
            throw A2aWireException.invalid(path, "missing required " + key);
        }
        return v;
    }

    /** A required id or name: a non-empty string. An id is a literal; nothing in it is read. */
    static String requiredString(Map<String, Object> o, String key, String path) {
        Object v = required(o, key, path);
        if (!(v instanceof String s) || s.isEmpty()) {
            throw A2aWireException.invalid(path + "." + key, "must be a non-empty string");
        }
        return s;
    }

    @SuppressWarnings("unchecked")
    static List<String> stringList(Object raw, String path) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof List<?> list)) {
            throw A2aWireException.invalid(path, "must be an array of strings");
        }
        for (Object item : list) {
            if (!(item instanceof String)) {
                throw A2aWireException.invalid(path, "must be an array of strings");
            }
        }
        return (List<String>) list;
    }

    static Map<String, Object> metadata(Object raw, String path) {
        if (raw == null) {
            return null;
        }
        return object(raw, path, "metadata must be an object");
    }

    static Boolean bool(Object raw, String path) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Boolean b)) {
            throw A2aWireException.invalid(path, "must be true or false");
        }
        return b;
    }

    private static void expectKind(Map<String, Object> o, String kind, String path) {
        Object k = o.get("kind");
        if (k != null && !kind.equals(k)) {
            throw A2aWireException.invalid(path + ".kind", "must be " + kind);
        }
    }

    private static Set<String> with(Set<String> base, String... more) {
        java.util.HashSet<String> out = new java.util.HashSet<>(base);
        out.addAll(List.of(more));
        return Set.copyOf(out);
    }

    private static Map<String, String> invert(Map<String, String> m) {
        Map<String, String> out = new java.util.HashMap<>();
        m.forEach((k, v) -> out.put(v, k));
        return Map.copyOf(out);
    }
}

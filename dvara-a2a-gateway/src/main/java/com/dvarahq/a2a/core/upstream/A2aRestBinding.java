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
package com.dvarahq.a2a.core.upstream;

import com.dvarahq.a2a.core.A2aMethods.Method;
import com.dvarahq.a2a.core.A2aProtocolVersions;
import com.dvarahq.a2a.core.wire.A2aWireException;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aPeerProtocol;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.StringJoiner;

/**
 * The HTTP+JSON/REST binding of A2A v1.0.1 § 11, toward peers. See {@code docs/adr/A2A-VERSION-POLICY.md} § 9.
 *
 * <p>The binding carries the same 1.0 request objects as JSON-RPC's {@code params}, and answers the same objects as
 * JSON-RPC's {@code result}, so the strict 1.0 codec ({@code A2aWire}) writes and reads both. What differs is where
 * the request goes: each operation is an HTTP method and a path under the peer's endpoint (§ 5.3, § 11.3). The fields
 * a path names leave the body; a GET or DELETE sends what is left as query parameters (§ 11.5), and a POST as its
 * body. The {@code tenant} is a field like any other (§ 8.3.2).
 *
 * <table>
 *   <caption>Operations and routes</caption>
 *   <tr><td>SendMessage</td><td>{@code POST /message:send}</td></tr>
 *   <tr><td>SendStreamingMessage</td><td>{@code POST /message:stream} (an event stream)</td></tr>
 *   <tr><td>GetTask</td><td>{@code GET /tasks/{id}}</td></tr>
 *   <tr><td>ListTasks</td><td>{@code GET /tasks}</td></tr>
 *   <tr><td>CancelTask</td><td>{@code POST /tasks/{id}:cancel}</td></tr>
 *   <tr><td>SubscribeToTask</td><td>{@code POST /tasks/{id}:subscribe} (an event stream)</td></tr>
 *   <tr><td>CreateTaskPushNotificationConfig</td><td>{@code POST /tasks/{taskId}/pushNotificationConfigs}</td></tr>
 *   <tr><td>GetTaskPushNotificationConfig</td><td>{@code GET /tasks/{taskId}/pushNotificationConfigs/{id}}</td></tr>
 *   <tr><td>ListTaskPushNotificationConfigs</td><td>{@code GET /tasks/{taskId}/pushNotificationConfigs}</td></tr>
 *   <tr><td>DeleteTaskPushNotificationConfig</td><td>{@code DELETE /tasks/{taskId}/pushNotificationConfigs/{id}}</td></tr>
 *   <tr><td>GetExtendedAgentCard</td><td>{@code GET /extendedAgentCard}</td></tr>
 * </table>
 *
 * <p>Fail closed: a query parameter can carry only a string, number or boolean (§ 11.5), so a nested value in a GET's
 * request is refused, never dropped. Every path segment and query value is percent-encoded, so a task id cannot add a
 * path segment or a parameter of its own.</p>
 */
public final class A2aRestBinding {

    private A2aRestBinding() {
    }

    /**
     * One REST call.
     *
     * @param httpMethod {@code GET}, {@code POST} or {@code DELETE}
     * @param path       the path under the peer's endpoint, its segments already encoded
     * @param query      the query parameters, unencoded, in order; empty for a POST
     * @param body       the JSON body of a POST; null for a GET or DELETE
     */
    public record Call(String httpMethod, String path, Map<String, String> query, Map<String, Object> body) {

        /** The call's URL under the peer's registered endpoint. */
        public URI uri(String endpointUrl) {
            String base = endpointUrl.strip();
            String endpointQuery = null;
            int q = base.indexOf('?');
            if (q >= 0) {
                endpointQuery = base.substring(q + 1);
                base = base.substring(0, q);
            }
            while (base.endsWith("/")) {
                base = base.substring(0, base.length() - 1);
            }
            StringJoiner params = new StringJoiner("&");
            if (endpointQuery != null && !endpointQuery.isEmpty()) {
                params.add(endpointQuery);
            }
            query.forEach((k, v) -> params.add(encode(k) + "=" + encode(v)));
            return URI.create(base + path + (params.length() > 0 ? "?" + params : ""));
        }
    }

    /** Whether a hop's peer is reached over HTTP+JSON: the binding chosen from its Agent Card. */
    public static boolean isRest(A2aAgent agent) {
        return A2aPeerProtocol.HTTP_JSON.equals(A2aProtocolVersions.peerBinding(agent));
    }

    /**
     * The REST call for an operation, from its request written at 1.0 (the {@code params} a JSON-RPC peer would get).
     *
     * @throws A2aWireException a request the binding cannot carry
     */
    public static Call call(Method method, Map<String, Object> params) {
        Map<String, Object> p = params == null ? new LinkedHashMap<>() : new LinkedHashMap<>(params);
        return switch (method) {
            case SEND_MESSAGE -> post("/message:send", p);
            case SEND_STREAMING_MESSAGE -> post("/message:stream", p);
            case GET_TASK -> get("/tasks/" + segment(take(p, "id")), p);
            case LIST_TASKS -> get("/tasks", p);
            case CANCEL_TASK -> post("/tasks/" + segment(take(p, "id")) + ":cancel", p);
            case SUBSCRIBE_TO_TASK -> post("/tasks/" + segment(take(p, "id")) + ":subscribe", p);
            case CREATE_PUSH_CONFIG -> post("/tasks/" + segment(take(p, "taskId")) + "/pushNotificationConfigs", p);
            case GET_PUSH_CONFIG -> {
                String task = segment(take(p, "taskId"));
                yield get("/tasks/" + task + "/pushNotificationConfigs/" + segment(take(p, "id")), p);
            }
            case LIST_PUSH_CONFIGS -> get("/tasks/" + segment(take(p, "taskId")) + "/pushNotificationConfigs", p);
            case DELETE_PUSH_CONFIG -> {
                String task = segment(take(p, "taskId"));
                Call c = get("/tasks/" + task + "/pushNotificationConfigs/" + segment(take(p, "id")), p);
                yield new Call("DELETE", c.path(), c.query(), null);
            }
            case GET_EXTENDED_AGENT_CARD -> get("/extendedAgentCard", p);
        };
    }

    private static Call post(String path, Map<String, Object> body) {
        return new Call("POST", path, Map.of(), body);
    }

    private static Call get(String path, Map<String, Object> rest) {
        Map<String, String> query = new LinkedHashMap<>();
        rest.forEach((k, v) -> {
            if (v != null) {
                query.put(k, scalar(k, v));
            }
        });
        return new Call("GET", path, query, null);
    }

    /** A path field: removed from what is left of the request, and required. */
    private static String take(Map<String, Object> p, String field) {
        Object v = p.remove(field);
        if (!(v instanceof String s) || s.isBlank()) {
            throw A2aWireException.invalid("params." + field, "the HTTP+JSON binding needs it in the path");
        }
        return s;
    }

    /** § 11.5: strings, numbers and booleans (lower case) only; nested objects need a POST body. */
    private static String scalar(String field, Object v) {
        if (v instanceof String s) {
            return s;
        }
        if (v instanceof Boolean b) {
            return b ? "true" : "false";
        }
        if (v instanceof Number n) {
            return n.toString();
        }
        throw A2aWireException.untranslatable("params." + field,
                "the HTTP+JSON binding sends this operation's fields as query parameters, which cannot carry an "
                        + "object or a list");
    }

    private static String segment(String value) {
        return encode(value);
    }

    /** RFC 3986 percent-encoding of everything but the unreserved characters. */
    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20").replace("*", "%2A");
    }
}

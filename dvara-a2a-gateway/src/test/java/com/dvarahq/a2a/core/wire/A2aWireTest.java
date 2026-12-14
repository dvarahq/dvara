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
import com.dvarahq.core.util.JsonMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The A2A v1.0 data model, read and written: unified {@code Part}, {@code SCREAMING_SNAKE_CASE} enums, stream
 * events by wrapper member with no {@code final}, timestamps, flat push configs, ListTasks paging. Every fixture here
 * is a v1.0.1 shape ({@code a2a.proto}, §6 examples). Fail closed: what is not known is a typed error, never a skip.
 */
@SuppressWarnings("unchecked")
class A2aWireTest {

    private static final String V03 = "0.3";
    private static final String V1 = "1.0";

    private static Map<String, Object> json(String text) {
        try {
            return JsonMapper.instance().readValue(text, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static Object jsonValue(String text) {
        try {
            return JsonMapper.instance().readValue(text, Object.class);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    // ------------------------------------------------------------------ Part: the four kinds, by member presence

    /** §4.1.6: one {@code Part}, {@code oneof content} of text, raw, url, data; mediaType and filename on any part. */
    @Test
    void everyV1PartKindRoundTripsThroughTheInternalForm() {
        Map<String, Object> params = json("""
                {"message":{"messageId":"m1","role":"ROLE_USER","parts":[
                  {"text":"hello","mediaType":"text/markdown","metadata":{"k":"v"}},
                  {"raw":"aGVsbG8=","mediaType":"image/png","filename":"a.png"},
                  {"url":"https://files.example/report.pdf","mediaType":"application/pdf","filename":"report.pdf"},
                  {"data":{"amount":12,"to":"bob"},"mediaType":"application/json"},
                  {"data":["a",1,true]}
                ]}}""");

        Map<String, Object> internal = A2aWire.decodeParams(Method.SEND_MESSAGE, V1, A2aWire.copy(params));
        List<Map<String, Object>> parts = A2aWire.messageParts(internal);
        assertThat(parts).extracting(p -> p.get("kind")).containsExactly("text", "file", "file", "data", "data");
        assertThat(parts.get(1).get("file")).isEqualTo(Map.of("bytes", "aGVsbG8=", "mimeType", "image/png",
                "name", "a.png"));
        assertThat(parts.get(2).get("file")).isEqualTo(Map.of("uri", "https://files.example/report.pdf",
                "mimeType", "application/pdf", "name", "report.pdf"));
        assertThat(((Map<?, ?>) internal.get("message")).get("role")).isEqualTo("user");

        Map<String, Object> back = A2aWire.encodeParams(Method.SEND_MESSAGE, V1, V1, internal);
        assertThat(back).isEqualTo(params);
    }

    @Test
    void aV1PartWithAnUnknownMemberIsRefusedNotSkipped() {
        assertThatThrownBy(() -> A2aWire.decodeParams(Method.SEND_MESSAGE, V1, json("""
                {"message":{"messageId":"m1","role":"ROLE_USER","parts":[{"text":"ok"},{"image":"aGk="}]}}""")))
                .isInstanceOfSatisfying(A2aWireException.class, e -> {
                    assertThat(e.kind()).isEqualTo(A2aWireException.Kind.INVALID);
                    assertThat(e.path()).isEqualTo("params.message.parts[1]");
                    assertThat(e.reason()).isEqualTo("unknown member image");
                });
    }

    /** v1.0 has no {@code kind}: a v0.3-shaped part sent as 1.0 is refused, not read as text with no text. */
    @Test
    void aV03PartSentAsV1IsRefused() {
        assertThatThrownBy(() -> A2aWire.decodeParams(Method.SEND_MESSAGE, V1, json("""
                {"message":{"messageId":"m1","role":"ROLE_USER","parts":[{"kind":"file","file":{"uri":"s3://b/k"}}]}}""")))
                .isInstanceOfSatisfying(A2aWireException.class,
                        e -> assertThat(e.reason()).isEqualTo("unknown member kind"));
    }

    @Test
    void aV1PartWithTwoContentMembersOrNoneIsRefused() {
        assertThatThrownBy(() -> A2aWire.decodeParams(Method.SEND_MESSAGE, V1, json("""
                {"message":{"messageId":"m1","role":"ROLE_USER","parts":[{"text":"a","data":{"b":1}}]}}""")))
                .isInstanceOfSatisfying(A2aWireException.class, e -> assertThat(e.reason())
                        .startsWith("a part must have exactly one of text, raw, url or data"));
        assertThatThrownBy(() -> A2aWire.decodeParams(Method.SEND_MESSAGE, V1, json("""
                {"message":{"messageId":"m1","role":"ROLE_USER","parts":[{"mediaType":"text/plain"}]}}""")))
                .isInstanceOfSatisfying(A2aWireException.class, e -> assertThat(e.reason())
                        .isEqualTo("a part must have one of text, raw, url or data"));
    }

    @Test
    void rawThatIsNotBase64IsRefused() {
        assertThatThrownBy(() -> A2aWire.decodeParams(Method.SEND_MESSAGE, V1, json("""
                {"message":{"messageId":"m1","role":"ROLE_USER","parts":[{"raw":"not base64!"}]}}""")))
                .isInstanceOfSatisfying(A2aWireException.class, e -> {
                    assertThat(e.path()).isEqualTo("params.message.parts[0].raw");
                    assertThat(e.reason()).isEqualTo("must be base64");
                });
    }

    /** A part that is not an object used to be skipped; the rest of the message went on, unscanned in part. */
    @ParameterizedTest
    @ValueSource(strings = {V03, V1})
    void aPartThatIsNotAnObjectIsRefusedAtBothVersions(String version) {
        String role = V1.equals(version) ? "ROLE_USER" : "user";
        assertThatThrownBy(() -> A2aWire.decodeParams(Method.SEND_MESSAGE, version, json("""
                {"message":{"messageId":"m1","role":"%s","parts":["just a string",{"text":"kept"}]}}"""
                .formatted(role))))
                .isInstanceOfSatisfying(A2aWireException.class, e -> {
                    assertThat(e.kind()).isEqualTo(A2aWireException.Kind.INVALID);
                    assertThat(e.path()).isEqualTo("params.message.parts[0]");
                });
    }

    // ------------------------------------------------------------------ v0.3 parts: checked, shape kept

    @Test
    void aV03BodyKeepsItsShapeAndAPartWithNoKindIsReadByItsMember() {
        Map<String, Object> params = json("""
                {"message":{"role":"user","parts":[{"text":"hello"},{"kind":"data","data":{"a":1}}]},"skill":"x"}""");
        assertThat(A2aWire.decodeParams(Method.SEND_MESSAGE, V03, params)).isSameAs(params);
    }

    @Test
    void aV1PartSentAsV03IsRefused() {
        assertThatThrownBy(() -> A2aWire.decodeParams(Method.SEND_MESSAGE, V03, json("""
                {"message":{"role":"user","parts":[{"raw":"aGk=","mediaType":"image/png"}]}}""")))
                .isInstanceOfSatisfying(A2aWireException.class, e -> {
                    assertThat(e.path()).isEqualTo("params.message.parts[0]");
                    assertThat(e.reason()).isEqualTo("unknown member raw");
                });
    }

    /**
     * MediaType and filename have no presence in a2a.proto, and the official SDK writes them as "" on every
     * part. "" is unset: such a text part reaches a 0.3 caller, where it used to be refused ("no filename").
     */
    @Test
    void anEmptyMediaTypeAndFilenameAreUnsetSoAProtoJsonPartReachesA03Caller() {
        Map<String, Object> result = json("""
                {"message":{"messageId":"m","role":"ROLE_AGENT","contextId":"","taskId":"",
                  "parts":[{"text":"hi","mediaType":"","filename":""},
                           {"url":"https://f.example/a","mediaType":"","filename":""}]}}""");
        Map<String, Object> internal = A2aWire.decodeResult(Method.SEND_MESSAGE, V1, result);
        Map<String, Object> to03 = (Map<String, Object>) A2aWire.encodeResult(Method.SEND_MESSAGE, V03, V1, internal);
        assertThat(to03.get("parts")).isEqualTo(List.of(Map.of("kind", "text", "text", "hi"),
                Map.of("kind", "file", "file", Map.of("uri", "https://f.example/a"))));
    }

    @Test
    void aV03TextPartWithNoTextAndAnUnknownKindAreRefused() {
        assertThatThrownBy(() -> A2aWire.decodeParams(Method.SEND_MESSAGE, V03, json("""
                {"message":{"role":"user","parts":[{"kind":"text"}]}}""")))
                .isInstanceOfSatisfying(A2aWireException.class,
                        e -> assertThat(e.path()).isEqualTo("params.message.parts[0].text"));
        assertThatThrownBy(() -> A2aWire.decodeParams(Method.SEND_MESSAGE, V03, json("""
                {"message":{"role":"user","parts":[{"kind":"image","image":"x"}]}}""")))
                .isInstanceOf(A2aWireException.class);
    }

    // ------------------------------------------------------------------ enums

    /** §5.5: enums are their proto names in JSON. Every state and both roles, both ways. */
    @Test
    void everyTaskStateAndRoleTranslatesBothWays() {
        Map<String, String> states = Map.of("TASK_STATE_UNSPECIFIED", "unknown", "TASK_STATE_SUBMITTED", "submitted",
                "TASK_STATE_WORKING", "working", "TASK_STATE_COMPLETED", "completed", "TASK_STATE_FAILED", "failed",
                "TASK_STATE_CANCELED", "canceled", "TASK_STATE_INPUT_REQUIRED", "input-required",
                "TASK_STATE_REJECTED", "rejected", "TASK_STATE_AUTH_REQUIRED", "auth-required");
        states.forEach((v1, v03) -> {
            assertThat(A2aWireObjects.stateFromV1(v1, "s")).isEqualTo(v03);
            assertThat(A2aWireObjects.stateToV1(v03, "s")).isEqualTo(v1);
        });
        Map<String, Object> task = A2aWire.decodeResult(Method.GET_TASK, V1, jsonValue("""
                {"id":"t1","status":{"state":"TASK_STATE_INPUT_REQUIRED","message":{"messageId":"m","role":"ROLE_AGENT",
                "parts":[{"text":"which city?"}]}}}"""));
        assertThat(((Map<?, ?>) ((Map<?, ?>) task.get("status")).get("message")).get("role")).isEqualTo("agent");
    }

    @ParameterizedTest
    @ValueSource(strings = {"completed", "TASK_STATE_PAUSED", "task_state_completed", ""})
    void aStateThatIsNotAV1StateIsRefused(String state) {
        assertThatThrownBy(() -> A2aWire.decodeResult(Method.GET_TASK, V1, jsonValue("""
                {"id":"t1","status":{"state":"%s"}}""".formatted(state))))
                .isInstanceOfSatisfying(A2aWireException.class, e -> {
                    assertThat(e.path()).isEqualTo("result.status.state");
                    assertThat(e.reason()).startsWith("not an A2A 1.0 task state");
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"user", "ROLE_UNSPECIFIED", "ROLE_SYSTEM"})
    void aRoleThatIsNotAV1RoleIsRefused(String role) {
        assertThatThrownBy(() -> A2aWire.decodeParams(Method.SEND_MESSAGE, V1, json("""
                {"message":{"messageId":"m1","role":"%s","parts":[{"text":"hi"}]}}""".formatted(role))))
                .isInstanceOfSatisfying(A2aWireException.class,
                        e -> assertThat(e.path()).isEqualTo("params.message.role"));
    }

    // ------------------------------------------------------------------ stream events: wrappers, no final

    /** §3.2.3 / §6.2: events are discriminated by wrapper member; v1.0 has no {@code final}. */
    @Test
    void aV1StreamEventIsReadByItsWrapperAndItsEndIsDerivedFromTheState() {
        Map<String, Object> working = A2aWire.decodeEvent(V1, json("""
                {"jsonrpc":"2.0","id":1,"result":{"statusUpdate":{"taskId":"t1","contextId":"c1",
                "status":{"state":"TASK_STATE_WORKING"}}}}"""));
        Map<String, Object> done = A2aWire.decodeEvent(V1, json("""
                {"jsonrpc":"2.0","id":1,"result":{"statusUpdate":{"taskId":"t1","contextId":"c1",
                "status":{"state":"TASK_STATE_COMPLETED","timestamp":"2025-10-28T10:30:00Z"}}}}"""));
        Map<String, Object> asked = A2aWire.decodeEvent(V1, json("""
                {"result":{"statusUpdate":{"taskId":"t1","status":{"state":"TASK_STATE_INPUT_REQUIRED"}}}}"""));

        assertThat((Map<String, Object>) working.get("result")).containsEntry("kind", "status-update")
                .containsEntry("final", false);
        assertThat((Map<String, Object>) done.get("result")).containsEntry("final", true);
        assertThat(((Map<?, ?>) ((Map<?, ?>) done.get("result")).get("status")).get("timestamp"))
                .isEqualTo("2025-10-28T10:30:00.000Z");
        assertThat((Map<String, Object>) asked.get("result")).containsEntry("final", true);
        assertThat(done).containsEntry("id", 1);
    }

    @Test
    void anInternalEventIsWrittenForAV1CallerWithNoKindAndNoFinal() {
        Map<String, Object> out = A2aWire.encodeEvent(V1, V03, json("""
                {"jsonrpc":"2.0","id":"x","result":{"kind":"status-update","taskId":"t1","contextId":"c1",
                "status":{"state":"completed"},"final":true}}"""));
        assertThat(out).isEqualTo(json("""
                {"jsonrpc":"2.0","id":"x","result":{"statusUpdate":{"taskId":"t1","contextId":"c1",
                "status":{"state":"TASK_STATE_COMPLETED"}}}}"""));
    }

    @Test
    void anArtifactUpdateRoundTrips() {
        Map<String, Object> v1 = json("""
                {"artifactUpdate":{"taskId":"t1","contextId":"c1","append":true,"lastChunk":false,
                "artifact":{"artifactId":"a1","name":"report","parts":[{"text":"# Report"}],"extensions":["urn:x"]}}}""");
        Map<String, Object> internal = A2aWire.decodeEvent(V1, A2aWire.copy(v1));
        assertThat(internal).containsEntry("kind", "artifact-update");
        assertThat(A2aWire.encodeEvent(V1, V1, internal)).isEqualTo(v1);
    }

    @Test
    void anUnknownStreamWrapperIsRefusedNotDropped() {
        assertThatThrownBy(() -> A2aWire.decodeEvent(V1, json("""
                {"result":{"taskUpdate":{"taskId":"t1"}}}""")))
                .isInstanceOfSatisfying(A2aWireException.class, e -> {
                    assertThat(e.path()).isEqualTo("result");
                    assertThat(e.reason()).startsWith("unknown stream event member taskUpdate");
                });
        assertThatThrownBy(() -> A2aWire.decodeEvent(V1, json("""
                {"result":{"kind":"status-update","taskId":"t1","status":{"state":"working"},"final":false}}""")))
                .isInstanceOf(A2aWireException.class);
        assertThatThrownBy(() -> A2aWire.decodeEvent(V1, json("""
                {"result":{"task":{"id":"t1","status":{"state":"TASK_STATE_WORKING"}},
                           "message":{"messageId":"m","role":"ROLE_AGENT","parts":[]}}}""")))
                .isInstanceOfSatisfying(A2aWireException.class, e -> assertThat(e.reason())
                        .startsWith("must have exactly one of"));
    }

    @Test
    void aPeersErrorEventPassesAsItIs() {
        Map<String, Object> error = json("""
                {"jsonrpc":"2.0","id":1,"error":{"code":-32001,"message":"Task not found"}}""");
        assertThat(A2aWire.decodeEvent(V1, error)).isSameAs(error);
        assertThat(A2aWire.encodeEvent(V1, V03, error)).isSameAs(error);
    }

    // ------------------------------------------------------------------ timestamps

    @Test
    void timestampsAreWrittenInUtcWithMilliseconds() {
        assertThat(A2aWireObjects.timestamp("2025-10-28T10:30:00Z", "t")).isEqualTo("2025-10-28T10:30:00.000Z");
        assertThat(A2aWireObjects.timestamp("2025-10-28T12:30:00.5+02:00", "t")).isEqualTo("2025-10-28T10:30:00.500Z");
        assertThatThrownBy(() -> A2aWireObjects.timestamp("yesterday", "t")).isInstanceOf(A2aWireException.class);
    }

    // ------------------------------------------------------------------ SendMessage

    /** §3.2.2: returnImmediately is v0.3 blocking turned round; the push config inside it is flat at 1.0. */
    @Test
    void sendMessageConfigurationTranslatesBothWays() {
        Map<String, Object> v1 = json("""
                {"message":{"messageId":"m1","role":"ROLE_USER","parts":[{"text":"hi"}]},
                 "configuration":{"acceptedOutputModes":["text/plain"],"historyLength":3,"returnImmediately":true,
                   "taskPushNotificationConfig":{"url":"https://hooks.example/a2a","token":"tok",
                     "authentication":{"scheme":"Bearer","credentials":"secret"}}},
                 "metadata":{"skill":"summarize"}}""");
        Map<String, Object> internal = A2aWire.decodeParams(Method.SEND_MESSAGE, V1, A2aWire.copy(v1));
        assertThat(internal.get("configuration")).isEqualTo(json("""
                {"acceptedOutputModes":["text/plain"],"historyLength":3,"blocking":false,
                 "pushNotificationConfig":{"url":"https://hooks.example/a2a","token":"tok",
                   "authentication":{"schemes":["Bearer"],"credentials":"secret"}}}"""));
        assertThat(A2aWire.encodeParams(Method.SEND_MESSAGE, V1, V1, internal)).isEqualTo(v1);
    }

    /** §9.4.1: the result is a SendMessageResponse, {"task"} or {"message"}. */
    @Test
    void sendMessageAnswerIsWrappedForAV1CallerAndUnwrappedForAV03One() {
        Map<String, Object> internal = A2aWire.decodeResult(Method.SEND_MESSAGE, V1, jsonValue("""
                {"message":{"messageId":"r1","contextId":"c1","role":"ROLE_AGENT","parts":[{"text":"Lisbon"}]}}"""));
        assertThat(internal).containsEntry("kind", "message").containsEntry("role", "agent");
        assertThat(A2aWire.encodeResult(Method.SEND_MESSAGE, V03, V1, internal)).isEqualTo(json("""
                {"kind":"message","messageId":"r1","role":"agent","parts":[{"kind":"text","text":"Lisbon"}],
                 "contextId":"c1"}"""));

        Object v1 = A2aWire.encodeResult(Method.SEND_MESSAGE, V1, V03, json("""
                {"kind":"task","id":"t1","contextId":"c1","status":{"state":"submitted"}}"""));
        assertThat(v1).isEqualTo(json("""
                {"task":{"id":"t1","contextId":"c1","status":{"state":"TASK_STATE_SUBMITTED"}}}"""));
    }

    @Test
    void aV1AnswerThatIsNotAWrapperIsRefused() {
        assertThatThrownBy(() -> A2aWire.decodeResult(Method.SEND_MESSAGE, V1, jsonValue("""
                {"kind":"task","id":"t1","status":{"state":"TASK_STATE_WORKING"}}""")))
                .isInstanceOfSatisfying(A2aWireException.class,
                        e -> assertThat(e.reason()).startsWith("unknown answer member kind"));
    }

    @Test
    void aFullTaskRoundTripsAtV1() {
        Map<String, Object> task = json("""
                {"id":"t1","contextId":"c1",
                 "status":{"state":"TASK_STATE_COMPLETED","timestamp":"2025-10-28T10:30:00.000Z",
                   "message":{"messageId":"s1","role":"ROLE_AGENT","parts":[{"text":"done"}]}},
                 "artifacts":[{"artifactId":"a1","parts":[{"data":{"rows":2}},{"url":"https://x/y.csv",
                   "mediaType":"text/csv"}],"extensions":["urn:e"]}],
                 "history":[{"messageId":"m1","role":"ROLE_USER","parts":[{"text":"go"}],"extensions":["urn:e"],
                   "referenceTaskIds":["t0"]}],
                 "metadata":{"k":"v"}}""");
        Map<String, Object> internal = A2aWire.decodeResult(Method.GET_TASK, V1, A2aWire.copy(task));
        assertThat(A2aWire.encodeResult(Method.GET_TASK, V1, V1, internal)).isEqualTo(task);
    }

    // ------------------------------------------------------------------ what one version cannot carry: refused

    @Test
    void contentAV03PeerCannotCarryIsRefusedNotDropped() {
        Map<String, Object> arrayData = A2aWire.decodeParams(Method.SEND_MESSAGE, V1, json("""
                {"message":{"messageId":"m1","role":"ROLE_USER","parts":[{"data":[1,2,3]}]}}"""));
        assertThatThrownBy(() -> A2aWire.encodeParams(Method.SEND_MESSAGE, V03, V1, arrayData))
                .isInstanceOfSatisfying(A2aWireException.class, e -> {
                    assertThat(e.kind()).isEqualTo(A2aWireException.Kind.UNTRANSLATABLE);
                    assertThat(e.path()).isEqualTo("params.message.parts[0].data");
                });

        Map<String, Object> markdown = A2aWire.decodeParams(Method.SEND_MESSAGE, V1, json("""
                {"message":{"messageId":"m1","role":"ROLE_USER","parts":[{"text":"# hi","mediaType":"text/markdown"}]}}"""));
        assertThatThrownBy(() -> A2aWire.encodeParams(Method.SEND_MESSAGE, V03, V1, markdown))
                .isInstanceOfSatisfying(A2aWireException.class,
                        e -> assertThat(e.kind()).isEqualTo(A2aWireException.Kind.UNTRANSLATABLE));

        Map<String, Object> named = A2aWire.decodeParams(Method.SEND_MESSAGE, V1, json("""
                {"message":{"messageId":"m1","role":"ROLE_USER","parts":[{"text":"x","filename":"x.txt"}]}}"""));
        assertThatThrownBy(() -> A2aWire.encodeParams(Method.SEND_MESSAGE, V03, V1, named))
                .isInstanceOf(A2aWireException.class);
    }

    /** What v0.3 says anyway is not a loss: text/plain on text, and a file's media type and name, translate. */
    @Test
    void whatV03AlreadySaysTranslatesToAV03Peer() {
        Map<String, Object> internal = A2aWire.decodeParams(Method.SEND_MESSAGE, V1, json("""
                {"message":{"messageId":"m1","role":"ROLE_USER","parts":[{"text":"hi","mediaType":"text/plain"},
                  {"raw":"aGk=","mediaType":"image/png","filename":"a.png"}]}}"""));
        Map<String, Object> out = A2aWire.encodeParams(Method.SEND_MESSAGE, V03, V1, internal);
        assertThat(out).isEqualTo(json("""
                {"message":{"kind":"message","messageId":"m1","role":"user","parts":[{"kind":"text","text":"hi"},
                  {"kind":"file","file":{"bytes":"aGk=","mimeType":"image/png","name":"a.png"}}]}}"""));
        // the internal form governance holds is not changed by the translation
        assertThat(A2aWire.messageParts(internal).get(0)).containsEntry("mediaType", "text/plain");
    }

    @Test
    void aV03BodyWithAFieldV1LacksIsRefusedOnTheWayToAV1Peer() {
        assertThatThrownBy(() -> A2aWire.encodeParams(Method.GET_TASK, V1, V03, json("""
                {"id":"t1","metadata":{"a":1}}""")))
                .isInstanceOfSatisfying(A2aWireException.class, e -> {
                    assertThat(e.kind()).isEqualTo(A2aWireException.Kind.UNTRANSLATABLE);
                    assertThat(e.reason()).isEqualTo("A2A 1.0 has no field for metadata");
                });
        // the gateway's own skill hint is not sent to a 1.0 peer
        assertThat(A2aWire.encodeParams(Method.GET_TASK, V1, V03, json("""
                {"id":"t1","skill":"x"}"""))).isEqualTo(Map.of("id", "t1"));
    }

    // ------------------------------------------------------------------ push configs

    /** §4.3.1 / {@code a2a.proto}: a 1.0 push config is flat (taskId, id, url, token, authentication.scheme). */
    @Test
    void aFlatV1PushConfigIsTheNestedV03OneInternally() {
        Map<String, Object> v1 = json("""
                {"taskId":"t1","id":"c1","url":"https://hooks.example/a2a","token":"tok",
                 "authentication":{"scheme":"Bearer","credentials":"s"}}""");
        Map<String, Object> internal = A2aWire.decodeParams(Method.CREATE_PUSH_CONFIG, V1, A2aWire.copy(v1));
        assertThat(internal).isEqualTo(json("""
                {"taskId":"t1","pushNotificationConfig":{"id":"c1","url":"https://hooks.example/a2a","token":"tok",
                  "authentication":{"schemes":["Bearer"],"credentials":"s"}}}"""));
        assertThat(A2aWire.encodeParams(Method.CREATE_PUSH_CONFIG, V1, V1, internal)).isEqualTo(v1);
    }

    @Test
    void aPushConfigWithSeveralSchemesCannotBeSentToAV1Peer() {
        assertThatThrownBy(() -> A2aWire.encodeParams(Method.CREATE_PUSH_CONFIG, V1, V03, json("""
                {"taskId":"t1","pushNotificationConfig":{"url":"https://h.example/a",
                  "authentication":{"schemes":["Bearer","Basic"]}}}""")))
                .isInstanceOfSatisfying(A2aWireException.class,
                        e -> assertThat(e.kind()).isEqualTo(A2aWireException.Kind.UNTRANSLATABLE));
    }

    @Test
    void pushConfigIdsAreLiteralsNamedByTaskIdAndId() {
        Map<String, Object> internal = A2aWire.decodeParams(Method.GET_PUSH_CONFIG, V1, json("""
                {"taskId":"tasks/123","id":"c1"}"""));
        assertThat(internal).isEqualTo(Map.of("id", "tasks/123", "pushNotificationConfigId", "c1"));
        assertThat(A2aWire.encodeParams(Method.GET_PUSH_CONFIG, V1, V1, internal))
                .isEqualTo(Map.of("taskId", "tasks/123", "id", "c1"));
        assertThatThrownBy(() -> A2aWire.decodeParams(Method.DELETE_PUSH_CONFIG, V1, json("""
                {"taskId":42,"id":"c1"}"""))).isInstanceOf(A2aWireException.class);
    }

    /** A v0.3 list answer is an array and a delete answers null; both are what a v0.3 caller gets back. */
    @Test
    void v03PushListAndDeleteAnswersKeepTheirShape() {
        Map<String, Object> list = A2aWire.decodeResult(Method.LIST_PUSH_CONFIGS, V03, jsonValue("""
                [{"taskId":"t1","pushNotificationConfig":{"url":"https://h.example/a"}}]"""));
        assertThat(A2aWire.encodeResult(Method.LIST_PUSH_CONFIGS, V03, V03, list)).isEqualTo(jsonValue("""
                [{"taskId":"t1","pushNotificationConfig":{"url":"https://h.example/a"}}]"""));
        assertThat(A2aWire.encodeResult(Method.LIST_PUSH_CONFIGS, V1, V03, list)).isEqualTo(json("""
                {"configs":[{"taskId":"t1","url":"https://h.example/a"}],"nextPageToken":""}"""));

        Map<String, Object> deleted = A2aWire.decodeResult(Method.DELETE_PUSH_CONFIG, V03, null);
        assertThat(A2aWire.encodeResult(Method.DELETE_PUSH_CONFIG, V03, V03, deleted)).isNull();
        assertThat(A2aWire.encodeResult(Method.DELETE_PUSH_CONFIG, V1, V03, deleted)).isEqualTo(Map.of());
    }

    /**
     * A 1.0 caller pages a 0.3 peer's push-config list: the peer is asked for the whole list with no paging
     * members, and the gateway cuts the page from it, with a token for the next and {@code ""} on the last.
     */
    @Test
    void aV1CallerPagesAV03PeersPushConfigList() {
        Map<String, Object> first = A2aWire.decodeParams(Method.LIST_PUSH_CONFIGS, V1, json("""
                {"taskId":"t1","pageSize":2}"""));
        assertThat(A2aWire.encodeParams(Method.LIST_PUSH_CONFIGS, V03, V1, first)).isEqualTo(Map.of("id", "t1"));

        com.dvarahq.gateway.core.a2a.A2aRequest request = new com.dvarahq.gateway.core.a2a.A2aRequest();
        request.setOperation("tasks/pushNotificationConfig/list");
        request.setProtocolVersion(V1);   // no agent resolved: the peer is 0.3
        request.setParams(first);
        Object all = jsonValue("""
                [{"taskId":"t1","pushNotificationConfig":{"id":"a","url":"https://h.example/a"}},
                 {"taskId":"t1","pushNotificationConfig":{"id":"b","url":"https://h.example/b"}},
                 {"taskId":"t1","pushNotificationConfig":{"id":"c","url":"https://h.example/c"}}]""");

        Map<String, Object> page1 = A2aWire.peerAnswer(request, "message/send", all);
        assertThat((List<?>) page1.get("configs")).hasSize(2);
        String next = (String) page1.get("nextPageToken");
        assertThat(next).isNotEmpty();
        assertThat(A2aWire.encodeResult(Method.LIST_PUSH_CONFIGS, V1, V03, page1)).isEqualTo(json("""
                {"configs":[{"taskId":"t1","id":"a","url":"https://h.example/a"},
                 {"taskId":"t1","id":"b","url":"https://h.example/b"}],"nextPageToken":"%s"}""".formatted(next)));

        Map<String, Object> second = A2aWire.decodeParams(Method.LIST_PUSH_CONFIGS, V1, json("""
                {"taskId":"t1","pageSize":2,"pageToken":"%s"}""".formatted(next)));
        assertThat(A2aWire.encodeParams(Method.LIST_PUSH_CONFIGS, V03, V1, second)).isEqualTo(Map.of("id", "t1"));
        request.setParams(second);
        Map<String, Object> page2 = A2aWire.peerAnswer(request, "message/send", all);
        assertThat(A2aWire.encodeResult(Method.LIST_PUSH_CONFIGS, V1, V03, page2)).isEqualTo(json("""
                {"configs":[{"taskId":"t1","id":"c","url":"https://h.example/c"}],"nextPageToken":""}"""));

        // no size: the whole list, as before
        request.setParams(A2aWire.decodeParams(Method.LIST_PUSH_CONFIGS, V1, json("""
                {"taskId":"t1"}""")));
        assertThat((List<?>) A2aWire.peerAnswer(request, "message/send", all).get("configs")).hasSize(3);
    }

    /** A page token the gateway did not give is the caller's invalid params, refused before the hop. */
    @ParameterizedTest
    @ValueSource(strings = {"next", "ZHZhcmEtYTJhMDMtcHVzaC1wYWdlOi0x", "ZHZhcmEtYTJhMDMtcHVzaC1wYWdlOng"})
    void aPushPageTokenTheGatewayDidNotGiveIsInvalidParams(String token) {
        assertThatThrownBy(() -> A2aWire.encodeParams(Method.LIST_PUSH_CONFIGS, V03, V1,
                A2aWire.decodeParams(Method.LIST_PUSH_CONFIGS, V1, json("""
                        {"taskId":"t1","pageToken":"%s"}""".formatted(token)))))
                .isInstanceOfSatisfying(A2aWireException.class, e -> {
                    assertThat(e.kind()).isEqualTo(A2aWireException.Kind.INVALID);
                    assertThat(e.getMessage()).contains("params.pageToken");
                });
    }

    @Test
    void aPagedV1PushListCannotReachAV03Caller() {
        Map<String, Object> page = A2aWire.decodeResult(Method.LIST_PUSH_CONFIGS, V1, jsonValue("""
                {"configs":[],"nextPageToken":"more"}"""));
        assertThatThrownBy(() -> A2aWire.encodeResult(Method.LIST_PUSH_CONFIGS, V03, V1, page))
                .isInstanceOf(A2aWireException.class);
    }

    // ------------------------------------------------------------------ ListTasks

    /** §3.1.4: cursor paging; pageSize 1..100; status is a TaskState; nextPageToken always present. */
    @Test
    void listTasksPagingTranslates() {
        Map<String, Object> v1 = json("""
                {"contextId":"c1","status":"TASK_STATE_WORKING","pageSize":50,"pageToken":"cursor-token",
                 "historyLength":2,"statusTimestampAfter":"2023-10-27T10:00:00.000Z","includeArtifacts":true}""");
        Map<String, Object> internal = A2aWire.decodeParams(Method.LIST_TASKS, V1, A2aWire.copy(v1));
        assertThat(internal).containsEntry("status", "working").containsEntry("pageToken", "cursor-token");
        assertThat(A2aWire.encodeParams(Method.LIST_TASKS, V1, V1, internal)).isEqualTo(v1);

        Map<String, Object> page = A2aWire.decodeResult(Method.LIST_TASKS, V1, jsonValue("""
                {"tasks":[{"id":"t1","status":{"state":"TASK_STATE_WORKING"}}],"nextPageToken":"n2",
                 "pageSize":50,"totalSize":120}"""));
        assertThat(A2aWire.encodeResult(Method.LIST_TASKS, V1, V1, page)).isEqualTo(json("""
                {"tasks":[{"id":"t1","status":{"state":"TASK_STATE_WORKING"}}],"nextPageToken":"n2",
                 "pageSize":50,"totalSize":120}"""));
        Map<String, Object> last = A2aWire.decodeResult(Method.LIST_TASKS, V1, jsonValue("""
                {"tasks":[],"pageSize":50,"totalSize":0}"""));
        assertThat(A2aWire.encodeResult(Method.LIST_TASKS, V1, V1, last)).isEqualTo(json("""
                {"tasks":[],"nextPageToken":"","pageSize":50,"totalSize":0}"""));
    }

    /**
     * ProtoJSON: a v1.0 caller may name a field by its proto name. The A2A TCK does ({@code context_id},
     * {@code page_size}); before this every ListTasks, GetTask with a history length and push config call it made was
     * refused as an unknown member.
     */
    @Test
    void protoFieldNamesAreReadAsTheirJsonNames() {
        Map<String, Object> internal = A2aWire.decodeParams(Method.LIST_TASKS, V1, json("""
                {"context_id":"c1","page_size":5,"history_length":2,"include_artifacts":false}"""));
        assertThat(internal).containsEntry("contextId", "c1").containsEntry("pageSize", 5)
                .containsEntry("historyLength", 2).containsEntry("includeArtifacts", false)
                .doesNotContainKeys("context_id", "page_size");

        Map<String, Object> get = A2aWire.decodeParams(Method.GET_TASK, V1, json("""
                {"id":"t1","history_length":1}"""));
        assertThat(get).containsEntry("historyLength", 1);

        // nested members too, but never the caller's own JSON in metadata or a data part
        Map<String, Object> send = A2aWire.decodeParams(Method.SEND_MESSAGE, V1, json("""
                {"message":{"message_id":"m1","role":"ROLE_USER","parts":[{"data":{"snake_key":1}}]},
                 "metadata":{"keep_me":true}}"""));
        assertThat(send).containsEntry("metadata", Map.of("keep_me", true));
        assertThat(((Map<?, ?>) send.get("message")).get("messageId")).isEqualTo("m1");
        assertThat(String.valueOf(send.get("message"))).contains("snake_key");
    }

    @Test
    void aFieldSentByBothNamesIsRefused() {
        assertThatThrownBy(() -> A2aWire.decodeParams(Method.GET_TASK, V1, json("""
                {"id":"t1","historyLength":1,"history_length":2}""")))
                .isInstanceOfSatisfying(A2aWireException.class, e -> assertThat(e.reason())
                        .isEqualTo("member historyLength is sent twice, by its JSON name and its proto name"));
    }

    @Test
    void aNameThatIsNeitherIsStillRefused() {
        assertThatThrownBy(() -> A2aWire.decodeParams(Method.GET_TASK, V1, json("""
                {"id":"t1","history_size":2}""")))
                .isInstanceOfSatisfying(A2aWireException.class,
                        e -> assertThat(e.reason()).startsWith("unknown member"));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 101, -1})
    void aPageSizeOutsideOneToAHundredIsRefused(int size) {
        assertThatThrownBy(() -> A2aWire.decodeParams(Method.LIST_TASKS, V1, json("""
                {"pageSize":%d}""".formatted(size))))
                .isInstanceOfSatisfying(A2aWireException.class,
                        e -> assertThat(e.reason()).isEqualTo("must be from 1 to 100"));
    }

    @Test
    void listTasksCannotBeSentToAV03Peer() {
        assertThatThrownBy(() -> A2aWire.encodeParams(Method.LIST_TASKS, V03, V1, Map.of()))
                .isInstanceOfSatisfying(A2aWireException.class, e -> assertThat(e.reason())
                        .contains("whose JSON-RPC binding has no tasks/list"));
    }

    // ------------------------------------------------------------------ v0.3 to v0.3: nothing translated

    @Test
    void betweenTwoV03SidesTheBodyIsPassedAsItCame() {
        Map<String, Object> params = json("""
                {"message":{"parts":[{"kind":"text","text":"x"}]},"anything":{"else":1}}""");
        assertThat(A2aWire.encodeParams(Method.SEND_MESSAGE, V03, V03, params)).isSameAs(params);
        Map<String, Object> answer = json("""
                {"status":"working","note":"not a task, but a 0.3 peer may answer it"}""");
        assertThat(A2aWire.decodeResult(Method.SEND_MESSAGE, V03, answer)).isSameAs(answer);
        assertThat(A2aWire.encodeResult(Method.SEND_MESSAGE, V03, V03, answer)).isSameAs(answer);
        assertThatThrownBy(() -> A2aWire.decodeResult(Method.SEND_MESSAGE, V03, json("""
                {"message":{"parts":[{"url":"https://x"}]}}""")))
                .isInstanceOfSatisfying(A2aWireException.class,
                        e -> assertThat(e.path()).isEqualTo("result.message.parts[0]"));
    }

    // ------------------------------------------------------------------ push notifications

    @Test
    void aV1PushNotificationIsDeliveredToAV03CallerAsAV03Event() {
        Map<String, Object> internal = A2aWire.decodePush(V1, json("""
                {"statusUpdate":{"taskId":"t1","contextId":"c1","status":{"state":"TASK_STATE_FAILED"}}}"""));
        assertThat(A2aWire.encodePush(V03, V1, internal)).isEqualTo(json("""
                {"kind":"status-update","taskId":"t1","contextId":"c1","status":{"state":"failed"},"final":true}"""));
        assertThat(A2aWire.encodePush(V1, V1, internal)).isEqualTo(json("""
                {"statusUpdate":{"taskId":"t1","contextId":"c1","status":{"state":"TASK_STATE_FAILED"}}}"""));
    }
}

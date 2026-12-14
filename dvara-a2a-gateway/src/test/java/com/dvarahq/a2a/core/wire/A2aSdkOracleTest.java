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

import com.dvarahq.a2a.core.A2aMethods;
import com.dvarahq.a2a.core.A2aMethods.Method;
import com.dvarahq.a2a.core.A2aRpcErrors;
import com.dvarahq.core.util.JsonMapper;
import com.google.gson.reflect.TypeToken;
import com.google.protobuf.Message;
import com.google.protobuf.MessageOrBuilder;
import com.google.protobuf.util.JsonFormat;
import org.a2aproject.sdk.compat03.json.JsonUtil_v0_3;
import org.a2aproject.sdk.compat03.spec.A2AErrorCodes_v0_3;
import org.a2aproject.sdk.compat03.spec.CancelTaskRequest_v0_3;
import org.a2aproject.sdk.compat03.spec.DeleteTaskPushNotificationConfigParams_v0_3;
import org.a2aproject.sdk.compat03.spec.DeleteTaskPushNotificationConfigRequest_v0_3;
import org.a2aproject.sdk.compat03.spec.EventKind_v0_3;
import org.a2aproject.sdk.compat03.spec.GetAuthenticatedExtendedCardRequest_v0_3;
import org.a2aproject.sdk.compat03.spec.GetTaskPushNotificationConfigParams_v0_3;
import org.a2aproject.sdk.compat03.spec.GetTaskPushNotificationConfigRequest_v0_3;
import org.a2aproject.sdk.compat03.spec.GetTaskRequest_v0_3;
import org.a2aproject.sdk.compat03.spec.JSONRPCErrorResponse_v0_3;
import org.a2aproject.sdk.compat03.spec.ListTaskPushNotificationConfigParams_v0_3;
import org.a2aproject.sdk.compat03.spec.ListTaskPushNotificationConfigRequest_v0_3;
import org.a2aproject.sdk.compat03.spec.MessageSendParams_v0_3;
import org.a2aproject.sdk.compat03.spec.Message_v0_3;
import org.a2aproject.sdk.compat03.spec.SendMessageRequest_v0_3;
import org.a2aproject.sdk.compat03.spec.SendStreamingMessageRequest_v0_3;
import org.a2aproject.sdk.compat03.spec.SetTaskPushNotificationConfigRequest_v0_3;
import org.a2aproject.sdk.compat03.spec.StreamingEventKind_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskIdParams_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskPushNotificationConfig_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskQueryParams_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskResubscriptionRequest_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskState_v0_3;
import org.a2aproject.sdk.compat03.spec.Task_v0_3;
import org.a2aproject.sdk.compat03.spec.AgentCard_v0_3;
import org.a2aproject.sdk.grpc.AgentCard;
import org.a2aproject.sdk.grpc.CancelTaskRequest;
import org.a2aproject.sdk.grpc.DeleteTaskPushNotificationConfigRequest;
import org.a2aproject.sdk.grpc.GetTaskPushNotificationConfigRequest;
import org.a2aproject.sdk.grpc.GetTaskRequest;
import org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsRequest;
import org.a2aproject.sdk.grpc.ListTaskPushNotificationConfigsResponse;
import org.a2aproject.sdk.grpc.ListTasksRequest;
import org.a2aproject.sdk.grpc.ListTasksResponse;
import org.a2aproject.sdk.grpc.Role;
import org.a2aproject.sdk.grpc.SendMessageRequest;
import org.a2aproject.sdk.grpc.SendMessageResponse;
import org.a2aproject.sdk.grpc.StreamResponse;
import org.a2aproject.sdk.grpc.SubscribeToTaskRequest;
import org.a2aproject.sdk.grpc.Task;
import org.a2aproject.sdk.grpc.TaskPushNotificationConfig;
import org.a2aproject.sdk.grpc.TaskState;
import org.a2aproject.sdk.grpc.utils.JSONRPCUtils;
import org.a2aproject.sdk.grpc.utils.ProtoUtils;
import org.a2aproject.sdk.jsonrpc.common.wrappers.A2AResponse;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.A2AErrorCodes;
import org.a2aproject.sdk.spec.A2AMethods;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The official A2A Java SDK ({@code org.a2aproject.sdk}, test scope only) as an oracle for DVARA's own codecs
 * ({@link A2aWire}). The runtime keeps its hand-rolled strict codecs (an owner decision); this checks them
 * against the SDK's types, field by field, at both versions.
 *
 * <p>How the SDK reads and writes each version is how its JSON-RPC transport does it: 1.0 through its
 * {@code a2a.proto} messages and ProtoJSON (a strict reader: an unknown field fails), converted through the SDK's own
 * spec types; 0.3 through the compat-0.3 spec types and their Gson mapper.</p>
 *
 * <p>For every shape (each request's params, each answer, each stream event and push body, the card, the errors),
 * four crossings: 1.0 to 1.0, 0.3 to 0.3, 1.0 to 0.3 and 0.3 to 1.0. In each, the SDK writes the shape, DVARA reads it
 * and writes it at the other side's version, and then (a) what DVARA wrote must have the fields, names and values the
 * SDK writes for the same content, and (b) the SDK must read what DVARA wrote back to the same values. A difference
 * fails with the shape and the field's path.</p>
 *
 * <p>Two sides write a default differently, and that is not a difference: ProtoJSON's wire form prints a field with
 * no presence at its default ({@code ""}, {@code 0}, {@code false}, {@code []}), and DVARA and Gson leave it out.
 * {@link #normalise} drops those, but never inside {@code metadata} or a part's {@code data}, which are the caller's
 * own JSON. Where the SDK reads back what it wrote at 1.0, nothing is dropped: both sides are ProtoJSON.</p>
 *
 * <p>Where DVARA refuses on purpose what the SDK reads leniently (fails closed), the case is in
 * {@link #FAIL_CLOSED}, with its reason; each entry is run, so an entry that stops being true fails too. What DVARA
 * writes that an SDK refuses would be a known gap; there is none which serves the card in the caller's
 * version.</p>
 */
@SuppressWarnings("unchecked")
class A2aSdkOracleTest {

    private static final String V03 = "0.3";
    private static final String V1 = "1.0";

    /** The SDK transport's 1.0 wire printer (JSONRPCUtils): every field without presence, at its default too. */
    private static final JsonFormat.Printer WIRE = JsonFormat.printer().alwaysPrintFieldsWithNoPresence()
            .omittingInsignificantWhitespace();

    private enum Kind { PARAMS, RESULT, EVENT, PUSH }

    // =================================================================================================== the shapes

    /** How a 1.0 shape is an {@code a2a.proto} message, and the round trip through the SDK's own spec types. */
    private record V1Type(Supplier<Message.Builder> builder, UnaryOperator<Message> viaSdkTypes) {
    }

    private static final V1Type SEND_PARAMS = new V1Type(SendMessageRequest::newBuilder,
            m -> ProtoUtils.ToProto.sendMessageRequest(ProtoUtils.FromProto.messageSendParams((SendMessageRequest) m)));
    private static final V1Type GET_TASK_PARAMS = new V1Type(GetTaskRequest::newBuilder,
            m -> ProtoUtils.ToProto.getTaskRequest(ProtoUtils.FromProto.taskQueryParams((GetTaskRequest) m)));
    private static final V1Type CANCEL_PARAMS = new V1Type(CancelTaskRequest::newBuilder,
            m -> ProtoUtils.ToProto.cancelTaskRequest(ProtoUtils.FromProto.cancelTaskParams((CancelTaskRequest) m)));
    private static final V1Type SUBSCRIBE_PARAMS = new V1Type(SubscribeToTaskRequest::newBuilder,
            m -> ProtoUtils.ToProto.subscribeToTaskRequest(
                    ProtoUtils.FromProto.taskIdParams((SubscribeToTaskRequest) m)));
    private static final V1Type LIST_TASKS_PARAMS = new V1Type(ListTasksRequest::newBuilder,
            m -> ProtoUtils.ToProto.listTasksParams(ProtoUtils.FromProto.listTasksParams((ListTasksRequest) m)));
    private static final V1Type PUSH_CONFIG = new V1Type(TaskPushNotificationConfig::newBuilder,
            m -> ProtoUtils.ToProto.taskPushNotificationConfig(
                    ProtoUtils.FromProto.taskPushNotificationConfig((TaskPushNotificationConfig) m)));
    private static final V1Type GET_PUSH_PARAMS = new V1Type(GetTaskPushNotificationConfigRequest::newBuilder,
            m -> ProtoUtils.ToProto.getTaskPushNotificationConfigRequest(
                    ProtoUtils.FromProto.getTaskPushNotificationConfigParams((GetTaskPushNotificationConfigRequest) m)));
    private static final V1Type LIST_PUSH_PARAMS = new V1Type(ListTaskPushNotificationConfigsRequest::newBuilder,
            m -> ProtoUtils.ToProto.listTaskPushNotificationConfigsRequest(ProtoUtils.FromProto
                    .listTaskPushNotificationConfigsParams((ListTaskPushNotificationConfigsRequest) m)));
    private static final V1Type DELETE_PUSH_PARAMS = new V1Type(DeleteTaskPushNotificationConfigRequest::newBuilder,
            m -> ProtoUtils.ToProto.deleteTaskPushNotificationConfigRequest(ProtoUtils.FromProto
                    .deleteTaskPushNotificationConfigParams((DeleteTaskPushNotificationConfigRequest) m)));
    private static final V1Type TASK = new V1Type(Task::newBuilder,
            m -> ProtoUtils.ToProto.task(ProtoUtils.FromProto.task((Task) m)));
    private static final V1Type SEND_RESULT = new V1Type(SendMessageResponse::newBuilder, m -> {
        SendMessageResponse r = (SendMessageResponse) m;
        return ProtoUtils.ToProto.taskOrMessage(r.hasMessage() ? ProtoUtils.FromProto.message(r.getMessage())
                : ProtoUtils.FromProto.task(r.getTask()));
    });
    private static final V1Type LIST_TASKS_RESULT = new V1Type(ListTasksResponse::newBuilder,
            m -> ProtoUtils.ToProto.listTasksResult(ProtoUtils.FromProto.listTasksResult((ListTasksResponse) m)));
    private static final V1Type LIST_PUSH_RESULT = new V1Type(ListTaskPushNotificationConfigsResponse::newBuilder,
            m -> ProtoUtils.ToProto.listTaskPushNotificationConfigsResponse(ProtoUtils.FromProto
                    .listTaskPushNotificationConfigsResult((ListTaskPushNotificationConfigsResponse) m)));
    private static final V1Type STREAM_RESPONSE = new V1Type(StreamResponse::newBuilder,
            m -> ProtoUtils.ToProto.streamResponse(ProtoUtils.FromProto.streamingEventKind((StreamResponse) m)));

    /**
     * One shape: its 1.0 fixture and, when the shape exists at 0.3 with the same content, its 0.3 fixture and SDK
     * type. A fixture is only a seed: what is compared is what the SDK writes after reading it into its own types.
     */
    private record Shape(String name, Kind kind, Method method, V1Type v1, String json1, Type type03, String json03) {
        @Override
        public String toString() {
            return name;
        }

        boolean at03() {
            return json03 != null;
        }
    }

    // ------------------------------------------------------------------------------------------------- fixtures

    private static final String TS = "2026-10-09T10:00:00.123Z";

    private static final String PARTS_1 = """
            [{"text":"hello"},
             {"raw":"aGVsbG8=","mediaType":"image/png","filename":"a.png"},
             {"url":"https://files.example/r.pdf","mediaType":"application/pdf","filename":"r.pdf"},
             {"data":{"amount":12,"to":"bob","ok":true,"tags":["a","b"]},"metadata":{"source":"form"}}]""";
    private static final String PARTS_03 = """
            [{"kind":"text","text":"hello"},
             {"kind":"file","file":{"bytes":"aGVsbG8=","mimeType":"image/png","name":"a.png"}},
             {"kind":"file","file":{"uri":"https://files.example/r.pdf","mimeType":"application/pdf","name":"r.pdf"}},
             {"kind":"data","data":{"amount":12,"to":"bob","ok":true,"tags":["a","b"]},"metadata":{"source":"form"}}]""";

    private static final String MESSAGE_1 = """
            {"messageId":"m-1","role":"ROLE_USER","parts":%s,"contextId":"c-1","taskId":"t-1",
             "referenceTaskIds":["t-0"],"extensions":["https://ext.example/v1"],"metadata":{"trace":"x"}}"""
            .formatted(PARTS_1);
    private static final String MESSAGE_03 = """
            {"kind":"message","messageId":"m-1","role":"user","parts":%s,"contextId":"c-1","taskId":"t-1",
             "referenceTaskIds":["t-0"],"extensions":["https://ext.example/v1"],"metadata":{"trace":"x"}}"""
            .formatted(PARTS_03);

    private static final String AGENT_MESSAGE_1 = """
            {"messageId":"m-2","role":"ROLE_AGENT","parts":[{"text":"working on it"}],"contextId":"c-1","taskId":"t-1"}""";
    private static final String AGENT_MESSAGE_03 = """
            {"kind":"message","messageId":"m-2","role":"agent","parts":[{"kind":"text","text":"working on it"}],
             "contextId":"c-1","taskId":"t-1"}""";

    private static final String TASK_1 = """
            {"id":"t-1","contextId":"c-1",
             "status":{"state":"TASK_STATE_WORKING","message":%s,"timestamp":"%s"},
             "artifacts":[{"artifactId":"a-1","name":"report","description":"the report","parts":%s,
                           "metadata":{"k":"v"},"extensions":["https://ext.example/v1"]}],
             "history":[%s],
             "metadata":{"priority":"high","n":3}}""".formatted(AGENT_MESSAGE_1, TS, PARTS_1, MESSAGE_1);
    private static final String TASK_03 = """
            {"kind":"task","id":"t-1","contextId":"c-1",
             "status":{"state":"working","message":%s,"timestamp":"%s"},
             "artifacts":[{"artifactId":"a-1","name":"report","description":"the report","parts":%s,
                           "metadata":{"k":"v"},"extensions":["https://ext.example/v1"]}],
             "history":[%s],
             "metadata":{"priority":"high","n":3}}""".formatted(AGENT_MESSAGE_03, TS, PARTS_03, MESSAGE_03);

    private static final String CANCELED_TASK_1 = """
            {"id":"t-1","contextId":"c-1","status":{"state":"TASK_STATE_CANCELED","timestamp":"%s"}}""".formatted(TS);
    private static final String CANCELED_TASK_03 = """
            {"kind":"task","id":"t-1","contextId":"c-1","status":{"state":"canceled","timestamp":"%s"}}"""
            .formatted(TS);

    private static final String PUSH_1 = """
            {"taskId":"t-1","id":"p-1","url":"https://hooks.example/a2a","token":"tok",
             "authentication":{"scheme":"Bearer","credentials":"secret"}}""";
    private static final String PUSH_03 = """
            {"taskId":"t-1","pushNotificationConfig":{"id":"p-1","url":"https://hooks.example/a2a","token":"tok",
             "authentication":{"schemes":["Bearer"],"credentials":"secret"}}}""";

    private static final String STATUS_UPDATE_1 = """
            {"statusUpdate":{"taskId":"t-1","contextId":"c-1",
             "status":{"state":"TASK_STATE_COMPLETED","message":%s,"timestamp":"%s"},"metadata":{"k":"v"}}}"""
            .formatted(AGENT_MESSAGE_1, TS);
    private static final String STATUS_UPDATE_03 = """
            {"kind":"status-update","taskId":"t-1","contextId":"c-1",
             "status":{"state":"completed","message":%s,"timestamp":"%s"},"final":true,"metadata":{"k":"v"}}"""
            .formatted(AGENT_MESSAGE_03, TS);
    private static final String WORKING_UPDATE_1 = """
            {"statusUpdate":{"taskId":"t-1","contextId":"c-1","status":{"state":"TASK_STATE_WORKING","timestamp":"%s"}}}"""
            .formatted(TS);
    private static final String WORKING_UPDATE_03 = """
            {"kind":"status-update","taskId":"t-1","contextId":"c-1","status":{"state":"working","timestamp":"%s"},
             "final":false}""".formatted(TS);
    private static final String ARTIFACT_UPDATE_1 = """
            {"artifactUpdate":{"taskId":"t-1","contextId":"c-1",
             "artifact":{"artifactId":"a-1","name":"chunks","parts":[{"text":"chunk 2"}]},
             "append":true,"lastChunk":true,"metadata":{"k":"v"}}}""";
    private static final String ARTIFACT_UPDATE_03 = """
            {"kind":"artifact-update","taskId":"t-1","contextId":"c-1",
             "artifact":{"artifactId":"a-1","name":"chunks","parts":[{"kind":"text","text":"chunk 2"}]},
             "append":true,"lastChunk":true,"metadata":{"k":"v"}}""";

    private static final Type PUSH_LIST_03 = new TypeToken<List<TaskPushNotificationConfig_v0_3>>() {}.getType();

    static Stream<Shape> shapes() {
        return Stream.of(
                // ---------------------------------------------------------------- request params
                new Shape("SendMessage params", Kind.PARAMS, Method.SEND_MESSAGE, SEND_PARAMS, """
                        {"message":%s,
                         "configuration":{"acceptedOutputModes":["text/plain","application/json"],"historyLength":5,
                           "taskPushNotificationConfig":{"id":"p-1","url":"https://hooks.example/a2a","token":"tok",
                             "authentication":{"scheme":"Bearer","credentials":"secret"}},
                           "returnImmediately":true},
                         "metadata":{"caller":"x"}}""".formatted(MESSAGE_1),
                        MessageSendParams_v0_3.class, """
                        {"message":%s,
                         "configuration":{"acceptedOutputModes":["text/plain","application/json"],"historyLength":5,
                           "pushNotificationConfig":{"id":"p-1","url":"https://hooks.example/a2a","token":"tok",
                             "authentication":{"schemes":["Bearer"],"credentials":"secret"}},
                           "blocking":false},
                         "metadata":{"caller":"x"}}""".formatted(MESSAGE_03)),
                new Shape("SendStreamingMessage params", Kind.PARAMS, Method.SEND_STREAMING_MESSAGE, SEND_PARAMS,
                        """
                        {"message":%s,"configuration":{"returnImmediately":false}}""".formatted(MESSAGE_1),
                        MessageSendParams_v0_3.class, """
                        {"message":%s,"configuration":{"blocking":true}}""".formatted(MESSAGE_03)),
                // 1.0 only: what 0.3 cannot carry (a text part's media type, data that is not an object, a tenant).
                new Shape("SendMessage params, 1.0 only", Kind.PARAMS, Method.SEND_MESSAGE, SEND_PARAMS, """
                        {"tenant":"acme","message":{"messageId":"m-3","role":"ROLE_USER","parts":[
                          {"text":"# Title","mediaType":"text/markdown","metadata":{"k":"v"}},
                          {"data":["a",1,true,null,{"b":2.5}],"mediaType":"application/json"}]}}""", null, null),
                new Shape("GetTask params", Kind.PARAMS, Method.GET_TASK, GET_TASK_PARAMS,
                        """
                        {"id":"t-1","historyLength":5}""", TaskQueryParams_v0_3.class, """
                        {"id":"t-1","historyLength":5}"""),
                new Shape("CancelTask params", Kind.PARAMS, Method.CANCEL_TASK, CANCEL_PARAMS,
                        """
                        {"id":"t-1","metadata":{"reason":"done"}}""", TaskIdParams_v0_3.class, """
                        {"id":"t-1","metadata":{"reason":"done"}}"""),
                new Shape("SubscribeToTask params", Kind.PARAMS, Method.SUBSCRIBE_TO_TASK, SUBSCRIBE_PARAMS,
                        """
                        {"id":"t-1"}""", TaskIdParams_v0_3.class, """
                        {"id":"t-1"}"""),
                new Shape("ListTasks params", Kind.PARAMS, Method.LIST_TASKS, LIST_TASKS_PARAMS, """
                        {"tenant":"acme","contextId":"c-1","status":"TASK_STATE_INPUT_REQUIRED","pageSize":10,
                         "pageToken":"n-1","historyLength":2,"statusTimestampAfter":"2026-10-09T10:00:00Z",
                         "includeArtifacts":true}""", null, null),
                new Shape("CreateTaskPushNotificationConfig params", Kind.PARAMS, Method.CREATE_PUSH_CONFIG,
                        PUSH_CONFIG, PUSH_1, TaskPushNotificationConfig_v0_3.class, PUSH_03),
                new Shape("GetTaskPushNotificationConfig params", Kind.PARAMS, Method.GET_PUSH_CONFIG,
                        GET_PUSH_PARAMS, """
                        {"taskId":"t-1","id":"p-1"}""", GetTaskPushNotificationConfigParams_v0_3.class, """
                        {"id":"t-1","pushNotificationConfigId":"p-1"}"""),
                new Shape("ListTaskPushNotificationConfigs params", Kind.PARAMS, Method.LIST_PUSH_CONFIGS,
                        LIST_PUSH_PARAMS, """
                        {"taskId":"t-1"}""", ListTaskPushNotificationConfigParams_v0_3.class, """
                        {"id":"t-1"}"""),
                new Shape("DeleteTaskPushNotificationConfig params", Kind.PARAMS, Method.DELETE_PUSH_CONFIG,
                        DELETE_PUSH_PARAMS, """
                        {"taskId":"t-1","id":"p-1"}""", DeleteTaskPushNotificationConfigParams_v0_3.class, """
                        {"id":"t-1","pushNotificationConfigId":"p-1"}"""),
                // ---------------------------------------------------------------- answers
                new Shape("GetTask result", Kind.RESULT, Method.GET_TASK, TASK, TASK_1, Task_v0_3.class, TASK_03),
                new Shape("CancelTask result", Kind.RESULT, Method.CANCEL_TASK, TASK, CANCELED_TASK_1,
                        Task_v0_3.class, CANCELED_TASK_03),
                new Shape("SendMessage result, a task", Kind.RESULT, Method.SEND_MESSAGE, SEND_RESULT,
                        "{\"task\":" + TASK_1 + "}", EventKind_v0_3.class, TASK_03),
                new Shape("SendMessage result, a message", Kind.RESULT, Method.SEND_MESSAGE, SEND_RESULT,
                        "{\"message\":" + AGENT_MESSAGE_1 + "}", EventKind_v0_3.class, AGENT_MESSAGE_03),
                new Shape("ListTasks result", Kind.RESULT, Method.LIST_TASKS, LIST_TASKS_RESULT, """
                        {"tasks":[%s,%s],"nextPageToken":"n-2","pageSize":2,"totalSize":11}"""
                        .formatted(TASK_1, CANCELED_TASK_1), null, null),
                new Shape("CreateTaskPushNotificationConfig result", Kind.RESULT, Method.CREATE_PUSH_CONFIG,
                        PUSH_CONFIG, PUSH_1, TaskPushNotificationConfig_v0_3.class, PUSH_03),
                new Shape("GetTaskPushNotificationConfig result", Kind.RESULT, Method.GET_PUSH_CONFIG,
                        PUSH_CONFIG, PUSH_1, TaskPushNotificationConfig_v0_3.class, PUSH_03),
                new Shape("ListTaskPushNotificationConfigs result", Kind.RESULT, Method.LIST_PUSH_CONFIGS,
                        LIST_PUSH_RESULT, "{\"configs\":[" + PUSH_1 + "]}", PUSH_LIST_03, "[" + PUSH_03 + "]"),
                // ---------------------------------------------------------------- stream events
                new Shape("stream event, a task", Kind.EVENT, Method.SEND_STREAMING_MESSAGE, STREAM_RESPONSE,
                        "{\"task\":" + TASK_1 + "}", StreamingEventKind_v0_3.class, TASK_03),
                new Shape("stream event, a message", Kind.EVENT, Method.SEND_STREAMING_MESSAGE, STREAM_RESPONSE,
                        "{\"message\":" + AGENT_MESSAGE_1 + "}", StreamingEventKind_v0_3.class, AGENT_MESSAGE_03),
                new Shape("stream event, a final status update", Kind.EVENT, Method.SEND_STREAMING_MESSAGE,
                        STREAM_RESPONSE, STATUS_UPDATE_1, StreamingEventKind_v0_3.class, STATUS_UPDATE_03),
                new Shape("stream event, a status update", Kind.EVENT, Method.SEND_STREAMING_MESSAGE,
                        STREAM_RESPONSE, WORKING_UPDATE_1, StreamingEventKind_v0_3.class, WORKING_UPDATE_03),
                new Shape("stream event, an artifact update", Kind.EVENT, Method.SEND_STREAMING_MESSAGE,
                        STREAM_RESPONSE, ARTIFACT_UPDATE_1, StreamingEventKind_v0_3.class, ARTIFACT_UPDATE_03),
                // ---------------------------------------------------------------- push notification bodies
                new Shape("push notification, a task", Kind.PUSH, Method.SEND_MESSAGE, STREAM_RESPONSE,
                        "{\"task\":" + CANCELED_TASK_1 + "}", StreamingEventKind_v0_3.class, CANCELED_TASK_03),
                new Shape("push notification, a status update", Kind.PUSH, Method.SEND_MESSAGE, STREAM_RESPONSE,
                        STATUS_UPDATE_1, StreamingEventKind_v0_3.class, STATUS_UPDATE_03),
                new Shape("push notification, an artifact update", Kind.PUSH, Method.SEND_MESSAGE, STREAM_RESPONSE,
                        ARTIFACT_UPDATE_1, StreamingEventKind_v0_3.class, ARTIFACT_UPDATE_03));
    }

    static Stream<Shape> shapes03() {
        return shapes().filter(Shape::at03);
    }

    // ============================================================================================= the four crossings

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    void v1ToV1(Shape shape) {
        Message sdk = sdkWrites1(shape);
        Object out = dvara(shape, V1, V1, tree(wire(sdk)));
        agree(shape, "1.0 to 1.0: DVARA writes what the SDK writes", tree(wire(sdk)), out);
        sdkReadsBack1(shape, out, sdk);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes03")
    void v03ToV03(Shape shape) {
        Object sdk = sdkWrites03(shape);
        Object out = dvara(shape, V03, V03, sdk);
        agree(shape, "0.3 to 0.3: DVARA writes what the SDK writes", sdk, out);
        sdkReadsBack03(shape, out);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes03")
    void v1ToV03(Shape shape) {
        Object out = dvara(shape, V1, V03, tree(wire(sdkWrites1(shape))));
        Object sdk = sdkWrites03(shape);
        agree(shape, "1.0 to 0.3: DVARA writes what the SDK writes at 0.3", sdk, out);
        sdkReadsBack03(shape, out);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes03")
    void v03ToV1(Shape shape) {
        Object out = dvara(shape, V03, V1, sdkWrites03(shape));
        Message sdk = sdkWrites1(shape);
        agree(shape, "0.3 to 1.0: DVARA writes what the SDK writes at 1.0", tree(wire(sdk)), out);
        sdkReadsBack1(shape, out, sdk);
    }

    /** A delete answers nothing: {@code {}} at 1.0 (Empty), {@code null} at 0.3; both read back as nothing. */
    @Test
    void deleteTaskPushNotificationConfigResultAtBothVersions() {
        assertThat(A2aWire.decodeResult(Method.DELETE_PUSH_CONFIG, V1, tree(wire(
                com.google.protobuf.Empty.getDefaultInstance())))).isEmpty();
        assertThat(A2aWire.encodeResult(Method.DELETE_PUSH_CONFIG, V1, V03, new LinkedHashMap<>()))
                .isEqualTo(Map.of());
        assertThat(A2aWire.decodeResult(Method.DELETE_PUSH_CONFIG, V03, null)).isEmpty();
        assertThat(A2aWire.encodeResult(Method.DELETE_PUSH_CONFIG, V03, V1, new LinkedHashMap<>())).isNull();
    }

    // ============================================================================================= enums

    /** Every 1.0 task state the SDK's a2a.proto names, read and written by DVARA, and its 0.3 twin by the 0.3 SDK. */
    @Test
    void everyTaskStateAgreesAtBothVersions() {
        Set<String> sdk1 = Arrays.stream(TaskState.values()).filter(s -> s != TaskState.UNRECOGNIZED)
                .map(Enum::name).collect(Collectors.toCollection(TreeSet::new));
        Set<String> sdk03 = Arrays.stream(TaskState_v0_3.values()).map(TaskState_v0_3::asString)
                .collect(Collectors.toCollection(TreeSet::new));
        Set<String> dvara03 = new TreeSet<>();
        for (String state : sdk1) {
            String internal = A2aWireObjects.stateFromV1(state, "state");
            dvara03.add(internal);
            assertThat(A2aWireObjects.stateToV1(internal, "state")).as("task state %s", state).isEqualTo(state);
            assertThat(internal).as("task state %s at 0.3", state).isEqualTo(state.equals("TASK_STATE_UNSPECIFIED")
                    ? "unknown" : state.substring("TASK_STATE_".length()).toLowerCase(Locale.ROOT).replace('_', '-'));
            // the SDK reads the state DVARA writes, in a task, at each version
            String task = "{\"kind\":\"task\",\"id\":\"t\",\"contextId\":\"c\",\"status\":{\"state\":\"%s\",\"timestamp\":\"" + TS + "\"}}";
            assertThat(sdkRead1(TASK, task.replace("\"kind\":\"task\",", "").formatted(state)) instanceof Task t ? t.getStatus().getState().name() : null)
                    .isEqualTo(state);
            assertThat(JsonUtil_v0_3.OBJECT_MAPPER.fromJson(task.formatted(internal), Task_v0_3.class).status()
                    .state().asString()).isEqualTo(internal);
        }
        assertThat(dvara03).as("the 0.3 task states DVARA writes are the 0.3 SDK's").isEqualTo(sdk03);
        assertThatThrownBy(() -> A2aWireObjects.stateFromV1("TASK_STATE_PAUSED", "state"))
                .isInstanceOf(A2aWireException.class);
    }

    @Test
    void bothRolesAgreeAtBothVersions() {
        for (Role role : Role.values()) {
            if (role == Role.UNRECOGNIZED || role == Role.ROLE_UNSPECIFIED) {
                continue;
            }
            Map<String, Object> message = json("""
                    {"messageId":"m","role":"%s","parts":[{"text":"x"}]}""".formatted(role.name()));
            Map<String, Object> internal = A2aWireObjects.messageFromV1(message, "message");
            Message_v0_3 sdk03 = JsonUtil_v0_3.OBJECT_MAPPER.fromJson(text(internal), Message_v0_3.class);
            assertThat(sdk03.role().name()).as("role %s", role).isEqualTo(role.name().substring("ROLE_".length()));
            assertThat(A2aWireObjects.messageToV1(internal, "message")).isEqualTo(message);
        }
    }

    // ============================================================================================= method names

    /** Every method DVARA dispatches, named at each version as the SDK names it. */
    @Test
    void methodNamesAreTheSdks() throws Exception {
        Set<String> sdk1 = constants(A2AMethods.class);
        Map<Method, String> sdk03 = Map.of(
                Method.SEND_MESSAGE, SendMessageRequest_v0_3.METHOD,
                Method.SEND_STREAMING_MESSAGE, SendStreamingMessageRequest_v0_3.METHOD,
                Method.GET_TASK, GetTaskRequest_v0_3.METHOD,
                Method.CANCEL_TASK, CancelTaskRequest_v0_3.METHOD,
                Method.SUBSCRIBE_TO_TASK, TaskResubscriptionRequest_v0_3.METHOD,
                Method.CREATE_PUSH_CONFIG, SetTaskPushNotificationConfigRequest_v0_3.METHOD,
                Method.GET_PUSH_CONFIG, GetTaskPushNotificationConfigRequest_v0_3.METHOD,
                Method.LIST_PUSH_CONFIGS, ListTaskPushNotificationConfigRequest_v0_3.METHOD,
                Method.DELETE_PUSH_CONFIG, DeleteTaskPushNotificationConfigRequest_v0_3.METHOD,
                Method.GET_EXTENDED_AGENT_CARD, GetAuthenticatedExtendedCardRequest_v0_3.METHOD);
        Set<String> dvara1 = new TreeSet<>();
        for (Method method : Method.values()) {
            dvara1.add(method.v1Name());
            if (method == Method.LIST_TASKS) {
                // 0.3's JSON-RPC binding has no ListTasks; DVARA refuses to send one to a 0.3 peer (A2aWire).
                assertThat(sdk03).doesNotContainKey(method);
                continue;
            }
            assertThat(method.v03Name()).as("%s at 0.3", method).isEqualTo(sdk03.get(method));
            assertThat(A2aMethods.resolve(sdk03.get(method), V03).method()).isEqualTo(method);
        }
        assertThat(dvara1).as("the 1.0 method names").isEqualTo(new TreeSet<>(sdk1));
        for (String name : sdk1) {
            assertThat(A2aMethods.resolve(name, V1).method()).as(name).isNotNull();
        }
    }

    // ============================================================================================= errors

    /** The A2A error codes, their 1.0 reasons and their names are the SDK's, at both versions. */
    @Test
    void errorCodesReasonsAndNamesAreTheSdks() throws Exception {
        Map<Integer, String> dvara = Map.ofEntries(
                Map.entry(A2aRpcErrors.PARSE_ERROR, "JSON_PARSE"),
                Map.entry(A2aRpcErrors.INVALID_REQUEST, "INVALID_REQUEST"),
                Map.entry(A2aRpcErrors.METHOD_NOT_FOUND, "METHOD_NOT_FOUND"),
                Map.entry(A2aRpcErrors.INVALID_PARAMS, "INVALID_PARAMS"),
                Map.entry(A2aRpcErrors.INTERNAL_ERROR, "INTERNAL"),
                Map.entry(A2aRpcErrors.TASK_NOT_FOUND, "TASK_NOT_FOUND"),
                Map.entry(A2aRpcErrors.TASK_NOT_CANCELABLE, "TASK_NOT_CANCELABLE"),
                Map.entry(A2aRpcErrors.PUSH_NOTIFICATION_NOT_SUPPORTED, "PUSH_NOTIFICATION_NOT_SUPPORTED"),
                Map.entry(A2aRpcErrors.UNSUPPORTED_OPERATION, "UNSUPPORTED_OPERATION"),
                Map.entry(A2aRpcErrors.CONTENT_TYPE_NOT_SUPPORTED, "CONTENT_TYPE_NOT_SUPPORTED"),
                Map.entry(A2aRpcErrors.INVALID_AGENT_RESPONSE, "INVALID_AGENT_RESPONSE"),
                Map.entry(A2aRpcErrors.EXTENDED_CARD_NOT_CONFIGURED, "EXTENDED_AGENT_CARD_NOT_CONFIGURED"),
                Map.entry(A2aRpcErrors.EXTENSION_SUPPORT_REQUIRED, "EXTENSION_SUPPORT_REQUIRED"),
                Map.entry(A2aRpcErrors.VERSION_NOT_SUPPORTED, "VERSION_NOT_SUPPORTED"));
        Map<Integer, String> sdk = Arrays.stream(A2AErrorCodes.values())
                .collect(Collectors.toMap(A2AErrorCodes::code, Enum::name));
        assertThat(dvara).as("the 1.0 error codes").isEqualTo(sdk);
        for (A2AErrorCodes code : A2AErrorCodes.values()) {
            if (A2aRpcErrors.isSpecCode(code.code())) {
                assertThat(A2aRpcErrors.specReason(code.code())).as("reason of %d", code.code()).isEqualTo(code.name());
            }
        }

        // 0.3: the codes of every error the 0.3 SDK defines.
        Map<String, Integer> sdk03 = new LinkedHashMap<>();
        for (Field f : A2AErrorCodes_v0_3.class.getFields()) {
            sdk03.put(f.getName(), f.getInt(null));
        }
        Map<String, Integer> dvara03 = new LinkedHashMap<>();
        for (Field f : A2aRpcErrors.class.getFields()) {
            if (Modifier.isStatic(f.getModifiers()) && f.getType() == int.class && sdk03.containsValue(f.getInt(null))) {
                dvara03.put(f.getName(), f.getInt(null));
            }
        }
        assertThat(new TreeSet<>(dvara03.values())).as("the 0.3 error codes").isEqualTo(new TreeSet<>(sdk03.values()));
    }

    /**
     * DVARA's error, written at 1.0, read by the SDK's JSON-RPC reader: the SDK's own error type for the code, and
     * the ErrorInfo reason and domain the SDK writes for it. And the SDK's error, read by DVARA from a peer.
     */
    @Test
    void errorsAtV1AgreeBothWays() throws Exception {
        for (A2AErrorCodes code : A2AErrorCodes.values()) {
            if (!A2aRpcErrors.isSpecCode(code.code())) {
                continue;
            }
            Map<String, Object> error = A2aRpcErrors.error(V1, code.code(), "a2a_upstream_error", "refused", "tr-1",
                    null);
            String body = text(A2aRpcErrors.response("1", error));
            A2AResponse<?> read = JSONRPCUtils.parseResponseBody(body, A2AMethods.GET_TASK_METHOD);
            A2AError sdkError = read.getError();
            assertThat(sdkError.getCode()).as("code %d", code.code()).isEqualTo(code.code());
            assertThat(sdkError.getClass().getSimpleName()).as("the SDK's type for %d", code.code())
                    .isEqualTo(A2aRpcErrors.specName(code.code()));
            assertThat(sdkError.getDetails()).as("ErrorInfo of %d", code.code())
                    .containsEntry("@type", A2aRpcErrors.ERROR_INFO_TYPE)
                    .containsEntry("reason", code.name())
                    .containsEntry("domain", A2aRpcErrors.A2A_DOMAIN);

            // the SDK writes it; DVARA reads the peer's error and passes the spec code and reason on.
            String sdkBody = JSONRPCUtils.toJsonRPCErrorResponse("1", sdkError);
            Map<String, Object> peer = (Map<String, Object>) json(sdkBody).get("error");
            assertThat(A2aRpcErrors.reasonOf(peer)).isEqualTo(new A2aRpcErrors.ErrorReason(code.name(),
                    A2aRpcErrors.A2A_DOMAIN));
            Map<String, Object> relayed = A2aRpcErrors.peerError(V1, peer, "A2A_UPSTREAM_ERROR", "upstream", "tr-1");
            assertThat(relayed.get("code")).as("relayed code of %d", code.code()).isEqualTo(code.code());
            assertThat(A2aRpcErrors.reasonOf(relayed).reason()).isEqualTo(code.name());
        }
        // The SDK's own default TaskNotFoundError is written with the code DVARA names it by.
        String sdkBody = JSONRPCUtils.toJsonRPCErrorResponse("1", new TaskNotFoundError());
        assertThat(json(sdkBody)).extracting(m -> ((Map<String, Object>) m.get("error")).get("code"))
                .isEqualTo(A2aRpcErrors.TASK_NOT_FOUND);
    }

    /** DVARA's error at 0.3, read by the 0.3 SDK: the type for the code, and data.type the 0.3 name of the error. */
    @Test
    void errorsAtV03AreReadByTheSdkAsTheirOwnType() {
        for (Field f : A2AErrorCodes_v0_3.class.getFields()) {
            int code;
            try {
                code = f.getInt(null);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
            Map<String, Object> error = A2aRpcErrors.error(V03, code, "a2a_upstream_error", "refused", "tr-1", null);
            JSONRPCErrorResponse_v0_3 read = JsonUtil_v0_3.OBJECT_MAPPER.fromJson(
                    text(A2aRpcErrors.response("1", error)), JSONRPCErrorResponse_v0_3.class);
            assertThat(read.getError().getCode()).as(f.getName()).isEqualTo(code);
            String sdkName = read.getError().getClass().getSimpleName().replace("_v0_3", "");
            if (A2aRpcErrors.isSpecCode(code)) {
                assertThat(((Map<String, Object>) error.get("data")).get("type")).as("data.type of %d", code)
                        .isEqualTo(sdkName);
            }
        }
    }

    // ============================================================================================= the Agent Card

    private static final String CARD_1 = """
            {"name":"Billing agent","description":"Answers billing questions","version":"2.1.0",
             "provider":{"organization":"Example","url":"https://example.com"},
             "documentationUrl":"https://example.com/docs","iconUrl":"https://example.com/icon.png",
             "supportedInterfaces":[
               {"url":"https://billing.example/a2a","protocolBinding":"JSONRPC","protocolVersion":"1.0","tenant":"t1"},
               {"url":"https://billing.example/a2a/v03","protocolBinding":"JSONRPC","protocolVersion":"0.3"}],
             "capabilities":{"streaming":true,"pushNotifications":true,"extendedAgentCard":false,
               "extensions":[{"uri":"https://ext.example/v1","description":"x","required":false}]},
             "defaultInputModes":["text/plain"],"defaultOutputModes":["text/plain","application/json"],
             "skills":[{"id":"refund","name":"Refund","description":"Refunds an order","tags":["billing"],
               "examples":["refund order 42"],"inputModes":["text/plain"],"outputModes":["application/json"]}]}""";

    /**
     * The card: DVARA reads the SDK's 1.0 card (version, name, every interface), and the card DVARA serves
     * (A2aServedCard) is read by the 1.0 SDK as its card resolver reads one and by the 0.3 SDK, with every field but the
     * interfaces kept and the interfaces the gateway's.
     */
    @Test
    void theCardAgreesAtBothVersions() throws Exception {
        Message sdkCard = sdkRead1(new V1Type(AgentCard::newBuilder,
                m -> ProtoUtils.ToProto.agentCard(ProtoUtils.FromProto.agentCard((AgentCard) m))), CARD_1);
        Map<String, Object> wire = tree(wire(sdkCard));
        var parsed = com.dvarahq.gateway.core.a2a.card.A2aAgentCard.parse(wire);
        assertThat(parsed.version()).isEqualTo(V1);
        assertThat(parsed.name()).isEqualTo("Billing agent");
        assertThat(parsed.interfaces()).extracting(i -> i.url() + " " + i.protocolBinding() + " " + i.protocolVersion())
                .containsExactly("https://billing.example/a2a JSONRPC 1.0",
                        "https://billing.example/a2a/v03 JSONRPC 0.3");

        Map<String, Object> served = com.dvarahq.a2a.core.A2aServedCard.rewrite(wire, "https://gw.example/a2a/billing",
                List.of(V03, V1), V1);
        // 1.0, as the SDK's card resolver reads a card: unknown members ignored.
        AgentCard.Builder builder = AgentCard.newBuilder();
        JSONRPCUtils.parseJsonString(text(served), builder, "", true);
        org.a2aproject.sdk.spec.AgentCard card1 = ProtoUtils.FromProto.agentCard(builder);
        assertThat(card1.supportedInterfaces()).extracting(i -> i.url() + " " + i.protocolBinding() + " "
                + i.protocolVersion()).containsExactly("https://gw.example/a2a/billing JSONRPC 1.0",
                "https://gw.example/a2a/billing JSONRPC 0.3");
        Map<String, Object> keptBySdk = tree(printed(builder.clearSupportedInterfaces()));
        Map<String, Object> original = tree(printed(sdkCard.toBuilder()
                .clearField(AgentCard.getDescriptor().findFieldByName("supported_interfaces"))));
        assertThat(diff("card", normalise(original), normalise(keptBySdk))).as("the served card, read by the SDK")
                .isEmpty();
        // 0.3: the card served at 0.3, and the 1.0 card too, whose v0.3 interface fields a 0.3 client that names
        // no version reads
        Map<String, Object> served03 = com.dvarahq.a2a.core.A2aServedCard.rewrite(wire,
                "https://gw.example/a2a/billing", List.of(V03, V1), V03);
        assertThat(served03).doesNotContainKey("supportedInterfaces");
        assertThat(JsonUtil_v0_3.OBJECT_MAPPER.fromJson(text(served), AgentCard_v0_3.class).url())
                .isEqualTo("https://gw.example/a2a/billing");
        AgentCard_v0_3 card03 = JsonUtil_v0_3.OBJECT_MAPPER.fromJson(text(served03), AgentCard_v0_3.class);
        assertThat(card03.url()).isEqualTo("https://gw.example/a2a/billing");
        assertThat(card03.preferredTransport()).isEqualTo("JSONRPC");
        assertThat(card03.protocolVersion()).isEqualTo(V03);
        assertThat(card03.additionalInterfaces()).extracting(i -> i.url() + " " + i.transport())
                .containsExactly("https://gw.example/a2a/billing JSONRPC");
        assertThat(card03.name()).isEqualTo("Billing agent");
        assertThat(card03.skills()).extracting(s -> s.id()).containsExactly("refund");

        // a 0.3 card the 0.3 SDK writes, read by DVARA
        Map<String, Object> written03 = tree(JsonUtil_v0_3.toJson(card03));
        var parsed03 = com.dvarahq.gateway.core.a2a.card.A2aAgentCard.parse(written03);
        assertThat(parsed03.version()).isEqualTo(V03);
        assertThat(parsed03.interfaces()).extracting(com.dvarahq.gateway.core.a2a.card.A2aAgentCard.Interface::url)
                .contains("https://gw.example/a2a/billing");
    }

    /**
     * A peer's security schemes, of every kind and in either version's shape, on the card the gateway serves
     * in each version: the official SDK of that version reads the whole card, schemes and requirements included, with
     * the same values. Before, the schemes were served as the peer wrote them and the other version's SDK refused the
     * whole card ({@code SecurityScheme must have a 'type' field}; {@code SecurityScheme oneof field not set}).
     */
    @Test
    void theServedCardsSchemesAreReadByTheSdkOfTheVersionItIsServedIn() throws Exception {
        String card1 = CARD_1.substring(0, CARD_1.lastIndexOf('}')) + """
                ,"securitySchemes":{
                   "bearer":{"httpAuthSecurityScheme":{"scheme":"bearer","bearerFormat":"JWT","description":"b"}},
                   "key":{"apiKeySecurityScheme":{"location":"header","name":"X-API-Key"}},
                   "oauth":{"oauth2SecurityScheme":{"flows":{"clientCredentials":{"tokenUrl":"https://idp.example/t",
                     "scopes":{"read":"Read"}}},"oauth2MetadataUrl":"https://idp.example/.well-known/x"}},
                   "oidc":{"openIdConnectSecurityScheme":{"openIdConnectUrl":"https://idp.example/.well-known/o"}},
                   "mtls":{"mtlsSecurityScheme":{"description":"client certificate"}}},
                 "securityRequirements":[{"schemes":{"bearer":{"list":[]}}},{"schemes":{"oauth":{"list":["read"]}}}]}""";
        Message sdkCard = sdkRead1(new V1Type(AgentCard::newBuilder, m -> m), card1);
        Map<String, Object> peer1 = tree(wire(sdkCard));

        String card03 = """
                {"protocolVersion":"0.3.0","name":"Billing agent","description":"d","url":"https://billing.example/a2a",
                 "version":"1","preferredTransport":"JSONRPC","capabilities":{},"defaultInputModes":["text/plain"],
                 "defaultOutputModes":["text/plain"],
                 "skills":[{"id":"refund","name":"Refund","description":"r","tags":["t"],"security":[{"key":[]}]}],
                 "securitySchemes":{
                   "bearer":{"type":"http","scheme":"bearer","bearerFormat":"JWT","description":"b"},
                   "key":{"type":"apiKey","in":"header","name":"X-API-Key"},
                   "oauth":{"type":"oauth2","flows":{"clientCredentials":{"tokenUrl":"https://idp.example/t",
                     "scopes":{"read":"Read"}}},"oauth2MetadataUrl":"https://idp.example/.well-known/x"},
                   "oidc":{"type":"openIdConnect","openIdConnectUrl":"https://idp.example/.well-known/o"},
                   "mtls":{"type":"mutualTLS","description":"client certificate"}},
                 "security":[{"bearer":[]},{"oauth":["read"]}]}""";
        Map<String, Object> peer03 = tree(JsonUtil_v0_3.toJson(
                JsonUtil_v0_3.OBJECT_MAPPER.fromJson(card03, AgentCard_v0_3.class)));

        for (Map<String, Object> peer : List.of(peer1, peer03)) {
            String which = peer == peer1 ? "a 1.0 peer's card" : "a 0.3 peer's card";

            // 1.0, as the SDK's card resolver reads a card
            Map<String, Object> served1 = com.dvarahq.a2a.core.A2aServedCard.rewrite(peer,
                    "https://gw.example/a2a/billing", List.of(V03, V1), V1);
            AgentCard.Builder builder = AgentCard.newBuilder();
            JSONRPCUtils.parseJsonString(text(served1), builder, "", true);
            org.a2aproject.sdk.spec.AgentCard read1 = ProtoUtils.FromProto.agentCard(builder);
            assertThat(read1.securitySchemes()).as(which + ", served at 1.0").containsOnlyKeys(
                    "bearer", "key", "oauth", "oidc", "mtls");
            assertThat(read1.securitySchemes().get("bearer"))
                    .isInstanceOfSatisfying(org.a2aproject.sdk.spec.HTTPAuthSecurityScheme.class, b -> {
                        assertThat(b.scheme()).isEqualTo("bearer");
                        assertThat(b.bearerFormat()).isEqualTo("JWT");
                    });
            assertThat(read1.securitySchemes().get("key"))
                    .isInstanceOfSatisfying(org.a2aproject.sdk.spec.APIKeySecurityScheme.class,
                            k -> assertThat(k.name()).isEqualTo("X-API-Key"));
            assertThat(read1.securitySchemes().get("oauth"))
                    .isInstanceOfSatisfying(org.a2aproject.sdk.spec.OAuth2SecurityScheme.class,
                            o -> assertThat(o.flows().clientCredentials().tokenUrl()).isEqualTo("https://idp.example/t"));
            assertThat(read1.securitySchemes().get("oidc"))
                    .isInstanceOf(org.a2aproject.sdk.spec.OpenIdConnectSecurityScheme.class);
            assertThat(read1.securitySchemes().get("mtls"))
                    .isInstanceOf(org.a2aproject.sdk.spec.MutualTLSSecurityScheme.class);
            assertThat(read1.securityRequirements()).as(which + ", requirements at 1.0").hasSize(2);
            assertThat(served1).doesNotContainKey("security")
                    .doesNotContainKey(com.dvarahq.a2a.core.A2aCardSecurity.OMITTED_KEY);

            // 0.3
            Map<String, Object> served03 = com.dvarahq.a2a.core.A2aServedCard.rewrite(peer,
                    "https://gw.example/a2a/billing", List.of(V03, V1), V03);
            AgentCard_v0_3 read03 = JsonUtil_v0_3.OBJECT_MAPPER.fromJson(text(served03), AgentCard_v0_3.class);
            assertThat(read03.securitySchemes()).as(which + ", served at 0.3").containsOnlyKeys(
                    "bearer", "key", "oauth", "oidc", "mtls");
            assertThat(read03.securitySchemes().get("bearer"))
                    .isInstanceOfSatisfying(org.a2aproject.sdk.compat03.spec.HTTPAuthSecurityScheme_v0_3.class, b -> {
                        assertThat(b.scheme()).isEqualTo("bearer");
                        assertThat(b.bearerFormat()).isEqualTo("JWT");
                    });
            assertThat(read03.securitySchemes().get("key"))
                    .isInstanceOfSatisfying(org.a2aproject.sdk.compat03.spec.APIKeySecurityScheme_v0_3.class,
                            k -> assertThat(k.name()).isEqualTo("X-API-Key"));
            assertThat(read03.securitySchemes().get("oauth"))
                    .isInstanceOfSatisfying(org.a2aproject.sdk.compat03.spec.OAuth2SecurityScheme_v0_3.class,
                            o -> assertThat(o.flows().clientCredentials().tokenUrl()).isEqualTo("https://idp.example/t"));
            assertThat(read03.securitySchemes().get("oidc"))
                    .isInstanceOf(org.a2aproject.sdk.compat03.spec.OpenIdConnectSecurityScheme_v0_3.class);
            assertThat(read03.securitySchemes().get("mtls"))
                    .isInstanceOf(org.a2aproject.sdk.compat03.spec.MutualTLSSecurityScheme_v0_3.class);
            assertThat(read03.security()).as(which + ", requirements at 0.3")
                    .containsExactly(Map.of("bearer", List.of()), Map.of("oauth", List.of("read")));
            assertThat(served03).doesNotContainKeys("securityRequirements", "supportedInterfaces");
        }
        // a skill's requirement is rewritten with the card's
        Map<String, Object> skill1 = (Map<String, Object>) ((List<?>) com.dvarahq.a2a.core.A2aServedCard.rewrite(peer03,
                "https://gw.example/a2a/billing", List.of(V03, V1), V1).get("skills")).getFirst();
        assertThat(skill1).doesNotContainKey("security")
                .containsEntry("securityRequirements", List.of(Map.of("schemes", Map.of("key", Map.of("list", List.of())))));
    }

    /**
     * A 1.0 scheme with no 0.3 form (an OAuth scheme whose only flow is {@code deviceCode}) is left out of the
     * card served at 0.3, with the reason on the card, and so is a requirement that names it: the 0.3 SDK reads the
     * rest. A 0.3 client that names no version reads the 1.0 card, as the owner decided: it must send
     * {@code A2A-Version: 0.3} to read a card with schemes.
     */
    @Test
    void aSchemeWithNoFormInTheCallersVersionIsLeftOutWithItsReason() throws Exception {
        String card1 = CARD_1.substring(0, CARD_1.lastIndexOf('}')) + """
                ,"securitySchemes":{
                   "bearer":{"httpAuthSecurityScheme":{"scheme":"bearer"}},
                   "device":{"oauth2SecurityScheme":{"flows":{"deviceCode":{"deviceAuthorizationUrl":"https://idp.example/d",
                     "tokenUrl":"https://idp.example/t","scopes":{}}}}}},
                 "securityRequirements":[{"schemes":{"device":{"list":[]}}},{"schemes":{"bearer":{"list":[]}}}]}""";
        Message sdkCard = sdkRead1(new V1Type(AgentCard::newBuilder, m -> m), card1);
        Map<String, Object> peer = tree(wire(sdkCard));

        Map<String, Object> served03 = com.dvarahq.a2a.core.A2aServedCard.rewrite(peer,
                "https://gw.example/a2a/billing", List.of(V03, V1), V03);
        AgentCard_v0_3 read03 = JsonUtil_v0_3.OBJECT_MAPPER.fromJson(text(served03), AgentCard_v0_3.class);
        assertThat(read03.securitySchemes()).containsOnlyKeys("bearer");
        assertThat(read03.security()).containsExactly(Map.of("bearer", List.of()));
        assertThat((List<Map<String, Object>>) served03.get(com.dvarahq.a2a.core.A2aCardSecurity.OMITTED_KEY))
                .anySatisfy(o -> assertThat(o).containsEntry("scheme", "device")
                        .hasEntrySatisfying("reason", r -> assertThat((String) r).contains("deviceCode")));

        // the 1.0 card keeps it
        Map<String, Object> served1 = com.dvarahq.a2a.core.A2aServedCard.rewrite(peer,
                "https://gw.example/a2a/billing", List.of(V03, V1), V1);
        AgentCard.Builder builder = AgentCard.newBuilder();
        JSONRPCUtils.parseJsonString(text(served1), builder, "", true);
        assertThat(ProtoUtils.FromProto.agentCard(builder).securitySchemes()).containsOnlyKeys("bearer", "device");

        // a 0.3 client that names no version is served the 1.0 card, whose schemes it cannot read
        assertThatThrownBy(() -> JsonUtil_v0_3.OBJECT_MAPPER.fromJson(text(served1), AgentCard_v0_3.class))
                .as("the 1.0 card, read by the 0.3 SDK").hasMessageContaining("SecurityScheme");
    }

    // ============================================================================================= fail closed

    /**
     * The shapes DVARA refuses on purpose where the SDK reads them leniently. Each is run: the SDK must read it, and
     * DVARA must refuse it with the reason given, so an entry that stops being true fails here.
     */
    private record FailClosed(String name, String why, Kind kind, Method method, String version, V1Type v1,
                              Type type03, String body, String dvaraReason) {
        @Override
        public String toString() {
            return name;
        }
    }

    private static final List<FailClosed> FAIL_CLOSED = List.of(
            new FailClosed("1.0 enum by number",
                    "ProtoJSON reads an enum by its number; the A2A JSON binding names enums by string (§5.5), and a "
                            + "number the gateway cannot name is not one it can govern",
                    Kind.PARAMS, Method.SEND_MESSAGE, V1, SEND_PARAMS, null, """
                    {"message":{"messageId":"m","role":1,"parts":[{"text":"x"}]}}""",
                    "not an A2A 1.0 role (ROLE_USER or ROLE_AGENT): 1"),
            new FailClosed("1.0 number as a string",
                    "ProtoJSON reads an int32 written as a string; the A2A schema types it as a number",
                    Kind.PARAMS, Method.GET_TASK, V1, GET_TASK_PARAMS, null, """
                    {"id":"t-1","historyLength":"5"}""", "must be a whole number"),
            new FailClosed("0.3 part with an unknown member",
                    "the 0.3 SDK's Gson reader skips members it does not know; a part member the gateway cannot "
                            + "name is content it cannot scan, so it is refused, not skipped",
                    Kind.PARAMS, Method.SEND_MESSAGE, V03, null, MessageSendParams_v0_3.class, """
                    {"message":{"kind":"message","messageId":"m","role":"user",
                      "parts":[{"kind":"text","text":"x","image":"aGk="}]}}""", "unknown member image"),
            new FailClosed("0.3 file with an unknown member",
                    "as above, for the members of a 0.3 file",
                    Kind.RESULT, Method.GET_TASK, V03, null, Task_v0_3.class, """
                    {"kind":"task","id":"t","contextId":"c","status":{"state":"working","timestamp":"%s"},
                     "artifacts":[{"artifactId":"a","parts":[{"kind":"file",
                       "file":{"uri":"https://f.example/x","path":"/etc/passwd"}}]}]}""".formatted(TS),
                    "unknown member path"));

    static Stream<FailClosed> failClosed() {
        return FAIL_CLOSED.stream();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("failClosed")
    void failsClosedWhereTheSdkIsLenient(FailClosed c) {
        assertThat(c.why()).as("every allow-list entry has a reason").isNotBlank();
        if (c.v1() != null) {
            assertThatCode(() -> c.v1().viaSdkTypes().apply(sdkRead1(c.v1(), c.body())))
                    .as("%s: the SDK reads it", c).doesNotThrowAnyException();
        } else {
            assertThatCode(() -> JsonUtil_v0_3.OBJECT_MAPPER.fromJson(c.body(), c.type03()))
                    .as("%s: the 0.3 SDK reads it", c).doesNotThrowAnyException();
        }
        Shape shape = new Shape(c.name(), c.kind(), c.method(), c.v1(), null, null, null);
        assertThatThrownBy(() -> dvara(shape, c.version(), c.version(), json(c.body())))
                .as("%s: DVARA refuses it", c)
                .isInstanceOfSatisfying(A2aWireException.class,
                        e -> assertThat(e.reason()).isEqualTo(c.dvaraReason()));
    }

    // ============================================================================================= the SDK's side

    /** As the SDK's JSON-RPC transport writes a 1.0 body. */
    private static String wire(MessageOrBuilder m) {
        try {
            return WIRE.print(m);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** ProtoJSON with the defaults left out. */
    private static String printed(MessageOrBuilder m) {
        try {
            return JsonFormat.printer().print(m);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Message sdkRead1(V1Type type, String json) {
        try {
            Message.Builder builder = type.builder().get();
            JsonFormat.parser().merge(json, builder);
            return builder.build();
        } catch (Exception e) {
            throw new AssertionError("the SDK (a2a.proto, ProtoJSON) refuses " + json + ": " + e.getMessage(), e);
        }
    }

    /** The 1.0 shape as the SDK writes it: the fixture read into the SDK's types and written back out. */
    private static Message sdkWrites1(Shape shape) {
        return shape.v1().viaSdkTypes().apply(sdkRead1(shape.v1(), shape.json1()));
    }

    /** The 0.3 shape as the SDK writes it, as a JSON tree. */
    private static Object sdkWrites03(Shape shape) {
        Object read = JsonUtil_v0_3.OBJECT_MAPPER.fromJson(shape.json03(), shape.type03());
        return treeOf(JsonUtil_v0_3.OBJECT_MAPPER.toJson(read, shape.type03()));
    }

    /** The SDK reads what DVARA wrote at 1.0, strictly, into its types; it must be what the SDK wrote. */
    private static void sdkReadsBack1(Shape shape, Object dvaraWrote, Message sdkWrote) {
        Message read;
        try {
            read = shape.v1().viaSdkTypes().apply(sdkRead1(shape.v1(), text(dvaraWrote)));
        } catch (RuntimeException | AssertionError e) {
            throw new AssertionError(shape + ": the SDK cannot read what DVARA wrote at 1.0: " + e.getMessage(), e);
        }
        exactly(shape, "the SDK reads back at 1.0 what it wrote", tree(printed(sdkWrote)), tree(printed(read)));
    }

    /**
     * The 0.3 SDK reads what DVARA wrote; written again, it must be what DVARA wrote. Its Gson reader skips a member it
     * does not know, so a field DVARA wrote that 0.3 has not would show here as one the SDK dropped.
     */
    private static void sdkReadsBack03(Shape shape, Object dvaraWrote) {
        Object read = JsonUtil_v0_3.OBJECT_MAPPER.fromJson(text(dvaraWrote), shape.type03());
        agree(shape, "the SDK reads at 0.3 every field DVARA wrote", dvaraWrote,
                treeOf(JsonUtil_v0_3.OBJECT_MAPPER.toJson(read, shape.type03())));
    }

    // ============================================================================================= DVARA's side

    /** DVARA reads the body at {@code from} and writes it at {@code to}, as the gateway does on a hop. */
    private static Object dvara(Shape shape, String from, String to, Object body) {
        Object copy = A2aWire.copy(body);
        Method m = shape.method();
        return switch (shape.kind()) {
            case PARAMS -> A2aWire.encodeParams(m, to, from, A2aWire.decodeParams(m, from, (Map<String, Object>) copy));
            case RESULT -> A2aWire.encodeResult(m, to, from, A2aWire.decodeResult(m, from, copy));
            case EVENT -> A2aWire.encodeEvent(to, from, A2aWire.decodeEvent(from, (Map<String, Object>) copy));
            case PUSH -> A2aWire.encodePush(to, from, A2aWire.decodePush(from, (Map<String, Object>) copy));
        };
    }

    // ============================================================================================= comparing

    private static void agree(Shape shape, String what, Object sdk, Object dvara) {
        List<String> differences = diff("", normalise(sdk), normalise(dvara));
        assertThat(differences).as("%s: %s", shape, what).isEmpty();
    }

    /**
     * Both trees as the SDK writes them, so nothing is left out: a field present on one side only, or a different
     * value, is a difference. Numbers are still compared by value.
     */
    private static void exactly(Shape shape, String what, Object sdk, Object read) {
        List<String> differences = diff("", normalise(sdk, true), normalise(read, true));
        assertThat(differences).as("%s: %s", shape, what).isEmpty();
    }

    /**
     * A JSON tree with the defaults left out (null, {@code ""}, {@code 0}, {@code false}, {@code []},
     * {@code {}}) and timestamps
     * as instants: ProtoJSON's wire form prints them, DVARA and Gson leave them out, and absence means the default at
     * both versions. Inside {@code metadata} and {@code data} nothing is left out: that is the caller's JSON.
     */
    static Object normalise(Object node) {
        return normalise(node, false);
    }

    private static Object normalise(Object node, boolean verbatim) {
        if (node instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String key = String.valueOf(e.getKey());
                boolean inside = verbatim || "metadata".equals(key) || "data".equals(key);
                Object v = normalise(e.getValue(), inside);
                if (key.equals("timestamp") || key.equals("statusTimestampAfter")) {
                    v = instant(v);
                }
                if (!verbatim && isDefault(v)) {
                    continue;
                }
                out.put(key, v);
            }
            return out;
        }
        if (node instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            for (Object item : list) {
                out.add(normalise(item, verbatim));
            }
            return out;
        }
        if (node instanceof Number n) {
            return new BigDecimal(n.toString()).stripTrailingZeros();
        }
        return node;
    }

    private static boolean isDefault(Object v) {
        return v == null || "".equals(v) || Boolean.FALSE.equals(v) || (v instanceof BigDecimal d && d.signum() == 0) || (v instanceof List<?> l && l.isEmpty())
                || (v instanceof Map<?, ?> m && m.isEmpty());
    }

    private static Object instant(Object v) {
        if (v instanceof String s) {
            try {
                return OffsetDateTime.parse(s).toInstant().toString();
            } catch (DateTimeParseException e) {
                return s;
            }
        }
        return v;
    }

    /** Every difference, by path: {@code status.message.parts[1].mediaType: the SDK has "x", DVARA has nothing}. */
    static List<String> diff(String path, Object sdk, Object dvara) {
        List<String> out = new ArrayList<>();
        if (sdk instanceof Map<?, ?> a && dvara instanceof Map<?, ?> b) {
            Set<String> keys = new TreeSet<>();
            a.keySet().forEach(k -> keys.add(String.valueOf(k)));
            b.keySet().forEach(k -> keys.add(String.valueOf(k)));
            for (String k : keys) {
                String at = path.isEmpty() ? k : path + "." + k;
                if (!a.containsKey(k)) {
                    out.add(at + ": the SDK has nothing, DVARA has " + b.get(k));
                } else if (!b.containsKey(k)) {
                    out.add(at + ": the SDK has " + a.get(k) + ", DVARA has nothing");
                } else {
                    out.addAll(diff(at, a.get(k), b.get(k)));
                }
            }
        } else if (sdk instanceof List<?> a && dvara instanceof List<?> b) {
            if (a.size() != b.size()) {
                out.add(path + ": the SDK has " + a.size() + " items, DVARA has " + b.size());
            } else {
                for (int i = 0; i < a.size(); i++) {
                    out.addAll(diff(path + "[" + i + "]", a.get(i), b.get(i)));
                }
            }
        } else if (sdk instanceof BigDecimal a && dvara instanceof BigDecimal b ? a.compareTo(b) != 0
                : !java.util.Objects.equals(sdk, dvara)) {
            out.add((path.isEmpty() ? "(the body)" : path) + ": the SDK has " + sdk + ", DVARA has " + dvara);
        }
        return out;
    }

    // ============================================================================================= JSON

    private static Map<String, Object> json(String text) {
        return (Map<String, Object>) treeOf(text);
    }

    private static Map<String, Object> tree(String text) {
        return json(text);
    }

    private static Object treeOf(String text) {
        try {
            return JsonMapper.instance().readValue(text, Object.class);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static String text(Object tree) {
        try {
            return JsonMapper.instance().writeValueAsString(tree);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static Set<String> constants(Class<?> type) throws IllegalAccessException {
        Set<String> out = new TreeSet<>();
        for (Field f : type.getFields()) {
            if (f.getType() == String.class) {
                out.add((String) f.get(null));
            }
        }
        return out;
    }
}

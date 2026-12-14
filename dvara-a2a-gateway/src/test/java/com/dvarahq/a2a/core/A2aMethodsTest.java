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

import com.dvarahq.a2a.core.A2aMethods.Method;
import com.dvarahq.a2a.core.A2aMethods.Outcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The one table of A2A JSON-RPC method names, and how a caller's name is read at each version. */
class A2aMethodsTest {

    /** A2A v0.3.0 §3.5.6 and v1.0.1 §5.3, name for name. */
    @Test
    void theTableIsTheSpecs() {
        Map<String, String> spec = new LinkedHashMap<>();
        spec.put("message/send", "SendMessage");
        spec.put("message/stream", "SendStreamingMessage");
        spec.put("tasks/get", "GetTask");
        spec.put("tasks/list", "ListTasks");
        spec.put("tasks/cancel", "CancelTask");
        spec.put("tasks/resubscribe", "SubscribeToTask");
        spec.put("tasks/pushNotificationConfig/set", "CreateTaskPushNotificationConfig");
        spec.put("tasks/pushNotificationConfig/get", "GetTaskPushNotificationConfig");
        spec.put("tasks/pushNotificationConfig/list", "ListTaskPushNotificationConfigs");
        spec.put("tasks/pushNotificationConfig/delete", "DeleteTaskPushNotificationConfig");
        spec.put("agent/getAuthenticatedExtendedCard", "GetExtendedAgentCard");

        Map<String, String> table = new LinkedHashMap<>();
        for (Method m : Method.values()) {
            table.put(m.v03Name(), m.v1Name());
        }
        assertThat(table).containsExactlyEntriesOf(spec);
    }

    @ParameterizedTest
    @EnumSource(value = Method.class, names = "GET_EXTENDED_AGENT_CARD", mode = EnumSource.Mode.EXCLUDE)
    void a03NameIsServedAt03(Method m) {
        A2aMethods.Resolution r = A2aMethods.resolve(m.v03Name(), "0.3");

        assertThat(r.outcome()).isEqualTo(Outcome.SERVED);
        assertThat(r.method()).isEqualTo(m);
        assertThat(m.operation()).as("the version-neutral id is the one stored since the plane shipped")
                .isEqualTo(m.v03Name());
    }

    @ParameterizedTest
    @EnumSource(Method.class)
    void a10NameAt03IsMethodNotFound_namingThe03Name(Method m) {
        A2aMethods.Resolution r = A2aMethods.resolve(m.v1Name(), "0.3");

        assertThat(r.outcome()).isEqualTo(Outcome.NOT_FOUND);
        assertThat(r.message()).isEqualTo("Method not found: " + m.v1Name() + " is the A2A 1.0 name, and this "
                + "request is A2A 0.3, where the method is " + m.v03Name());
    }

    @ParameterizedTest
    @EnumSource(Method.class)
    void a03NameAt10IsMethodNotFound_namingThe10Name(Method m) {
        A2aMethods.Resolution r = A2aMethods.resolve(m.v03Name(), "1.0");

        assertThat(r.outcome()).isEqualTo(Outcome.NOT_FOUND);
        assertThat(r.message()).contains("is the A2A 0.3 name", "where the method is " + m.v1Name());
    }

    /** Every JSON-RPC method's 1.0 shape is read and written now, so every 1.0 name is served at 1.0. */
    @ParameterizedTest
    @EnumSource(value = Method.class, names = "GET_EXTENDED_AGENT_CARD", mode = EnumSource.Mode.EXCLUDE)
    void every10NameIsServedAt10(Method m) {
        A2aMethods.Resolution r = A2aMethods.resolve(m.v1Name(), "1.0");

        assertThat(r.outcome()).isEqualTo(Outcome.SERVED);
        assertThat(r.method()).isEqualTo(m);
    }

    /** A 1.0 method left out of the served set is still recognised and refused with the reason, never read as 0.3. */
    @ParameterizedTest
    @EnumSource(value = Method.class, names = "GET_EXTENDED_AGENT_CARD", mode = EnumSource.Mode.EXCLUDE)
    void a10NameNotInTheServedSetIsRefusedWithTheReason(Method m) {
        A2aMethods.Resolution r = A2aMethods.resolve(m.v1Name(), "1.0", EnumSet.noneOf(Method.class));

        assertThat(r.outcome()).isEqualTo(Outcome.UNSUPPORTED);
        assertThat(r.method()).isEqualTo(m);
        assertThat(r.message()).startsWith(m.v1Name() + " is not served at A2A 1.0 yet: at 1.0 ")
                .endsWith("Call " + m.v03Name() + " with A2A-Version 0.3");
    }

    /** When a method's 1.0 shape lands, adding it to the served set is the whole change. */
    @ParameterizedTest
    @EnumSource(value = Method.class, names = "GET_EXTENDED_AGENT_CARD", mode = EnumSource.Mode.EXCLUDE)
    void a10MethodInTheServedSetIsServedAt10(Method m) {
        A2aMethods.Resolution r = A2aMethods.resolve(m.v1Name(), "1.0", EnumSet.of(m));

        assertThat(r.outcome()).isEqualTo(Outcome.SERVED);
        assertThat(r.method()).isEqualTo(m);
    }

    @Test
    void theCardMethodIsNotDispatchedAtEitherVersion() {
        assertThat(A2aMethods.resolve("agent/getAuthenticatedExtendedCard", "0.3").outcome())
                .isEqualTo(Outcome.UNSUPPORTED);
        assertThat(A2aMethods.resolve("GetExtendedAgentCard", "1.0", EnumSet.allOf(Method.class)).message())
                .contains(".well-known/agent-card.json");
    }

    @Test
    void namesAreMatchedExactly_andAnUnknownOneIsEchoedSafely() {
        assertThat(A2aMethods.resolve("sendmessage", "1.0").outcome()).isEqualTo(Outcome.NOT_FOUND);
        assertThat(A2aMethods.resolve("Message/Send", "0.3").method()).isNull();
        assertThat(A2aMethods.resolve("tasks/explode\n" + "x".repeat(200), "0.3").message())
                .isEqualTo("Method not found: tasks/explode?" + "x".repeat(50) + " is not an A2A 0.3 method");
    }

    @ParameterizedTest
    @EnumSource(Method.class)
    void thePeerIsSentTheNameAtItsVersion(Method m) {
        assertThat(A2aMethods.wireName(m.operation(), "1.0")).isEqualTo(m.v1Name());
        assertThat(A2aMethods.wireName(m.operation(), "0.3")).isEqualTo(m.v03Name());
        assertThat(A2aMethods.wireName("x/unknown", "1.0")).as("not in the table: sent as it is").isEqualTo("x/unknown");
    }

    @Test
    void eachMethodNamesItsRouteDoorway() {
        assertThat(Method.SEND_MESSAGE.route()).isEqualTo("message:send");
        assertThat(Method.SUBSCRIBE_TO_TASK.route()).isEqualTo("tasks:resubscribe");
        assertThat(Method.DELETE_PUSH_CONFIG.route()).isEqualTo("pushConfig:delete");
        assertThat(Method.GET_EXTENDED_AGENT_CARD.route()).isNull();
    }
}

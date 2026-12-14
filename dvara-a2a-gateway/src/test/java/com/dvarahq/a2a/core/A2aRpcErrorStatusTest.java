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

import com.dvarahq.gateway.core.a2a.A2aResponse;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The HTTP status of a JSON-RPC error, and the class the plane keeps beside it. */
class A2aRpcErrorStatusTest {

    @Test
    void okAnswersAJsonRpcErrorWith200ButKeeps401() {
        A2aRpcErrorStatus ok = A2aRpcErrorStatus.DEFAULT;
        assertThat(ok.mode()).isEqualTo(A2aRpcErrorStatus.Mode.OK);
        for (int status : new int[]{400, 402, 403, 404, 408, 409, 413, 429, 500, 502, 503}) {
            assertThat(ok.status(status)).as("status %d", status).isEqualTo(200);
        }
        assertThat(ok.status(401)).as("authentication is refused at the HTTP layer (v0.3.0 § 4.4)").isEqualTo(401);
        assertThat(ok.status(200)).isEqualTo(200);
    }

    @Test
    void refusalRestoresTheTablesStatus() {
        A2aRpcErrorStatus refusal = new A2aRpcErrorStatus(A2aRpcErrorStatus.Mode.REFUSAL);
        for (int status : new int[]{400, 401, 403, 409, 429, 502}) {
            assertThat(refusal.status(status)).isEqualTo(status);
        }
        assertThat(A2aRpcErrorStatus.orDefault(null)).isSameAs(A2aRpcErrorStatus.DEFAULT);
        assertThat(new A2aRpcErrorStatus(null).mode()).isEqualTo(A2aRpcErrorStatus.Mode.OK);
    }

    @Test
    void theReasonIsReadAtBothVersions() {
        assertThat(A2aRpcErrors.reason(A2aRpcErrors.error("1.0", "A2A_POLICY_DENIED", null, "no", "t")))
                .isEqualTo("A2A_POLICY_DENIED");
        assertThat(A2aRpcErrors.reason(A2aRpcErrors.error("0.3", "A2A_POLICY_DENIED", null, "no", "t")))
                .isEqualTo("A2A_POLICY_DENIED");
        assertThat(A2aRpcErrors.reason(A2aRpcErrors.error("0.3", "A2A_TASK_TERMINAL", "tasks/cancel", "no", "t")))
                .isEqualTo("TASK_NOT_CANCELABLE");
        assertThat(A2aRpcErrors.reason(A2aRpcErrors.error("1.0", "a2a_parse_error", null, "no", "t")))
                .isEqualTo("A2A_PARSE_ERROR");
        assertThat(A2aRpcErrors.reason(Map.of("code", -32603))).isEqualTo("INTERNAL");
        assertThat(A2aRpcErrors.reason(null)).isNull();
    }

    @Test
    void theAuditCodeIsThePeersWhenThePeerRefused() {
        A2aResponse peer = A2aResponse.builder().httpStatus(502).errorCode("A2A_UPSTREAM_ERROR")
                .upstreamError(Map.of("code", -32001, "data", List.of())).build();
        assertThat(A2aRpcErrors.rpcCodeOf(peer, "A2A_UPSTREAM_ERROR", "tasks/get")).isEqualTo(-32001);
        A2aResponse other = A2aResponse.builder().upstreamError(Map.of("code", -32050)).build();
        assertThat(A2aRpcErrors.rpcCodeOf(other, "A2A_UPSTREAM_ERROR", null)).isEqualTo(-32000);
        assertThat(A2aRpcErrors.rpcCodeOf(null, "A2A_TASK_TERMINAL", "tasks/cancel")).isEqualTo(-32002);
        assertThat(A2aRpcErrors.rpcCodeOf(null, null, null)).isEqualTo(-32603);
    }

    @Test
    void aPeersJsonRpcRequestErrorKeepsItsCodeButNotAParseError() {
        for (int code : new int[]{-32600, -32601, -32602, -32603}) {
            assertThat(A2aRpcErrors.peerError("1.0", Map.of("code", code), "A2A_UPSTREAM_ERROR", "m", "t").get("code"))
                    .isEqualTo(code);
        }
        assertThat(A2aRpcErrors.peerError("1.0", Map.of("code", -32700), "A2A_UPSTREAM_ERROR", "m", "t").get("code"))
                .as("the gateway wrote the JSON the peer could not parse").isEqualTo(-32000);
    }
}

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

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The plane's one error mapper: codes, shapes by version, peer errors, and reading a peer's reason. */
class A2aRpcErrorsTest {

    @Test
    void aSpecErrorAt10IsAnErrorInfoUnderTheA2aDomainWithTheSpecsReason() {
        Map<String, Object> error = A2aRpcErrors.error("1.0", "A2A_VERSION_NOT_SUPPORTED", null, "No", "t-1");

        assertThat(error).containsOnlyKeys("code", "message", "data");
        assertThat(error.get("code")).isEqualTo(-32009);
        assertThat(error.get("data")).isEqualTo(List.of(Map.of(
                "@type", "type.googleapis.com/google.rpc.ErrorInfo",
                "reason", "VERSION_NOT_SUPPORTED",
                "domain", "a2a-protocol.org",
                "metadata", Map.of("code", "a2a_version_not_supported", "traceId", "t-1"))));
    }

    @Test
    void aGovernanceRefusalAt10IsMinus32000UnderTheGatewaysDomainWithItsOwnCodeAsReason() {
        Map<String, Object> error = A2aRpcErrors.error("1.0", "a2a_policy_denied", "message/send", "Denied", "t-2");

        assertThat(error.get("code")).isEqualTo(-32000);
        assertThat(error.get("message")).isEqualTo("Denied");
        @SuppressWarnings("unchecked")
        Map<String, Object> info = (Map<String, Object>) ((List<?>) error.get("data")).getFirst();
        assertThat(info).containsEntry("reason", "A2A_POLICY_DENIED").containsEntry("domain", "dvarahq.com");
        assertThat(info.get("metadata")).isEqualTo(Map.of("code", "a2a_policy_denied", "traceId", "t-2"));
    }

    @Test
    void at03DataIsAnObjectWithTheGatewaysCodeAndTheSpecsName() {
        Map<String, Object> error = A2aRpcErrors.error("0.3", A2aRpcErrors.METHOD_NOT_FOUND, "a2a_method_not_found",
                "Unknown", "t-3", Map.of("operation", "x"));

        assertThat(error.get("code")).isEqualTo(-32601);
        assertThat(error.get("data")).isEqualTo(Map.of("type", "MethodNotFoundError", "code", "a2a_method_not_found",
                "trace_id", "t-3", "operation", "x"));
    }

    /** 0.3 named -32007 for the card it had; the 0.3 SDK reads it by that name. 1.0 keeps the new name. */
    @Test
    void minus32007IsNamedAsEachVersionNamesIt() {
        assertThat(((Map<?, ?>) A2aRpcErrors.error("0.3", A2aRpcErrors.EXTENDED_CARD_NOT_CONFIGURED, "a2a_x", "No",
                "t", null).get("data")).get("type")).isEqualTo("AuthenticatedExtendedCardNotConfiguredError");
        assertThat(A2aRpcErrors.specReason(A2aRpcErrors.EXTENDED_CARD_NOT_CONFIGURED))
                .isEqualTo("EXTENDED_AGENT_CARD_NOT_CONFIGURED");
    }

    @Test
    void metadataValuesAreStrings_asErrorInfoRequires() {
        Map<String, Object> error = A2aRpcErrors.error("1.0", -32009, "a2a_version_not_supported", "No", null,
                Map.of("supportedVersions", List.of("0.3", "1.0")));
        @SuppressWarnings("unchecked")
        Map<String, Object> info = (Map<String, Object>) ((List<?>) error.get("data")).getFirst();
        assertThat(info.get("metadata")).isEqualTo(Map.of("code", "a2a_version_not_supported", "traceId", "",
                "supportedVersions", "0.3,1.0"));
    }

    @Test
    void codesFollowTheSpecTables() {
        assertThat(A2aRpcErrors.rpcCode("A2A_TASK_TERMINAL", "message/send")).isEqualTo(-32004);
        assertThat(A2aRpcErrors.rpcCode("A2A_TASK_TERMINAL", "tasks/cancel")).isEqualTo(-32002);
        assertThat(A2aRpcErrors.rpcCode("A2A_PUSH_NOT_AVAILABLE", null)).isEqualTo(-32003);
        assertThat(A2aRpcErrors.rpcCode("a2a_upstream_invalid_response", null)).isEqualTo(-32006);
        assertThat(A2aRpcErrors.rpcCode("a2a_invalid_params", null)).isEqualTo(-32602);
        assertThat(A2aRpcErrors.rpcCode("a2a_parse_error", null)).isEqualTo(-32700);
        assertThat(A2aRpcErrors.rpcCode("A2A_PEER_VERSION_NOT_SUPPORTED", null))
                .as("the caller's version is served; the gateway failed toward the peer").isEqualTo(-32000);
        assertThat(A2aRpcErrors.rpcCode("SESSION_KILLED", null)).isEqualTo(-32000);
        assertThat(A2aRpcErrors.rpcCode(null, null)).isEqualTo(-32603);
        assertThat(A2aRpcErrors.specReason(-32007)).isEqualTo("EXTENDED_AGENT_CARD_NOT_CONFIGURED");
        assertThat(A2aRpcErrors.specReason(-32001)).isEqualTo("TASK_NOT_FOUND");
    }

    @Test
    void statusesAreTheOnesThePlaneAnsweredBefore() {
        // The table moved from A2aExceptionHandler.mapStatus; these are its answers, unchanged.
        Map<String, Integer> before = Map.ofEntries(Map.entry("A2A_NOT_AVAILABLE", 400),
                Map.entry("A2A_AGENT_NOT_FOUND", 404), Map.entry("A2A_AGENT_UNAVAILABLE", 503),
                Map.entry("A2A_POLICY_ERROR", 403), Map.entry("A2A_MESSAGE_TOO_LARGE", 413),
                Map.entry("SESSION_KILLED", 403), Map.entry("A2A_APPROVAL_TIMEOUT", 408),
                Map.entry("A2A_DELEGATION_HOP_BUDGET_UNAVAILABLE", 503), Map.entry("A2A_DELEGATION_CYCLE", 409),
                Map.entry("A2A_CAP_EXCEEDED", 402), Map.entry("A2A_TASK_POST_TERMINAL_UPDATE", 502),
                Map.entry("PII_DETECTED", 400), Map.entry("A2A_PUSH_NOT_AVAILABLE", 503),
                Map.entry("AGENT_LOOP_DETECTED", 429), Map.entry("MCP_DELEGATED_TOKEN_REQUIRED", 401),
                Map.entry("A2A_AUTH_EXPIRED", 401), Map.entry("A2A_ENDPOINT_NOT_HTTPS", 502),
                Map.entry("SOMETHING_UNKNOWN", 502));
        before.forEach((code, status) -> assertThat(A2aRpcErrors.httpStatus(code)).as(code).isEqualTo(status));
        assertThat(A2aRpcErrors.httpStatus(null)).isEqualTo(502);
    }

    @Test
    void anHttpErrorAt10IsAGoogleRpcStatus_andAt03KeepsThePlanesShape() {
        assertThat(A2aRpcErrors.httpError("1.0", 404, "A2A_AGENT_NOT_FOUND", "No agent", "t-4")).isEqualTo(Map.of(
                "error", Map.of("code", 404, "status", "NOT_FOUND", "message", "No agent",
                        "details", List.of(Map.of("@type", "type.googleapis.com/google.rpc.ErrorInfo",
                                "reason", "A2A_AGENT_NOT_FOUND", "domain", "dvarahq.com",
                                "metadata", Map.of("code", "a2a_agent_not_found", "traceId", "t-4"))))));
        assertThat(A2aRpcErrors.httpError("0.3", 404, "A2A_AGENT_NOT_FOUND", "No agent", "t-4")).isEqualTo(Map.of(
                "error", Map.of("message", "No agent", "type", "a2a_error", "code", "a2a_agent_not_found",
                        "trace_id", "t-4")));
    }

    @Test
    void aPeersReasonIsReadFromJsonRpcDataOrAStatusesDetails() {
        Map<String, Object> info = Map.of("@type", "type.googleapis.com/google.rpc.ErrorInfo",
                "reason", "VERSION_NOT_SUPPORTED", "domain", "a2a-protocol.org");
        assertThat(A2aRpcErrors.reasonOf(Map.of("error", Map.of("code", -32000, "data", List.of(info)))))
                .isEqualTo(new A2aRpcErrors.ErrorReason("VERSION_NOT_SUPPORTED", "a2a-protocol.org"));
        assertThat(A2aRpcErrors.reasonOf(Map.of("error", Map.of("code", 400, "details", List.of(info)))))
                .isEqualTo(new A2aRpcErrors.ErrorReason("VERSION_NOT_SUPPORTED", "a2a-protocol.org"));
        assertThat(A2aRpcErrors.reasonOf(Map.of("error", Map.of("code", -32001, "data", Map.of("x", 1))))).isNull();
        assertThat(A2aRpcErrors.hasA2aReason(Map.of("error", Map.of("details", List.of(Map.of(
                "@type", "type.googleapis.com/google.rpc.ErrorInfo", "reason", "VERSION_NOT_SUPPORTED",
                "domain", "example.com")))), "VERSION_NOT_SUPPORTED")).as("another domain's reason").isFalse();
    }

    @Test
    void aPeerThatRefusesTheVersionByReasonIsRecognised_notOnlyByCode() {
        // A 1.0 peer behind the HTTP+JSON binding, or one using another number, still names the reason.
        assertThat(A2aProtocolVersions.isVersionNotSupported(Map.of("error", Map.of("code", 400,
                "status", "FAILED_PRECONDITION", "details", List.of(Map.of(
                        "@type", "type.googleapis.com/google.rpc.ErrorInfo", "reason", "VERSION_NOT_SUPPORTED",
                        "domain", "a2a-protocol.org")))))).isTrue();
        assertThat(A2aProtocolVersions.isVersionNotSupported(Map.of("error", Map.of("code", -32001)))).isFalse();
    }

    @Test
    void aPeerErrorKeepsOnlyItsCodeReasonAndDomain() {
        Map<String, Object> peer = Map.of("code", -32001, "message", "gone", "data", List.of(Map.of(
                "@type", "type.googleapis.com/google.rpc.ErrorInfo", "reason", "TASK_NOT_FOUND",
                "domain", "a2a-protocol.org", "metadata", Map.of("secret", "x")),
                Map.of("@type", "type.googleapis.com/google.rpc.DebugInfo", "detail", "stack")));
        Map<String, Object> error = A2aRpcErrors.peerError("1.0", peer, "A2A_UPSTREAM_ERROR", "Upstream said no", "t");

        assertThat(error.get("code")).isEqualTo(-32001);
        assertThat(error.toString()).doesNotContain("secret", "stack", "DebugInfo");
        assertThat((List<?>) error.get("data")).hasSize(1);
    }

    /** A REST peer's google.rpc.Status carries the HTTP status; its A2A reason gives the spec code. */
    @Test
    void aRestPeersStatusReachesAJsonRpcCallerWithTheSpecCodeOfItsReason() {
        Map<String, Object> status = Map.of("code", 404, "status", "NOT_FOUND", "message", "no such task",
                "details", List.of(Map.of("@type", "type.googleapis.com/google.rpc.ErrorInfo",
                        "reason", "TASK_NOT_FOUND", "domain", "a2a-protocol.org")));

        Map<String, Object> at10 = A2aRpcErrors.peerError("1.0", status, "A2A_UPSTREAM_ERROR", "Upstream said no", "t");
        assertThat(at10.get("code")).isEqualTo(-32001);
        assertThat(at10.toString()).contains("TASK_NOT_FOUND").contains("upstreamCode=404")
                .doesNotContain("no such task");
        assertThat(A2aRpcErrors.peerError("0.3", status, "A2A_UPSTREAM_ERROR", "m", "t").get("code"))
                .isEqualTo(-32001);

        Map<String, Object> notCancelable = Map.of("code", 400, "details", List.of(Map.of(
                "@type", "type.googleapis.com/google.rpc.ErrorInfo", "reason", "TASK_NOT_CANCELABLE")));
        assertThat(A2aRpcErrors.peerError("1.0", notCancelable, "A2A_UPSTREAM_ERROR", "m", "t").get("code"))
                .as("a reason with no domain is read as the spec's").isEqualTo(-32002);

        Map<String, Object> otherDomain = Map.of("code", 404, "details", List.of(Map.of(
                "@type", "type.googleapis.com/google.rpc.ErrorInfo", "reason", "TASK_NOT_FOUND",
                "domain", "example.com")));
        assertThat(A2aRpcErrors.peerError("1.0", otherDomain, "A2A_UPSTREAM_ERROR", "m", "t").get("code"))
                .as("another domain's reason is not the spec's").isEqualTo(-32000);
        assertThat(A2aRpcErrors.peerError("1.0", Map.of("code", 500), "A2A_UPSTREAM_ERROR", "m", "t").get("code"))
                .isEqualTo(-32000);
    }

    /**
     * Each verifiable-delegation refusal code is a gateway decision: {@code -32000}, its own code as the
     * 1.0 {@code ErrorInfo} reason under the gateway's domain, its status from the table, and the chain's reason beside
     * the code at both versions.
     */
    @Test
    void eachDelegationRefusalCodeMapsAtBothVersions_withTheChainsReason() {
        Map<String, Object[]> codes = Map.of(
                "A2A_DELEGATION_INVALID", new Object[]{403, "bad-sig"},
                "A2A_DELEGATION_SCOPE_WIDENED", new Object[]{403, "scope-widened"},
                "A2A_DELEGATION_EXPIRED", new Object[]{403, "expired"},
                "A2A_DELEGATION_BINDING_UNAVAILABLE", new Object[]{503, "binding-unavailable"});
        codes.forEach((code, expected) -> {
            String wire = code.toLowerCase(java.util.Locale.ROOT);
            Map<String, String> detail = Map.of("reason", (String) expected[1]);
            assertThat(A2aRpcErrors.httpStatus(code)).as(code).isEqualTo(expected[0]);

            Map<String, Object> v03 = A2aRpcErrors.error("0.3", code, "message/send", "Refused", "t-9", detail);
            assertThat(v03.get("code")).as(code + " at 0.3").isEqualTo(-32000);
            assertThat(v03.get("data")).as(code + " at 0.3").isEqualTo(Map.of("type", "a2a_error", "code", wire,
                    "trace_id", "t-9", "reason", expected[1]));

            Map<String, Object> v10 = A2aRpcErrors.error("1.0", code, "message/send", "Refused", "t-9", detail);
            assertThat(v10.get("code")).as(code + " at 1.0").isEqualTo(-32000);
            assertThat(v10.get("data")).as(code + " at 1.0").isEqualTo(List.of(Map.of(
                    "@type", "type.googleapis.com/google.rpc.ErrorInfo",
                    "reason", code,
                    "domain", "dvarahq.com",
                    "metadata", Map.of("code", wire, "traceId", "t-9", "reason", expected[1]))));
        });
    }
}

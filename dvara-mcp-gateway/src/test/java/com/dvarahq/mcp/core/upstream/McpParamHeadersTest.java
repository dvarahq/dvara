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
package com.dvarahq.mcp.core.upstream;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The header values a 2026-07-28 client sends, and the {@code x-mcp-header} rules a tool must keep. */
class McpParamHeadersTest {

    /** The spec's own encoding examples (transports, Value Encoding). */
    @Test
    void valuesAreEncodedAsTheSpecificationShows() {
        assertThat(McpParamHeaders.encode("us-west1")).isEqualTo("us-west1");
        assertThat(McpParamHeaders.encode("Hello, 世界")).isEqualTo("=?base64?SGVsbG8sIOS4lueVjA==?=");
        assertThat(McpParamHeaders.encode(" padded ")).isEqualTo("=?base64?IHBhZGRlZCA=?=");
        assertThat(McpParamHeaders.encode("line1\nline2")).isEqualTo("=?base64?bGluZTEKbGluZTI=?=");
        assertThat(McpParamHeaders.encode("=?base64?literal?=")).isEqualTo("=?base64?PT9iYXNlNjQ/bGl0ZXJhbD89?=");
    }

    @Test
    void aSchemaThatKeepsTheRulesIsValid() {
        assertThat(McpParamHeaders.invalid(schema(Map.of("type", "string", "x-mcp-header", "Region")))).isNull();
        assertThat(McpParamHeaders.invalid(Map.of("type", "object", "properties", Map.of("outer",
                Map.of("type", "object", "properties", Map.of("inner",
                        Map.of("type", "boolean", "x-mcp-header", "Inner"))))))).isNull();
        assertThat(McpParamHeaders.invalid(Map.of("type", "object"))).isNull();
    }

    /** Each broken rule the conformance suite's http-invalid-tool-headers scenario uses is found. */
    @Test
    void eachBrokenRuleIsFound() {
        assertThat(McpParamHeaders.invalid(schema(Map.of("type", "string", "x-mcp-header", "")))).contains("non-empty");
        for (String type : List.of("object", "array", "null", "number")) {
            assertThat(McpParamHeaders.invalid(schema(Map.of("type", type, "x-mcp-header", "X"))))
                    .as(type).contains("not a string, integer or boolean");
        }
        for (String name : List.of("has space", "has:colon", "café", "ctl\u0001")) {
            assertThat(McpParamHeaders.invalid(schema(Map.of("type", "string", "x-mcp-header", name))))
                    .as(name).contains("not a valid header name");
        }
        assertThat(McpParamHeaders.invalid(Map.of("type", "object", "properties", Map.of(
                "a", Map.of("type", "string", "x-mcp-header", "Region"),
                "b", Map.of("type", "string", "x-mcp-header", "region"))))).contains("used twice");
        assertThat(McpParamHeaders.invalid(Map.of("type", "object", "properties", Map.of("list",
                Map.of("type", "array", "items", Map.of("type", "string", "x-mcp-header", "Item"))))))
                .contains("not reached through properties alone");
    }

    @Test
    void aCallMirrorsMarkedValuesAndOmitsAbsentOnes() {
        Map<String, Object> schema = Map.of("type", "object", "properties", Map.of(
                "region", Map.of("type", "string", "x-mcp-header", "Region"),
                "dry", Map.of("type", "boolean", "x-mcp-header", "Dry"),
                "n", Map.of("type", "integer", "x-mcp-header", "N"),
                "gone", Map.of("type", "string", "x-mcp-header", "Gone")));
        java.util.Map<String, Object> args = new java.util.HashMap<>(Map.of("region", "Hello, 世界", "dry", true,
                "n", 42.0));
        args.put("gone", null);

        assertThat(McpParamHeaders.forCall(schema, args)).containsOnly(
                Map.entry("Mcp-Param-Region", "=?base64?SGVsbG8sIOS4lueVjA==?="),
                Map.entry("Mcp-Param-Dry", "true"),
                Map.entry("Mcp-Param-N", "42"));
    }

    // --- the same rules on /mcp, and both sides agree ---------------------------------------------------------

    private static final Map<String, Object> MIRRORED = Map.of("type", "object", "properties", Map.of(
            "region", Map.of("type", "string", "x-mcp-header", "Region"),
            "dry", Map.of("type", "boolean", "x-mcp-header", "Dry"),
            "n", Map.of("type", "integer", "x-mcp-header", "N"),
            "outer", Map.of("type", "object", "properties", Map.of(
                    "inner", Map.of("type", "string", "x-mcp-header", "Inner")))));

    /** Header lookup the way a servlet container does it: names ignore case. */
    private static java.util.function.Function<String, List<String>> lookup(Map<String, String> sent) {
        java.util.TreeMap<String, String> byName = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        byName.putAll(sent);
        return name -> byName.containsKey(name) ? List.of(byName.get(name)) : List.of();
    }

    /**
     * Both ways: what the gateway sends upstream ({@link McpParamHeaders#forCall}) passes the check it makes of a
     * client on {@code /mcp}, for each kind of value the encoding rules treat differently; and dropping any one of
     * those headers fails it.
     */
    @Test
    void whatTheGatewaySendsUpstreamPassesTheInboundCheck() {
        for (Object region : List.of("us-west1", "Hello, 世界", " padded ", "line1\nline2", "=?base64?literal?=",
                "tab\there", "")) {
            Map<String, Object> args = Map.of("region", region, "dry", false, "n", -7,
                    "outer", Map.of("inner", "x y"));
            Map<String, String> sent = McpParamHeaders.forCall(MIRRORED, args);
            assertThat(sent).as("%s", region).hasSize(4);

            assertThat(McpParamHeaders.mismatch(MIRRORED, args, lookup(sent), true)).as("%s", region).isNull();
            for (String header : sent.keySet()) {
                Map<String, String> fewer = new java.util.HashMap<>(sent);
                fewer.remove(header);
                assertThat(McpParamHeaders.mismatch(MIRRORED, args, lookup(fewer), true))
                        .as("without %s", header).contains(header).contains("missing");
            }
        }
    }

    @Test
    void anIntegerIsComparedAsANumber() {
        Map<String, Object> args = Map.of("n", 42);
        assertThat(McpParamHeaders.mismatch(MIRRORED, args, lookup(Map.of("Mcp-Param-N", "42.0")), true)).isNull();
        assertThat(McpParamHeaders.mismatch(MIRRORED, Map.of("n", 42.0), lookup(Map.of("Mcp-Param-N", "42")), true))
                .isNull();
        assertThat(McpParamHeaders.mismatch(MIRRORED, args, lookup(Map.of("Mcp-Param-N", "4.2e1")), true)).isNull();
        assertThat(McpParamHeaders.mismatch(MIRRORED, args, lookup(Map.of("Mcp-Param-N", "41")), true))
                .contains("does not match");
        assertThat(McpParamHeaders.mismatch(MIRRORED, args, lookup(Map.of("Mcp-Param-N", "forty-two")), true))
                .contains("does not match");
    }

    @Test
    void aBooleanIsLowercaseTrueOrFalse() {
        assertThat(McpParamHeaders.mismatch(MIRRORED, Map.of("dry", true), lookup(Map.of("Mcp-Param-Dry", "true")),
                true)).isNull();
        assertThat(McpParamHeaders.mismatch(MIRRORED, Map.of("dry", true), lookup(Map.of("Mcp-Param-Dry", "TRUE")),
                true)).contains("does not match");
    }

    /** Older revisions: a header that is absent is not required, one that is sent must still agree. */
    @Test
    void withoutRequiredHeadersOnlyThoseSentAreChecked() {
        Map<String, Object> args = Map.of("region", "us-west1");
        assertThat(McpParamHeaders.mismatch(MIRRORED, args, lookup(Map.of()), false)).isNull();
        assertThat(McpParamHeaders.mismatch(MIRRORED, args, lookup(Map.of("Mcp-Param-Region", "eu")), false))
                .contains("does not match");
    }

    @Test
    void aHeaderSentTwiceOrTooLongIsRefused() {
        Map<String, Object> args = Map.of("region", "us-west1");
        assertThat(McpParamHeaders.mismatch(MIRRORED, args, name -> name.equalsIgnoreCase("Mcp-Param-Region")
                ? List.of("us-west1", "us-west1") : List.of(), true)).contains("more than once");
        String longValue = "a".repeat(McpParamHeaders.MAX_VALUE_CHARS + 1);
        assertThat(McpParamHeaders.mismatch(MIRRORED, Map.of("region", longValue),
                lookup(Map.of("Mcp-Param-Region", longValue)), true)).contains("longer than");
    }

    /** A tool whose x-mcp-header breaks the rules is never listed, so its calls are not checked. */
    @Test
    void aSchemaThatBreaksTheRulesIsNotChecked() {
        Map<String, Object> broken = schema(Map.of("type", "number", "x-mcp-header", "P"));
        assertThat(McpParamHeaders.mismatch(broken, Map.of("p", 1.5), lookup(Map.of()), true)).isNull();
    }

    /** Strict Base64: the suite's bad padding and bad alphabet, and bytes that are not UTF-8, do not decode. */
    @Test
    void base64DecodingIsStrict() {
        assertThat(McpParamHeaders.decode("=?base64?SGVsbG8=?=")).isEqualTo("Hello");
        assertThat(McpParamHeaders.decode("=?base64?SGVsbG8?=")).isNull();
        assertThat(McpParamHeaders.decode("=?base64?SGVs!!!bG8=?=")).isNull();
        assertThat(McpParamHeaders.decode("=?base64?/w==?=")).as("0xFF is not UTF-8").isNull();
        assertThat(McpParamHeaders.decode("SGVsbG8=")).isEqualTo("SGVsbG8=");
        assertThat(McpParamHeaders.decode("=?base64?SGVsbG8=")).isEqualTo("=?base64?SGVsbG8=");
    }

    private static Map<String, Object> schema(Map<String, Object> property) {
        return Map.of("type", "object", "properties", Map.of("p", property));
    }
}

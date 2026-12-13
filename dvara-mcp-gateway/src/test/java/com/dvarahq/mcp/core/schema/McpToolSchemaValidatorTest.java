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
package com.dvarahq.mcp.core.schema;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** JSON Schema 2020-12 as MCP 2026-07-28 specifies it for tool schemas. */
class McpToolSchemaValidatorTest {

    private final McpToolSchemaValidator validator = new McpToolSchemaValidator();

    private static Map<String, Object> weather() {
        return Map.of("type", "object",
                "properties", Map.of("location", Map.of("type", "string"),
                        "days", Map.of("type", "integer", "minimum", 1, "maximum", 7)),
                "required", List.of("location"));
    }

    @Test
    void conformingArguments_areValid_andTheDefaultDialectIs2020_12() {
        var outcome = validator.validate(weather(), Map.of("location", "Pune", "days", 3));

        assertThat(outcome.status()).isEqualTo(McpToolSchemaValidator.Status.VALID);
        assertThat(outcome.dialect()).isEqualTo("https://json-schema.org/draft/2020-12/schema");
    }

    @Test
    void missingRequiredAndWrongType_areReportedWithPathAndKeyword() {
        var outcome = validator.validate(weather(), Map.of("days", "three"));

        assertThat(outcome.status()).isEqualTo(McpToolSchemaValidator.Status.INVALID);
        assertThat(outcome.violations()).extracting(McpToolSchemaValidator.Violation::keyword)
                .contains("required", "type");
        assertThat(outcome.violations()).extracting(McpToolSchemaValidator.Violation::path)
                .anyMatch(p -> p.contains("days"));
    }

    @Test
    void outOfRange_isAViolation() {
        assertThat(validator.validate(weather(), Map.of("location", "x", "days", 30)).status())
                .isEqualTo(McpToolSchemaValidator.Status.INVALID);
    }

    @Test
    void keywordsNewIn2020_12_areEnforced() {
        // prefixItems (2020-12 replaced the array form of items) and unevaluatedProperties.
        Map<String, Object> tuple = Map.of("type", "array",
                "prefixItems", List.of(Map.of("type", "string"), Map.of("type", "integer")),
                "items", false);
        assertThat(validator.validate(tuple, List.of("a", 1)).isValid()).isTrue();
        assertThat(validator.validate(tuple, List.of("a", "b")).isValid()).isFalse();
        assertThat(validator.validate(tuple, List.of("a", 1, true)).isValid()).isFalse();

        Map<String, Object> closed = Map.of("type", "object",
                "allOf", List.of(Map.of("properties", Map.of("a", Map.of("type", "string")))),
                "unevaluatedProperties", false);
        assertThat(validator.validate(closed, Map.of("a", "x")).isValid()).isTrue();
        assertThat(validator.validate(closed, Map.of("a", "x", "b", 1)).isValid()).isFalse();

        Map<String, Object> dependent = Map.of("type", "object",
                "dependentRequired", Map.of("card", List.of("cvv")));
        assertThat(validator.validate(dependent, Map.of("card", "4111")).isValid()).isFalse();
    }

    @Test
    void localRefsIntoDefs_resolve() {
        Map<String, Object> schema = Map.of("type", "object",
                "$defs", Map.of("id", Map.of("type", "string", "pattern", "^[a-z]+$")),
                "properties", Map.of("user", Map.of("$ref", "#/$defs/id")));

        assertThat(validator.validate(schema, Map.of("user", "alice")).isValid()).isTrue();
        assertThat(validator.validate(schema, Map.of("user", "Alice!")).isValid()).isFalse();
    }

    @Test
    void anExplicitDraft07Schema_isValidatedAsDraft07() {
        // In draft-07 an array-valued items is tuple validation; 2020-12 would reject the schema form.
        Map<String, Object> schema = Map.of("$schema", "http://json-schema.org/draft-07/schema#",
                "type", "array", "items", List.of(Map.of("type", "string")), "additionalItems", false);

        var outcome = validator.validate(schema, List.of("a"));

        assertThat(outcome.status()).isEqualTo(McpToolSchemaValidator.Status.VALID);
        assertThat(outcome.dialect()).startsWith("http://json-schema.org/draft-07/schema");
        assertThat(validator.validate(schema, List.of("a", "b")).isValid()).isFalse();
    }

    @Test
    void anUnsupportedDialect_isReportedAsSuch_notTreatedAsPermissive() {
        Map<String, Object> schema = Map.of("$schema", "https://example.com/my-dialect", "type", "object");

        var outcome = validator.validate(schema, Map.of());

        assertThat(outcome.status()).isEqualTo(McpToolSchemaValidator.Status.SCHEMA_UNUSABLE);
        assertThat(outcome.problem()).contains("not supported").contains("https://example.com/my-dialect");
    }

    @Test
    void aNetworkRef_isNeverFetched_andTheSchemaIsUnusable() {
        // A host that does not resolve: if the validator tried to fetch it, the test would still fail, but
        // it must fail as "unusable", never be treated as permissive.
        Map<String, Object> schema = Map.of("type", "object",
                "properties", Map.of("x", Map.of("$ref", "https://schemas.invalid/thing.json")));

        var outcome = validator.validate(schema, Map.of("x", 1));

        assertThat(outcome.status()).isEqualTo(McpToolSchemaValidator.Status.SCHEMA_UNUSABLE);
    }

    @Test
    void aFileRef_isNeverRead() {
        Map<String, Object> schema = Map.of("type", "object",
                "properties", Map.of("x", Map.of("$ref", "file:///etc/hosts")));

        assertThat(validator.validate(schema, Map.of("x", 1)).status())
                .isEqualTo(McpToolSchemaValidator.Status.SCHEMA_UNUSABLE);
    }

    @Test
    void aDeeplyNestedSchema_isRefusedBeforeCompiling() {
        Map<String, Object> schema = new HashMap<>(Map.of("type", "object"));
        Map<String, Object> cursor = schema;
        for (int i = 0; i < 100; i++) {
            Map<String, Object> next = new LinkedHashMap<>();
            cursor.put("properties", Map.of("p", next));
            cursor = next;
        }

        var outcome = new McpToolSchemaValidator(32, 10_000).validate(schema, Map.of());

        assertThat(outcome.status()).isEqualTo(McpToolSchemaValidator.Status.SCHEMA_UNUSABLE);
        assertThat(outcome.problem()).contains("nested deeper");
    }

    @Test
    void aHugeSchema_isRefused() {
        Map<String, Object> properties = new LinkedHashMap<>();
        for (int i = 0; i < 500; i++) {
            properties.put("p" + i, Map.of("type", "string"));
        }

        var outcome = new McpToolSchemaValidator(64, 100).validate(Map.of("properties", properties), Map.of());

        assertThat(outcome.problem()).contains("more than 100 nodes");
    }

    @Test
    void noSchema_isNotAnError() {
        assertThat(validator.validate(null, Map.of()).status()).isEqualTo(McpToolSchemaValidator.Status.NO_SCHEMA);
        assertThat(validator.validate(Map.of(), Map.of()).status()).isEqualTo(McpToolSchemaValidator.Status.NO_SCHEMA);
    }

    @Test
    void violationsAreCapped() {
        Map<String, Object> properties = new LinkedHashMap<>();
        Map<String, Object> instance = new LinkedHashMap<>();
        for (int i = 0; i < 40; i++) {
            properties.put("p" + i, Map.of("type", "integer"));
            instance.put("p" + i, "not a number");
        }

        var outcome = validator.validate(Map.of("type", "object", "properties", properties), instance);

        assertThat(outcome.violations()).hasSize(McpToolSchemaValidator.MAX_VIOLATIONS);
        assertThat(outcome.violationCount()).isEqualTo(40);
    }
}

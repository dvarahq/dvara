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
package com.dvarahq.mcp.core.sync;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The workspace setting that holds newly found MCP tools until someone approves them. */
class McpNewToolHoldSettingsTest {

    private static Map<String, Object> settings(Object value) {
        Map<String, Object> settings = new HashMap<>();
        settings.put(McpNewToolHoldSettings.KEY, value);
        return settings;
    }

    // enabled

    @Test
    void nullSettingsAreOff() {
        assertThat(McpNewToolHoldSettings.enabled(null)).isFalse();
    }

    @Test
    void aMissingKeyIsOff() {
        assertThat(McpNewToolHoldSettings.enabled(Map.of("some.other.key", "true"))).isFalse();
    }

    @Test
    void aNullValueIsOff() {
        assertThat(McpNewToolHoldSettings.enabled(settings(null))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "no", "off", "FALSE", "No", " off ", "  False\t", "", "   "})
    void offWordsAndBlankAreOff(String value) {
        assertThat(McpNewToolHoldSettings.enabled(settings(value))).isFalse();
    }

    @Test
    void booleanFalseIsOff() {
        assertThat(McpNewToolHoldSettings.enabled(settings(Boolean.FALSE))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "yes", "on", "TRUE", "Yes", " on "})
    void onWordsAreOn(String value) {
        assertThat(McpNewToolHoldSettings.enabled(settings(value))).isTrue();
    }

    @Test
    void booleanTrueIsOn() {
        assertThat(McpNewToolHoldSettings.enabled(settings(Boolean.TRUE))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"maybe", "1", "enabled", "tru"})
    void anUnreadableValueIsOn(String value) {
        // Deliberately safe: a value nobody can read never turns the hold off.
        assertThat(McpNewToolHoldSettings.enabled(settings(value))).isTrue();
    }

    // canonical

    @ParameterizedTest
    @ValueSource(strings = {"true", "yes", "on", " YES ", "On"})
    void onValuesBecomeTrue(String value) {
        assertThat(McpNewToolHoldSettings.canonical(value)).isEqualTo("true");
    }

    @Test
    void booleanTrueBecomesTrue() {
        assertThat(McpNewToolHoldSettings.canonical(Boolean.TRUE)).isEqualTo("true");
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "no", "off", " OFF ", "", "   "})
    void offAndBlankValuesBecomeNull(String value) {
        assertThat(McpNewToolHoldSettings.canonical(value)).isNull();
    }

    @Test
    void nullAndBooleanFalseBecomeNull() {
        assertThat(McpNewToolHoldSettings.canonical(null)).isNull();
        assertThat(McpNewToolHoldSettings.canonical(Boolean.FALSE)).isNull();
    }

    @Test
    void anUnreadableValueComesBackTrimmed() {
        assertThat(McpNewToolHoldSettings.canonical("  Maybe  ")).isEqualTo("Maybe");
    }

    // problems

    @ParameterizedTest
    @ValueSource(strings = {"true", "yes", "on", "false", "no", "off", " TRUE ", "", "  "})
    void acceptedStringValuesHaveNoProblems(String value) {
        assertThat(McpNewToolHoldSettings.problems(value)).isEmpty();
    }

    @Test
    void nullAndBooleansHaveNoProblems() {
        assertThat(McpNewToolHoldSettings.problems(null)).isEmpty();
        assertThat(McpNewToolHoldSettings.problems(Boolean.TRUE)).isEmpty();
        assertThat(McpNewToolHoldSettings.problems(Boolean.FALSE)).isEmpty();
    }

    @Test
    void anUnreadableValueHasOneProblemNamingIt() {
        List<String> problems = McpNewToolHoldSettings.problems(" maybe ");

        assertThat(problems).containsExactly(
                "mcp.tools.hold-new must be 'true' or 'false', not 'maybe'");
    }

    @Test
    void aValueOf64CharactersIsShownWhole() {
        String value = "x".repeat(64);

        assertThat(McpNewToolHoldSettings.problems(value)).singleElement()
                .asString().endsWith("not '" + value + "'");
    }

    @Test
    void aLongerValueIsCutTo64CharactersWithAnEllipsis() {
        String value = "y".repeat(100);

        assertThat(McpNewToolHoldSettings.problems(value)).singleElement()
                .asString().endsWith("not '" + "y".repeat(64) + "…'");
    }
}

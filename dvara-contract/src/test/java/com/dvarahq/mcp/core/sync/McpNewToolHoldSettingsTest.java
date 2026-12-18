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

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The hold for new tools: what reads as on, what is stored, and what a writer is told is wrong. */
class McpNewToolHoldSettingsTest {

    private static Map<String, Object> settings(Object value) {
        return Map.of(McpNewToolHoldSettings.KEY, value);
    }

    // enabled

    @Test
    void noSettingsOrNoKeyIsOff() {
        assertThat(McpNewToolHoldSettings.enabled(null)).isFalse();
        assertThat(McpNewToolHoldSettings.enabled(Map.of())).isFalse();
        assertThat(McpNewToolHoldSettings.enabled(Map.of("some.other.key", "true"))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "FALSE", " False ", "no", "NO", "  No", "off", "OFF", "oFf  ", "", "   "})
    void offValuesInAnyCaseAndBlankAreOff(String value) {
        assertThat(McpNewToolHoldSettings.enabled(settings(value))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "TRUE", " True ", "yes", "YES", "  Yes", "on", "ON", "oN  "})
    void onValuesInAnyCaseAreOn(String value) {
        assertThat(McpNewToolHoldSettings.enabled(settings(value))).isTrue();
    }

    @Test
    void booleansAreTakenAsTheyAre() {
        assertThat(McpNewToolHoldSettings.enabled(settings(Boolean.TRUE))).isTrue();
        assertThat(McpNewToolHoldSettings.enabled(settings(Boolean.FALSE))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"maybe", " MAYBE ", "1", "0", "enabled", "falsey"})
    void aValueNobodyCanReadIsOn(String value) {
        assertThat(McpNewToolHoldSettings.enabled(settings(value))).isTrue();
    }

    // canonical

    @ParameterizedTest
    @ValueSource(strings = {"true", "TRUE", " True ", "yes", " YES", "on", "On  "})
    void onValuesAreStoredAsTrue(String value) {
        assertThat(McpNewToolHoldSettings.canonical(value)).isEqualTo("true");
    }

    @Test
    void booleanTrueIsStoredAsTrue_andFalseAsNoKey() {
        assertThat(McpNewToolHoldSettings.canonical(Boolean.TRUE)).isEqualTo("true");
        assertThat(McpNewToolHoldSettings.canonical(Boolean.FALSE)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "FALSE", " False ", "no", "NO ", "off", " oFF", "", "   "})
    void offValuesAndBlankAreStoredAsNoKey(String value) {
        assertThat(McpNewToolHoldSettings.canonical(value)).isNull();
    }

    @Test
    void nullIsStoredAsNoKey() {
        assertThat(McpNewToolHoldSettings.canonical(null)).isNull();
    }

    @Test
    void aValueNobodyCanReadComesBackTrimmed_inItsOwnCase() {
        assertThat(McpNewToolHoldSettings.canonical("  Maybe \t")).isEqualTo("Maybe");
        assertThat(McpNewToolHoldSettings.canonical("maybe")).isEqualTo("maybe");
    }

    // problems

    @ParameterizedTest
    @ValueSource(strings = {"true", " TRUE ", "yes", "On", "false", " No ", "OFF", "", "   "})
    void everyAcceptedValueHasNoProblems(String value) {
        assertThat(McpNewToolHoldSettings.problems(value)).isEmpty();
    }

    @Test
    void nullAndBooleansHaveNoProblems() {
        assertThat(McpNewToolHoldSettings.problems(null)).isEmpty();
        assertThat(McpNewToolHoldSettings.problems(Boolean.TRUE)).isEmpty();
        assertThat(McpNewToolHoldSettings.problems(Boolean.FALSE)).isEmpty();
    }

    @Test
    void aValueNobodyCanReadHasOneProblem_namingItTrimmed() {
        assertThat(McpNewToolHoldSettings.problems("  maybe ")).containsExactly(
                "mcp.tools.hold-new must be 'true' or 'false', not 'maybe'");
    }

    @Test
    void aValueOf64CharactersIsShownWhole() {
        String sixtyFour = "x".repeat(64);

        assertThat(McpNewToolHoldSettings.problems(sixtyFour)).containsExactly(
                "mcp.tools.hold-new must be 'true' or 'false', not '" + sixtyFour + "'");
    }

    @Test
    void aLongerValueIsCutTo64Characters_withTheEllipsisAfterThem() {
        String first64 = "a".repeat(32) + "b".repeat(32);

        assertThat(McpNewToolHoldSettings.problems(first64 + "c")).containsExactly(
                "mcp.tools.hold-new must be 'true' or 'false', not '" + first64 + "…'");
        assertThat(McpNewToolHoldSettings.problems("  " + first64 + "cccccccc  ")).containsExactly(
                "mcp.tools.hold-new must be 'true' or 'false', not '" + first64 + "…'");
    }
}

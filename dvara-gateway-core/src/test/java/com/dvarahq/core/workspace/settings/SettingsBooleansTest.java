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
package com.dvarahq.core.workspace.settings;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link SettingsBooleans}.
 */
class SettingsBooleansTest {

    @Test
    void yaml_readsEveryYaml11TruthySpellingInMixedCaseWithWhitespace() {
        for (String spelling : new String[]{
                "true", "TRUE", "TrUe", "  true  ",
                "t", "T", " t ",
                "yes", "YES", "Yes", "  yes\t",
                "y", "Y", " y ",
                "on", "ON", "On", "  on  ",
                "1", " 1 "
        }) {
            assertThat(SettingsBooleans.yaml(spelling))
                    .as("yaml(%s) should be true", spelling)
                    .isTrue();
        }
    }

    @Test
    void yaml_readsEveryYaml11FalsySpellingInMixedCaseWithWhitespace() {
        for (String spelling : new String[]{
                "false", "FALSE", "FaLsE", "  false  ",
                "f", "F", " f ",
                "no", "NO", "No", "  no\t",
                "n", "N", " n ",
                "off", "OFF", "Off", "  off  ",
                "0", " 0 "
        }) {
            assertThat(SettingsBooleans.yaml(spelling))
                    .as("yaml(%s) should be false", spelling)
                    .isFalse();
        }
    }

    @Test
    void yaml_readsBooleansAndNumbersIncludingFractionalNonZero() {
        assertThat(SettingsBooleans.yaml(Boolean.TRUE)).isTrue();
        assertThat(SettingsBooleans.yaml(Boolean.FALSE)).isFalse();
        assertThat(SettingsBooleans.yaml(1)).isTrue();
        assertThat(SettingsBooleans.yaml(0)).isFalse();
        assertThat(SettingsBooleans.yaml(0.0)).isFalse();
        assertThat(SettingsBooleans.yaml(0.5)).isTrue();
        assertThat(SettingsBooleans.yaml(-0.5)).isTrue();
    }

    @Test
    void yaml_returnsNullForNullAndUnrecognisedValues() {
        assertThat(SettingsBooleans.yaml(null)).isNull();
        assertThat(SettingsBooleans.yaml("maybe")).isNull();
        assertThat(SettingsBooleans.yaml("")).isNull();
        assertThat(SettingsBooleans.yaml("   ")).isNull();
    }

    @Test
    void yamlOrFalse_returnsNullForNullAndFalseForUnrecognisedValues() {
        assertThat(SettingsBooleans.yamlOrFalse(null)).isNull();
        assertThat(SettingsBooleans.yamlOrFalse("maybe")).isEqualTo(Boolean.FALSE);
        assertThat(SettingsBooleans.yamlOrFalse("")).isEqualTo(Boolean.FALSE);
        assertThat(SettingsBooleans.yamlOrFalse("yes")).isTrue();
        assertThat(SettingsBooleans.yamlOrFalse("no")).isFalse();
        assertThat(SettingsBooleans.yamlOrFalse(0.5)).isTrue();
        assertThat(SettingsBooleans.yamlOrFalse(0)).isFalse();
    }
}

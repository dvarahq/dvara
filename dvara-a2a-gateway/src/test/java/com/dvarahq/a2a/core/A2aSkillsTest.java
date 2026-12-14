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

import com.dvarahq.gateway.core.a2a.A2aSkillResolution;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** How the skill of a hop is found, and when it is missing or conflicting. */
class A2aSkillsTest {

    @Test
    void noHint_isAbsent() {
        assertThat(A2aSkills.resolve(Map.of("message", Map.of("parts", List.of()))).resolution())
                .isEqualTo(A2aSkillResolution.ABSENT);
        assertThat(A2aSkills.resolve(null).resolution()).isEqualTo(A2aSkillResolution.ABSENT);
        assertThat(A2aSkills.resolve(Map.of("skill", "  ")).resolution()).isEqualTo(A2aSkillResolution.ABSENT);
    }

    @Test
    void eachHintAlone_resolves() {
        assertThat(A2aSkills.resolve(Map.of("metadata", Map.of("skill", "refund"))).skill()).isEqualTo("refund");
        assertThat(A2aSkills.resolve(Map.of("message", Map.of("metadata", Map.of("skill", "refund")))).skill())
                .isEqualTo("refund");
        assertThat(A2aSkills.resolve(Map.of("skill", " refund ")).skill()).isEqualTo("refund");
    }

    @Test
    void theSameSkillInTwoPlaces_isOneSkill() {
        A2aSkills.Resolved r = A2aSkills.resolve(Map.of("metadata", Map.of("skill", "refund"), "skill", "refund"));
        assertThat(r.resolution()).isEqualTo(A2aSkillResolution.RESOLVED);
        assertThat(r.skill()).isEqualTo("refund");
    }

    @Test
    void twoDifferentSkills_areAmbiguous_andNeitherIsPicked() {
        A2aSkills.Resolved r = A2aSkills.resolve(Map.of(
                "metadata", Map.of("skill", "lookup"),
                "message", Map.of("metadata", Map.of("skill", "refund"))));
        assertThat(r.resolution()).isEqualTo(A2aSkillResolution.AMBIGUOUS);
        assertThat(r.skill()).isNull();
        assertThat(r.named()).containsExactly("lookup", "refund");
    }

    @Test
    void aSkillThatIsNotOneString_isAmbiguous() {
        A2aSkills.Resolved r = A2aSkills.resolve(Map.of("metadata", Map.of("skill", List.of("lookup", "refund"))));
        assertThat(r.resolution()).isEqualTo(A2aSkillResolution.AMBIGUOUS);
        assertThat(r.skill()).isNull();
    }
}

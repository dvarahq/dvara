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
package com.dvarahq.a2a.core.delegation.verify;

import com.dvarahq.a2a.core.delegation.block.DelegationFormatException;
import com.dvarahq.a2a.core.delegation.block.DelegationGrant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code globContains} and the match of design § 4: the decision table, its fail-closed default, and agreement
 * with brute force on a small alphabet. It adds the exhaustive check: every glob up to length 4 over {@code a},
 * {@code b} and {@code *}, against brute force, both ways.
 */
class DelegationGlobsTest {

    @ParameterizedTest(name = "{0} contains {1}: {2}")
    @CsvSource({
            // a = *: always
            "*, refund, true",
            "*, pay*, true",
            "*, *, true",
            // a literal: only itself
            "refund, refund, true",
            "refund, refund*, false",
            "refund, refunds, false",
            "refund, Refund, false",
            "refund, *, false",
            // a = P*: a literal or Q* with Q starting with P
            "pay*, payment, true",
            "pay*, pay, true",
            "pay*, pay-*, true",
            "pay*, pay*, true",
            "pay*, p*, false",
            "pay*, *, false",
            "pay*, pa, false",
            "payments-*, payments-eu, true",
            "payments-*, identity-*, false",
            // outside the grammar: unprovable, so a widen
            "pa*y, pay, false",
            "pay*, pa*y, false",
            "**, pay, false",
            "'', pay, false",
            "pay, '', false",
    })
    void theDecisionTable(String parent, String child, boolean contains) {
        assertThat(DelegationGlobs.contains(parent, child)).isEqualTo(contains);
    }

    @Test
    void nullIsNeverContained_andNeverContains() {
        assertThat(DelegationGlobs.contains(null, "pay")).isFalse();
        assertThat(DelegationGlobs.contains("*", null)).isFalse();
    }

    @ParameterizedTest(name = "{0} matches {1}: {2}")
    @CsvSource({
            "*, anything, true",
            "payments-*, payments-eu, true",
            "payments-*, payments-, true",
            "payments-*, payment, false",
            "payments-eu, payments-eu, true",
            "payments-eu, payments-EU, false",
            "payments-eu, payments-eu2, false",
    })
    void matching(String glob, String value, boolean matches) {
        assertThat(DelegationGlobs.matches(glob, value)).isEqualTo(matches);
    }

    @Test
    void aMissingValueMatchesOnlyTheStar() {
        assertThat(DelegationGlobs.matches("*", null)).isTrue();
        assertThat(DelegationGlobs.matches("pay*", null)).isFalse();
        assertThat(DelegationGlobs.matches("pay", null)).isFalse();
    }

    /**
     * Containment is sound: whenever {@code contains(a, b)}, every string up to length 4 over {a, b} that {@code b}
     * matches, {@code a} matches too. (Completeness on the grammar is the exhaustive test's.)
     */
    @Test
    void containmentIsSoundAgainstBruteForce() {
        List<String> globs = new ArrayList<>(List.of("*"));
        List<String> strings = new ArrayList<>(List.of(""));
        for (String s : words(3)) {
            globs.add(s);
            globs.add(s + "*");
        }
        strings.addAll(words(4));
        for (String a : globs) {
            for (String b : globs) {
                if (!DelegationGlobs.contains(a, b)) {
                    continue;
                }
                for (String s : strings) {
                    if (DelegationGlobs.matches(b, s)) {
                        assertThat(DelegationGlobs.matches(a, s)).as("%s contains %s, so it matches %s", a, b, s).isTrue();
                    }
                }
            }
        }
    }

    /**
     * {@code globContains} is exactly right on the whole of its small domain, not only on examples.
     *
     * <p>Every string of length 1 to 4 over {@code a}, {@code b} and {@code *} is a candidate glob, the ones the
     * grammar refuses included. For every pair, the truth is computed by brute force: {@code a} contains {@code b} when
     * every value up to length 6 over {@code a} and {@code b} that {@code b} matches, {@code a} matches too. Length 6
     * is enough: a value that tells two globs of length 4 apart is never longer than 5. A glob outside the grammar
     * contains nothing and is contained by nothing but {@code *} (fail-closed). A false positive here is privilege
     * escalation, so any disagreement fails the build.
     */
    @Test
    void containmentAgreesWithBruteForce_onEveryGlobUpToLengthFour() {
        List<String> candidates = words(4, "ab*");
        List<String> values = new ArrayList<>(List.of(""));
        values.addAll(words(6, "ab"));
        int pairs = 0;
        int contained = 0;
        for (String a : candidates) {
            for (String b : candidates) {
                boolean truth;
                if ("*".equals(a)) {
                    truth = true;
                } else if (!inGrammar(a) || !inGrammar(b)) {
                    truth = false;
                } else {
                    truth = values.stream().noneMatch(v -> DelegationGlobs.matches(b, v) && !DelegationGlobs.matches(a, v));
                }
                assertThat(DelegationGlobs.contains(a, b)).as("contains(%s, %s)", a, b).isEqualTo(truth);
                pairs++;
                if (truth) {
                    contained++;
                }
            }
        }
        // 120 candidates: the enumeration really ran, and both answers occur.
        assertThat(candidates).hasSize(3 + 9 + 27 + 81);
        assertThat(pairs).isEqualTo(120 * 120);
        assertThat(contained).isBetween(1, pairs - 1);
    }

    /**
     * The proof above holds only if a glob outside the grammar never reaches the check: building a grant refuses
     * every such candidate ({@code malformed}), and accepts every one inside it.
     */
    @Test
    void theGrantRefusesEveryGlobOutsideTheGrammar_andAcceptsEveryOneInside() {
        for (String glob : words(4, "ab*")) {
            if (inGrammar(glob)) {
                assertThat(DelegationGrant.a2aSkill(glob, glob).target()).isEqualTo(glob);
            } else {
                assertThatThrownBy(() -> DelegationGrant.a2aSkill(glob, "refund")).as("target %s", glob)
                        .isInstanceOf(DelegationFormatException.class).hasMessageContaining("not the last character");
                assertThatThrownBy(() -> DelegationGrant.a2aSkill("payments-eu", glob)).as("skill %s", glob)
                        .isInstanceOf(DelegationFormatException.class).hasMessageContaining("not the last character");
            }
        }
        assertThatThrownBy(() -> DelegationGrant.a2aSkill("", "refund"))
                .isInstanceOf(DelegationFormatException.class).hasMessageContaining("empty");
    }

    /** The grammar of § 4, written out again here so the test does not trust the code under test. */
    private static boolean inGrammar(String glob) {
        int star = glob.indexOf('*');
        return !glob.isEmpty() && (star < 0 || star == glob.length() - 1);
    }

    private static List<String> words(int maxLength) {
        return words(maxLength, "ab");
    }

    private static List<String> words(int maxLength, String alphabet) {
        List<String> out = new ArrayList<>();
        List<String> level = List.of("");
        for (int len = 1; len <= maxLength; len++) {
            List<String> next = new ArrayList<>();
            for (String w : level) {
                for (char c : alphabet.toCharArray()) {
                    next.add(w + c);
                }
            }
            out.addAll(next);
            level = next;
        }
        return out;
    }
}

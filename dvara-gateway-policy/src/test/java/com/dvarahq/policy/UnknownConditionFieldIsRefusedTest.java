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
package com.dvarahq.policy;

import com.dvarahq.core.policy.Policy;
import com.dvarahq.core.policy.PolicyStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * A condition field the condition does not take is refused when the policy is compiled.
 *
 * <p>{@code max_tokens: {max: 1000}} instead of {@code limit: 1000} reads like a ceiling and checks nothing. The
 * message names the policy, the rule, the condition, the field and the fields the condition does take, so the
 * author can fix it without opening the grammar.
 */
class UnknownConditionFieldIsRefusedTest {

    private final PolicyCompiler compiler = new PolicyCompiler(List.of());

    @Test
    void aMisspeltFieldIsRefused_namingThePolicyRuleConditionFieldAndTheFieldsItTakes() {
        String dsl = """
                version: "1"
                rules:
                  - id: max-reply
                    conditions:
                      max_tokens:
                        max: 1000
                    action: DENY
                """;

        assertThatThrownBy(() -> compiler.compile(policy("output-ceiling", dsl)))
                .isInstanceOf(PolicyCompiler.PolicyCompilationException.class)
                .hasMessageStartingWith("Policy 'output-ceiling', rule 'max-reply': the condition 'max_tokens' "
                        + "has no field 'max'")
                .hasMessageEndingWith(". The fields it takes: limit.");
    }

    /** Every condition kind, with a field it does not take. The fields named are the ones the condition reads. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "model: {allow: [a]}                         | model              | allow        | allowlist, denylist",
            "tools: {deny: [a]}                          | tools              | deny         | allowlist, denylist",
            "data_residency: {regions: [eu]}             | data_residency     | regions      | allowed_regions",
            "time_of_day: {tz: UTC}                      | time_of_day        | tz           | deny_days, deny_hours, timezone",
            "mcp_server: {allow: [a]}                    | mcp_server         | allow        | allowlist, denylist",
            "mcp_tool: {allow: [a]}                      | mcp_tool           | allow        | allowlist, denylist",
            "mcp_arg: {arg_rules: []}                    | mcp_arg            | arg_rules    | rules",
            "budget_utilization: {threshold: 80}         | budget_utilization | threshold    | threshold_pct",
    })
    void everyConditionKindRefusesAFieldItDoesNotTake(String condition, String name, String field, String takes) {
        String dsl = "rules:\n  - id: r\n    conditions: {" + condition + "}\n";

        assertThatThrownBy(() -> compiler.parseDsl(dsl))
                .isInstanceOf(PolicyCompiler.PolicyCompilationException.class)
                .hasMessageStartingWith("Rule 'r': the condition '" + name + "' has no field '" + field + "'")
                .hasMessageEndingWith(". The fields it takes: " + takes + ".");
    }

    @Test
    void aMisspeltFieldInsideAConditionsListIsNamedWithItsPlace() {
        String dsl = """
                rules:
                  - id: r
                    conditions:
                      mcp_arg:
                        rules:
                          - nam: path
                            pattern: "^/etc"
                """;

        assertThatThrownBy(() -> compiler.parseDsl(dsl))
                .hasMessageStartingWith("Rule 'r': the condition 'mcp_arg' has no field 'rules[0].nam'")
                .hasMessageEndingWith(". The fields it takes in 'rules[0]': allowlist, denylist, name, pattern.");
    }

    @Test
    void anUnknownConditionIsRefused_namingTheConditionsThereAre() {
        String dsl = """
                rules:
                  - conditions:
                      max_token:
                        limit: 1000
                """;

        assertThatThrownBy(() -> compiler.parseDsl(dsl))
                .hasMessageStartingWith("Rule rules[0] has no condition 'max_token'")
                .hasMessageEndingWith(". Conditions are: budget_utilization, data_residency, max_tokens, mcp_arg, "
                        + "mcp_server, mcp_tool, model, time_of_day, tools.");
    }

    /** Every field of every condition kind, optional ones included, is read. */
    @Test
    void everyFieldOfEveryConditionIsAccepted() {
        String dsl = """
                version: "1"
                rules:
                  - id: all
                    conditions:
                      model: {allowlist: [a], denylist: [b]}
                      max_tokens: {limit: 1000}
                      tools: {allowlist: [a], denylist: [b]}
                      data_residency: {allowed_regions: [eu-west-1]}
                      time_of_day:
                        timezone: UTC
                        deny_hours: [{start: "22:00", end: "06:00"}]
                        deny_days: [SATURDAY]
                      mcp_server: {allowlist: [a], denylist: [b]}
                      mcp_tool: {allowlist: [a], denylist: [b]}
                      mcp_arg:
                        rules:
                          - {name: path, pattern: "^/etc", denylist: [x], allowlist: [y]}
                      budget_utilization: {threshold_pct: 80}
                """;

        assertThatCode(() -> compiler.parseDsl(dsl)).doesNotThrowAnyException();
    }

    private static Policy policy(String id, String dsl) {
        return Policy.builder().id(id).workspaceId("default").name(id).dsl(dsl).status(PolicyStatus.ACTIVE)
                .version(1).build();
    }
}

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
package com.dvarahq.autoconfigure.config.yaml;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The {@code budget_caps} and {@code model_prices} sections: how they are read, and each mistake
 * named when the file loads.
 */
class GatewayYamlBudgetSectionsTest {

    private static final String KEYS = """
            api_keys:
              - key_hash: sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
                name: ci-runner
                workspace: team-a
              - key_hash: sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
                name: lone
              - key_hash: sha256:cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc
                workspace: team-b
            """;

    @TempDir
    Path dir;

    @Test
    void readsCapsAndPrices() throws IOException {
        GatewayYamlConfig config = load(KEYS + """
                budget_caps:
                  - id: ci-monthly
                    api_key: ci-runner
                    limit_usd: 50.25
                  - id: team-a-weekly
                    workspace: team-a
                    limit_usd: 500
                    period: weekly
                    soft_limit_pct: 90
                model_prices:
                  - model: gpt-4o
                    provider: openai
                    input_per_million: 2.50
                    output_per_million: 10
                  - model: llama3
                    provider: ollama
                    input_per_million: 0
                    output_per_million: 0
                """);

        assertThat(GatewayYamlLoader.validate(config)).isEmpty();
        GatewayYamlConfig.BudgetCapEntry key = config.getBudgetCaps().get(0);
        assertThat(key.getApiKey()).isEqualTo("ci-runner");
        assertThat(key.getLimitUsd()).isEqualByComparingTo("50.25");
        assertThat(key.periodOrDefault()).isEqualTo("MONTHLY");
        assertThat(key.getSoftLimitPct()).isNull();
        GatewayYamlConfig.BudgetCapEntry workspace = config.getBudgetCaps().get(1);
        assertThat(workspace.getWorkspace()).isEqualTo("team-a");
        assertThat(workspace.periodOrDefault()).isEqualTo("WEEKLY");
        assertThat(workspace.getSoftLimitPct()).isEqualTo(90);
        GatewayYamlConfig.ModelPriceEntry price = config.getModelPrices().get(0);
        assertThat(price.getProvider()).isEqualTo("openai");
        assertThat(price.getInputPerMillion()).isEqualByComparingTo("2.50");
        assertThat(price.getOutputPerMillion()).isEqualByComparingTo(BigDecimal.TEN);
        assertThat(config.getModelPrices().get(1).getInputPerMillion()).isEqualByComparingTo(BigDecimal.ZERO);
    }

    @Test
    void aKeyThatNamesNoWorkspaceIsCappedInTheDefaultOne() throws IOException {
        assertThat(problems(KEYS + """
                budget_caps:
                  - id: lone
                    api_key: lone
                    workspace: default
                    limit_usd: 5
                    period: DAILY
                """)).isEmpty();
    }

    @Test
    void refusesALifetimeOrUnknownPeriod() throws IOException {
        assertThat(problems(KEYS + """
                budget_caps:
                  - id: forever
                    api_key: ci-runner
                    limit_usd: 5
                    period: lifetime
                  - id: hourly
                    api_key: ci-runner
                    limit_usd: 5
                    period: hourly
                """)).containsExactly(
                "budget_caps[0].period: 'lifetime' is not accepted here. A budget that never resets would "
                        + "refuse the key or workspace for good once spent. Use monthly, weekly or daily.",
                "budget_caps[1].period: unsupported period 'hourly' (valid: monthly, weekly, daily; absent "
                        + "means monthly)");
    }

    @Test
    void refusesACapWithNoScopeOrAnUnknownOrUnnamedKey() throws IOException {
        List<String> problems = problems(KEYS + """
                budget_caps:
                  - id: everything
                    limit_usd: 5
                  - id: typo
                    api_key: ci-runer
                    limit_usd: 5
                  - id: unnamed
                    api_key: key-cccccccccccccccc
                    limit_usd: 5
                """);
        assertThat(problems).hasSize(3);
        assertThat(problems.get(0)).startsWith("budget_caps[0]: must name 'api_key', 'workspace' or both");
        assertThat(problems.get(1)).startsWith("budget_caps[1].api_key: no api_keys entry is named 'ci-runer'");
        assertThat(problems.get(2)).startsWith("budget_caps[2].api_key: no api_keys entry is named");
    }

    @Test
    void refusesAKeyInAnotherWorkspaceAndAWorkspaceNoRequestCarries() throws IOException {
        List<String> problems = problems(KEYS + """
                budget_caps:
                  - id: wrong-home
                    api_key: ci-runner
                    workspace: team-b
                    limit_usd: 5
                  - id: ghost
                    workspace: team-z
                    limit_usd: 5
                """);
        assertThat(problems).hasSize(2);
        assertThat(problems.get(0)).isEqualTo("budget_caps[0].api_key: key 'ci-runner' belongs to workspace "
                + "'team-a', not 'team-b'. Remove 'workspace' or name the key's own.");
        assertThat(problems.get(1)).startsWith("budget_caps[1].workspace: no workspace 'team-z' is declared");
    }

    @Test
    void refusesAMissingIdLimitOrPercentageAndARepeatedId() throws IOException {
        assertThat(problems(KEYS + """
                budget_caps:
                  - workspace: team-a
                    limit_usd: 0
                    soft_limit_pct: 101
                  - id: twice
                    workspace: team-a
                  - id: twice
                    workspace: team-a
                    limit_usd: -1
                """)).containsExactly(
                "budget_caps[0].id: required field is missing",
                "budget_caps[0].limit_usd: a positive amount of US dollars",
                "budget_caps[0].soft_limit_pct: a percentage from 1 to 100",
                "budget_caps[1].limit_usd: required field is missing",
                "budget_caps[2].id: 'twice' is already the id of budget_caps[1]. Give each cap its own id.",
                "budget_caps[2].limit_usd: a positive amount of US dollars");
    }

    @Test
    void refusesABadPrice() throws IOException {
        assertThat(problems("""
                model_prices:
                  - model: gpt-*
                    provider: openai
                    input_per_million: 1
                    output_per_million: 1
                  - model: o1
                    input_per_million: -1
                  - model: gpt-4o
                    provider: openai
                    input_per_million: 1
                    output_per_million: 2
                  - model: gpt-4o
                    provider: openai
                    input_per_million: 1
                    output_per_million: 2
                  - model: gpt-4o
                    provider: azure
                    input_per_million: 1
                    output_per_million: 2
                """)).containsExactly(
                "model_prices[0].model: a model's exact name; a '*' is not accepted here",
                "model_prices[1].provider: required field is missing. A price is for one provider, named as "
                        + "routes name it, since one model can cost differently on two",
                "model_prices[1].input_per_million: US dollars per million tokens, zero or more",
                "model_prices[1].output_per_million: required field is missing",
                "model_prices[3]: model_prices[2] already prices 'gpt-4o' on 'openai'. Keep one price for each "
                        + "model and provider.");
    }

    private List<String> problems(String yaml) throws IOException {
        return GatewayYamlLoader.validate(load(yaml));
    }

    private GatewayYamlConfig load(String yaml) throws IOException {
        Path file = dir.resolve("gateway.yaml");
        Files.writeString(file, yaml);
        return GatewayYamlLoader.load(Map.of("DVARA_CONFIG_FILE", file.toString())::get).orElseThrow();
    }
}

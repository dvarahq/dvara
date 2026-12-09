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
package com.dvarahq.autoconfigure.config.yaml.repo;

import com.dvarahq.autoconfigure.config.yaml.GatewayYamlConfig;
import com.dvarahq.autoconfigure.config.yaml.GatewayYamlSectionReader;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** A budget section nothing in the build reads is named at startup, and one a reader names is not. */
class YamlSectionsNothingReadsTest {

    @Test
    void theStoreNamesTheBudgetSectionsTheFileDeclares() {
        GatewayYamlConfig config = new GatewayYamlConfig();
        assertThat(new YamlConfigStore(config).sectionsReadElsewhere()).isEmpty();

        GatewayYamlConfig.BudgetCapEntry cap = new GatewayYamlConfig.BudgetCapEntry();
        cap.setId("c");
        cap.setWorkspace("default");
        cap.setLimitUsd(BigDecimal.ONE);
        config.setBudgetCaps(List.of(cap));
        config.setModelPrices(List.of(new GatewayYamlConfig.ModelPriceEntry()));
        assertThat(new YamlConfigStore(config).sectionsReadElsewhere())
                .containsExactly("budget_caps", "model_prices");
    }

    @Test
    void aSectionNoReaderNamesIsReported() {
        Set<String> declared = new java.util.LinkedHashSet<>(List.of("budget_caps", "model_prices"));
        assertThat(YamlConfigStoreAutoConfiguration.unreadSections(declared, List.of()))
                .containsExactly("budget_caps", "model_prices");

        GatewayYamlSectionReader caps = () -> Set.of("budget_caps");
        assertThat(YamlConfigStoreAutoConfiguration.unreadSections(declared, List.of(caps)))
                .containsExactly("model_prices");

        GatewayYamlSectionReader prices = () -> Set.of("model_prices");
        assertThat(YamlConfigStoreAutoConfiguration.unreadSections(declared, List.of(caps, prices))).isEmpty();
    }
}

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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The load checks for {@code budget_caps} and {@code model_prices}.
 *
 * <p>Each mistake here would otherwise fail without a sound: a cap on a key that does not exist
 * limits nothing, and a price on a misspelt model prices nothing. So each is named when the file
 * loads, with the entry it is in.
 */
final class YamlBudgetSections {

    /** What a {@code budget_caps} entry is called when it names no workspace and its key names none. */
    private static final String DEFAULT_WORKSPACE = "default";

    private YamlBudgetSections() {
    }

    static List<String> problems(GatewayYamlConfig config, Set<String> servedWorkspaces) {
        List<String> errors = new ArrayList<>();
        if (config.getBudgetCaps() != null) {
            budgetCaps(config, servedWorkspaces, errors);
        }
        if (config.getModelPrices() != null) {
            modelPrices(config.getModelPrices(), errors);
        }
        return errors;
    }

    private static void budgetCaps(GatewayYamlConfig config, Set<String> servedWorkspaces, List<String> errors) {
        Map<String, String> workspaceOfKey = workspaceOfEachNamedKey(config);
        Map<String, Integer> firstCapWithId = new HashMap<>();
        List<GatewayYamlConfig.BudgetCapEntry> caps = config.getBudgetCaps();
        for (int i = 0; i < caps.size(); i++) {
            GatewayYamlConfig.BudgetCapEntry cap = caps.get(i);
            String prefix = "budget_caps[" + i + "]";
            if (cap == null) {
                errors.add(prefix + ": empty entry");
                continue;
            }
            if (blank(cap.getId())) {
                errors.add(prefix + ".id: required field is missing");
            } else if (cap.getId().chars().anyMatch(Character::isWhitespace)) {
                errors.add(prefix + ".id: an id, with no spaces");
            } else {
                Integer first = firstCapWithId.putIfAbsent(cap.getId(), i);
                if (first != null) {
                    errors.add(prefix + ".id: '" + cap.getId() + "' is already the id of budget_caps[" + first
                            + "]. Give each cap its own id.");
                }
            }

            if (cap.getLimitUsd() == null) {
                errors.add(prefix + ".limit_usd: required field is missing");
            } else if (cap.getLimitUsd().signum() <= 0) {
                errors.add(prefix + ".limit_usd: a positive amount of US dollars");
            }

            switch (cap.periodOrDefault()) {
                case "MONTHLY", "DAILY", "WEEKLY" -> { }
                case "LIFETIME" -> errors.add(prefix + ".period: 'lifetime' is not accepted here. A budget "
                        + "that never resets would refuse the key or workspace for good once spent. Use "
                        + "monthly, weekly or daily.");
                default -> errors.add(prefix + ".period: unsupported period '" + cap.getPeriod()
                        + "' (valid: monthly, weekly, daily; absent means monthly)");
            }

            if (cap.getSoftLimitPct() != null && (cap.getSoftLimitPct() < 1 || cap.getSoftLimitPct() > 100)) {
                errors.add(prefix + ".soft_limit_pct: a percentage from 1 to 100");
            }

            scope(cap, prefix, workspaceOfKey, servedWorkspaces, errors);
        }
    }

    /**
     * A cap names a key, a workspace, or both. A key is named by its name, which is its id, so an
     * unnamed key cannot carry a cap. When both are named, the key must belong to the workspace.
     */
    private static void scope(GatewayYamlConfig.BudgetCapEntry cap, String prefix, Map<String, String> workspaceOfKey,
                              Set<String> servedWorkspaces, List<String> errors) {
        boolean noKey = blank(cap.getApiKey());
        boolean noWorkspace = blank(cap.getWorkspace());
        if (noKey && noWorkspace) {
            errors.add(prefix + ": must name 'api_key', 'workspace' or both. A cap for the whole gateway is "
                    + "not supported here.");
            return;
        }
        if (!noWorkspace) {
            GatewayYamlLoader.reportWorkspace(errors, prefix + ".workspace", cap.getWorkspace(), servedWorkspaces);
        }
        if (noKey) {
            return;
        }
        String keyWorkspace = workspaceOfKey.get(cap.getApiKey());
        if (keyWorkspace == null) {
            errors.add(prefix + ".api_key: no api_keys entry is named '" + cap.getApiKey() + "', so this cap "
                    + "would limit nothing. A cap names a key by its 'name'; give the key a name if it has none.");
        } else if (!noWorkspace && !keyWorkspace.equals(cap.getWorkspace())) {
            errors.add(prefix + ".api_key: key '" + cap.getApiKey() + "' belongs to workspace '" + keyWorkspace
                    + "', not '" + cap.getWorkspace() + "'. Remove 'workspace' or name the key's own.");
        }
    }

    private static void modelPrices(List<GatewayYamlConfig.ModelPriceEntry> prices, List<String> errors) {
        Map<String, Integer> firstPriceFor = new HashMap<>();
        for (int i = 0; i < prices.size(); i++) {
            GatewayYamlConfig.ModelPriceEntry price = prices.get(i);
            String prefix = "model_prices[" + i + "]";
            if (price == null) {
                errors.add(prefix + ": empty entry");
                continue;
            }
            if (blank(price.getModel())) {
                errors.add(prefix + ".model: required field is missing");
            } else if (price.getModel().indexOf('*') >= 0) {
                errors.add(prefix + ".model: a model's exact name; a '*' is not accepted here");
            }
            if (blank(price.getProvider())) {
                errors.add(prefix + ".provider: required field is missing. A price is for one provider, "
                        + "named as routes name it, since one model can cost differently on two");
            }
            amount(prefix + ".input_per_million", price.getInputPerMillion(), errors);
            amount(prefix + ".output_per_million", price.getOutputPerMillion(), errors);

            if (!blank(price.getModel()) && !blank(price.getProvider())) {
                String key = price.getModel().strip() + "\u0000" + price.getProvider().strip();
                Integer first = firstPriceFor.putIfAbsent(key, i);
                if (first != null) {
                    errors.add(prefix + ": model_prices[" + first + "] already prices '" + price.getModel()
                            + "' on '" + price.getProvider() + "'. Keep one price for each model and provider.");
                }
            }
        }
    }

    /** A price may be zero, for a model that is free to run, but never negative. */
    private static void amount(String field, BigDecimal value, List<String> errors) {
        if (value == null) {
            errors.add(field + ": required field is missing");
        } else if (value.signum() < 0) {
            errors.add(field + ": US dollars per million tokens, zero or more");
        }
    }

    /** Each named key's workspace, with the one a key gets when it names none. */
    private static Map<String, String> workspaceOfEachNamedKey(GatewayYamlConfig config) {
        Map<String, String> workspaceOf = new HashMap<>();
        if (config.getApiKeys() != null) {
            for (GatewayYamlConfig.ApiKeyEntry key : config.getApiKeys()) {
                if (key != null && !blank(key.getName())) {
                    workspaceOf.putIfAbsent(key.getName(),
                            blank(key.getWorkspace()) ? DEFAULT_WORKSPACE : key.getWorkspace());
                }
            }
        }
        return workspaceOf;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}

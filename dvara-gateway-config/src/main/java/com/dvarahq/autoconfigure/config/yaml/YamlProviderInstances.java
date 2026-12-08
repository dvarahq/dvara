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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Named provider instances in {@code gateway.yaml}: several OpenAI-compatible hosts side by side, each with its own
 * name, base URL, key and models.
 *
 * <pre>
 * providers:
 *   - name: together
 *     type: openai-compatible
 *     base_url: https://api.together.xyz/v1
 *     api_key: ${TOGETHER_API_KEY}
 *     models: [meta-llama/Llama-3.3-70B-Instruct-Turbo]
 * </pre>
 *
 * <p>An entry is an instance when it lists {@code models}. An entry without them is the type's single provider, read
 * by {@link YamlProviderType} exactly as before, so a file written for one provider per type keeps working unchanged.
 * The instance's name is the provider's name everywhere: in routes, health, circuit breaking, rate limits and the
 * usage record. An instance becomes the properties under {@code dvara.llm-gateway.providers.instances.<name>}.
 */
public final class YamlProviderInstances {

    /** The one type an instance may have today. {@code openai} is accepted as the same adapter. */
    public static final String OPENAI_COMPATIBLE = "openai-compatible";

    static final String PREFIX = "dvara.llm-gateway.providers.instances.";

    /** Lower-case letters, digits and dashes, starting with a letter: the name is a property segment and a label. */
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,62}");

    private YamlProviderInstances() {
    }

    /** Whether the entry is a named instance rather than its type's single provider. */
    public static boolean isInstance(GatewayYamlConfig.ProviderEntry entry) {
        return entry.getModels() != null || OPENAI_COMPATIBLE.equalsIgnoreCase(trim(entry.getType()));
    }

    /**
     * The problems in every instance of the file, as {@code providers[i].<field>: <reason>} lines. Checked across the
     * whole list, because two instances must not share a name.
     */
    public static List<String> problems(List<GatewayYamlConfig.ProviderEntry> entries) {
        List<String> problems = new ArrayList<>();
        Map<String, Integer> firstByName = new HashMap<>();
        for (int i = 0; i < entries.size(); i++) {
            GatewayYamlConfig.ProviderEntry entry = entries.get(i);
            if (entry == null || !isInstance(entry)) {
                continue;
            }
            String prefix = "providers[" + i + "]";
            String type = trim(entry.getType());
            if (!OPENAI_COMPATIBLE.equalsIgnoreCase(type) && !"openai".equalsIgnoreCase(type)) {
                problems.add(prefix + ".type: a provider that lists models is a named instance, and only "
                        + OPENAI_COMPATIBLE + " (or openai) has named instances; '" + type + "' has one provider, "
                        + "so remove its models");
            }
            String name = trim(entry.getName());
            if (name == null) {
                problems.add(prefix + ".name: required for a named instance, and it is the provider's name in "
                        + "routes, health and usage");
            } else if (!NAME.matcher(name).matches()) {
                problems.add(prefix + ".name: '" + name + "' must be lower-case letters, digits and dashes, "
                        + "starting with a letter");
            } else if (YamlProviderType.of(name).isPresent() || OPENAI_COMPATIBLE.equals(name)) {
                problems.add(prefix + ".name: '" + name + "' is a provider type; give the instance a name of its "
                        + "own, such as the host's");
            } else {
                Integer first = firstByName.putIfAbsent(name, i);
                if (first != null) {
                    problems.add(prefix + ".name: '" + name + "' is already the name of providers[" + first
                            + "]; each instance needs its own name");
                }
            }
            if (trim(entry.getBaseUrl()) == null) {
                problems.add(prefix + ".base_url: required for a named instance, the host's API root");
            }
            if (trim(entry.getApiKey()) == null) {
                problems.add(prefix + ".api_key: required for a named instance");
            }
            List<String> models = entry.getModels();
            if (models == null || models.isEmpty()) {
                problems.add(prefix + ".models: list the models this instance serves");
            } else {
                for (int m = 0; m < models.size(); m++) {
                    String model = trim(models.get(m));
                    if (model == null) {
                        problems.add(prefix + ".models[" + m + "]: must not be empty");
                    } else if (model.indexOf('*') >= 0 && model.indexOf('*') != model.length() - 1) {
                        problems.add(prefix + ".models[" + m + "]: a '*' may appear only at the end");
                    }
                }
            }
            if (!isBlank(entry.getAccessKey()) || !isBlank(entry.getSecretKey()) || !isBlank(entry.getProject())
                    || !isBlank(entry.getCredentialsFile()) || !isBlank(entry.getRegion())) {
                problems.add(prefix + ": a named instance reads name, type, base_url, api_key and models only");
            }
        }
        return problems;
    }

    /** Writes a valid instance into the properties its provider bean is built from. */
    public static void mapTo(GatewayYamlConfig.ProviderEntry entry, Map<String, Object> props) {
        String name = trim(entry.getName());
        if (name == null) {
            return;
        }
        String p = PREFIX + name.toLowerCase(Locale.ROOT) + ".";
        props.put(p + "type", OPENAI_COMPATIBLE);
        putIfNotBlank(props, p + "base-url", entry.getBaseUrl());
        putIfNotBlank(props, p + "api-key", entry.getApiKey());
        List<String> models = entry.getModels() == null ? List.of() : entry.getModels();
        for (int m = 0; m < models.size(); m++) {
            putIfNotBlank(props, p + "models[" + m + "]", models.get(m));
        }
    }

    private static void putIfNotBlank(Map<String, Object> props, String key, String value) {
        if (!isBlank(value)) props.put(key, value.strip());
    }

    private static String trim(String s) {
        return isBlank(s) ? null : s.strip();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}

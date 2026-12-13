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
package com.dvarahq.gateway.security.actuator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Which {@code show-details} settings are unsafe, read once and shared by everything that acts on
 * them.
 *
 * <p><b>Why this is its own class.</b> Two things now act on the answer — the startup log in
 * {@link HealthShowDetailsStartupGuard} and the per-probe refusal in
 * {@link HealthShowDetailsIndicator} — and they must never disagree. A guard that logs
 * <em>REFUSING TRAFFIC</em> beside a probe that reports {@code UP} is the exact failure this prevents; two
 * copies of this detection would let that reappear one edit later, with the log still saying the
 * reassuring thing.
 *
 * <p>The detection itself is unchanged from what shipped and is the half that always worked:
 * the endpoint's own value, plus every group's, because a group carries its own
 * {@code management.endpoint.health.group.<name>.show-details} which wins over the endpoint value
 * and {@code /actuator/health/readiness} is as anonymous as {@code /actuator/health}.
 */
final class HealthShowDetailsSettings {

    private static final Logger log = LoggerFactory.getLogger(HealthShowDetailsSettings.class);

    static final String PROPERTY = "management.endpoint.health.show-details";
    static final String GROUPS = "management.endpoint.health.group";

    private HealthShowDetailsSettings() {
    }

    /**
     * The property names currently set to {@code always}, in a stable order.
     *
     * <p>Empty means safe. Anything unrecognised is warned about and treated as Boot treats it —
     * as the default {@code when-authorized} — rather than counted as unsafe, so a typo does not
     * take a pod out of rotation.
     */
    static List<String> unsafe(Environment env) {
        Map<String, String> settings = new TreeMap<>();
        settings.put(PROPERTY, env.getProperty(PROPERTY, "when-authorized"));
        groupSettings(env).forEach((group, value) ->
                settings.put(GROUPS + "." + group + ".show-details", value));

        List<String> unsafe = new ArrayList<>();
        settings.forEach((property, raw) -> {
            String value = raw == null ? "" : raw.toLowerCase(Locale.ROOT).trim();
            if ("always".equals(value)) {
                unsafe.add(property);
            } else if (!"when-authorized".equals(value) && !"never".equals(value)) {
                log.warn("Unknown {}={}; expected `when-authorized` or `never`. "
                        + "Spring Boot will treat this as the default `when-authorized`.", property, raw);
            }
        });
        return unsafe;
    }

    /** The one sentence both the log line and the probe detail are built from. */
    static String reason(List<String> unsafe) {
        return unsafe + " set to `always`, which is unsafe with permitAll on /actuator/health and "
                + "its probe groups. Anonymous callers would see every per-indicator JSON detail "
                + "(cluster state, DB pool internals, custom gatewayReadiness breakdown). "
                + "Set each to `when-authorized` (default) or `never`.";
    }

    /** Each group's own show-details, where one is set. Groups without one inherit the endpoint's. */
    private static Map<String, String> groupSettings(Environment env) {
        Map<String, String> result = new TreeMap<>();
        try {
            Binder.get(env)
                    .bind(GROUPS, Bindable.mapOf(String.class, GroupShow.class))
                    .ifBound(groups -> groups.forEach((name, group) -> {
                        if (group.getShowDetails() != null) {
                            result.put(name, group.getShowDetails());
                        }
                    }));
        } catch (RuntimeException e) {
            // Boot binds the same keys to its own properties and fails the context on a malformed
            // one, so nothing is served on the value this could not read.
            log.warn("Could not read health group show-details settings: {}", e.getMessage());
        }
        return result;
    }

    /** The one group field this reads. Bound as a String so an unknown value is reported, not thrown. */
    public static final class GroupShow {
        private String showDetails;

        public String getShowDetails() {
            return showDetails;
        }

        public void setShowDetails(String showDetails) {
            this.showDetails = showDetails;
        }
    }
}

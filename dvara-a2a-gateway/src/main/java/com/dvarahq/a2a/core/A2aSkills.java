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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Finds the skill a hop invokes. The A2A wire, 0.3 and 1.0 alike, has no skill field, so the gateway
 * reads the caller's hints, in this order:
 * <ol>
 *   <li>{@code params.metadata.skill};</li>
 *   <li>{@code params.message.metadata.skill};</li>
 *   <li>{@code params.skill} (the gateway's own hint; never sent on to a 1.0 peer).</li>
 * </ol>
 *
 * <p>A blank value counts as not named. When two hints name <b>different</b> skills, or a hint is not a single
 * string, the skill is {@link A2aSkillResolution#AMBIGUOUS}. Picking the first one let a caller show policy one skill
 * while the peer read another. The same value in several places is one skill.</p>
 */
public final class A2aSkills {

    private A2aSkills() {
    }

    /** The skill a hop names and how it was found. {@code skill} is null unless {@code resolution} is RESOLVED. */
    public record Resolved(String skill, A2aSkillResolution resolution, List<String> named) {
    }

    /** Resolves the skill of a message hop from its internal params. */
    @SuppressWarnings("unchecked")
    public static Resolved resolve(Map<String, Object> params) {
        if (params == null) {
            return new Resolved(null, A2aSkillResolution.ABSENT, List.of());
        }
        List<Object> hints = new ArrayList<>(3);
        hints.add(fromMetadata(params.get("metadata")));
        if (params.get("message") instanceof Map<?, ?> message) {
            hints.add(fromMetadata(((Map<String, Object>) message).get("metadata")));
        }
        hints.add(params.get("skill"));

        List<String> named = new ArrayList<>(3);
        boolean notAString = false;
        for (Object hint : hints) {
            if (hint == null || (hint instanceof String s && s.isBlank())) {
                continue;
            }
            if (!(hint instanceof String s)) {
                notAString = true;
                named.add(String.valueOf(hint));
                continue;
            }
            if (!named.contains(s.strip())) {
                named.add(s.strip());
            }
        }
        if (notAString || named.size() > 1) {
            return new Resolved(null, A2aSkillResolution.AMBIGUOUS, List.copyOf(named));
        }
        if (named.isEmpty()) {
            return new Resolved(null, A2aSkillResolution.ABSENT, List.of());
        }
        return new Resolved(named.get(0), A2aSkillResolution.RESOLVED, List.copyOf(named));
    }

    private static Object fromMetadata(Object metadata) {
        return metadata instanceof Map<?, ?> m ? m.get("skill") : null;
    }
}

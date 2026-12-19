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
package com.dvarahq.gateway.policy;

import com.dvarahq.policy.rule.PolicyRule;

import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.policy.PolicyContext;
import com.dvarahq.policy.dsl.McpArgRuleDsl;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class McpArgRule implements PolicyRule {

    /**
     * The policy context attribute that says the tool's arguments are not known yet: a tool a server offers a model in
     * sampling, checked before the model has called it. A missing argument counts as a match, so this rule would deny
     * every offered tool it names; it does not match then, and is applied when the model calls the tool.
     */
    public static final String ARGUMENTS_NOT_YET_KNOWN = "mcp.args.not_yet_known";

    private final List<CompiledArgConstraint> constraints;

    McpArgRule(List<CompiledArgConstraint> constraints) {
        this.constraints = List.copyOf(constraints);
    }

    public static McpArgRule fromDsl(List<McpArgRuleDsl> rules) {
        List<CompiledArgConstraint> compiled = rules.stream()
                .map(r -> new CompiledArgConstraint(
                        r.getName(),
                        r.getPattern() != null ? Pattern.compile(r.getPattern()) : null,
                        r.getDenylist() != null ? Set.copyOf(r.getDenylist()) : null,
                        r.getAllowlist() != null ? Set.copyOf(r.getAllowlist()) : null))
                .toList();
        return new McpArgRule(compiled);
    }

    @Override
    @SuppressWarnings("unchecked")
    public boolean matches(PolicyContext context, ChatRequest request) {
        if (context.attributes() == null) return false;
        if (context.attributes().get("mcp.server_id") == null) return false;
        if (Boolean.TRUE.equals(context.attributes().get(ARGUMENTS_NOT_YET_KNOWN))) return false;

        Map<String, Object> args = null;
        if (request.getMetadata() != null) {
            Object argsObj = request.getMetadata().get("mcp.args");
            if (argsObj instanceof Map<?, ?>) {
                args = (Map<String, Object>) argsObj;
            }
        }

        for (CompiledArgConstraint constraint : constraints) {
            String value = null;
            if (args != null && args.get(constraint.name()) != null) {
                value = args.get(constraint.name()).toString();
            }

            if (value == null) {
                // Missing arg → deny (constraint cannot be satisfied)
                return true;
            }

            if (constraint.pattern() != null && !constraint.pattern().matcher(value).matches()) {
                return true;
            }

            if (constraint.denylist() != null && constraint.denylist().contains(value)) {
                return true;
            }

            if (constraint.allowlist() != null && !constraint.allowlist().contains(value)) {
                return true;
            }
        }

        return false;
    }

    record CompiledArgConstraint(String name, Pattern pattern, Set<String> denylist, Set<String> allowlist) {
    }
}
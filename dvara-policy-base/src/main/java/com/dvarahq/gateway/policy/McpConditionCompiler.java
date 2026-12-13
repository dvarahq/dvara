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

import com.dvarahq.policy.ConditionCompiler;
import com.dvarahq.policy.dsl.ConditionDsl;
import com.dvarahq.policy.dsl.RuleDsl;
import com.dvarahq.policy.rule.PolicyRule;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The MCP policy conditions: {@code mcp_server} and {@code mcp_tool} allow and deny lists, and {@code mcp_arg}, the
 * rules on a tool call's arguments.
 *
 * <p>Registered on its own by {@link McpPolicyConditionsAutoConfiguration} when nothing else compiles conditions. A
 * compiler that adds more conditions can hold one and call it, so the MCP conditions are compiled once.
 */
public class McpConditionCompiler implements ConditionCompiler {

    /** The conditions this compiler claims. */
    public static final Set<String> CONDITIONS = Set.of("mcp_server", "mcp_tool", "mcp_arg");

    @Override
    public Set<String> supportedConditions() {
        return CONDITIONS;
    }

    @Override
    public List<PolicyRule> compile(ConditionDsl conditions, RuleDsl rule) {
        List<PolicyRule> matchers = new ArrayList<>();
        if (conditions.getMcpServer() != null) {
            var mcp = conditions.getMcpServer();
            if (mcp.getDenylist() != null && !mcp.getDenylist().isEmpty()) {
                matchers.add(new McpServerDenylistRule(new HashSet<>(mcp.getDenylist())));
            }
            if (mcp.getAllowlist() != null && !mcp.getAllowlist().isEmpty()) {
                matchers.add(new McpServerAllowlistRule(new HashSet<>(mcp.getAllowlist())));
            }
        }
        if (conditions.getMcpTool() != null) {
            var mcp = conditions.getMcpTool();
            if (mcp.getDenylist() != null && !mcp.getDenylist().isEmpty()) {
                matchers.add(new McpToolDenylistRule(new HashSet<>(mcp.getDenylist())));
            }
            if (mcp.getAllowlist() != null && !mcp.getAllowlist().isEmpty()) {
                matchers.add(new McpToolAllowlistRule(new HashSet<>(mcp.getAllowlist())));
            }
        }
        if (conditions.getMcpArg() != null && conditions.getMcpArg().getRules() != null
                && !conditions.getMcpArg().getRules().isEmpty()) {
            matchers.add(McpArgRule.fromDsl(conditions.getMcpArg().getRules()));
        }
        return matchers;
    }
}

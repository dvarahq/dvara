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
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * Makes the MCP policy conditions available to the policy compiler.
 *
 * <p>It backs off when the application has another {@link ConditionCompiler}: such a compiler is expected to cover
 * these conditions itself, through a {@link McpConditionCompiler} it holds, so no rule is compiled twice. A policy
 * that uses a condition no compiler claims is refused when it is loaded, with the condition named.
 */
@AutoConfiguration
public class McpPolicyConditionsAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(ConditionCompiler.class)
    public ConditionCompiler mcpConditionCompiler() {
        return new McpConditionCompiler();
    }
}

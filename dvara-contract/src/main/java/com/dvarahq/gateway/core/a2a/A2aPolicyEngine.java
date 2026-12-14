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
package com.dvarahq.gateway.core.a2a;

/**
 * Evaluates A2A-native policy for a single hop — may the source agent invoke the
 * requested skill on the target agent? Distinct from the LLM/MCP {@code PolicyEngine}:
 * the A2A plane owns its own rules (a separate {@code a2a_policies} table) so its
 * governance can diverge freely.
 *
 * <p>Default: allow (no-op engine). Licensed override: full A2A DSL evaluation.</p>
 */
public interface A2aPolicyEngine {

    A2aPolicyDecision evaluate(A2aRequest request);

    /**
     * Reload the active A2A policy set from the backing store. Called by the config
     * refresher when the {@code a2a_policies} version counter advances. Default no-op
     * for the stateless engine.
     */
    default void reload() {
    }
}
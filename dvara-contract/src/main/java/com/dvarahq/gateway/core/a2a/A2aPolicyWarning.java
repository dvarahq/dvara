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
 * A non-blocking warning produced by A2A per-hop policy evaluation (e.g. a
 * soft-advisory "warn but allow" rule). The A2A-native analogue of
 * {@code PolicyWarning} — the A2A plane owns its own policy types and reuses none
 * of the LLM/MCP ones.
 *
 * @param type      warning type (e.g. "WARN_SOURCE")
 * @param message   human-readable warning message
 * @param policyId  the A2A policy that produced this warning
 * @param ruleId    the rule within the policy
 */
public record A2aPolicyWarning(String type, String message, String policyId, String ruleId) {
}
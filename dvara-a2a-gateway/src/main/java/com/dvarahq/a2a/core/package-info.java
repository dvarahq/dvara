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
/**
 * A2A (Agent-to-Agent) governance plane proxy core — the filter chain, chain
 * assembly, and auto-configuration for governing a single hop (agent A → agent B).
 *
 * <p>Mirrors {@code com.dvarahq.mcp.core} but is a <b>fully independent plane</b>:
 * it reuses none of the MCP governance engines. The A2A domain types and engine
 * interfaces live in {@code com.dvarahq.gateway.core.a2a} (dvara-gateway-core); this module adds
 * the runnable chain wiring. It needs no licence .</p>
 */
package com.dvarahq.a2a.core;

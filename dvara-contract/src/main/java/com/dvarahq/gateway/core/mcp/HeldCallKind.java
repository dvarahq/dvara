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
package com.dvarahq.gateway.core.mcp;

/**
 * what a row of the shared approval queue ({@code mcp_approvals}) holds. An MCP tool call, or a model call a
 * policy rule held for a person's approval. Both are decided on the same Approvals pages, by the same roles, and park
 * the same way when nobody decides in time.
 */
public final class HeldCallKind {

    /** An MCP tool call. Older rows carry no kind and are tool calls too. */
    public static final String TOOL_CALL = "tool_call";

    /** A chat, messages, responses or completions call a {@code REQUIRE_APPROVAL} policy rule held. */
    public static final String CHAT = "chat";

    private HeldCallKind() {
    }
}

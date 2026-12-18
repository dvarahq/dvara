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

public interface McpFilter {

    McpResponse filter(McpRequest request, McpFilterChain chain);

    default int order() {
        return 0;
    }

    /**
     * Whether this filter also checks a tool call that a model asked for while answering a server's sampling
     * request. Such a call is never sent by the gateway (the server runs it), so it passes only the filters that
     * say yes here, with {@link McpRequest#getSampledToolCheck()} set to {@link McpRequest#SAMPLED_TOOL_CALL}, and
     * stops before anything that would reach a server. A filter that says yes must refuse, rewrite the arguments
     * or pass the call on; it must not hold it for later or send it anywhere. False by default.
     */
    default boolean checksSampledToolCalls() {
        return false;
    }

    /**
     * Whether this filter also checks a tool that a server offers a model in a sampling request, before any model
     * call: is it a tool of that server which the caller may call. There are no arguments yet, so only a check
     * that needs none says yes. Such a check has {@link McpRequest#getSampledToolCheck()} set to
     * {@link McpRequest#SAMPLED_TOOL_OFFER}. False by default.
     */
    default boolean checksSampledToolOffers() {
        return false;
    }
}
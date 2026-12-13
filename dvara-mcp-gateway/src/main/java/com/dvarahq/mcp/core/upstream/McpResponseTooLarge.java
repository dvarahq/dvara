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
package com.dvarahq.mcp.core.upstream;

import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.net.ResponseLimitInterceptor;
import com.dvarahq.gateway.core.net.ResponseLimitResolver;
import com.dvarahq.gateway.core.net.ResponseLimits;
import com.dvarahq.gateway.core.net.ResponseTooLargeException;
import org.springframework.web.client.RestClient;

import java.util.Map;

/**
 * The refusal of an MCP server's answer that is larger than the plane's response limit.
 *
 * <p>502, because the server failed the call, with {@value #CODE}. The call is not retried: the same call would get
 * the same answer. The routing filter records it as a DENY, so the call's audit event and tool-call row carry the
 * gateway's decision.</p>
 */
public final class McpResponseTooLarge {

    public static final String CODE = "MCP_RESPONSE_TOO_LARGE";

    private McpResponseTooLarge() {
    }

    public static McpResponse response(ResponseTooLargeException refused, long latencyMs) {
        String message = "The MCP server's " + (refused.streamed() ? "streamed answer" : "answer")
                + " was larger than the gateway's limit of " + refused.limitBytes() + " bytes, so it was refused.";
        return McpResponse.builder()
                .httpStatus(502)
                .body(Map.of("error", Map.of("message", message, "type", "mcp_error",
                        "code", CODE.toLowerCase(java.util.Locale.ROOT))))
                .latencyMs(latencyMs)
                .responseBytes(0)
                .errorCode(CODE)
                .errorMessage(message)
                .build();
    }

    /** A client that holds every answer to the limits a call names, or to the fleet limits when it names none. */
    static RestClient limited(RestClient client, ResponseLimitResolver limits) {
        return client.mutate().requestInterceptor(new ResponseLimitInterceptor(limits.fleet())).build();
    }

    /** The resolver for a caller that was given none: the default limits, the same for every workspace. */
    static ResponseLimitResolver orDefaults(ResponseLimitResolver limits) {
        return limits != null ? limits : ResponseLimitResolver.fleetOnly(ResponseLimits.MCP_DEFAULTS);
    }
}

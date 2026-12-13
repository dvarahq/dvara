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

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class McpResponse {

    private int httpStatus;
    private Map<String, Object> body;
    private long latencyMs;
    private String errorCode;
    private String errorMessage;

    /**
     * {@code errorMessage} quotes what the call carried: text the server wrote, a URL built from the arguments, or
     * schema checker sentences that can quote the result. The caller still gets the message. The audit
     * record keeps the error code and never this message, because the MCP plane stores no tool payload
     * (docs/adr/MCP-AUDIT-KEEPS-NO-PAYLOAD.md).
     */
    private boolean errorMessageQuotesContent;
    private int responseBytes;
    private boolean piiInResponse;

    /**
     * HTTP headers the REST surface adds to this response, e.g. an RFC 6750 {@code WWW-Authenticate}
     * challenge on a 401. Null when there are none.
     */
    private Map<String, String> headers;

    /**
     * The {@code ttlMs} an MCP {@code 2026-07-28} server put on this result: {@code null} when it sent none,
     * as a server on a handshake revision or a REST server never does. A negative value is kept as {@code 0}, as the
     * specification tells a client to treat it. The gateway uses it only to bound the hint it gives its own caller,
     * never to decide how long it keeps anything.
     */
    private Long upstreamTtlMs;

    /** The {@code cacheScope} the server put on this result, as sent, or {@code null}. Recorded, never passed on. */
    private String upstreamCacheScope;
}
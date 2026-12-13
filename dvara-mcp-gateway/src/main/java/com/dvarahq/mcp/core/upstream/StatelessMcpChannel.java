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

import java.io.IOException;
import java.util.Map;

/**
 * One way to send an MCP {@code 2026-07-28} request to an upstream server and wait for its answer: one POST
 * over Streamable HTTP ({@link StatelessMcpClient}), or one line to a STDIO server's process
 * ({@link StatelessStdioClient}). The connector takes the same path for both, so a revision choice, MRTR, Tasks,
 * extensions, caching hints and progress work on either.
 */
interface StatelessMcpChannel {

    /**
     * Sends one request and waits, at most the channel's timeout, for its answer.
     *
     * @param version            the revision the request is on
     * @param method             the JSON-RPC method
     * @param params             the request's params; any {@code _meta} in it is replaced by the client's own
     * @param clientCapabilities the capabilities declared for this request
     * @param credential         sent as a bearer token over HTTP; a STDIO server has no header layer and gets none
     * @param extraHeaders       {@code Mcp-Param-*} headers, already encoded; HTTP only
     * @param progress           the progress asked for, or {@code null}
     */
    StatelessMcpClient.Answer send(String version, String method, Map<String, Object> params,
                                   Map<String, Object> clientCapabilities, String credential,
                                   Map<String, String> extraHeaders, StatelessMcpClient.Progress progress)
            throws IOException;
}

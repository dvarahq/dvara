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

import com.dvarahq.gateway.core.aws.AwsClockSkew;
import com.dvarahq.gateway.core.aws.AwsGatewayCredentials;
import com.dvarahq.gateway.core.aws.UpstreamSigV4Access;
import com.dvarahq.gateway.core.aws.UpstreamSigV4Signer;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpUpstreamAuthRules;

import java.util.ArrayList;
import java.util.List;

/**
 * The AWS SigV4 signing of an MCP server behind IAM, for a tool call and for the tool sync alike.
 *
 * <p>The access key is the server's stored credential (resolved like any other: only a credential the server's
 * workspace owns), or the gateway's own AWS identity when the server says so and an operator allows it. The resolved
 * credential is what the call carries, so its fingerprint is the evidence of a rotation. Every HTTP request of the
 * call is then signed by the transport, last, over the body as sent: Streamable HTTP POSTs and GETs, legacy SSE GETs
 * and POSTs, 2026-07-28 calls, the REST and REST bridge connectors and the tool sync. Any failure refuses the call;
 * nothing is sent unsigned and no other credential is sent in its place.
 */
public final class McpUpstreamSigV4 {

    /** The error code of a call refused because it could not be signed. */
    public static final String FAILED_CODE = "MCP_UPSTREAM_SIGV4_FAILED";

    private McpUpstreamSigV4() {
    }

    /** Whether this server's requests are signed with SigV4. */
    public static boolean applies(McpServer server) {
        return server != null && server.getUpstreamAuth() != null && server.getUpstreamAuth().hasSigV4();
    }

    /**
     * The credentials for a call.
     *
     * @param stored  the resolved value of the server's credential reference, or null
     * @param gateway the gateway's own identity; null refuses a server set to sign with it
     */
    public static UpstreamSigV4Access.Outcome prepare(McpServer server, String stored, AwsGatewayCredentials gateway) {
        List<String> problems = new ArrayList<>(McpUpstreamAuthRules.problems(server.getUpstreamAuth(),
                server.getAuthMode(), true));
        String conflict = McpUpstreamAuthRules.sigv4Conflict(server.getUpstreamAuth(), server.getCredentialRef(),
                server.getTransport());
        if (conflict != null) {
            problems.add(conflict);
        }
        if (!problems.isEmpty()) {
            return new UpstreamSigV4Access.Refused("sigv4_invalid_settings", "The SigV4 settings of MCP server '"
                    + server.getServerId() + "' are not valid: " + String.join(" ", problems));
        }
        return UpstreamSigV4Access.resolve(server.getUpstreamAuth().getSigv4(), stored, gateway,
                "MCP server '" + server.getServerId() + "'");
    }

    /**
     * The signer for a call or session of a SigV4 server, from the credential {@link #prepare} produced; null for a
     * server that does not sign.
     *
     * @throws IllegalStateException when the server signs and the credential cannot sign, so nothing is sent unsigned
     */
    public static UpstreamSigV4Signer signer(McpServer server, String credential, AwsClockSkew clock) {
        if (!applies(server)) {
            return null;
        }
        UpstreamSigV4Signer signer = UpstreamSigV4Access.signer(server.getUpstreamAuth().getSigv4(), credential, clock);
        if (signer == null) {
            throw new IllegalStateException(FAILED_CODE + ": the request to MCP server '" + server.getServerId()
                    + "' cannot be signed with SigV4");
        }
        return signer;
    }
}

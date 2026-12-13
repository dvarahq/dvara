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
package com.dvarahq.gateway.core.aws;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * How the gateway signs its requests to an MCP server or an A2A agent behind AWS IAM: AWS Signature Version 4
 * for one region and one service, such as {@code bedrock-agentcore}, {@code execute-api} or {@code lambda}.
 *
 * <p>Holds no secret. With {@link Source#STORED} the server's or agent's own credential reference names an encrypted
 * credential holding the access key (see {@link AwsSigV4Signer.Credentials#parse}). With {@link Source#GATEWAY} the
 * gateway signs with its own AWS identity ({@code AwsGatewayCredentials}, on the gateway side), which an
 * operator must switch on and only a platform role can choose. The rules are in {@link UpstreamSigV4Rules}.
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class UpstreamSigV4 {

    /** Where the AWS credentials come from. */
    public enum Source {
        /** The server's or agent's credential reference: an access key id, a secret and an optional session token. */
        STORED,
        /**
         * The gateway's own AWS identity: environment variables, IRSA web identity, container credentials or the EC2
         * instance profile. Off unless {@code dvara.upstream-sigv4.gateway-credentials.enabled} is true.
         */
        GATEWAY
    }

    /** The AWS region the upstream is in, such as {@code us-east-1}. */
    private String region;

    /** The service name the upstream signs for, such as {@code bedrock-agentcore} or {@code execute-api}. */
    private String service;

    /** Where the credentials come from. Null is {@link Source#STORED}. */
    private Source credentials;

    /** Whether nothing is set, which is the same as no signing. */
    @JsonIgnore
    public boolean isEmpty() {
        return blank(region) && blank(service) && credentials == null;
    }

    /** The source in force: {@link Source#STORED} when none is set. */
    @JsonIgnore
    public Source effectiveCredentials() {
        return credentials != null ? credentials : Source.STORED;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}

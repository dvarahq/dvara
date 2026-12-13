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

import java.util.List;

/**
 * Works out the AWS credentials an MCP server or A2A agent signs with for one call, the same way on both
 * planes, before anything is sent. Any failure refuses the call: there is no unsigned request, and no other credential
 * is sent in its place.
 */
public final class UpstreamSigV4Access {

    /** The credential source a record names for the gateway's own identity. */
    public static final String GATEWAY_SOURCE = "aws_gateway_credentials";

    /** The credential source a record names for a stored access key. */
    public static final String STORED_SOURCE = "aws_stored_credentials";

    private UpstreamSigV4Access() {
    }

    /** The outcome of {@link #resolve}. */
    public sealed interface Outcome permits Ready, Refused {
    }

    /**
     * Credentials to sign with.
     *
     * @param credential the credentials as one string ({@code ACCESS_KEY_ID:SECRET[:TOKEN]} for the gateway's own,
     *                   the stored value otherwise), carried as the call's resolved credential so its fingerprint is
     *                   the evidence of a rotation. Never logged.
     */
    public record Ready(AwsSigV4Signer.Credentials credentials, String credential, String source) implements Outcome {
        @Override
        public String toString() {
            return "Ready[source=" + source + ", accessKeyId=" + credentials.accessKeyId() + "]";
        }
    }

    /**
     * No credentials; the call is refused (502: only an administrator can fix it).
     *
     * @param reason a short, stable reason for the audit record, starting {@code sigv4_}
     */
    public record Refused(String reason, String message) implements Outcome {
    }

    /**
     * @param setting      the server's or agent's setting
     * @param stored       the resolved value of its credential reference, or null when there is none or it did not
     *                     resolve
     * @param gateway      the gateway's own identity; null refuses the GATEWAY source
     * @param what         names the server or agent in a message, such as {@code MCP server 'tickets'}
     */
    public static Outcome resolve(UpstreamSigV4 setting, String stored, AwsGatewayCredentials gateway, String what) {
        List<String> problems = UpstreamSigV4Rules.problems(setting);
        if (setting == null || setting.isEmpty() || !problems.isEmpty()) {
            return new Refused("sigv4_invalid_settings", "The SigV4 settings of " + what + " are not valid: "
                    + String.join(" ", problems));
        }
        if (setting.effectiveCredentials() == UpstreamSigV4.Source.GATEWAY) {
            if (gateway == null) {
                return new Refused("sigv4_gateway_credentials_disabled", what + " signs with the gateway's own AWS "
                        + "identity, and this gateway has none");
            }
            try {
                AwsGatewayCredentials.Found found = gateway.get();
                AwsSigV4Signer.Credentials c = found.credentials();
                return new Ready(c, c.accessKeyId() + ":" + c.secretAccessKey()
                        + (c.sessionToken() != null ? ":" + c.sessionToken() : ""), GATEWAY_SOURCE);
            } catch (AwsGatewayCredentials.Unavailable e) {
                return new Refused("sigv4_gateway_credentials_" + e.reason(), what + " signs with the gateway's own "
                        + "AWS identity, which is not available: " + e.getMessage());
            }
        }
        if (stored == null || stored.isBlank()) {
            return new Refused("sigv4_credential_unresolved", "The AWS credentials of " + what
                    + " could not be resolved");
        }
        AwsSigV4Signer.Credentials parsed = AwsSigV4Signer.Credentials.parse(stored);
        if (parsed == null) {
            return new Refused("sigv4_credential_invalid", "The stored credential of " + what + " is not an AWS "
                    + "access key: it needs an access key id and a secret access key");
        }
        return new Ready(parsed, stored, STORED_SOURCE);
    }

    /**
     * The signer for a call or session whose credential {@link #resolve} produced, or null when the setting or the
     * credential cannot sign (the caller then refuses, it never sends unsigned).
     */
    public static UpstreamSigV4Signer signer(UpstreamSigV4 setting, String credential, AwsClockSkew clock) {
        if (setting == null || setting.isEmpty() || !UpstreamSigV4Rules.problems(setting).isEmpty()) {
            return null;
        }
        AwsSigV4Signer.Credentials parsed = AwsSigV4Signer.Credentials.parse(credential);
        return parsed == null ? null : new UpstreamSigV4Signer(setting, parsed, clock);
    }
}

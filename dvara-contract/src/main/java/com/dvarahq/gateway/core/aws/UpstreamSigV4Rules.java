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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The rules for an {@link UpstreamSigV4} setting, in one place so the control plane (on save and on import) and the
 * gateway (before each call) apply the same ones.
 */
public final class UpstreamSigV4Rules {

    /** An AWS region name: {@code us-east-1}, {@code eu-central-1}, {@code us-gov-west-1}, {@code cn-north-1}. */
    private static final Pattern REGION = Pattern.compile("[a-z]{2}(-[a-z0-9]+){1,3}-[0-9]{1,2}");

    /** A signing service name: {@code bedrock-agentcore}, {@code execute-api}, {@code lambda}. */
    private static final Pattern SERVICE = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");

    private UpstreamSigV4Rules() {
    }

    /**
     * Checks a setting.
     *
     * @param sigv4 the setting; null or empty passes
     * @return every problem found, in plain words; empty when there are none
     */
    public static List<String> problems(UpstreamSigV4 sigv4) {
        List<String> problems = new ArrayList<>();
        if (sigv4 == null || sigv4.isEmpty()) {
            return problems;
        }
        if (sigv4.getRegion() == null || !REGION.matcher(sigv4.getRegion().trim()).matches()) {
            problems.add("SigV4 needs the AWS region the upstream is in, such as us-east-1.");
        }
        if (sigv4.getService() == null || !SERVICE.matcher(sigv4.getService().trim()).matches()) {
            problems.add("SigV4 needs the service name the upstream signs for, in lower case, such as "
                    + "bedrock-agentcore or execute-api.");
        }
        return problems;
    }

    /**
     * Why the setting and the server's or agent's credential reference do not fit together, or null. A STORED setting
     * needs the reference that names the access key; a GATEWAY one signs with the gateway's identity and has none, so
     * there is never a stored key sent in its place.
     */
    public static String credentialProblem(UpstreamSigV4 sigv4, String credentialRef) {
        if (sigv4 == null || sigv4.isEmpty()) {
            return null;
        }
        boolean hasRef = credentialRef != null && !credentialRef.isBlank();
        if (sigv4.effectiveCredentials() == UpstreamSigV4.Source.STORED && !hasRef) {
            return "SigV4 with stored credentials needs a credential reference naming the AWS access key.";
        }
        if (sigv4.effectiveCredentials() == UpstreamSigV4.Source.GATEWAY && hasRef) {
            return "SigV4 with the gateway's own AWS identity takes no credential reference. Clear it, or choose "
                    + "stored credentials.";
        }
        return null;
    }

    /**
     * Why a workspace-role user cannot save this setting, or null: only a platform role can let a workspace's server
     * or agent sign with the gateway's own AWS identity.
     */
    public static String workspaceRoleProblem(UpstreamSigV4 sigv4) {
        if (sigv4 != null && !sigv4.isEmpty() && sigv4.effectiveCredentials() == UpstreamSigV4.Source.GATEWAY) {
            return "Only a platform administrator can let a server or agent sign with the gateway's own AWS identity. "
                    + "Use stored credentials.";
        }
        return null;
    }

    /** The setting with its region and service trimmed and in lower case, ready to store. Null stays null. */
    public static UpstreamSigV4 normalized(UpstreamSigV4 sigv4) {
        if (sigv4 == null || sigv4.isEmpty()) {
            return null;
        }
        return sigv4.toBuilder()
                .region(sigv4.getRegion() == null ? null : sigv4.getRegion().trim().toLowerCase(Locale.ROOT))
                .service(sigv4.getService() == null ? null : sigv4.getService().trim().toLowerCase(Locale.ROOT))
                .build();
    }
}

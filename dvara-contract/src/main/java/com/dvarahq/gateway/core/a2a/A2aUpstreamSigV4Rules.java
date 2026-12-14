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
package com.dvarahq.gateway.core.a2a;

import com.dvarahq.gateway.core.aws.UpstreamSigV4;
import com.dvarahq.gateway.core.aws.UpstreamSigV4Rules;

import java.util.ArrayList;
import java.util.List;

/**
 * The rules for an A2A agent whose requests are signed with AWS SigV4, the same on the agent pages, on import
 * and before each hop.
 */
public final class A2aUpstreamSigV4Rules {

    private A2aUpstreamSigV4Rules() {
    }

    /** Every problem with the agent's SigV4 setting, in plain words; empty when there are none. */
    public static List<String> problems(A2aAgent agent) {
        List<String> problems = new ArrayList<>();
        UpstreamSigV4 sigv4 = agent.getUpstreamSigV4();
        boolean set = sigv4 != null && !sigv4.isEmpty();
        if (!agent.usesUpstreamSigV4()) {
            if (set) {
                problems.add("SigV4 settings are for an AWS_SIGV4 agent.");
            }
            return problems;
        }
        if (!set) {
            problems.add("An AWS_SIGV4 agent needs the AWS region and service its requests are signed for.");
            return problems;
        }
        if (agent.getAuthMode() == A2aAuthMode.DELEGATED) {
            problems.add("SigV4 signs with AWS credentials the gateway holds; a DELEGATED agent forwards the caller's "
                    + "token instead. Use STORED.");
        }
        if (agent.getUpstreamOAuth() != null && !agent.getUpstreamOAuth().isEmpty()) {
            problems.add("An agent signs with SigV4 or obtains an OAuth token, not both.");
        }
        problems.addAll(UpstreamSigV4Rules.problems(sigv4));
        String credential = UpstreamSigV4Rules.credentialProblem(sigv4, agent.getCredentialRef());
        if (credential != null) {
            problems.add(credential);
        }
        return problems;
    }

    /** {@link #problems}, as one exception for a form or an import. */
    public static void validate(A2aAgent agent) {
        List<String> problems = problems(agent);
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException(String.join(" ", problems));
        }
    }
}

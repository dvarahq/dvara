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

import java.util.Locale;

/**
 * The security scheme DVARA uses to authenticate to a peer A2A agent — the five
 * schemes the A2A protocol's Agent Card can declare, and AWS SigV4 for a peer behind
 * AWS IAM. The terminal upstream connector dispatches on this; the registry
 * just stores it.
 */
public enum A2aAuthScheme {

    /** API key in a header (scheme {@code apiKey}). */
    API_KEY,
    /** HTTP bearer / basic (scheme {@code http}). */
    HTTP,
    /** OAuth 2.0 (scheme {@code oauth2}). */
    OAUTH2,
    /** OpenID Connect (scheme {@code openIdConnect}). */
    OPENID_CONNECT,
    /** Mutual TLS (scheme {@code mutualTLS}). */
    MUTUAL_TLS,
    /**
     * AWS Signature Version 4: every request is signed for the agent's region and service
     * ({@link A2aAgent#getUpstreamSigV4()}). Not a scheme an Agent Card can declare: a peer behind AWS IAM
     * (Bedrock AgentCore Runtime, API Gateway with IAM auth, a Lambda function URL) is reached this way.
     */
    AWS_SIGV4;

    /** Case-insensitive parse; null / unknown → {@link #API_KEY} (the simplest default). */
    public static A2aAuthScheme fromString(String value) {
        if (value == null) {
            return API_KEY;
        }
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return API_KEY;
        }
    }
}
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

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Signs the requests to one MCP server or A2A agent: its region, its service and the credentials resolved for
 * this call or session. Built per call or per session; holds the secret only in memory and never prints it.
 *
 * <p><b>What is signed.</b> {@code host}, {@code x-amz-date}, {@code x-amz-security-token} with temporary credentials,
 * {@code content-type} when the request has one, any other {@code x-amz-*} header, and the SHA-256 of the body as sent.
 * Other headers (trace context, MCP session and protocol headers, the server's extra headers) travel unsigned, which
 * AWS accepts: what adds them, and in what order, then does not matter, and nothing on the way can break a signature by
 * adding one. Any {@code Authorization} header already on the request is replaced.
 */
public final class UpstreamSigV4Signer {

    /**
     * The {@code RestClient} request attribute carrying the signer for one call; see {@code UpstreamSigV4Interceptor}.
     */
    public static final String ATTRIBUTE = UpstreamSigV4Signer.class.getName();

    private final String region;
    private final String service;
    private final AwsSigV4Signer.Credentials credentials;
    private final AwsClockSkew clock;

    public UpstreamSigV4Signer(UpstreamSigV4 setting, AwsSigV4Signer.Credentials credentials, AwsClockSkew clock) {
        this.region = setting.getRegion().trim().toLowerCase(Locale.ROOT);
        this.service = setting.getService().trim().toLowerCase(Locale.ROOT);
        this.credentials = credentials;
        this.clock = clock != null ? clock : new AwsClockSkew();
    }

    /**
     * The headers to set on a request: {@code X-Amz-Date}, {@code X-Amz-Security-Token} with temporary credentials,
     * and {@code Authorization}.
     *
     * @param headers the request's headers as they will be sent, names in any case
     * @param body    the body exactly as it will be sent; null is none
     */
    public Map<String, String> sign(String method, URI uri, List<Map.Entry<String, String>> headers, byte[] body) {
        String host = AwsSigV4Signer.hostHeader(uri);
        AwsSigV4Signer.Request request = new AwsSigV4Signer.Request(method, uri.getRawPath(), uri.getRawQuery(), host,
                headers, body);
        return AwsSigV4Signer.sign(request, credentials, region, service, clock.now(uri.getHost()), true,
                UpstreamSigV4Signer::signed, false).headers();
    }

    /** Reads an answer's status and {@code Date}, for the clock skew of that host. */
    public void observe(URI uri, int status, String dateHeader) {
        clock.observe(uri.getHost(), status, dateHeader);
    }

    /** The access key id in use: not a secret, and what an AWS key report names. */
    public String accessKeyId() {
        return credentials.accessKeyId();
    }

    static boolean signed(String lowerCaseName) {
        return lowerCaseName.equals("content-type") || lowerCaseName.startsWith("x-amz-");
    }

    @Override
    public String toString() {
        return "UpstreamSigV4Signer[region=" + region + ", service=" + service + ", accessKeyId="
                + credentials.accessKeyId() + "]";
    }
}

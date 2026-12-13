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
package com.dvarahq.gateway.core.net;

import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;

import java.net.http.HttpClient;
import java.time.Duration;

/**
 * An HTTP request factory that never follows a redirect, for every client that calls a
 * caller-supplied URL: MCP servers, REST bridges, health checks, tool sync and A2A peers.
 *
 * <p>{@link EgressUrlValidator} checks such a URL only when it is registered. The clients that
 * later called it followed redirects, so a registered URL could answer 302 with an address the
 * validator refuses (a metadata service, an internal endpoint) and the gateway went there, returning
 * the body to the caller. A 3xx now comes back to the caller as the response it is.
 */
public final class NoRedirects {

    private NoRedirects() {
    }

    public static ClientHttpRequestFactory requestFactory() {
        return requestFactory(null, null);
    }

    /** @param connectTimeout null for the JDK default; @param readTimeout null for none */
    public static ClientHttpRequestFactory requestFactory(Duration connectTimeout, Duration readTimeout) {
        HttpClient.Builder client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER);
        if (connectTimeout != null) {
            client.connectTimeout(connectTimeout);
        }
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(client.build());
        if (readTimeout != null) {
            factory.setReadTimeout(readTimeout);
        }
        return factory;
    }
}

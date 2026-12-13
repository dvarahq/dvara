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

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Signs a {@code RestClient} call to an MCP server or A2A agent that uses SigV4. The call carries its signer
 * in the request attribute {@link UpstreamSigV4Signer#ATTRIBUTE}; a call without one passes untouched, so one client
 * serves signed and unsigned upstreams alike.
 *
 * <p>It signs the body exactly as written, after the message converter set the content type. The answer's status and
 * {@code Date} feed the clock skew of that host.
 */
public class UpstreamSigV4Interceptor implements ClientHttpRequestInterceptor {

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        if (!(request.getAttributes().get(UpstreamSigV4Signer.ATTRIBUTE) instanceof UpstreamSigV4Signer signer)) {
            return execution.execute(request, body);
        }
        HttpHeaders headers = request.getHeaders();
        headers.remove(HttpHeaders.AUTHORIZATION);
        List<Map.Entry<String, String>> current = new ArrayList<>();
        headers.forEach((name, values) -> values.forEach(v -> current.add(Map.entry(name, v))));
        signer.sign(request.getMethod().name(), request.getURI(), current, body).forEach(headers::set);
        ClientHttpResponse response = execution.execute(request, body);
        signer.observe(request.getURI(), response.getStatusCode().value(), response.getHeaders().getFirst("Date"));
        return response;
    }
}

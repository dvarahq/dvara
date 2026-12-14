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
package com.dvarahq.a2a.core;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The A2A protocol versions the gateway serves, prefix {@code a2a.protocol}. See {@link A2aProtocolVersions}.
 */
@ConfigurationProperties(prefix = "a2a.protocol")
public class A2aProtocolProperties {

    /**
     * Serve A2A 1.0 requests as well as 0.3, and choose 1.0 for a peer whose card offers it first. On by default since
     * the 1.0 method names and data model landed: a 1.0 request is read with 1.0 rules into the one
     * form the gateway governs. Turn it off to serve 0.3 only: a 1.0 request is then refused with
     * {@code VersionNotSupportedError} naming 0.3, and every peer is called at 0.3.
     */
    private boolean serveV1 = true;

    /**
     * The HTTP status of a JSON-RPC error on {@code /a2a}: {@code ok} (the default) answers it with 200, as the
     * reference SDK's server does, so an SDK client reads the error; {@code refusal} answers it with the refusal's own
     * status (403, 401, 429, ...). See {@link A2aRpcErrorStatus}.
     */
    private A2aRpcErrorStatus.Mode jsonRpcErrorStatus = A2aRpcErrorStatus.Mode.OK;

    public A2aRpcErrorStatus.Mode getJsonRpcErrorStatus() {
        return jsonRpcErrorStatus;
    }

    public void setJsonRpcErrorStatus(A2aRpcErrorStatus.Mode jsonRpcErrorStatus) {
        this.jsonRpcErrorStatus = jsonRpcErrorStatus;
    }

    public boolean isServeV1() {
        return serveV1;
    }

    public void setServeV1(boolean serveV1) {
        this.serveV1 = serveV1;
    }
}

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

/**
 * The gateway's own enrolment certificate and key, issued by the control plane's CA (subject
 * {@code CN=gateway:<scope>}), as a client certificate the gateway shows to an AgentRun runtime on an A2A hop. A
 * runtime set to accept calls only through a gateway trusts that certificate.
 *
 * <p>Registered by the config bundle module when the gateway enrols. Read on every hop, so a renewed certificate is
 * shown on the next hop without a restart.
 */
@FunctionalInterface
public interface GatewayClientIdentity {

    /** The current enrolment certificate and key; null while the gateway is not enrolled. */
    ClientCertificate current();
}

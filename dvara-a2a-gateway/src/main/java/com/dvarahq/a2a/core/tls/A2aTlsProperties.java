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
package com.dvarahq.a2a.core.tls;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * TLS for the gateway's connections to A2A peers, prefix {@code a2a.tls}.
 *
 * <p>A peer must be {@code https://}. Its certificate was checked against the JVM trust store only, so a peer
 * with a certificate from a private CA failed every hop unless the operator added that CA to the JVM trust store,
 * which trusts it for every outbound connection. An agent can now name its own trust store, read from a file mounted
 * on the gateway (never a control-plane field), used only for connections to that agent. Certificate and host-name
 * checks stay on for every agent.
 */
@ConfigurationProperties(prefix = "a2a.tls")
public class A2aTlsProperties {

    /**
     * The lowest TLS version the gateway offers an A2A peer: {@code TLSv1.3} (the default, as on the LLM plane) or
     * {@code TLSv1.2}. A peer that offers only a lower version is refused.
     */
    private String minVersion = "TLSv1.3";

    /** Per-agent trust, keyed by the agent id as registered. */
    private Map<String, AgentTrust> agents = new LinkedHashMap<>();

    public String getMinVersion() {
        return minVersion;
    }

    public void setMinVersion(String minVersion) {
        this.minVersion = minVersion;
    }

    public Map<String, AgentTrust> getAgents() {
        return agents;
    }

    public void setAgents(Map<String, AgentTrust> agents) {
        this.agents = agents;
    }

    /** One agent's trust store. */
    public static class AgentTrust {

        /** The workspace the agent belongs to. Blank: the agent id in any workspace. */
        private String workspaceId;

        /** Path to the trust store on the gateway: PEM (one or more certificates), JKS or PKCS12. */
        private String trustStorePath;

        /** {@code PEM}, {@code JKS} or {@code PKCS12}; blank: from the file's extension ({@code .p12}, {@code .jks}, else PEM). */
        private String trustStoreType;

        /** Password for a JKS or PKCS12 store; none for PEM. */
        private String trustStorePassword;

        /**
         * True (the default): the agent's certificates are trusted as well as the JVM trust store. False: only the
         * agent's own trust store.
         */
        private boolean includeJvmTrust = true;

        public String getWorkspaceId() {
            return workspaceId;
        }

        public void setWorkspaceId(String workspaceId) {
            this.workspaceId = workspaceId;
        }

        public String getTrustStorePath() {
            return trustStorePath;
        }

        public void setTrustStorePath(String trustStorePath) {
            this.trustStorePath = trustStorePath;
        }

        public String getTrustStoreType() {
            return trustStoreType;
        }

        public void setTrustStoreType(String trustStoreType) {
            this.trustStoreType = trustStoreType;
        }

        public String getTrustStorePassword() {
            return trustStorePassword;
        }

        public void setTrustStorePassword(String trustStorePassword) {
            this.trustStorePassword = trustStorePassword;
        }

        public boolean isIncludeJvmTrust() {
            return includeJvmTrust;
        }

        public void setIncludeJvmTrust(boolean includeJvmTrust) {
            this.includeJvmTrust = includeJvmTrust;
        }
    }
}

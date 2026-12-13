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
package com.dvarahq.gateway.security.actuator;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Shared-secret keys for the actuator + control-plane channel.
 *
 * <p>Two independent service-to-service keys:
 * <ul>
 *   <li>{@code dvara.actuator.api-key} ({@link #apiKey}) — Bearer
 *       required for {@code /actuator/gateway-status} and any future
 *       authenticated actuator endpoint. Sent by the control plane's
 *       {@code controlPlaneRestClient} on every proxy call.</li>
 *   <li>{@code dvara.actuator.metrics-api-key} ({@link #metricsApiKey})
 *       — Bearer required for {@code /actuator/prometheus} only.
 *       Sent by the Prometheus scraper via {@code bearer_token_file}.
 *       Principle of least privilege: a leaked metrics token does
 *       not grant access to the license envelope or other actuator
 *       endpoints.</li>
 * </ul>
 *
 * <p><b>Legacy alias.</b> {@link #apiKey} was previously exposed as
 * {@code gateway.control-plane.api-key} ({@code GATEWAY_CONTROL_PLANE_API_KEY}).
 * The legacy property still binds for one release as a fallback —
 * see {@link ActuatorSecurityAutoConfiguration#actuatorBearerFilter}
 * which reads it directly from the Environment when the new property
 * is blank. Removed in 1.1.0-GA.
 *
 * <p>Both values are shared secrets the operator generates externally
 * (e.g. {@code openssl rand -base64 32}) and sets identically on the
 * gateway side (which validates) and on the consumer side
 * (the control plane for {@code apiKey}, Prometheus for {@code metricsApiKey}).
 * No generation CLI is provided.
 */
@ConfigurationProperties(prefix = "dvara.actuator")
public class ActuatorAuthProperties {

    /** Bearer the actuator filter requires on every authenticated
     *  actuator endpoint except {@code /actuator/prometheus} (which
     *  uses {@link #metricsApiKey}). Env: {@code DVARA_ACTUATOR_API_KEY}. */
    private String apiKey = "";

    /** Bearer the actuator filter requires ONLY on
     *  {@code /actuator/prometheus}. Env: {@code DVARA_ACTUATOR_METRICS_API_KEY}. */
    private String metricsApiKey = "";

    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey == null ? "" : apiKey; }

    public String getMetricsApiKey() { return metricsApiKey; }
    public void setMetricsApiKey(String metricsApiKey) {
        this.metricsApiKey = metricsApiKey == null ? "" : metricsApiKey;
    }
}

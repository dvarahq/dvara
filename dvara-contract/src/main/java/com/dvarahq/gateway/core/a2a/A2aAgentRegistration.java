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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * What a program said about an A2A agent when it registered it through the control plane's registry API: a display
 * name, a description, the auth scheme it asked for, and where the agent came from (for an agent runtime, the deployment).
 *
 * <p>A record, not a control. The gateway never reads it and the config bundle does not carry it. An agent added on
 * the pages, by the catalog or by an import has none.
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class A2aAgentRegistration {

    /** A display name, such as "Fraud check". */
    private String name;

    /** One line about what the agent does. */
    private String description;

    /** The registry API's auth scheme: NONE, BEARER, DELEGATED_TOKEN_EXCHANGE or DELEGATED_PASSTHROUGH. */
    private String authScheme;

    /** Where the agent came from. */
    private Source source;

    /** The product and deployment that registered the agent. Every field is free text. */
    @Data
    @Builder(toBuilder = true)
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Source {
        private String product;
        private String deploymentId;
        private String release;
        private String environment;
    }
}

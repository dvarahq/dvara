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
package com.dvarahq.core.guardrail;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

/**
 * A registered output schema and the requests it applies to: a route id, a model pattern, or both.
 * A schema that names neither would never match any request and is refused at registration.
 * The validator validates once; there is no retry or correction.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OutputSchemaConfig {

    private String id;
    private String modelPattern;
    private String routeId;
    /**
     * The workspace this schema belongs to, or {@code null} for a schema that applies to every workspace. A
     * workspace's own schema is preferred over one that applies to every workspace; a schema of another workspace
     * never applies.
     */
    private String workspaceId;
    private Map<String, Object> schema;
    @Builder.Default
    private boolean enabled = true;
}
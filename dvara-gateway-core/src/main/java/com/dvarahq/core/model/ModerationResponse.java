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
package com.dvarahq.core.model;

import lombok.Builder;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * A provider's moderation verdict, one result per input.
 *
 * <p>Each result is kept as the provider sent it ({@code flagged}, {@code categories},
 * {@code category_scores} and whatever else it adds), so a category the provider introduces later reaches
 * the caller without a gateway release.
 */
@Data
@Builder
public class ModerationResponse {
    private String id;
    private String model;
    private List<Map<String, Object>> results;
}

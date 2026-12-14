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

/** A call to a provider's moderation endpoint: is this text, or these texts, harmful, and how. */
@Data
@Builder
public class ModerationRequest {
    /** The moderation model, such as {@code omni-moderation-latest}. */
    private String model;
    /** A string or a list of strings, relayed as the caller sent it. */
    private Object input;
}

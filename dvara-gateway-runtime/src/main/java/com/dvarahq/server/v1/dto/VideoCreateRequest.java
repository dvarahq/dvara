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
package com.dvarahq.server.v1.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/** The JSON body of {@code POST /v1/videos}. A start from an image comes as a multipart form instead. */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class VideoCreateRequest {
    private String model;
    @NotBlank
    private String prompt;
    /** {@code 4}, {@code 8} or {@code 12}; a number is taken too. */
    private Object seconds;
    private String size;
}

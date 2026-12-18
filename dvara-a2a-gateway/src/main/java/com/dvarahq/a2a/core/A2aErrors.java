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

import com.dvarahq.gateway.core.a2a.A2aResponse;

import java.util.Locale;
import java.util.Map;

/** Builds a fail-closed {@link A2aResponse} error for the A2A filter chain. */
public final class A2aErrors {

    private A2aErrors() {
    }

    public static A2aResponse error(int status, String code, String message) {
        return A2aResponse.builder()
                .httpStatus(status)
                .body(Map.of("error", Map.of(
                        "message", message,
                        "type", "a2a_error",
                        "code", code.toLowerCase(Locale.ROOT))))
                .errorCode(code)
                .errorMessage(message)
                .build();
    }
}

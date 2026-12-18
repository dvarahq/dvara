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
import org.junit.jupiter.api.Test;

import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The filter chain's error response: its lower-cased code must not depend on the JVM's locale. */
class A2aErrorsTest {

    // On a Turkish JVM, a default-locale toLowerCase() turns I into a dotless i, so
    // A2A_INVALID_REQUEST would become a2a_ınvalıd_request and a client matching on the code misses it.
    @Test
    void errorLowerCasesTheCodeWhateverTheDefaultLocale() {
        Locale saved = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        try {
            A2aResponse response = A2aErrors.error(400, "A2A_INVALID_REQUEST", "m");

            @SuppressWarnings("unchecked")
            Map<String, Object> error = (Map<String, Object>) response.getBody().get("error");
            assertThat(error.get("code")).isEqualTo("a2a_invalid_request");
            assertThat(response.getErrorCode()).isEqualTo("A2A_INVALID_REQUEST");
            assertThat(response.getHttpStatus()).isEqualTo(400);
        } finally {
            Locale.setDefault(saved);
        }
    }
}

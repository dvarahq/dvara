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
package com.dvarahq.gateway.core.apikey;

import com.dvarahq.core.apikey.ApiKey;
import com.dvarahq.core.apikey.ApiKeyStatus;
import com.dvarahq.gateway.core.apikey.ApiKeyValidity.Verdict;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Whether a found API key may be used: revoked is checked first, then expired. */
class ApiKeyValidityTest {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void anActiveKeyWithNoExpiryIsValid() {
        assertThat(ApiKeyValidity.of(key(ApiKeyStatus.ACTIVE, null), NOW)).isEqualTo(Verdict.VALID);
    }

    @Test
    void anActiveKeyWhoseExpiryHasPassedIsExpired() {
        assertThat(ApiKeyValidity.of(key(ApiKeyStatus.ACTIVE, NOW.minusSeconds(1)), NOW)).isEqualTo(Verdict.EXPIRED);
    }

    @Test
    void aRevokedKeyThatHasAlsoExpiredIsRevoked() {
        assertThat(ApiKeyValidity.of(key(ApiKeyStatus.REVOKED, NOW.minusSeconds(1)), NOW)).isEqualTo(Verdict.REVOKED);
    }

    @Test
    void aKeyExpiringExactlyNowIsStillValid() {
        assertThat(ApiKeyValidity.of(key(ApiKeyStatus.ACTIVE, NOW), NOW)).isEqualTo(Verdict.VALID);
    }

    private static ApiKey key(ApiKeyStatus status, Instant expiresAt) {
        return ApiKey.builder().status(status).expiresAt(expiresAt).build();
    }
}

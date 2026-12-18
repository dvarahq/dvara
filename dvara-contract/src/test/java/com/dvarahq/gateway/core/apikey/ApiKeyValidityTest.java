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
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** The rule that decides whether a found API key may be used on {@code /mcp} and {@code /a2a}. */
class ApiKeyValidityTest {

    private static final Instant NOW = Instant.parse("2026-06-01T12:00:00Z");

    private static ApiKey key(ApiKeyStatus status, Instant expiresAt) {
        return ApiKey.builder().id("key-1").status(status).expiresAt(expiresAt).build();
    }

    @Test
    void anActiveKeyWithNoExpiryIsValid() {
        assertThat(ApiKeyValidity.of(key(ApiKeyStatus.ACTIVE, null), NOW))
                .isEqualTo(ApiKeyValidity.Verdict.VALID);
    }

    @Test
    void anActiveKeyThatExpiresLaterIsValid() {
        assertThat(ApiKeyValidity.of(key(ApiKeyStatus.ACTIVE, NOW.plusSeconds(60)), NOW))
                .isEqualTo(ApiKeyValidity.Verdict.VALID);
    }

    @Test
    void anActiveKeyThatHasExpiredIsExpired() {
        assertThat(ApiKeyValidity.of(key(ApiKeyStatus.ACTIVE, NOW.minusSeconds(1)), NOW))
                .isEqualTo(ApiKeyValidity.Verdict.EXPIRED);
    }

    @Test
    void aKeyExpiringExactlyNowIsStillValid() {
        // The check is expiresAt.isBefore(now), so the expiry instant itself is still inside.
        assertThat(ApiKeyValidity.of(key(ApiKeyStatus.ACTIVE, NOW), NOW))
                .isEqualTo(ApiKeyValidity.Verdict.VALID);
    }

    @Test
    void aRevokedKeyIsRevoked() {
        assertThat(ApiKeyValidity.of(key(ApiKeyStatus.REVOKED, null), NOW))
                .isEqualTo(ApiKeyValidity.Verdict.REVOKED);
    }

    @Test
    void revokedWinsOverExpired() {
        assertThat(ApiKeyValidity.of(key(ApiKeyStatus.REVOKED, NOW.minusSeconds(3600)), NOW))
                .isEqualTo(ApiKeyValidity.Verdict.REVOKED);
    }

    @Test
    void anyStatusOtherThanActiveCountsAsRevoked() {
        assertThat(ApiKeyValidity.of(key(ApiKeyStatus.ROTATED, null), NOW))
                .isEqualTo(ApiKeyValidity.Verdict.REVOKED);
    }
}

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

import java.time.Instant;

/**
 * Whether a found API key may be used, for the MCP and A2A planes.
 *
 * <p>{@code /v1} checks a key in the open runtime's {@code ApiKeyAuthFilter}: a key that is not
 * {@code ACTIVE} is revoked, and then a key whose {@code expiresAt} has passed is expired. Both planes
 * checked the status only, so an expired key worked on {@code /mcp} and {@code /a2a}. This is the same rule,
 * in the same order, in one place. Both plane authenticators call it, {@code ApiKeyValidityMatchesV1Test}
 * holds it to the open filter, and {@code EveryPlaneUsesApiKeyValidityTest} fails the build if a plane
 * authenticator stops calling it.
 *
 * <p>A key has no "valid from" time, so there is nothing else to check.
 */
public final class ApiKeyValidity {

    /** What the key is. Revoked wins over expired, as on {@code /v1}. */
    public enum Verdict {
        VALID,
        REVOKED,
        EXPIRED
    }

    private ApiKeyValidity() {
    }

    public static Verdict of(ApiKey key) {
        return of(key, Instant.now());
    }

    public static Verdict of(ApiKey key, Instant now) {
        if (key.getStatus() != ApiKeyStatus.ACTIVE) {
            return Verdict.REVOKED;
        }
        if (key.getExpiresAt() != null && key.getExpiresAt().isBefore(now)) {
            return Verdict.EXPIRED;
        }
        return Verdict.VALID;
    }
}

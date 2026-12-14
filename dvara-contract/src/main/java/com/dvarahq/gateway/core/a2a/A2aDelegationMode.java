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

import java.util.Locale;

/**
 * How a workspace runs the A2A delegation guard, setting {@code a2a.delegation.mode}.
 */
public enum A2aDelegationMode {

    /** The guard does not run: no chain is read, minted or forwarded. */
    OFF,
    /** Chains are carried and checked; a hop the guard would refuse is recorded and audited, and let through. */
    OBSERVE,
    /** Chains are carried and checked, and a hop the guard refuses is refused. The default. */
    ENFORCE;

    /** The value as the setting spells it: {@code off}, {@code observe}, {@code enforce}. */
    public String value() {
        return name().toLowerCase(Locale.ROOT);
    }

    /**
     * Parses a setting value, case-insensitively. An unknown value is refused rather than read as the default, so a
     * typo cannot turn the guard off.
     *
     * @throws IllegalArgumentException for an unknown value
     */
    public static A2aDelegationMode parse(String value) {
        if (value != null) {
            for (A2aDelegationMode mode : values()) {
                if (mode.value().equalsIgnoreCase(value.trim())) {
                    return mode;
                }
            }
        }
        throw new IllegalArgumentException("a2a.delegation.mode must be off, observe or enforce, not '" + value + "'");
    }
}

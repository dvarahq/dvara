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
package com.dvarahq.a2a.core.delegation.block;

/**
 * A delegation block, chain or header value that is not in the v1 format.
 *
 * <p>The reason is one of the {@code A2A_DELEGATION_INVALID} reasons of design § 10
 * ({@code docs/18_a2a_delegation_crypto_design.md}). The format can only fail two ways: {@link Reason#MALFORMED}
 * (anything not exactly the v1 shape) and {@link Reason#UNSUPPORTED} (a reserved claim, {@code cnf}, that a later
 * version may check). The verifier adds the reasons that need keys and time.
 *
 * <p>It extends {@link IllegalArgumentException}, so building a block from bad values in code fails the same way as
 * parsing bad bytes.
 */
public final class DelegationFormatException extends IllegalArgumentException {

    /** Why a block was refused, with the reason string the audit event carries (design § 10). */
    public enum Reason {
        /** Not the v1 shape: a bad segment, header, claim, grant, identifier or bound. */
        MALFORMED("malformed"),
        /** A reserved claim a v1 verifier cannot check ({@code cnf}). Refused, never ignored (design § 2). */
        UNSUPPORTED("unsupported");

        private final String wire;

        Reason(String wire) {
            this.wire = wire;
        }

        /** The reason as the audit event writes it. */
        public String wire() {
            return wire;
        }
    }

    private final Reason reason;

    public DelegationFormatException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    static DelegationFormatException malformed(String message) {
        return new DelegationFormatException(Reason.MALFORMED, message);
    }

    public Reason reason() {
        return reason;
    }
}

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
package com.dvarahq.a2a.core.delegation.verify;

import com.dvarahq.a2a.core.delegation.block.DelegationFormatException;

/**
 * A delegation chain the verifier refused (design § 6). Every refusal has one typed {@link Reason}.
 *
 * <p>The reasons are the {@code A2A_DELEGATION_INVALID} reasons of design § 10, plus {@code scope-widened} and
 * {@code expired}, which design § 6 gives their own codes ({@code A2A_DELEGATION_SCOPE_WIDENED} and
 * {@code A2A_DELEGATION_EXPIRED}). Which HTTP status and error code each reason maps to is decided by
 * {@code A2aVerifiedDelegationCheck}, which also writes the audit event that carries the reason. The message is for logs only and never names a key.
 */
public final class DelegationRefusedException extends RuntimeException {

    /** Why a chain was refused, with the reason string the audit event carries (design § 10). */
    public enum Reason {
        /** Not the v1 shape: a bad segment, header, claim, grant, identifier, bound or chain shape. */
        MALFORMED("malformed"),
        /** A reserved claim a v1 verifier cannot check ({@code cnf}). */
        UNSUPPORTED("unsupported"),
        /** No trusted key for the block's issuer and {@code kid} in this workspace. */
        UNRESOLVED_KEY("unresolved-key"),
        /** The Ed25519 signature does not verify over the received octets. */
        BAD_SIG("bad-sig"),
        /** A block's {@code iss} is not its parent's {@code sub}, or its {@code pdig} is not its parent's digest. */
        BROKEN_CHAIN("broken-chain"),
        /** A block grants more than its parent: a grant or an {@code aud} entry its parent does not contain. */
        SCOPE_WIDENED("scope-widened"),
        /** Outside a block's {@code nbf}..{@code exp} window, or a window longer than the lifetime ceiling. */
        EXPIRED("expired"),
        /** The hop's target agent is not named in the leaf's {@code aud}. */
        WRONG_AUDIENCE("wrong-audience"),
        /** A {@code ver: 2} block names another workspace than the one the hop is in. */
        WRONG_WORKSPACE("wrong-workspace");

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

    public DelegationRefusedException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    /** The refusal for a block or chain the codec found not to be in the v1 format. */
    static DelegationRefusedException of(DelegationFormatException e) {
        Reason reason = e.reason() == DelegationFormatException.Reason.UNSUPPORTED ? Reason.UNSUPPORTED
                : Reason.MALFORMED;
        return new DelegationRefusedException(reason, e.getMessage());
    }

    public Reason reason() {
        return reason;
    }
}

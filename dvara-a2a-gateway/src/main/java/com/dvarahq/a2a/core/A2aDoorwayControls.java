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

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;

import java.util.Objects;
import java.util.Optional;

/**
 * The A2A chain's own auth, cap and approval filters, for the doorways that do not run the chain.
 *
 * <p>Only {@code message:send} runs the A2A filter chain. {@code message:stream}, the task and
 * push-config operations and Agent Card discovery call the engines directly, and they
 * skipped every control that lives only in a chain filter: a key's scopes and the suspended-workspace
 * block ({@code A2aAuthFilter}), the hop cap ({@code A2aCapFilter}) and human approval
 * ({@code A2aApprovalFilter}). A hop that waited for a reviewer on {@code message:send} went straight
 * through on {@code message:stream}.
 *
 * <p>Each step runs the same filter instance the chain runs, with a terminal that admits, so the
 * doorways cannot drift from the chain: a change to a filter reaches all of them. A step returns the
 * filter's refusal, or empty when the request was admitted. The auth step also sets the request's
 * workspace and principal, as it does in the chain.
 */
public final class A2aDoorwayControls {

    private static final A2aResponse ADMITTED = A2aResponse.builder().httpStatus(200).build();

    private final A2aFilter auth;
    private final A2aFilter cap;
    private final A2aFilter approval;

    /**
     * @param auth     required: authentication, scopes and suspension
     * @param cap      the hop cap, or null where none is wired
     * @param approval human approval, or null where none is wired
     */
    public A2aDoorwayControls(A2aFilter auth, A2aFilter cap, A2aFilter approval) {
        this.auth = Objects.requireNonNull(auth, "auth");
        this.cap = cap;
        this.approval = approval;
    }

    /** Authenticates the key, checks its scopes for the request's operation, refuses a suspended workspace. */
    public Optional<A2aResponse> authenticate(A2aRequest request) {
        return run(auth, request);
    }

    /** The workspace's monthly hop cap. An admitted request is counted against it. */
    public Optional<A2aResponse> enforceCap(A2aRequest request) {
        return run(cap, request);
    }

    /** Human approval, waiting for a reviewer when the workspace's rules require one. */
    public Optional<A2aResponse> awaitApproval(A2aRequest request) {
        return run(approval, request);
    }

    /** Throws the refusal as the {@link GatewayException} the services and their error mapping use. */
    public static void refuse(A2aResponse refusal) {
        throw new GatewayException(refusal.getErrorCode(), refusal.getErrorMessage());
    }

    private static Optional<A2aResponse> run(A2aFilter filter, A2aRequest request) {
        if (filter == null) {
            return Optional.empty();
        }
        // A doorway goes on to the peer once its controls admit the request, so for a doorway the rest of the
        // chain is the upstream call: the cap counts the hop when it admits it, as it did before.
        A2aResponse outcome = filter.filter(request, admitted -> {
            com.dvarahq.gateway.core.tier.GovernedCallAdmission.reached();
            return ADMITTED;
        });
        if (outcome == ADMITTED) {
            return Optional.empty();
        }
        return Optional.of(outcome != null ? outcome
                : A2aErrors.error(500, "A2A_INTERNAL_ERROR", "An A2A control returned no outcome"));
    }
}

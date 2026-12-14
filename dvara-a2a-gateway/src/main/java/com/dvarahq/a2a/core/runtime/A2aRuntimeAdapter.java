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
package com.dvarahq.a2a.core.runtime;

import com.dvarahq.a2a.core.upstream.A2aRestBinding;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.runtime.A2aRuntimeType;

import java.util.Map;

/**
 * The seam between the A2A plane and an agent runtime that does not speak A2A. The caller's side stays A2A;
 * the adapter writes the runtime's own request and reads its answer back into A2A.
 *
 * <p>An adapter only translates. It never sends anything: {@code A2aUpstreamConnector} sends the call it returns with
 * the agent's credential, TLS, size limit, timeouts and trace headers, after the whole governance chain has run (auth,
 * registry, audit, policy, PII, loop, cap, approval). So a fronted agent is governed exactly as an A2A peer is.</p>
 *
 * <p>Both directions fail closed with {@link com.dvarahq.a2a.core.wire.A2aWireException}: content the runtime cannot
 * take is refused before the hop counts ({@code UNTRANSLATABLE}), and an answer the adapter cannot read is the
 * runtime's failure ({@code INVALID}). Nothing is dropped on the way.</p>
 */
public interface A2aRuntimeAdapter {

    /** The runtime this adapter calls. */
    A2aRuntimeType type();

    /**
     * The runtime call for a {@code message/send} hop: method, path under the agent's endpoint, and body.
     *
     * @param request the governed hop; its params are in the plane's internal (A2A 0.3) form
     */
    A2aRestBinding.Call send(A2aRequest request, A2aAgent agent);

    /**
     * The runtime's 2xx answer as an A2A {@code message/send} result, in the plane's internal (A2A 0.3) form: a
     * Message or a Task.
     *
     * @throws RunFailed when the runtime answered that the run failed
     */
    Map<String, Object> answer(A2aRequest request, A2aAgent agent, Map<String, Object> body);

    /**
     * The Agent Card the gateway serves for the agent, since the runtime publishes none: an A2A 0.3 card, marked as
     * made by DVARA ({@link A2aRuntimes#SYNTHESISED_KEY}).
     */
    Map<String, Object> card(A2aAgent agent);

    /**
     * The runtime answered with a success status but said the run itself failed. The hop ends as an upstream error.
     * The message is the runtime's error type only, never its text, which can hold internal detail.
     */
    final class RunFailed extends RuntimeException {
        public RunFailed(String message) {
            super(message);
        }
    }
}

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
package com.dvarahq.gateway.core.tier;

import java.util.function.Supplier;

/**
 * Whether a governed call reached its upstream.
 *
 * <p>The MCP and A2A cap filters admit a call and then run the rest of the chain, where a later filter can still
 * refuse it: budget, policy, loop detection, approval, a session kill, argument PII. A refused call did not happen,
 * so it must not use up the pooled allowance. The cap filter runs the rest of the chain in {@link #run}; the plane's
 * terminal filter calls {@link #reached} as it calls the upstream; the call is counted only if that happened, and
 * then even when the upstream fails. The chains run on one thread, so the scope is a thread-local.</p>
 */
public final class GovernedCallAdmission {

    private static final ThreadLocal<boolean[]> CURRENT = new ThreadLocal<>();

    private GovernedCallAdmission() {
    }

    /** Runs the rest of the chain, then {@code onReached} if the upstream was reached. Nested scopes are separate. */
    public static <T> T run(Supplier<T> rest, Runnable onReached) {
        boolean[] previous = CURRENT.get();
        boolean[] reached = new boolean[1];
        CURRENT.set(reached);
        try {
            return rest.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
            if (reached[0]) {
                onReached.run();
            }
        }
    }

    /** Called by a terminal filter as it calls the upstream. Outside {@link #run} it does nothing. */
    public static void reached() {
        boolean[] current = CURRENT.get();
        if (current != null) {
            current[0] = true;
        }
    }
}

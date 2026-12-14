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

import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.tier.GovernedCallAdmission;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The doorways that do not run the A2A chain go on to the peer once their controls admit the request, so the
 * cap run at a doorway still counts the hop it admits.
 */
class A2aDoorwayControlsAdmissionTest {

    @Test
    void aHopTheCapAdmitsAtADoorwayIsCounted() {
        AtomicBoolean counted = new AtomicBoolean();
        A2aFilter cap = (request, chain) -> GovernedCallAdmission.run(
                () -> chain.doFilter(request), () -> counted.set(true));

        A2aFilter auth = (request, chain) -> chain.doFilter(request); // the doorway requires one; this admits
        var refusal = new A2aDoorwayControls(auth, cap, null)
                .enforceCap(A2aRequest.builder().workspaceId("t1").targetAgentId("peer").build());

        assertThat(refusal).isEmpty();
        assertThat(counted).isTrue();
    }
}

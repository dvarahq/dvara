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

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.defaults.NoOpA2aAuditWriter;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;

import java.lang.reflect.Method;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A licensed pod whose A2A audit events go to the no-op writer says so.
 */
class A2aAuditPostureCheckTest {

    @Test
    void theNoOpWriterIsReportedOnGatewayStatus() {
        A2aAuditPostureCheck check = new A2aAuditPostureCheck(new NoOpA2aAuditWriter());

        assertThat(check.dropsEvents()).isTrue();
        assertThat(check.warnings()).singleElement(org.assertj.core.api.InstanceOfAssertFactories.STRING)
                .contains("A2A audit events are not being recorded");
    }

    @Test
    void theWarningNamesTheSpoolAsTheWayOut() {
        // A pod with a local store keeps its A2A chain, so the warning is for the pod that
        // has neither a datasource nor a spool. Naming the property is what makes it actionable.
        A2aAuditPostureCheck check = new A2aAuditPostureCheck(new NoOpA2aAuditWriter());

        assertThat(check.warnings()).singleElement(org.assertj.core.api.InstanceOfAssertFactories.STRING)
                .contains("no local store to spool them to");
    }

    @Test
    void aWriterThatKeepsEventsIsNotReported() {
        A2aAuditWriter keeps = (AuditEvent event) -> { };

        A2aAuditPostureCheck check = new A2aAuditPostureCheck(keeps);

        assertThat(check.dropsEvents()).isFalse();
        assertThat(check.warnings()).isEmpty();
        assertThat(check.value()).isNull();
    }

    @Test
    void theLicensedPlaneRegistersTheCheck() {
        // The check only helps if the plane's own configuration registers it: the plane is the one
        // thing that starts on a pod with no database, so a check registered anywhere else would not
        // be there when it matters.
        Method[] beans = Arrays.stream(A2aGatewayAutoConfiguration.class.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(Bean.class))
                .filter(m -> m.getReturnType() == A2aAuditPostureCheck.class)
                .toArray(Method[]::new);

        assertThat(beans).hasSize(1);
        assertThat(beans[0].getParameterTypes()).containsExactly(A2aAuditWriter.class);
    }
}

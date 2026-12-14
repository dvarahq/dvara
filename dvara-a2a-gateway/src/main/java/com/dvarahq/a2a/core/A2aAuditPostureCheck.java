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

import com.dvarahq.core.status.GatewayStatusSection;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.defaults.NoOpA2aAuditWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * Says so when the A2A plane is serving but its audit events go nowhere.
 *
 * <p>The only A2A audit writer that keeps anything is the database one. On a licensed pod with no
 * datasource the plane still starts, and every event it writes (hop intent and result, denials,
 * PII and loop detections, card discovery, stream summaries) lands in the no-op writer. Before this
 * the pod reported healthy and logged nothing, and the A2A sections of a compliance report read an
 * empty chain as valid.
 *
 * <p>This check logs one WARN at startup and puts a warning on {@code /actuator/gateway-status}
 * for as long as that is true. It does not refuse to start: the A2A plane still governs traffic on
 * such a pod, and turning a missing audit record into an outage of the plane is a decision for the
 * operator, not for this check.
 *
 * <p><b>It covers a narrower case.</b> A pod with a local store spools its A2A chain and
 * drains it to the control plane, and gets {@code SpoolingA2aAuditWriter} rather than the no-op — so
 * this warns only where there is neither a datasource nor a spool, which is the one arrangement that
 * genuinely has nowhere to put an envelope.
 */
public final class A2aAuditPostureCheck implements GatewayStatusSection {

    private static final Logger log = LoggerFactory.getLogger(A2aAuditPostureCheck.class);

    static final String WARNING = "A2A audit events are not being recorded: this pod has no database and "
            + "no local store to spool them to, so every A2A audit event is dropped";

    private final boolean dropsEvents;

    public A2aAuditPostureCheck(A2aAuditWriter writer) {
        this.dropsEvents = writer instanceof NoOpA2aAuditWriter;
        if (dropsEvents) {
            log.warn("{}. The A2A plane still serves and enforces its policies, but none of its hops, denials "
                    + "or detections will appear in the audit trail, compliance reports or SIEM export. "
                    + "Give this pod a datasource, or set dvara.llm-gateway.local-store.path so its A2A "
                    + "chain spools and drains to the control plane.", WARNING);
        }
    }

    public boolean dropsEvents() {
        return dropsEvents;
    }

    @Override
    public String key() {
        return "a2aAudit";
    }

    @Override
    public Object value() {
        return null;
    }

    @Override
    public List<String> warnings() {
        return dropsEvents ? List.of(WARNING) : List.of();
    }
}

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
package com.dvarahq.a2a.core.file;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;

/**
 * The A2A plane's audit events on a gateway that runs alone ({@code A2A_HOP_INTENT}, {@code A2A_HOP_RESULT},
 * {@code A2A_HOP_DENIED} and the rest), written to the gateway's own audit record, the file audit chain on an open
 * build, instead of being dropped.
 */
public class AuditChainA2aAuditWriter implements A2aAuditWriter {

    private final AuditWriter auditWriter;

    public AuditChainA2aAuditWriter(AuditWriter auditWriter) {
        this.auditWriter = auditWriter;
    }

    @Override
    public void write(AuditEvent event) {
        auditWriter.write(event);
    }
}

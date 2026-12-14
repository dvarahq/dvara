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
package com.dvarahq.gateway.core.defaults;

import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.core.audit.AuditEvent;

/**
 * No-op A2A audit writer. Drops events: the A2A audit chain is kept only in the database. The
 * {@code JdbcA2aAuditWriter} overrides this via {@code @Primary} when a datasource is configured.
 * A licensed pod without one still serves the A2A plane, and {@code A2aAuditPostureCheck} warns
 * that its events are being dropped.
 */
public class NoOpA2aAuditWriter implements A2aAuditWriter {

    @Override
    public void write(AuditEvent event) {
    }
}
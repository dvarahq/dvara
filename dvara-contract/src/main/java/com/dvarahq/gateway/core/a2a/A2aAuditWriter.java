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
package com.dvarahq.gateway.core.a2a;

import com.dvarahq.core.audit.AuditEvent;

/**
 * Writes an A2A audit event to the A2A plane's <b>own</b> tamper-evident HMAC hash chain
 * — {@code a2a_audit_events} / {@code a2a_signed_envelopes}, distinct from the shared
 * {@code AuditWriter} sink. A separate interface so the two writers never collide as beans.
 *
 * <p>Default: NoOp (drops the event). Licensed override: {@code JdbcA2aAuditWriter}, which
 * signs with the shared {@code HmacSigner} and appends to this pod's own chain segment.</p>
 */
public interface A2aAuditWriter {

    void write(AuditEvent event);
}
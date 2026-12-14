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

import java.util.Iterator;

/**
 * Governs the A2A task-lifecycle operations: {@code tasks/get}, {@code tasks/list},
 * {@code tasks/cancel} (unary), and {@code tasks/resubscribe} (SSE) — plus the push-notification
 * config CRUD: {@code tasks/pushNotificationConfig/{set,get,list,delete}} (unary via
 * {@link #execute}), where {@code set} SSRF-validates the workspace-supplied webhook URL before it
 * reaches the peer. Runs a deliberately lighter
 * chain than a message hop — authenticate → resolve the agent (workspace-scoped) → policy → audit →
 * forward — since a task op is not a delegation (no loop detection, no outbound-message PII). Task
 * read responses are PII-scanned; {@code tasks/resubscribe} inherits the streaming PII guard.
 *
 * <p>Default (unlicensed): NoOp throwing {@code GatewayException("A2A_NOT_AVAILABLE", ...)}.
 * Licensed override: {@code DefaultA2aTaskService} in {@code dvara-a2a-gateway}.</p>
 */
public interface A2aTaskService {

    /** Governs a unary task op — {@code tasks/get} / {@code tasks/list} / {@code tasks/cancel}. */
    A2aResponse execute(A2aRequest request);

    /** Governs {@code tasks/resubscribe} — re-attaches to a task's live SSE stream, PII-enforced. */
    Iterator<A2aStreamEvent> resubscribe(A2aRequest request);
}
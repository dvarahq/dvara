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
package com.dvarahq.a2a.core.streaming;

import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import com.dvarahq.gateway.core.session.SessionKillEnforcement;
import com.dvarahq.gateway.core.session.SessionKillIndex;

import java.io.Closeable;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * Ends an A2A stream when its session is killed while it runs.
 *
 * <p>The kill check ran only when a {@code message:stream} or {@code tasks:resubscribe} opened, so a stream opened
 * before the kill went on relaying the peer's events until the peer finished. This asks the gateway's
 * {@link SessionKillIndex} before each event, a memory lookup. Once the session is killed it closes the peer's
 * stream and ends with one {@code a2a_session_killed} error event, and the stream's outcome is
 * {@code A2A_SESSION_KILLED}. An event the peer is still producing when the kill lands is not waited for past the
 * one being read.
 */
public final class A2aSessionKillStreamGuard implements Iterator<A2aStreamEvent>, A2aUpstreamOutcome {

    public static final String CODE = "A2A_SESSION_KILLED";

    private final Iterator<A2aStreamEvent> upstream;
    private final SessionKillIndex index;
    private final SessionKillEnforcement enforcement;
    private final String workspaceId;
    private final String sessionId;
    private boolean killed;
    private boolean ended;

    private A2aSessionKillStreamGuard(Iterator<A2aStreamEvent> upstream, SessionKillIndex index,
                                      SessionKillEnforcement enforcement, String workspaceId, String sessionId) {
        this.upstream = upstream;
        this.index = index;
        this.enforcement = enforcement;
        this.workspaceId = workspaceId;
        this.sessionId = sessionId;
    }

    /** The stream, guarded; unchanged where there is no index or no session. */
    public static Iterator<A2aStreamEvent> guard(Iterator<A2aStreamEvent> upstream, SessionKillIndex index,
                                                 SessionKillEnforcement enforcement, String workspaceId,
                                                 String sessionId) {
        if (index == null || sessionId == null || sessionId.isBlank()) {
            return upstream;
        }
        return new A2aSessionKillStreamGuard(upstream, index, enforcement, workspaceId, sessionId);
    }

    /** Why the watched stream ended early, as it says. */
    @Override
    public String failureCode() {
        return A2aUpstreamOutcome.of(upstream);
    }

    /** Whether the stream was ended by a kill. */
    public boolean killed() {
        return killed;
    }

    @Override
    public boolean hasNext() {
        if (killed) {
            return !ended;
        }
        if (index.isKilled(workspaceId, sessionId)) {
            killed = true;
            if (enforcement != null) {
                enforcement.enforced(SessionKillEnforcement.Plane.A2A, workspaceId, sessionId,
                        index.find(workspaceId, sessionId).orElse(null));
            }
            if (upstream instanceof Closeable closeable) {
                try {
                    closeable.close();
                } catch (Exception ignored) {
                    // best-effort: the peer's connection is dropped either way
                }
            }
            return true;
        }
        return upstream.hasNext();
    }

    @Override
    public A2aStreamEvent next() {
        if (!hasNext()) {
            throw new NoSuchElementException();
        }
        if (killed) {
            ended = true;
            return A2aStreamEvent.of("{\"error\":{\"code\":\"a2a_session_killed\",\"message\":"
                    + "\"A2A session has been killed: " + jsonSafe(sessionId) + "\",\"type\":\"a2a_error\"}}");
        }
        return upstream.next();
    }

    /** Session ids are checked to letters, digits and {@code ._:-}; this keeps the event valid JSON regardless. */
    private static String jsonSafe(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}

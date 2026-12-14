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
package com.dvarahq.a2a.core.wire;

import com.dvarahq.a2a.core.streaming.A2aUpstreamOutcome;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.gateway.core.a2a.A2aStreamEvent;
import com.fasterxml.jackson.core.type.TypeReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * A peer's event stream in the internal form. It sits between the connector's event reader and every guard:
 * each event is read at the peer's version, and checked that it can be written at the caller's, before the lifecycle
 * check, the session-kill guard and the PII guard see it. So they read one form, whatever either side speaks.
 *
 * <p>An event the gateway cannot read (an unknown wrapper, part member or state), or cannot write at the caller's
 * version, ends the stream with one error event, {@code a2a_upstream_invalid_response} or
 * {@code a2a_upstream_untranslatable}, and that failure code. It is never dropped: a dropped event is content the
 * guards never saw, and a stream summary written over less than the peer sent.</p>
 *
 * <p>An event that is not JSON is passed on unchanged: the PII guard already refuses one it cannot parse.</p>
 */
public final class A2aWireStream implements Iterator<A2aStreamEvent>, Closeable, A2aUpstreamOutcome {

    public static final String INVALID_CODE = "A2A_UPSTREAM_INVALID_RESPONSE";
    public static final String UNTRANSLATABLE_CODE = "A2A_UPSTREAM_UNTRANSLATABLE";

    private static final Logger log = LoggerFactory.getLogger(A2aWireStream.class);
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    private final Iterator<A2aStreamEvent> upstream;
    private final String peerVersion;
    private final String callerVersion;
    private final String agentId;
    private A2aStreamEvent pending;
    private String failure;
    private boolean ended;

    public A2aWireStream(Iterator<A2aStreamEvent> upstream, String peerVersion, String callerVersion,
                         String agentId) {
        this.upstream = upstream;
        this.peerVersion = peerVersion;
        this.callerVersion = callerVersion;
        this.agentId = agentId;
    }

    @Override
    public boolean hasNext() {
        if (pending != null) {
            return true;
        }
        if (ended || !upstream.hasNext()) {
            return false;
        }
        pending = translate(upstream.next());
        return true;
    }

    @Override
    public A2aStreamEvent next() {
        if (!hasNext()) {
            throw new NoSuchElementException();
        }
        A2aStreamEvent e = pending;
        pending = null;
        return e;
    }

    private A2aStreamEvent translate(A2aStreamEvent raw) {
        if (raw.data() == null || raw.data().isBlank()) {
            return raw;
        }
        Map<String, Object> event;
        try {
            event = JsonMapper.instance().readValue(raw.data(), MAP);
        } catch (Exception notJson) {
            return raw;
        }
        try {
            Map<String, Object> internal = A2aWire.decodeEvent(peerVersion, event);
            // Checked now, before the guards and the hop row: an event the caller's version cannot carry ends the
            // stream here, as the peer's failure, rather than after the caller has had part of it.
            A2aWire.encodeEvent(callerVersion, peerVersion, A2aWire.copy(internal));
            if (internal == event) {
                return raw;
            }
            return new A2aStreamEvent(JsonMapper.instance().writeValueAsString(internal), raw.finishReason(),
                    raw.done());
        } catch (A2aWireException e) {
            boolean invalid = e.kind() == A2aWireException.Kind.INVALID;
            failure = invalid ? INVALID_CODE : UNTRANSLATABLE_CODE;
            log.warn("A2A peer stream event refused: agent={} peer_version={} caller_version={}: {}",
                    agentId, peerVersion, callerVersion, e.getMessage());
            end();
            return errorEvent(failure.toLowerCase(java.util.Locale.ROOT), (invalid
                    ? "Upstream agent sent a stream event the gateway cannot read: "
                    : "Upstream agent sent a stream event the caller's A2A version cannot carry: ") + e.getMessage());
        } catch (Exception e) {
            failure = INVALID_CODE;
            end();
            return errorEvent(INVALID_CODE.toLowerCase(java.util.Locale.ROOT),
                    "Upstream agent sent a stream event the gateway cannot read");
        }
    }

    private static A2aStreamEvent errorEvent(String code, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        error.put("type", "a2a_error");
        try {
            return A2aStreamEvent.of(JsonMapper.instance().writeValueAsString(Map.of("error", error)));
        } catch (Exception e) {
            return A2aStreamEvent.of("{\"error\":{\"code\":\"" + code + "\",\"type\":\"a2a_error\"}}");
        }
    }

    private void end() {
        ended = true;
        close();
    }

    @Override
    public String failureCode() {
        return failure != null ? failure : A2aUpstreamOutcome.of(upstream);
    }

    @Override
    public void close() {
        if (upstream instanceof AutoCloseable c) {
            try {
                c.close();
            } catch (Exception ignored) {
                // best-effort: the reader releases the peer connection
            }
        }
    }
}

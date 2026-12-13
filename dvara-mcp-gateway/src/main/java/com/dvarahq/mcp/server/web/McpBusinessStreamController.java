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
package com.dvarahq.mcp.server.web;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.dvarahq.gateway.core.auth.BusinessStreamActor;
import com.dvarahq.gateway.core.mcp.McpGatewayService;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpBusinessTasks;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.ObjectMapper;

@RestController
@ConditionalOnBean(McpBusinessTasks.class)
public final class McpBusinessStreamController {
    private static final int MAX_CALLS = 128;
    private static final int MAX_RESULT_BYTES = 262_144;
    private static final long LIFE = TimeUnit.SECONDS.toNanos(60);
    private final Map<UUID, Call> calls = new HashMap<>();
    private final McpBusinessTasks authorizer;
    private final McpGatewayService gateway;
    private final ObjectMapper json;

    public McpBusinessStreamController(McpBusinessTasks authorizer, McpGatewayService gateway,
                                       ObjectMapper json) {
        this.authorizer = authorizer;
        this.gateway = gateway;
        this.json = json;
    }

    @PostMapping(path = "/mcp/{server}/tools/stream", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> open(@PathVariable String server, @RequestBody Map<String, Object> body,
                                           HttpServletRequest request) {
        var invocation = McpRequest.builder().serverId(server).operation("tools/call")
                .toolName(body.get("name") instanceof String name ? name : null)
                .body(body).businessRequestUri(request.getRequestURL().toString())
                .businessAuthorization(header(request, "Authorization")).businessProof(header(request, "DPoP"))
                .businessSessionPresent(request.getQueryString() != null || request.getHeader("Last-Event-ID") != null
                        || request.getHeader("Mcp-Session-Id") != null || request.getHeader("X-Session-Id") != null)
                .delegatedToken(request.getHeader(NativeMcpEndpointFilter.DELEGATED_HEADER))
                .traceId((String) request.getAttribute(McpTraceIdFilter.ATTR)).build();
        var verified = this.authorizer.openStream(invocation);
        invocation.setBusinessAuthorization(null);
        invocation.setBusinessProof(null);
        if (verified.isEmpty()) {
            return denied();
        }
        var actor = verified.orElseThrow();
        if (actor.streamCurrent() == null || !actor.streamCurrent().getAsBoolean()) {
            return denied();
        }
        invocation.setBusinessStreamActor(actor);
        UUID id = UUID.randomUUID();
        var result = new FutureTask<byte[]>(() -> {
            var response = this.gateway.execute(invocation);
            byte[] encoded = this.json.writeValueAsBytes(Map.of(
                    "status", response.getHttpStatus(), "body", response.getBody() == null ? Map.of() : response.getBody()));
            if (encoded.length > MAX_RESULT_BYTES) {
                throw new IOException("Stream result exceeds the reconnect buffer");
            }
            return encoded;
        });
        var call = new Call(server, actor, result, System.nanoTime());
        synchronized (this.calls) {
            prune();
            if (this.calls.size() >= MAX_CALLS) {
                return ResponseEntity.status(503).build();
            }
            this.calls.put(id, call);
        }
        call.attached().set(true);
        Thread.startVirtualThread(result);
        Thread.startVirtualThread(() -> watch(id, call));
        return attach(id, call);
    }

    @GetMapping(path = "/mcp/{server}/tools/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> reconnect(@PathVariable String server, HttpServletRequest request) {
        String cursor = header(request, "Last-Event-ID");
        if (cursor == null || !cursor.matches("[0-9a-f-]{36}:0") || request.getQueryString() != null) {
            return denied();
        }
        UUID id;
        try {
            id = UUID.fromString(cursor.substring(0, 36));
        } catch (IllegalArgumentException ex) {
            return denied();
        }
        Call call;
        synchronized (this.calls) {
            prune();
            call = this.calls.get(id);
        }
        if (call == null || !server.equals(call.server())
                || !this.authorizer.reconnect(server, request.getRequestURL().toString(), call.actor(),
                    header(request, "Authorization"), header(request, "DPoP")) || !current(call)) {
            return denied();
        }
        if (!call.attached().compareAndSet(false, true)) {
            return ResponseEntity.status(409).build();
        }
        return attach(id, call);
    }

    private ResponseEntity<SseEmitter> attach(UUID id, Call call) {
        var emitter = new SseEmitter(TimeUnit.NANOSECONDS.toMillis(LIFE));
        var detached = new AtomicBoolean();
        Runnable detach = () -> {
            if (detached.compareAndSet(false, true)) {
                call.attached().set(false);
            }
        };
        emitter.onCompletion(detach);
        emitter.onTimeout(detach);
        emitter.onError(failure -> detach.run());
        Thread.startVirtualThread(() -> {
            try {
                if (!current(call)) {
                    throw new IOException("Stream authority is unavailable");
                }
                emitter.send(SseEmitter.event().id(id + ":0").name("ready").data(Map.of()));
                while (!detached.get() && !call.result().isDone() && !call.revoked().get()) {
                    Thread.sleep(250);
                    if (!detached.get()) {
                        emitter.send(SseEmitter.event().comment("waiting"));
                    }
                }
                if (!detached.get()) {
                    if (!current(call)) {
                        throw new IOException("Stream authority is unavailable");
                    }
                    var result = this.json.readTree(call.result().get());
                    if (!detached.get() && !call.revoked().get()) {
                        emitter.send(SseEmitter.event().id(id + ":1").name("result").data(result, MediaType.APPLICATION_JSON));
                    }
                }
                detach.run();
                emitter.complete();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                emitter.complete();
            } catch (Exception ex) {
                emitter.complete();
            } finally {
                detach.run();
            }
        });
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(emitter);
    }

    private void watch(UUID id, Call call) {
        try {
            while (System.nanoTime() - call.started() < LIFE
                    && (call.result().isDone() || current(call))) {
                Thread.sleep(1000);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            call.revoked().set(true);
            call.result().cancel(true);
            synchronized (this.calls) {
                this.calls.remove(id, call);
            }
        }
    }

    private static boolean current(Call call) {
        return !call.revoked().get() && System.nanoTime() - call.started() < LIFE
                && call.actor().streamCurrent().getAsBoolean();
    }

    private void prune() {
        long now = System.nanoTime();
        this.calls.values().removeIf(call -> now - call.started() >= LIFE);
    }

    private static ResponseEntity<SseEmitter> denied() {
        return ResponseEntity.status(403).cacheControl(CacheControl.noStore()).build();
    }

    private static String header(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        String value = values.hasMoreElements() ? values.nextElement() : null;
        return values.hasMoreElements() ? null : value;
    }

    private record Call(String server, BusinessStreamActor actor, FutureTask<byte[]> result, long started,
                        AtomicBoolean attached, AtomicBoolean revoked) {
        Call(String server, BusinessStreamActor actor, FutureTask<byte[]> result, long started) {
            this(server, actor, result, started, new AtomicBoolean(), new AtomicBoolean());
        }
    }
}

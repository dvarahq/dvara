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
package com.dvarahq.mcp.core.upstream;

import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * An SDK client transport that hands each {@code notifications/progress} from the server to {@code onProgress} as it
 * is read, in the order read and before any later message, so before the response to the call it belongs to.
 * The SDK's own progress consumers run later, on another thread, each on its own: a notification just before the
 * response could reach them after the call had returned, and two could swap places. Everything else goes to the
 * transport it wraps, unchanged.
 *
 * <p>Named {@code ExtensionRecordingTransport} until it also read {@code capabilities.extensions} from the raw
 * {@code initialize} result, because SDK 2.0.1 dropped that field. SDK 2.1.0 keeps it, so the connector reads
 * it from {@code McpSyncClient.getServerCapabilities()}.
 */
final class ProgressRelayTransport implements McpClientTransport {

    private final McpClientTransport delegate;
    private final Consumer<McpSchema.ProgressNotification> onProgress;
    private final Consumer<Throwable> onTransportError;

    /**
     * @param delegate   the transport that does the work
     * @param onProgress told of each progress notification as it is read; null for none
     */
    ProgressRelayTransport(McpClientTransport delegate, Consumer<McpSchema.ProgressNotification> onProgress) {
        this(delegate, onProgress, null);
    }

    /**
     * @param onTransportError told of each failure the transport reports to the SDK, before the SDK acts on it; null
     *                         for none. An unknown session is seen here, as the SDK then fails the waiting call
     *                         with a plain "session terminated" that no longer says why.
     */
    ProgressRelayTransport(McpClientTransport delegate, Consumer<McpSchema.ProgressNotification> onProgress,
                           Consumer<Throwable> onTransportError) {
        this.delegate = delegate;
        this.onProgress = onProgress;
        this.onTransportError = onTransportError;
    }

    @Override
    public <T> T unmarshalFrom(Object data, TypeRef<T> typeRef) {
        return delegate.unmarshalFrom(data, typeRef);
    }

    @Override
    public Mono<Void> connect(Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler) {
        if (onProgress == null) {
            return delegate.connect(handler);
        }
        return delegate.connect(message -> handler.apply(message.doOnNext(this::progress)));
    }

    private void progress(McpSchema.JSONRPCMessage message) {
        if (message instanceof McpSchema.JSONRPCNotification notification
                && McpSchema.METHOD_NOTIFICATION_PROGRESS.equals(notification.method())) {
            try {
                onProgress.accept(delegate.unmarshalFrom(notification.params(),
                        new TypeRef<McpSchema.ProgressNotification>() {
                        }));
            } catch (RuntimeException e) {
                // A notification the gateway cannot read is dropped; it never fails the session.
            }
        }
    }

    @Override
    public void setExceptionHandler(Consumer<Throwable> handler) {
        if (onTransportError == null) {
            delegate.setExceptionHandler(handler);
            return;
        }
        delegate.setExceptionHandler(failure -> {
            try {
                onTransportError.accept(failure);
            } catch (RuntimeException ignored) {
                // An observer never changes what the SDK does with the failure.
            }
            handler.accept(failure);
        });
    }

    @Override
    public Mono<Void> closeGracefully() {
        return delegate.closeGracefully();
    }

    @Override
    public void close() {
        delegate.close();
    }

    @Override
    public Mono<Void> sendMessage(McpSchema.JSONRPCMessage message) {
        return delegate.sendMessage(message);
    }

    @Override
    public List<String> protocolVersions() {
        return delegate.protocolVersions();
    }
}

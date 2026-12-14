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
package com.dvarahq.a2a.core.push;

import com.dvarahq.gateway.core.a2a.A2aEndpointTransport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Onward delivery to the workspace's webhook: its token, bounded retries, and the URL checked again. */
class A2aPushDeliveryTest {

    private static final String WEBHOOK = "https://8.8.8.8/hook";

    private final A2aPushProperties properties = new A2aPushProperties();

    private static A2aPushCallbacks.Callback callback(String url) {
        return new A2aPushCallbacks.Callback("cb", "ws", "peer", "t", url, "client-token", "cred-1",
                List.of("Bearer"), Instant.now().plusSeconds(60));
    }

    @Test
    void deliversWithTheWorkspacesTokenAndCredentials() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(WEBHOOK)).andExpect(method(POST))
                .andExpect(header("X-A2A-Notification-Token", "client-token"))
                .andExpect(header("Authorization", "Bearer cred-1"))
                .andExpect(content().string("{\"id\":\"t\"}"))
                .andRespond(withSuccess());

        var outcome = new A2aPushDelivery(builder.build(), properties, A2aEndpointTransport.httpsOnly())
                .deliver(callback(WEBHOOK), "{\"id\":\"t\"}");

        assertThat(outcome.delivered()).isTrue();
        server.verify();
    }

    @Test
    void aServerErrorIsRetriedAndAClientErrorIsNot() {
        properties.setDeliveryBackoffMillis(1);
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(times(3), requestTo(WEBHOOK)).andRespond(withStatus(SERVICE_UNAVAILABLE));
        var delivery = new A2aPushDelivery(builder.build(), properties, A2aEndpointTransport.httpsOnly());

        var failed = delivery.deliver(callback(WEBHOOK), "{}");
        assertThat(failed.delivered()).isFalse();
        assertThat(failed.attempts()).isEqualTo(3);
        server.verify();

        server.reset();
        server.expect(times(1), requestTo(WEBHOOK)).andRespond(withStatus(BAD_REQUEST));
        var refused = delivery.deliver(callback(WEBHOOK), "{}");
        assertThat(refused.attempts()).isEqualTo(1);
        assertThat(refused.status()).isEqualTo(400);
        server.verify();
    }

    @Test
    void aWebhookThatIsNotAllowedIsNeverCalled() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();   // no request expected
        var delivery = new A2aPushDelivery(builder.build(), properties, A2aEndpointTransport.httpsOnly());

        assertThat(delivery.deliver(callback("https://169.254.169.254/latest"), "{}").delivered()).isFalse();
        assertThat(delivery.deliver(callback("http://8.8.8.8/hook"), "{}").error()).contains("https");
        server.verify();
    }

    /**
     * The webhook name passes the URL check (it does not resolve then) and resolves to an internal address
     * for the post itself. The shipped client refuses it before connecting, sends nothing, and does not retry.
     */
    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "169.254.169.254", "10.0.0.5", "::1"})
    void aWebhookNameThatResolvesToAnInternalAddressIsRefusedBeforeConnecting(String internal) throws Exception {
        properties.setDeliveryBackoffMillis(1);
        AtomicInteger connections = new AtomicInteger();
        try (ServerSocket listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            listener.setSoTimeout(200);
            Thread acceptor = Thread.ofVirtual().start(() -> {
                while (!listener.isClosed()) {
                    try (var ignored = listener.accept()) {
                        connections.incrementAndGet();
                    } catch (java.net.SocketTimeoutException again) {
                        // keep listening
                    } catch (Exception closed) {
                        return;
                    }
                }
            });
            InetAddress answer = InetAddress.getByName(internal);
            var delivery = new A2aPushDelivery(A2aPushDelivery.defaultClient(properties,
                    host -> new InetAddress[] {answer}), properties, A2aEndpointTransport.httpsOnly());

            var outcome = delivery.deliver(callback("https://hook.rebind.test:" + listener.getLocalPort() + "/hook"),
                    "{}");

            assertThat(outcome.delivered()).isFalse();
            assertThat(outcome.attempts()).isEqualTo(1);
            assertThat(outcome.error()).isEqualTo(
                    "webhook URL refused: its host resolves to a private or reserved network");
            assertThat(connections).hasValue(0);
            listener.close();
            acceptor.join(1000);
        }
    }

    /** Control: a webhook name that does not resolve is unreachable and retried, not refused. */
    @Test
    void aWebhookNameThatDoesNotResolveIsRetriedAsUnreachable() {
        properties.setDeliveryBackoffMillis(1);
        var delivery = new A2aPushDelivery(A2aPushDelivery.defaultClient(properties, host -> {
            throw new java.net.UnknownHostException(host);
        }), properties, A2aEndpointTransport.httpsOnly());

        var outcome = delivery.deliver(callback("https://hook.rebind.test/hook"), "{}");

        assertThat(outcome.delivered()).isFalse();
        assertThat(outcome.attempts()).isEqualTo(properties.getDeliveryAttempts());
        assertThat(outcome.error()).startsWith("webhook unreachable:");
    }
}

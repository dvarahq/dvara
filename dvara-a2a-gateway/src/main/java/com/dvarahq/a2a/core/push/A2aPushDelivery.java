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
import com.dvarahq.gateway.core.net.EgressGuardedHttp;
import com.dvarahq.gateway.core.net.EgressUrlValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.net.InetAddress;
import java.time.Duration;

/**
 * Posts a governed push notification on to the workspace's own webhook.
 *
 * <p>Delivery happens before the gateway answers the peer. It is tried up to {@code a2a.push.delivery-attempts}
 * times, waiting {@code a2a.push.delivery-backoff-millis} and then twice as long each time. A 4xx answer is not
 * retried, since the webhook refused the notification itself. If no try succeeds, the gateway answers the peer 502,
 * so a peer that retries delivers again; the gateway keeps nothing. The webhook URL is checked again before each
 * delivery (egress and HTTPS), because a name can resolve somewhere else since the config was set.</p>
 *
 * <p>The client checks the address it connects to as well: {@link EgressGuardedHttp}, with private networks
 * refused as the URL check refuses them. A name that passes the URL check but resolves to an internal address for the
 * post itself is refused before any connection, so the token and credentials are never sent there, and it is not
 * retried.</p>
 */
public class A2aPushDelivery {

    private static final Logger log = LoggerFactory.getLogger(A2aPushDelivery.class);

    /** The outcome of delivering one notification. */
    public record Outcome(boolean delivered, int status, int attempts, String error) {
    }

    private final RestClient client;
    private final A2aPushProperties properties;
    private final A2aEndpointTransport transport;

    public A2aPushDelivery(RestClient client, A2aPushProperties properties, A2aEndpointTransport transport) {
        this.client = client;
        this.properties = properties;
        this.transport = transport;
    }

    /** A client that follows no redirect, with the delivery timeout, and checks the address it connects to. */
    public static RestClient defaultClient(A2aPushProperties properties) {
        return defaultClient(properties, InetAddress::getAllByName);
    }

    /** As {@link #defaultClient(A2aPushProperties)}, with host names resolved by {@code resolver}. For tests. */
    static RestClient defaultClient(A2aPushProperties properties, EgressGuardedHttp.Resolver resolver) {
        Duration timeout = Duration.ofSeconds(Math.max(1, properties.getDeliveryTimeoutSeconds()));
        EgressGuardedHttp http = EgressGuardedHttp.builder()
                .resolver(resolver)
                .allowPrivateNetworks(false)
                .connectTimeout(timeout)
                .readTimeout(timeout)
                .build();
        return RestClient.builder().requestFactory(http.requestFactory()).build();
    }

    public Outcome deliver(A2aPushCallbacks.Callback callback, String body) {
        String url = callback.webhookUrl();
        String refused = EgressUrlValidator.reject(url);
        if (refused == null) {
            refused = transport.rejectCallback(url);
        }
        if (refused != null) {
            return new Outcome(false, 0, 0, "webhook URL refused: " + refused);
        }
        int attempts = Math.max(1, properties.getDeliveryAttempts());
        long pause = Math.max(0, properties.getDeliveryBackoffMillis());
        int status = 0;
        String error = null;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                // A 1.0 caller gets a StreamResponse as application/a2a+json (§4.3.3); a 0.3 caller, JSON.
                RestClient.RequestBodySpec spec = client.post().uri(url).contentType(
                        com.dvarahq.a2a.core.A2aProtocolVersions.V1_0.equals(callback.callerVersion())
                                ? com.dvarahq.a2a.core.A2aMediaTypes.A2A_JSON : MediaType.APPLICATION_JSON);
                if (callback.webhookToken() != null) {
                    spec.header("X-A2A-Notification-Token", callback.webhookToken());
                }
                if (callback.credentials() != null && bearer(callback)) {
                    spec.header("Authorization", "Bearer " + callback.credentials());
                }
                ResponseEntity<Void> answer = spec.body(body).retrieve().toBodilessEntity();
                status = answer.getStatusCode().value();
                if (answer.getStatusCode().is2xxSuccessful()) {
                    return new Outcome(true, status, attempt, null);
                }
                error = "webhook answered " + status;   // a redirect, which is not followed
            } catch (RestClientResponseException e) {
                status = e.getStatusCode().value();
                error = "webhook answered " + status;
                if (e.getStatusCode().is4xxClientError()) {
                    return new Outcome(false, status, attempt, error);
                }
            } catch (RuntimeException e) {
                if (EgressGuardedHttp.refused(e)) {
                    // The name passed the URL check but resolved to a refused address for this post.
                    return new Outcome(false, 0, attempt,
                            "webhook URL refused: its host resolves to a private or reserved network");
                }
                status = 0;
                error = "webhook unreachable: " + e.getClass().getSimpleName();
            }
            log.warn("A2A push delivery try {}/{} failed: workspace={} callback={}: {}",
                    attempt, attempts, callback.workspaceId(), callback.id(), error);
            if (attempt < attempts && pause > 0) {
                try {
                    Thread.sleep(pause);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return new Outcome(false, status, attempt, error);
                }
                pause *= 2;
            }
        }
        return new Outcome(false, status, attempts, error);
    }

    private static boolean bearer(A2aPushCallbacks.Callback callback) {
        return callback.schemes().isEmpty()
                || callback.schemes().stream().anyMatch(s -> "bearer".equalsIgnoreCase(s.trim()));
    }
}

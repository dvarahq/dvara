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

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Governed A2A push notifications, prefix {@code a2a.push}.
 *
 * <p>A peer posts a task's updates to a push-notification webhook. Without the gateway in the way, that result
 * reached the workspace unscanned and unaudited. So the gateway gives the peer its own callback URL, receives the
 * notification, checks who sent it, scans it, audits it, records it as a hop, and then posts it on to the
 * workspace's webhook.</p>
 */
@ConfigurationProperties(prefix = "a2a.push")
public class A2aPushProperties {

    /**
     * The gateway's public base URL as a peer agent reaches it, such as {@code https://dvara.example.com}. Callback
     * URLs are built from it. Unset means governed push is not available: a push config is refused, unless the
     * workspace chose direct delivery. It is not taken from the request, because a Host header can be forged.
     */
    private String callbackBaseUrl;

    /** How long a callback URL handed to a peer stays valid, in hours. */
    private long callbackTtlHours = 168;

    /** How many times the gateway tries the workspace's webhook before it answers the peer 502. */
    private int deliveryAttempts = 3;

    /** The pause before the second try, doubled for each try after it, in milliseconds. */
    private long deliveryBackoffMillis = 500;

    /** Connect and read timeout for one delivery to the workspace's webhook, in seconds. */
    private int deliveryTimeoutSeconds = 10;

    /**
     * How old a signed notification may be ({@code iat}), and how long a notification is remembered so a repeat is
     * not delivered twice, in seconds.
     */
    private long maxNotificationAgeSeconds = 300;

    /** The largest notification body the gateway accepts, in bytes. */
    private int maxBodyBytes = 1_048_576;

    public String getCallbackBaseUrl() {
        return callbackBaseUrl;
    }

    public void setCallbackBaseUrl(String callbackBaseUrl) {
        this.callbackBaseUrl = callbackBaseUrl;
    }

    public long getCallbackTtlHours() {
        return callbackTtlHours;
    }

    public void setCallbackTtlHours(long callbackTtlHours) {
        this.callbackTtlHours = callbackTtlHours;
    }

    public int getDeliveryAttempts() {
        return deliveryAttempts;
    }

    public void setDeliveryAttempts(int deliveryAttempts) {
        this.deliveryAttempts = deliveryAttempts;
    }

    public long getDeliveryBackoffMillis() {
        return deliveryBackoffMillis;
    }

    public void setDeliveryBackoffMillis(long deliveryBackoffMillis) {
        this.deliveryBackoffMillis = deliveryBackoffMillis;
    }

    public int getDeliveryTimeoutSeconds() {
        return deliveryTimeoutSeconds;
    }

    public void setDeliveryTimeoutSeconds(int deliveryTimeoutSeconds) {
        this.deliveryTimeoutSeconds = deliveryTimeoutSeconds;
    }

    public long getMaxNotificationAgeSeconds() {
        return maxNotificationAgeSeconds;
    }

    public void setMaxNotificationAgeSeconds(long maxNotificationAgeSeconds) {
        this.maxNotificationAgeSeconds = maxNotificationAgeSeconds;
    }

    public int getMaxBodyBytes() {
        return maxBodyBytes;
    }

    public void setMaxBodyBytes(int maxBodyBytes) {
        this.maxBodyBytes = maxBodyBytes;
    }
}

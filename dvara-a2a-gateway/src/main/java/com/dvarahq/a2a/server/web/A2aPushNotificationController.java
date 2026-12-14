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
package com.dvarahq.a2a.server.web;

import com.dvarahq.a2a.core.push.A2aPushReceiver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code POST /a2a/{agentId}/push:notify/{callback}} — where a peer posts a task's push notifications when the
 * gateway governs them. It takes no DVARA API key: the peer proves itself with the sealed callback in the
 * path and the notification token it was given (and, for an agent with a pinned key, a signed JWT). See
 * {@link A2aPushReceiver}.
 */
@RestController
public class A2aPushNotificationController {

    private final ObjectProvider<A2aPushReceiver> receiver;

    public A2aPushNotificationController(ObjectProvider<A2aPushReceiver> receiver) {
        this.receiver = receiver;
    }

    @PostMapping("/a2a/{agentId}/push:notify/{callback}")
    public ResponseEntity<Map<String, Object>> notify(
            @PathVariable String agentId, @PathVariable String callback,
            @RequestHeader(value = "X-A2A-Notification-Token", required = false) String notificationToken,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            jakarta.servlet.http.HttpServletRequest request) throws java.io.IOException {
        A2aPushReceiver r = receiver.getIfAvailable();
        A2aPushReceiver.Answer answer;
        if (r == null) {
            answer = new A2aPushReceiver.Answer(404, "A2A_PUSH_CALLBACK_UNKNOWN", "No such push callback");
        } else {
            // The body is read up to one byte past the limit, not whole: a stated length over the limit is
            // not read at all, and a body sent without one stops being read once it passes the limit.
            long limit = r.maxBodyBytes();
            boolean overLimit = request.getContentLengthLong() > limit;
            byte[] body = overLimit ? new byte[0]
                    : request.getInputStream().readNBytes((int) Math.min(Integer.MAX_VALUE - 8, limit + 1));
            overLimit = overLimit || body.length > limit;
            answer = r.receive(agentId, callback, notificationToken, authorization, body, overLimit);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (answer.errorCode() == null) {
            out.put("status", answer.message());
        } else {
            out.put("error", Map.of("code", answer.errorCode().toLowerCase(java.util.Locale.ROOT),
                    "message", answer.message(), "type", "a2a_error"));
        }
        return ResponseEntity.status(answer.status()).body(out);
    }
}

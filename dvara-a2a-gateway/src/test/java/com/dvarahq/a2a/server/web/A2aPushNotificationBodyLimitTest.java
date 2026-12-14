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
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequestWrapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A push notification is read up to one byte past {@code a2a.push.max-body-bytes}, not whole. The limit was
 * checked on a body Spring had already read into memory, so a peer could post any size.
 */
class A2aPushNotificationBodyLimitTest {

    private static final long LIMIT = 1024;

    private final A2aPushReceiver receiver = mock(A2aPushReceiver.class);
    private final A2aPushNotificationController controller;

    A2aPushNotificationBodyLimitTest() {
        when(receiver.maxBodyBytes()).thenReturn(LIMIT);
        when(receiver.receive(any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(new A2aPushReceiver.Answer(413, "A2A_PUSH_TOO_LARGE", "too large"));
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("receiver", receiver);
        controller = new A2aPushNotificationController(beans.getBeanProvider(A2aPushReceiver.class));
    }

    @Test
    void aBodyWithNoStatedLengthStopsBeingReadPastTheLimit() throws IOException {
        AtomicLong read = new AtomicLong();
        var request = new HttpServletRequestWrapper(new MockHttpServletRequest("POST", "/")) {
            @Override
            public long getContentLengthLong() {
                return -1;
            }

            @Override
            public ServletInputStream getInputStream() {
                return new EndlessBody(read);
            }
        };

        controller.notify("agent", "cb", "token", null, request);

        assertThat(read.get()).isLessThanOrEqualTo(LIMIT + 1);
        verify(receiver).receive(eq("agent"), eq("cb"), eq("token"), eq(null), any(), eq(true));
    }

    @Test
    void aBodyWhoseStatedLengthIsOverTheLimitIsNotRead() throws IOException {
        AtomicLong read = new AtomicLong();
        var request = new HttpServletRequestWrapper(new MockHttpServletRequest("POST", "/")) {
            @Override
            public long getContentLengthLong() {
                return LIMIT * 10;
            }

            @Override
            public ServletInputStream getInputStream() {
                return new EndlessBody(read);
            }
        };

        controller.notify("agent", "cb", "token", null, request);

        assertThat(read.get()).isZero();
        verify(receiver).receive(eq("agent"), eq("cb"), eq("token"), eq(null), any(), eq(true));
        verify(receiver, never()).receive(any(), any(), any(), any(), any());
    }

    /** A body that never ends, counting what is read of it. */
    private static final class EndlessBody extends ServletInputStream {
        private final AtomicLong read;

        EndlessBody(AtomicLong read) {
            this.read = read;
        }

        @Override
        public int read() {
            read.incrementAndGet();
            return 'x';
        }

        @Override
        public boolean isFinished() {
            return false;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener listener) {
        }
    }
}

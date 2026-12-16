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
package com.dvarahq.autoconfigure.resilience;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.ImageRequest;
import com.dvarahq.core.model.ImageResponse;
import com.dvarahq.core.model.SpeechRequest;
import com.dvarahq.core.model.TranscriptionRequest;
import com.dvarahq.core.provider.LlmProvider;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.timelimiter.TimeLimiter;
import io.github.resilience4j.timelimiter.TimeLimiterConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A call billed per job (an image, a transcription, speech) is sent again only when its first attempt never
 * reached the provider. Otherwise the provider may already have done the work, and a repeat would bill it twice.
 */
class BilledPerJobRetryTest {

    private LlmProvider delegate;
    private ResilientLlmProvider resilient;

    @BeforeEach
    void setUp() {
        delegate = mock(LlmProvider.class);
        when(delegate.name()).thenReturn("test-provider");
        CircuitBreaker circuitBreaker = CircuitBreaker.of("test", CircuitBreakerConfig.custom()
                .slidingWindowSize(100).minimumNumberOfCalls(100).build());
        // The production rule for what is worth retrying, so the test exercises the real decision.
        Retry retry = Retry.of("test", RetryConfig.custom()
                .maxAttempts(3)
                .waitDuration(Duration.ofMillis(5))
                .retryOnException(ResilienceAutoConfiguration::isRetryable)
                .build());
        TimeLimiter limiter = TimeLimiter.of("test", TimeLimiterConfig.custom()
                .timeoutDuration(Duration.ofSeconds(5)).build());
        resilient = new ResilientLlmProvider(delegate, circuitBreaker, retry, limiter, limiter);
    }

    @Test
    void anImageWhoseAnswerTimedOutIsSentOnce() {
        when(delegate.generateImages(any())).thenThrow(readTimeout());

        assertThatThrownBy(() -> resilient.generateImages(ImageRequest.builder().build()))
                .isInstanceOf(GatewayException.class)
                .extracting(e -> ((GatewayException) e).getCode()).isEqualTo("PROVIDER_ERROR");
        verify(delegate, times(1)).generateImages(any());
    }

    @Test
    void anImageTheProviderFailedWithA5xxIsSentOnce() {
        when(delegate.editImages(any())).thenThrow(GatewayException.upstream(502, "bad gateway"));

        assertThatThrownBy(() -> resilient.editImages(ImageRequest.builder().build()))
                .isInstanceOf(GatewayException.class);
        verify(delegate, times(1)).editImages(any());
    }

    @Test
    void anImageVariationThatTimedOutIsSentOnce() {
        when(delegate.createImageVariations(any())).thenThrow(readTimeout());

        assertThatThrownBy(() -> resilient.createImageVariations(ImageRequest.builder().build()))
                .isInstanceOf(GatewayException.class);
        verify(delegate, times(1)).createImageVariations(any());
    }

    @Test
    void anImageWhoseConnectionFailedIsRetried() {
        AtomicInteger calls = new AtomicInteger();
        ImageResponse made = ImageResponse.builder().build();
        when(delegate.generateImages(any())).thenAnswer(inv -> {
            if (calls.incrementAndGet() == 1) {
                throw new ResourceAccessException("connect failed", new ConnectException("Connection refused"));
            }
            return made;
        });

        assertThat(resilient.generateImages(ImageRequest.builder().build())).isSameAs(made);
        verify(delegate, times(2)).generateImages(any());
    }

    @Test
    void anImageRefusedWith429IsRetried() {
        AtomicInteger calls = new AtomicInteger();
        ImageResponse made = ImageResponse.builder().build();
        when(delegate.generateImages(any())).thenAnswer(inv -> {
            if (calls.incrementAndGet() == 1) {
                throw GatewayException.upstream(429, "too many requests");
            }
            return made;
        });

        assertThat(resilient.generateImages(ImageRequest.builder().build())).isSameAs(made);
        verify(delegate, times(2)).generateImages(any());
    }

    @Test
    void aTranscriptionThatTimedOutIsSentOnce() {
        when(delegate.transcribe(any())).thenThrow(readTimeout());

        assertThatThrownBy(() -> resilient.transcribe(TranscriptionRequest.builder().build()))
                .isInstanceOf(GatewayException.class);
        verify(delegate, times(1)).transcribe(any());
    }

    @Test
    void anOcrCallTheProviderFailedWithA5xxIsSentOnce() {
        when(delegate.ocr(any())).thenThrow(GatewayException.upstream(500, "server error"));

        assertThatThrownBy(() -> resilient.ocr(com.dvarahq.core.model.OcrRequest.builder().build()))
                .isInstanceOf(GatewayException.class);
        verify(delegate, times(1)).ocr(any());
    }

    @Test
    void anOcrCallRefusedWith429IsRetried() {
        AtomicInteger calls = new AtomicInteger();
        com.dvarahq.core.model.OcrResponse read = com.dvarahq.core.model.OcrResponse.builder().build();
        when(delegate.ocr(any())).thenAnswer(inv -> {
            if (calls.incrementAndGet() == 1) {
                throw GatewayException.upstream(429, "too many requests");
            }
            return read;
        });

        assertThat(resilient.ocr(com.dvarahq.core.model.OcrRequest.builder().build())).isSameAs(read);
        verify(delegate, times(2)).ocr(any());
    }

    @Test
    void speechTheProviderFailedWithA5xxIsSentOnce() {
        when(delegate.speech(any())).thenThrow(GatewayException.upstream(500, "server error"));

        assertThatThrownBy(() -> resilient.speech(SpeechRequest.builder().build()))
                .isInstanceOf(GatewayException.class);
        verify(delegate, times(1)).speech(any());
    }

    @Test
    void theCallersErrorKeepsTheProvidersStatus() {
        when(delegate.generateImages(any())).thenThrow(GatewayException.upstream(503, "unavailable"));

        assertThatThrownBy(() -> resilient.generateImages(ImageRequest.builder().build()))
                .isInstanceOf(GatewayException.class)
                .extracting(e -> ((GatewayException) e).getUpstreamStatus()).isEqualTo(503);
    }

    @Test
    void chatIsStillRetriedAfterA5xx() {
        AtomicInteger calls = new AtomicInteger();
        ChatResponse answer = mock(ChatResponse.class);
        when(delegate.chat(any())).thenAnswer(inv -> {
            if (calls.incrementAndGet() == 1) {
                throw GatewayException.upstream(502, "bad gateway");
            }
            return answer;
        });

        assertThat(resilient.chat(mock(ChatRequest.class))).isSameAs(answer);
        verify(delegate, times(2)).chat(any());
    }

    @Test
    void onlyAFailedConnectionOrA429CountsAsNeverReachingTheProvider() {
        assertThat(ResilienceAutoConfiguration.neverReachedProvider(
                new ResourceAccessException("x", new ConnectException("refused")))).isTrue();
        assertThat(ResilienceAutoConfiguration.neverReachedProvider(
                new ResourceAccessException("x", new java.net.UnknownHostException("nope")))).isTrue();
        assertThat(ResilienceAutoConfiguration.neverReachedProvider(GatewayException.upstream(429, "slow down")))
                .isTrue();
        assertThat(ResilienceAutoConfiguration.neverReachedProvider(readTimeout())).isFalse();
        assertThat(ResilienceAutoConfiguration.neverReachedProvider(GatewayException.upstream(503, "down")))
                .isFalse();
        assertThat(ResilienceAutoConfiguration.neverReachedProvider(new IllegalStateException("bug"))).isFalse();
    }

    private static ResourceAccessException readTimeout() {
        return new ResourceAccessException("read timed out", new SocketTimeoutException("Read timed out"));
    }
}

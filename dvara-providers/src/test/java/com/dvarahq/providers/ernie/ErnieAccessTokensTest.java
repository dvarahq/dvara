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
package com.dvarahq.providers.ernie;

import com.dvarahq.core.exception.GatewayException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.queryParam;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** The older ERNIE API's access token: fetched once, kept, renewed before it expires, dropped when refused. */
class ErnieAccessTokensTest {

    private static final String TOKEN_A = "{\"access_token\":\"token-a\",\"expires_in\":2592000}";
    private static final String TOKEN_B = "{\"access_token\":\"token-b\",\"expires_in\":2592000}";

    private MockRestServiceServer server;
    private RestClient http;
    private MutableClock clock;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://aip.baidubce.com");
        server = MockRestServiceServer.bindTo(builder).build();
        http = builder.build();
        clock = new MutableClock(Instant.parse("2026-12-14T10:00:00Z"));
    }

    private ErnieAccessTokens tokens(String secret) {
        return new ErnieAccessTokens(http, "client-1", () -> secret, clock);
    }

    @Test
    void fetchesOnce_withTheClientCredentials_andKeepsTheToken() {
        server.expect(ExpectedCount.once(), requestTo(containsString("/oauth/2.0/token")))
                .andExpect(method(HttpMethod.POST))
                .andExpect(queryParam("grant_type", "client_credentials"))
                .andExpect(queryParam("client_id", "client-1"))
                .andExpect(queryParam("client_secret", "secret-1"))
                .andRespond(withSuccess(TOKEN_A, MediaType.APPLICATION_JSON));
        ErnieAccessTokens tokens = tokens("secret-1");

        assertThat(tokens.token().value()).isEqualTo("token-a");
        assertThat(tokens.token().value()).isEqualTo("token-a");
        assertThat(tokens.token().expiresAt()).isEqualTo(clock.instant().plus(Duration.ofDays(30)));
        server.verify();
    }

    @Test
    void renewsAnHourBeforeExpiry() {
        server.expect(ExpectedCount.once(), requestTo(containsString("/oauth/2.0/token")))
                .andRespond(withSuccess(TOKEN_A, MediaType.APPLICATION_JSON));
        server.expect(ExpectedCount.once(), requestTo(containsString("/oauth/2.0/token")))
                .andRespond(withSuccess(TOKEN_B, MediaType.APPLICATION_JSON));
        ErnieAccessTokens tokens = tokens("secret-1");

        assertThat(tokens.token().value()).isEqualTo("token-a");
        clock.advance(Duration.ofDays(30).minus(Duration.ofMinutes(59)));
        assertThat(tokens.token().value()).isEqualTo("token-b");
        server.verify();
    }

    @Test
    void anInvalidatedTokenIsFetchedAgain() {
        server.expect(ExpectedCount.once(), requestTo(containsString("/oauth/2.0/token")))
                .andRespond(withSuccess(TOKEN_A, MediaType.APPLICATION_JSON));
        server.expect(ExpectedCount.once(), requestTo(containsString("/oauth/2.0/token")))
                .andRespond(withSuccess(TOKEN_B, MediaType.APPLICATION_JSON));
        ErnieAccessTokens tokens = tokens("secret-1");

        ErnieAccessTokens.AccessToken first = tokens.token();
        tokens.invalidate(first);
        assertThat(tokens.token().value()).isEqualTo("token-b");
        server.verify();
    }

    @Test
    void aRefusedRequestIsAProviderError_withTheReason() {
        server.expect(requestTo(containsString("/oauth/2.0/token")))
                .andRespond(withSuccess("{\"error\":\"invalid_client\",\"error_description\":\"unknown client id\"}",
                        MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> tokens("secret-1").token())
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("unknown client id");
    }

    @Test
    void noClientSecret_isRefusedBeforeAnyCall() {
        assertThatThrownBy(() -> tokens(" ").token())
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("no client secret");
        server.verify();
    }

    @Test
    void noClientId_isRefusedAtStart() {
        assertThatThrownBy(() -> new ErnieAccessTokens(http, "", () -> "s"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("client id");
    }

    @Test
    void toString_neverShowsTheToken() {
        ErnieAccessTokens.AccessToken t = new ErnieAccessTokens.AccessToken("secret-token", Instant.EPOCH);
        assertThat(t.toString()).doesNotContain("secret-token");
    }

    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}

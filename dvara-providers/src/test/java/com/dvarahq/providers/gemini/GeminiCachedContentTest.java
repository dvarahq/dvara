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
package com.dvarahq.providers.gemini;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.providers.vertexai.VertexAiProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Gemini's cachedContents API, as the provider calls it. */
class GeminiCachedContentTest {

    private static final String BASE = "https://generativelanguage.googleapis.com";
    private static final String CACHE = """
            {"name": "cachedContents/abc123", "model": "models/gemini-2.5-flash",
             "expireTime": "2026-12-16T11:00:00Z", "usageMetadata": {"totalTokenCount": 5000}}
            """;

    private MockRestServiceServer server;
    private GeminiProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl(BASE);
        server = MockRestServiceServer.bindTo(builder).build();
        provider = new GeminiProvider(builder.build());
    }

    @Test
    void geminisOwnApiServesCaches_vertexDoesNot() {
        assertThat(provider.servesGeminiCachedContent()).isTrue();
        VertexAiProvider vertex = new VertexAiProvider(key -> Optional.empty(),
                new VertexAiProvider.Settings("project-1", "us-central1", null, null, null), RestClient.builder());
        assertThat(vertex.servesGeminiCachedContent()).isFalse();
        assertThatThrownBy(() -> vertex.createCachedContent("{}"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void aCacheIsCreatedWithTheBodyAsGiven_andGooglesObjectComesBack() {
        String body = "{\"model\":\"models/gemini-2.5-flash\",\"contents\":[],\"ttl\":\"600s\"}";
        server.expect(requestTo(BASE + "/v1beta/cachedContents"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-goog-api-key", "test-key"))
                .andExpect(content().json(body))
                .andRespond(withSuccess(CACHE, MediaType.APPLICATION_JSON));

        assertThat(provider.createCachedContent(body)).contains("cachedContents/abc123");
        server.verify();
    }

    @Test
    void getUpdateAndDeleteNameTheCacheInThePath() {
        server.expect(requestTo(BASE + "/v1beta/cachedContents/abc123"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("x-goog-api-key", "test-key"))
                .andRespond(withSuccess(CACHE, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/v1beta/cachedContents/abc123?updateMask=ttl"))
                .andExpect(method(HttpMethod.PATCH))
                .andExpect(content().json("{\"ttl\":\"3600s\"}"))
                .andRespond(withSuccess(CACHE, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/v1beta/cachedContents/abc123"))
                .andExpect(method(HttpMethod.DELETE))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        assertThat(provider.getCachedContent("cachedContents/abc123")).contains("expireTime");
        assertThat(provider.updateCachedContent("cachedContents/abc123", "{\"ttl\":\"3600s\"}", "ttl"))
                .contains("abc123");
        provider.deleteCachedContent("cachedContents/abc123");
        server.verify();
    }

    @Test
    void googlesRefusalComesBackWithItsStatusAndReason() {
        server.expect(requestTo(BASE + "/v1beta/cachedContents"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"code\":400,\"message\":\"Cached content is too small. "
                                + "total_token_count=10, min_total_token_count=4096\",\"status\":\"INVALID_ARGUMENT\"}}"));

        assertThatThrownBy(() -> provider.createCachedContent("{}"))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("min_total_token_count=4096")
                .satisfies(e -> assertThat(((GatewayException) e).getUpstreamStatus()).isEqualTo(400));
    }

    @Test
    void aNameThatIsNotOnePathSegmentIsRefused_beforeAnyCall() {
        assertThatThrownBy(() -> provider.getCachedContent("cachedContents/../files/x"))
                .isInstanceOf(GatewayException.class);
        server.verify();
    }
}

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
package com.dvarahq.providers.openai;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.VideoJob;
import com.dvarahq.core.model.VideoRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.ByteArrayOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class OpenAiProviderVideosTest {

    private MockRestServiceServer server;
    private OpenAiProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://api.openai.com/v1");
        server = MockRestServiceServer.bindTo(builder).build();
        provider = new OpenAiProvider(builder.build());
    }

    @Test
    void onlyTheSoraModelsAreServed() {
        assertThat(provider.supportsVideoGeneration("sora-2")).isTrue();
        assertThat(provider.supportsVideoGeneration("sora-2-pro")).isTrue();
        assertThat(provider.supportsVideoGeneration("gpt-4o")).isFalse();
        assertThat(provider.supportsVideoGeneration(null)).isFalse();
    }

    @Test
    void aJobIsStartedAsAFormAndReadBack() {
        server.expect(requestTo("https://api.openai.com/v1/videos"))
              .andExpect(method(HttpMethod.POST))
              .andExpect(content().contentTypeCompatibleWith(MediaType.MULTIPART_FORM_DATA))
              .andExpect(content().string(org.hamcrest.Matchers.containsString("a red bicycle")))
              .andExpect(content().string(org.hamcrest.Matchers.containsString("sora-2")))
              .andRespond(withSuccess("""
                      {"id": "video_abc", "object": "video", "model": "sora-2", "status": "queued",
                       "progress": 0, "created_at": 1760000000, "seconds": "8", "size": "1280x720"}
                      """, MediaType.APPLICATION_JSON));

        VideoJob job = provider.createVideo(VideoRequest.builder()
                .model("sora-2").prompt("a red bicycle").seconds("8").size("1280x720").build());

        assertThat(job.getId()).isEqualTo("video_abc");
        assertThat(job.getStatus()).isEqualTo("queued");
        assertThat(job.getSeconds()).isEqualTo("8");
        assertThat(job.getSize()).isEqualTo("1280x720");
        server.verify();
    }

    @Test
    void aJobIsReadWithItsErrorAndDeleted() {
        server.expect(requestTo("https://api.openai.com/v1/videos/video_abc"))
              .andExpect(method(HttpMethod.GET))
              .andRespond(withSuccess("""
                      {"id": "video_abc", "status": "failed",
                       "error": {"code": "moderation_blocked", "message": "blocked"}}
                      """, MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://api.openai.com/v1/videos/video_abc"))
              .andExpect(method(HttpMethod.DELETE))
              .andRespond(withSuccess("{\"id\": \"video_abc\", \"deleted\": true}", MediaType.APPLICATION_JSON));

        VideoJob failed = provider.getVideo("sora-2", "video_abc");
        assertThat(failed.isFinished()).isTrue();
        assertThat(failed.isCompleted()).isFalse();
        assertThat(failed.getErrorCode()).isEqualTo("moderation_blocked");
        assertThat(provider.deleteVideo("sora-2", "video_abc").isDeleted()).isTrue();
        server.verify();
    }

    @Test
    void theContentIsCopiedToTheSink() {
        byte[] video = {9, 8, 7};
        server.expect(requestTo("https://api.openai.com/v1/videos/video_abc/content?variant=thumbnail"))
              .andExpect(method(HttpMethod.GET))
              .andRespond(withSuccess(video, MediaType.parseMediaType("image/webp")));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String[] type = new String[1];
        provider.downloadVideo("sora-2", "video_abc", "thumbnail", (contentType, length) -> {
            type[0] = contentType;
            return out;
        });

        assertThat(out.toByteArray()).isEqualTo(video);
        assertThat(type[0]).isEqualTo("image/webp");
        server.verify();
    }

    @Test
    void aJobTheProviderNoLongerHoldsIsNotFound() {
        server.expect(requestTo("https://api.openai.com/v1/videos/video_gone"))
              .andRespond(withStatus(HttpStatus.NOT_FOUND));

        assertThatThrownBy(() -> provider.getVideo("sora-2", "video_gone"))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("VIDEO_NOT_FOUND"));
    }
}

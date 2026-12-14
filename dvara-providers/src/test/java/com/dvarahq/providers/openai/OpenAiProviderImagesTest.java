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
import com.dvarahq.core.model.ImageRequest;
import com.dvarahq.core.model.ImageResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class OpenAiProviderImagesTest {

    private MockRestServiceServer server;
    private OpenAiProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://api.openai.com/v1");
        server = MockRestServiceServer.bindTo(builder).build();
        provider = new OpenAiProvider(builder.build());
    }

    @Test
    void onlyTheImageModelsAreServed() {
        assertThat(provider.supportsImageGeneration("gpt-image-1")).isTrue();
        assertThat(provider.supportsImageGeneration("dall-e-3")).isTrue();
        assertThat(provider.supportsImageGeneration("dall-e-2")).isTrue();
        assertThat(provider.supportsImageGeneration("gpt-4o")).isFalse();
        assertThat(provider.supportsImageGeneration(null)).isFalse();
    }

    @Test
    void aGenerationSendsOnlyTheFieldsSetAndReadsImagesAndTokens() {
        server.expect(requestTo("https://api.openai.com/v1/images/generations"))
              .andExpect(method(HttpMethod.POST))
              .andExpect(jsonPath("$.model").value("gpt-image-1"))
              .andExpect(jsonPath("$.prompt").value("a red bicycle"))
              .andExpect(jsonPath("$.n").value(2))
              .andExpect(jsonPath("$.size").value("1024x1024"))
              .andExpect(jsonPath("$.quality").value("high"))
              .andExpect(jsonPath("$.style").doesNotExist())
              .andExpect(jsonPath("$.response_format").doesNotExist())
              .andRespond(withSuccess("""
                      {"created": 1713833628,
                       "data": [{"b64_json": "aGVsbG8="}, {"b64_json": "d29ybGQ="}],
                       "size": "1024x1024", "quality": "high", "output_format": "png", "background": "opaque",
                       "usage": {"input_tokens": 50, "output_tokens": 4160, "total_tokens": 4210,
                                 "input_tokens_details": {"text_tokens": 50, "image_tokens": 0}}}
                      """, MediaType.APPLICATION_JSON));

        ImageResponse resp = provider.generateImages(ImageRequest.builder()
                .model("gpt-image-1").prompt("a red bicycle").n(2).size("1024x1024").quality("high").build());

        server.verify();
        assertThat(resp.getCreated()).isEqualTo(1713833628L);
        assertThat(resp.getData()).extracting(ImageResponse.Image::b64Json).containsExactly("aGVsbG8=", "d29ybGQ=");
        assertThat(resp.getSize()).isEqualTo("1024x1024");
        assertThat(resp.getQuality()).isEqualTo("high");
        assertThat(resp.getOutputFormat()).isEqualTo("png");
        assertThat(resp.getUsage()).isEqualTo(new ImageResponse.Usage(50, 4160, 4210, 0));
    }

    @Test
    void aDallEAnswerWithUrlsAndARevisedPromptHasNoUsage() {
        server.expect(requestTo("https://api.openai.com/v1/images/generations"))
              .andExpect(jsonPath("$.response_format").value("url"))
              .andExpect(jsonPath("$.style").value("vivid"))
              .andRespond(withSuccess("""
                      {"created": 1, "data": [{"url": "https://files.example/img.png",
                                               "revised_prompt": "A bright red bicycle"}]}
                      """, MediaType.APPLICATION_JSON));

        ImageResponse resp = provider.generateImages(ImageRequest.builder()
                .model("dall-e-3").prompt("a red bicycle").style("vivid").responseFormat("url").build());

        assertThat(resp.getData()).singleElement().satisfies(i -> {
            assertThat(i.url()).isEqualTo("https://files.example/img.png");
            assertThat(i.revisedPrompt()).isEqualTo("A bright red bicycle");
            assertThat(i.b64Json()).isNull();
        });
        assertThat(resp.getUsage()).isNull();
    }

    @Test
    void anUpstreamRefusalIsAGatewayError() {
        server.expect(requestTo("https://api.openai.com/v1/images/generations"))
              .andRespond(withBadRequest().contentType(MediaType.APPLICATION_JSON).body("""
                      {"error": {"message": "Your request was rejected by the safety system.",
                                 "type": "image_generation_user_error", "code": "content_policy_violation"}}
                      """));

        assertThatThrownBy(() -> provider.generateImages(ImageRequest.builder()
                .model("dall-e-3").prompt("something").build()))
                .isInstanceOf(GatewayException.class);
    }

    @Test
    void editsAreGptImageAndDallE2_variationsOnlyDallE2() {
        assertThat(provider.supportsImageEdit("gpt-image-1")).isTrue();
        assertThat(provider.supportsImageEdit("dall-e-2")).isTrue();
        assertThat(provider.supportsImageEdit("dall-e-3")).isFalse();
        assertThat(provider.supportsImageVariation("dall-e-2")).isTrue();
        assertThat(provider.supportsImageVariation("gpt-image-1")).isFalse();
    }

    @Test
    void anEditOfSeveralImagesIsMultipartWithImageArrayAndAMask() {
        server.expect(requestTo("https://api.openai.com/v1/images/edits"))
              .andExpect(method(HttpMethod.POST))
              .andExpect(header("Content-Type", startsWith("multipart/form-data")))
              .andExpect(content().string(containsString("name=\"image[]\"; filename=\"a.png\"")))
              .andExpect(content().string(containsString("name=\"image[]\"; filename=\"b.png\"")))
              .andExpect(content().string(containsString("name=\"mask\"")))
              .andExpect(content().string(containsString("name=\"prompt\"")))
              .andExpect(content().string(containsString("name=\"model\"")))
              .andRespond(withSuccess("""
                      {"created": 3, "data": [{"b64_json": "aGk="}],
                       "usage": {"input_tokens": 400, "output_tokens": 4160, "total_tokens": 4560,
                                 "input_tokens_details": {"text_tokens": 12, "image_tokens": 388}}}
                      """, MediaType.APPLICATION_JSON));

        ImageResponse resp = provider.editImages(ImageRequest.builder()
                .model("gpt-image-1").prompt("put both in one picture")
                .images(java.util.List.of(new ImageRequest.ImageFile(new byte[] {1}, "a.png", "image/png"),
                        new ImageRequest.ImageFile(new byte[] {2}, "b.png", "image/png")))
                .mask(new ImageRequest.ImageFile(new byte[] {3}, "m.png", "image/png"))
                .build());

        server.verify();
        assertThat(resp.getUsage().imageInputTokens()).isEqualTo(388);
    }

    @Test
    void aVariationSendsOneImageAndNoPrompt() {
        server.expect(requestTo("https://api.openai.com/v1/images/variations"))
              .andExpect(content().string(containsString("name=\"image\"; filename=\"a.png\"")))
              .andExpect(content().string(not(containsString("name=\"prompt\""))))
              .andExpect(content().string(containsString("256x256")))
              .andRespond(withSuccess("""
                      {"created": 4, "data": [{"url": "https://files.example/v.png"}]}
                      """, MediaType.APPLICATION_JSON));

        ImageResponse resp = provider.createImageVariations(ImageRequest.builder()
                .model("dall-e-2").size("256x256")
                .images(java.util.List.of(new ImageRequest.ImageFile(new byte[] {1}, "a.png", "image/png")))
                .build());

        server.verify();
        assertThat(resp.getData()).singleElement().satisfies(i -> assertThat(i.url()).isNotNull());
    }
}

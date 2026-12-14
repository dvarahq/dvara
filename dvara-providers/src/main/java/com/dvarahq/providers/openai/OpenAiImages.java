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

import com.dvarahq.core.model.ImageRequest;
import com.dvarahq.core.model.ImageResponse;
import com.dvarahq.providers.support.ProviderErrors;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenAI's Images API, as OpenAI and Azure OpenAI serve it: the request body, and the answer read back into the
 * gateway's {@link ImageResponse}. Only the fields the caller set are sent, so a model that does not take one
 * never sees it.
 */
final class OpenAiImages {

    private OpenAiImages() {
    }

    /** Whether {@code model}, without any routing prefix, is one of OpenAI's image models. */
    static boolean isImageModel(String model) {
        return model != null && (model.startsWith("gpt-image") || model.startsWith("dall-e"));
    }

    static ImageResponse generate(RestClient restClient, String label, String uri, Object[] uriVars,
                                  ImageRequest request, String bodyModel) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (bodyModel != null) {
            body.put("model", bodyModel);
        }
        body.put("prompt", request.getPrompt());
        putIfSet(body, "n", request.getN());
        putIfSet(body, "size", request.getSize());
        putIfSet(body, "quality", request.getQuality());
        putIfSet(body, "style", request.getStyle());
        putIfSet(body, "response_format", request.getResponseFormat());
        putIfSet(body, "output_format", request.getOutputFormat());
        putIfSet(body, "background", request.getBackground());
        putIfSet(body, "user", request.getUser());

        OaiImagesResponse oai = restClient.post()
                .uri(uri, uriVars)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(label, res, label + " image generation error");
                })
                .body(OaiImagesResponse.class);
        return toResponse(oai);
    }

    /**
     * An edit or a variation: multipart, as OpenAI takes them. One image goes as {@code image}; several, which
     * only the gpt-image models take, as {@code image[]}. A variation sends no prompt.
     */
    static ImageResponse multipart(RestClient restClient, String label, String uri, Object[] uriVars,
                                   ImageRequest request, String bodyModel, String what) {
        // A plain multi-value map of parts: the form converter writes it, with no reactive types on the class path.
        MultiValueMap<String, Object> parts = new LinkedMultiValueMap<>();
        if (bodyModel != null) {
            parts.add("model", bodyModel);
        }
        if (request.getPrompt() != null) {
            parts.add("prompt", request.getPrompt());
        }
        List<ImageRequest.ImageFile> images = request.getImages() != null ? request.getImages() : List.of();
        String field = images.size() > 1 ? "image[]" : "image";
        for (ImageRequest.ImageFile image : images) {
            filePart(parts, field, image);
        }
        if (request.getMask() != null) {
            filePart(parts, "mask", request.getMask());
        }
        textPart(parts, "n", request.getN());
        textPart(parts, "size", request.getSize());
        textPart(parts, "quality", request.getQuality());
        textPart(parts, "response_format", request.getResponseFormat());
        textPart(parts, "output_format", request.getOutputFormat());
        textPart(parts, "background", request.getBackground());
        textPart(parts, "user", request.getUser());

        OaiImagesResponse oai = restClient.post()
                .uri(uri, uriVars)
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(parts)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(label, res, label + " " + what + " error");
                })
                .body(OaiImagesResponse.class);
        return toResponse(oai);
    }

    private static void filePart(MultiValueMap<String, Object> parts, String name, ImageRequest.ImageFile file) {
        String filename = file.filename() != null && !file.filename().isBlank() ? file.filename() : "image.png";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(file.contentType() != null
                ? MediaType.parseMediaType(file.contentType()) : MediaType.APPLICATION_OCTET_STREAM);
        parts.add(name, new HttpEntity<>(new ByteArrayResource(file.bytes()) {
            @Override
            public String getFilename() {
                return filename;
            }
        }, headers));
    }

    private static void textPart(MultiValueMap<String, Object> parts, String name, Object value) {
        if (value != null && !(value instanceof String s && s.isBlank())) {
            parts.add(name, String.valueOf(value));
        }
    }

    static ImageResponse toResponse(OaiImagesResponse oai) {
        if (oai == null) {
            return ImageResponse.builder().data(List.of()).build();
        }
        OaiUsage u = oai.getUsage();
        return ImageResponse.builder()
                .created(oai.getCreated())
                .data(oai.getData() == null ? List.of() : oai.getData().stream()
                        .map(d -> new ImageResponse.Image(d.getB64Json(), d.getUrl(), d.getRevisedPrompt()))
                        .toList())
                .size(oai.getSize())
                .quality(oai.getQuality())
                .outputFormat(oai.getOutputFormat())
                .background(oai.getBackground())
                .usage(u == null ? null : new ImageResponse.Usage(u.getInputTokens(), u.getOutputTokens(),
                        u.getTotalTokens(),
                        u.getInputTokensDetails() != null ? u.getInputTokensDetails().getImageTokens() : 0))
                .build();
    }

    static void putIfSet(Map<String, Object> body, String key, Object value) {
        if (value != null && !(value instanceof String s && s.isBlank())) {
            body.put(key, value);
        }
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class OaiImagesResponse {
        private long created;
        private List<OaiImage> data;
        private String size;
        private String quality;
        @JsonProperty("output_format") private String outputFormat;
        private String background;
        private OaiUsage usage;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class OaiImage {
        @JsonProperty("b64_json") private String b64Json;
        private String url;
        @JsonProperty("revised_prompt") private String revisedPrompt;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class OaiUsage {
        @JsonProperty("input_tokens") private int inputTokens;
        @JsonProperty("output_tokens") private int outputTokens;
        @JsonProperty("total_tokens") private int totalTokens;
        @JsonProperty("input_tokens_details") private OaiInputDetails inputTokensDetails;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class OaiInputDetails {
        @JsonProperty("image_tokens") private int imageTokens;
        @JsonProperty("text_tokens") private int textTokens;
    }
}

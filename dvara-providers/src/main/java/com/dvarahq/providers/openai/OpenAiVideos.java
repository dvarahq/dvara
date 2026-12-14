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
import com.dvarahq.core.model.VideoContentSink;
import com.dvarahq.core.model.VideoJob;
import com.dvarahq.core.model.VideoRequest;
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

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;

/**
 * OpenAI's Videos API, as OpenAI and Azure OpenAI serve it: start a job, read it, download its content and delete
 * it. A job is started as a multipart form, so a starting image can go with it; only the fields the caller set are
 * sent.
 */
final class OpenAiVideos {

    private OpenAiVideos() {
    }

    /** Whether {@code model}, without any routing prefix, is one of OpenAI's video models. */
    static boolean isVideoModel(String model) {
        return model != null && model.startsWith("sora");
    }

    static VideoJob create(RestClient restClient, String label, String uri, Object[] uriVars, VideoRequest request,
                           String bodyModel) {
        MultiValueMap<String, Object> parts = new LinkedMultiValueMap<>();
        if (bodyModel != null) {
            parts.add("model", bodyModel);
        }
        parts.add("prompt", request.getPrompt());
        if (request.getSeconds() != null) {
            parts.add("seconds", request.getSeconds());
        }
        if (request.getSize() != null) {
            parts.add("size", request.getSize());
        }
        VideoRequest.InputReference ref = request.getInputReference();
        if (ref != null) {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType(ref.contentType()));
            parts.add("input_reference", new HttpEntity<>(new ByteArrayResource(ref.bytes()) {
                @Override
                public String getFilename() {
                    return ref.filename() != null ? ref.filename() : "input";
                }
            }, headers));
        }
        OaiVideo video = restClient.post()
                .uri(uri, uriVars)
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(parts)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(label, res, label + " video error");
                })
                .body(OaiVideo.class);
        return toJob(video);
    }

    static VideoJob get(RestClient restClient, String label, String uri, Object[] uriVars) {
        OaiVideo video = restClient.get()
                .uri(uri, uriVars)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw notFoundOr(label, res);
                })
                .body(OaiVideo.class);
        return toJob(video);
    }

    static VideoJob delete(RestClient restClient, String label, String uri, Object[] uriVars) {
        OaiVideo video = restClient.delete()
                .uri(uri, uriVars)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw notFoundOr(label, res);
                })
                .body(OaiVideo.class);
        VideoJob job = toJob(video);
        job.setDeleted(true);
        return job;
    }

    /** Copies the content to {@code sink} as it arrives; it is never held whole. */
    static void download(RestClient restClient, String label, String uri, Object[] uriVars, VideoContentSink sink) {
        restClient.get()
                .uri(uri, uriVars)
                .exchange((req, res) -> {
                    if (res.getStatusCode().isError()) {
                        throw notFoundOr(label, res);
                    }
                    MediaType type = res.getHeaders().getContentType();
                    long length = res.getHeaders().getContentLength();
                    try (InputStream in = res.getBody()) {
                        OutputStream out = sink.open(type != null ? type.toString() : null, length);
                        in.transferTo(out);
                        out.flush();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                    return null;
                }, true);
    }

    private static GatewayException notFoundOr(String label, org.springframework.http.client.ClientHttpResponse res)
            throws IOException {
        if (res.getStatusCode().value() == 404) {
            return new GatewayException("VIDEO_NOT_FOUND", label + " no longer holds this video job");
        }
        return ProviderErrors.refusal(label, res, label + " video error");
    }

    static VideoJob toJob(OaiVideo v) {
        if (v == null) {
            return VideoJob.builder().build();
        }
        return VideoJob.builder()
                .id(v.getId())
                .model(v.getModel())
                .status(v.getStatus())
                .progress(v.getProgress())
                .seconds(v.getSeconds())
                .size(v.getSize())
                .createdAt(v.getCreatedAt())
                .completedAt(v.getCompletedAt())
                .expiresAt(v.getExpiresAt())
                .errorCode(v.getError() != null ? v.getError().getCode() : null)
                .errorMessage(v.getError() != null ? v.getError().getMessage() : null)
                .deleted(Boolean.TRUE.equals(v.getDeleted()))
                .build();
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class OaiVideo {
        private String id;
        private String model;
        private String status;
        private Integer progress;
        private String seconds;
        private String size;
        @JsonProperty("created_at") private Long createdAt;
        @JsonProperty("completed_at") private Long completedAt;
        @JsonProperty("expires_at") private Long expiresAt;
        private OaiError error;
        private Boolean deleted;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class OaiError {
        private String code;
        private String message;
    }
}

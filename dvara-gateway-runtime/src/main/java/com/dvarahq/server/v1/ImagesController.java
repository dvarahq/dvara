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
package com.dvarahq.server.v1;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.filter.FilterContext;
import com.dvarahq.core.metering.UsageUnits;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.ImageRequest;
import com.dvarahq.core.model.ImageResponse;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.ratelimit.RateLimiter;
import com.dvarahq.server.service.ChatExecutionService;
import com.dvarahq.server.service.ProviderDispatcher;
import com.dvarahq.server.v1.dto.ImageGenerationRequest;
import com.dvarahq.server.v1.dto.ImagesResponse;
import com.dvarahq.server.web.AuditResponseFilter;
import com.dvarahq.server.web.TraceIdFilter;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code POST /v1/images/generations}. The prompt runs through the same policy, PII and guardrail checks as a
 * chat call, via {@link ChatExecutionService#prepare}, and the governed prompt is what the model draws from.
 *
 * <p>The call is metered as images: the usage row carries how many, at what size and quality, and the tokens
 * for the models that bill in them. The audit record carries the parameters and a SHA-256 of each image the
 * provider returned as data. The images themselves are never stored.
 */
@RestController
@RequestMapping("/v1")
@Tag(name = "Images", description = "Image generation")
public class ImagesController {

    /** The model OpenAI uses when the request names none. */
    static final String DEFAULT_MODEL = "dall-e-2";

    private final ProviderDispatcher dispatcher;
    private final RateLimiter rateLimiter;
    private final ChatExecutionService chatExecutionService;

    public ImagesController(ProviderDispatcher dispatcher, RateLimiter rateLimiter,
                            ChatExecutionService chatExecutionService) {
        this.dispatcher = dispatcher;
        this.rateLimiter = rateLimiter;
        this.chatExecutionService = chatExecutionService;
    }

    @PostMapping("/images/generations")
    @Operation(summary = "Create images", description = "Returns images drawn from a prompt.")
    @ApiResponse(responseCode = "200", description = "Images returned")
    @ApiResponse(responseCode = "400", description = "Invalid request or no provider available")
    @ApiResponse(responseCode = "403", description = "Blocked by policy, PII or guardrail enforcement")
    @ApiResponse(responseCode = "402", description = "Budget cap or per-call cost ceiling exceeded")
    public ResponseEntity<ImagesResponse> generations(@Valid @RequestBody ImageGenerationRequest request,
                                                      HttpServletRequest httpRequest,
                                                      HttpServletResponse httpResponse) {
        if (Boolean.TRUE.equals(request.getStream())) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY",
                    "stream=true is not supported on /v1/images/generations; send the request without it.");
        }
        String model = request.getModel() == null || request.getModel().isBlank()
                ? DEFAULT_MODEL : request.getModel();
        String traceId = (String) httpRequest.getAttribute(TraceIdFilter.ATTR);

        ChatRequest governanceView = ChatRequest.builder()
                .model(model)
                .messages(List.of(MultimodalMessage.user(request.getPrompt())))
                .build();
        ChatExecutionService.Prepared prep =
                chatExecutionService.prepare(governanceView, httpRequest, httpResponse, traceId);
        FilterContext ctx = prep.ctx();
        try {
            ImageRequest internal = ImageRequest.builder()
                    .model(prep.request().getModel())
                    .prompt(governedPrompt(prep.request(), request.getPrompt()))
                    .n(request.getN())
                    .size(request.getSize())
                    .quality(request.getQuality())
                    .style(request.getStyle())
                    .responseFormat(request.getResponseFormat())
                    .outputFormat(request.getOutputFormat())
                    .background(request.getBackground())
                    .user(request.getUser())
                    .build();
            ImageResponse resp = dispatcher.generateImages(internal);
            record(httpRequest, prep.request(), "generation", internal, resp, 0);
            return ResponseEntity.ok()
                    .header(TraceIdFilter.HEADER, traceId)
                    .body(external(resp));
        } finally {
            chatExecutionService.releasePriority(ctx);
        }
    }

    /**
     * Meters the call and leaves its audit fields for the record of the response. {@code imageInputTokens} is the
     * part of the input tokens that encoded the caller's images, where the provider said.
     */
    void record(HttpServletRequest httpRequest, ChatRequest governed, String operation, ImageRequest sent,
                ImageResponse resp, int imageInputTokens) {
        int count = resp.getData() != null ? resp.getData().size() : 0;
        String size = resp.getSize() != null ? resp.getSize() : sent.getSize();
        String quality = resp.getQuality() != null ? resp.getQuality() : sent.getQuality();
        UsageUnits units = new UsageUnits(imageInputTokens, count, size, quality, null, 0, null, null, null, 0);
        ImageResponse.Usage tokens = resp.getUsage();
        ChatResponse.Usage usage = ChatResponse.Usage.builder()
                .promptTokens(tokens != null ? tokens.inputTokens() : 0)
                .completionTokens(tokens != null ? tokens.outputTokens() : 0)
                .totalTokens(tokens != null ? tokens.totalTokens() : 0)
                .units(units.isEmpty() ? null : units)
                .build();
        if (usage.getTotalTokens() > 0) {
            // The rate-limit filter reserved an estimate for this call, as for chat; the actual settles it.
            var settlement = ChatExecutionService.TokenSettlement.capture(httpRequest);
            rateLimiter.reconcileTokens(settlement.limiterKey(), settlement.reserved(), usage.getTotalTokens(),
                    settlement.reservationId());
        }
        chatExecutionService.persistImageUsage(httpRequest, governed, usage);
        httpRequest.setAttribute(AuditResponseFilter.ATTR_IMAGES, auditFields(operation, sent, resp, units));
    }

    /** What the record of the response says about an image call: the parameters, and a hash of each image. */
    static Map<String, Object> auditFields(String operation, ImageRequest sent, ImageResponse resp,
                                           UsageUnits units) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("operation", operation);
        putIfSet(fields, "n", sent.getN());
        putIfSet(fields, "size", sent.getSize());
        putIfSet(fields, "quality", sent.getQuality());
        putIfSet(fields, "style", sent.getStyle());
        putIfSet(fields, "response_format", sent.getResponseFormat());
        putIfSet(fields, "output_format", sent.getOutputFormat());
        putIfSet(fields, "background", sent.getBackground());
        fields.putAll(units.asMap());
        List<String> hashes = new ArrayList<>();
        int asUrls = 0;
        for (ImageResponse.Image image : resp.getData() != null ? resp.getData() : List.<ImageResponse.Image>of()) {
            if (image.b64Json() != null) {
                hashes.add(sha256(Base64.getDecoder().decode(image.b64Json())));
            } else if (image.url() != null) {
                asUrls++;
            }
        }
        fields.put("image_sha256", hashes);
        if (asUrls > 0) {
            // A URL points at the provider's copy; the gateway never holds the bytes, so it has nothing to hash.
            fields.put("images_as_urls", asUrls);
        }
        return fields;
    }

    static ImagesResponse external(ImageResponse resp) {
        ImageResponse.Usage u = resp.getUsage();
        return ImagesResponse.builder()
                .created(resp.getCreated())
                .data(resp.getData() == null ? List.of() : resp.getData().stream()
                        .map(i -> ImagesResponse.ImageData.builder()
                                .b64Json(i.b64Json())
                                .url(i.url())
                                .revisedPrompt(i.revisedPrompt())
                                .build())
                        .toList())
                .size(resp.getSize())
                .quality(resp.getQuality())
                .outputFormat(resp.getOutputFormat())
                .background(resp.getBackground())
                .usage(u == null ? null : ImagesResponse.Usage.builder()
                        .inputTokens(u.inputTokens())
                        .outputTokens(u.outputTokens())
                        .totalTokens(u.totalTokens())
                        .inputTokensDetails(ImagesResponse.InputTokensDetails.builder()
                                .textTokens(u.inputTokens() - u.imageInputTokens())
                                .imageTokens(u.imageInputTokens())
                                .build())
                        .build())
                .build();
    }

    /** The prompt after the checks: the governed request's first text, or the caller's when it has none. */
    static String governedPrompt(ChatRequest governed, String original) {
        if (governed == null || governed.getMessages() == null || governed.getMessages().isEmpty()) {
            return original;
        }
        MultimodalMessage m = governed.getMessages().getFirst();
        if (m == null || m.getContent() == null) {
            return original;
        }
        return m.getContent().stream()
                .filter(b -> b instanceof ContentBlock.TextBlock)
                .map(b -> ((ContentBlock.TextBlock) b).text())
                .filter(t -> t != null)
                .findFirst()
                .orElse(original);
    }

    private static void putIfSet(Map<String, Object> map, String key, Object value) {
        if (value != null && !(value instanceof String s && s.isBlank())) {
            map.put(key, value);
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }
}

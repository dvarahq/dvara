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
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code POST /v1/images/generations}, {@code /v1/images/edits} and {@code /v1/images/variations}. The prompt and
 * any images the caller sends run through the same policy, PII and guardrail checks as a chat call, via
 * {@link ChatExecutionService#prepare}: an image goes in as an image part of the message, as in a vision chat. The
 * governed prompt is what the model works from.
 *
 * <p>The call is metered as images: the usage row carries how many, at what size and quality, and the tokens
 * for the models that bill in them. The audit record carries the parameters and a SHA-256 of each image the
 * provider returned as data. The images themselves are never stored.
 */
@RestController
@RequestMapping("/v1")
@Tag(name = "Images", description = "Image generation, edits and variations")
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
        ChatExecutionService.planUnits(httpRequest, planned(request.getN(), request.getSize(), request.getQuality()));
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

    @PostMapping(value = "/images/edits", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "Edit images", description = "Returns images edited from one or more images and a prompt.")
    @ApiResponse(responseCode = "200", description = "Images returned")
    @ApiResponse(responseCode = "400", description = "Invalid request or no provider available")
    @ApiResponse(responseCode = "403", description = "Blocked by policy, PII or guardrail enforcement")
    @ApiResponse(responseCode = "402", description = "Budget cap or per-call cost ceiling exceeded")
    public ResponseEntity<ImagesResponse> edits(MultipartHttpServletRequest multipart,
                                                HttpServletResponse httpResponse) {
        String prompt = param(multipart, "prompt");
        if (prompt == null) {
            throw new GatewayException("INVALID_REQUEST", "prompt is required");
        }
        List<ImageRequest.ImageFile> images = new ArrayList<>(files(multipart, "image"));
        images.addAll(files(multipart, "image[]"));
        if (images.isEmpty()) {
            throw new GatewayException("INVALID_REQUEST", "image is required");
        }
        List<ImageRequest.ImageFile> masks = files(multipart, "mask");
        ImageRequest.ImageFile mask = masks.isEmpty() ? null : masks.getFirst();
        ImageRequest request = baseRequest(multipart)
                .prompt(prompt)
                .quality(param(multipart, "quality"))
                .outputFormat(param(multipart, "output_format"))
                .background(param(multipart, "background"))
                .images(images)
                .mask(mask)
                .build();
        return governedCall(multipart, httpResponse, request, "edit", dispatcher::editImages);
    }

    @PostMapping(value = "/images/variations", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "Vary an image", description = "Returns variations of one image.")
    @ApiResponse(responseCode = "200", description = "Images returned")
    @ApiResponse(responseCode = "400", description = "Invalid request or no provider available")
    @ApiResponse(responseCode = "403", description = "Blocked by policy, PII or guardrail enforcement")
    @ApiResponse(responseCode = "402", description = "Budget cap or per-call cost ceiling exceeded")
    public ResponseEntity<ImagesResponse> variations(MultipartHttpServletRequest multipart,
                                                     HttpServletResponse httpResponse) {
        List<ImageRequest.ImageFile> images = files(multipart, "image");
        if (images.size() != 1) {
            throw new GatewayException("INVALID_REQUEST", "exactly one image is required");
        }
        ImageRequest request = baseRequest(multipart).images(images).build();
        return governedCall(multipart, httpResponse, request, "variation", dispatcher::createImageVariations);
    }

    /**
     * Runs an edit or a variation through the checks: the prompt, if any, as text, and each image as an image part
     * of the same message. The governed prompt goes on; the images go on as sent, because a check that objects to
     * an image refuses the call rather than changing the image.
     */
    private ResponseEntity<ImagesResponse> governedCall(HttpServletRequest httpRequest,
                                                        HttpServletResponse httpResponse, ImageRequest request,
                                                        String operation,
                                                        java.util.function.Function<ImageRequest, ImageResponse> call) {
        String traceId = (String) httpRequest.getAttribute(TraceIdFilter.ATTR);
        List<ContentBlock> content = new ArrayList<>();
        if (request.getPrompt() != null) {
            content.add(new ContentBlock.TextBlock(request.getPrompt()));
        }
        for (ImageRequest.ImageFile image : request.getImages()) {
            content.add(new ContentBlock.ImageBlock(image.contentType(),
                    Base64.getEncoder().encodeToString(image.bytes())));
        }
        ChatRequest governanceView = ChatRequest.builder()
                .model(request.getModel())
                .messages(List.of(MultimodalMessage.builder().role("user").content(content).build()))
                .build();
        ChatExecutionService.planUnits(httpRequest, planned(request.getN(), request.getSize(), request.getQuality()));
        ChatExecutionService.Prepared prep =
                chatExecutionService.prepare(governanceView, httpRequest, httpResponse, traceId);
        FilterContext ctx = prep.ctx();
        try {
            ImageRequest internal = request.toBuilder()
                    .model(prep.request().getModel())
                    .prompt(request.getPrompt() == null ? null : governedPrompt(prep.request(), request.getPrompt()))
                    .build();
            ImageResponse resp = call.apply(internal);
            int imageInputTokens = resp.getUsage() != null ? resp.getUsage().imageInputTokens() : 0;
            record(httpRequest, prep.request(), operation, internal, resp, imageInputTokens);
            return ResponseEntity.ok()
                    .header(TraceIdFilter.HEADER, traceId)
                    .body(external(resp));
        } finally {
            chatExecutionService.releasePriority(ctx);
        }
    }

    /**
     * The images a call asks for, before it is sent: {@code n} of them (one when the request names no number), at the
     * size and quality asked. What the provider made is metered after the call.
     */
    static UsageUnits planned(Integer n, String size, String quality) {
        int count = n == null ? 1 : Math.max(0, n);
        return new UsageUnits(0, count, size, quality, null, 0, null, null, null, 0);
    }

    /** The fields an edit and a variation share, with OpenAI's default model when none is named. */
    private static ImageRequest.ImageRequestBuilder baseRequest(MultipartHttpServletRequest multipart) {
        String model = param(multipart, "model");
        String n = param(multipart, "n");
        Integer count;
        try {
            count = n == null ? null : Integer.valueOf(n);
        } catch (NumberFormatException e) {
            throw new GatewayException("INVALID_REQUEST", "n must be a whole number");
        }
        return ImageRequest.builder()
                .model(model == null ? DEFAULT_MODEL : model)
                .n(count)
                .size(param(multipart, "size"))
                .responseFormat(param(multipart, "response_format"))
                .user(param(multipart, "user"));
    }

    private static String param(MultipartHttpServletRequest multipart, String name) {
        String value = multipart.getParameter(name);
        return value == null || value.isBlank() ? null : value;
    }

    /**
     * The images sent under {@code name}. Each must be a PNG, JPEG or WebP image, as the Images API takes, known by
     * its bytes rather than the type the client declared.
     */
    static List<ImageRequest.ImageFile> files(MultipartHttpServletRequest multipart, String name) {
        List<ImageRequest.ImageFile> out = new ArrayList<>();
        for (MultipartFile file : multipart.getFiles(name)) {
            byte[] bytes;
            try {
                bytes = file.getBytes();
            } catch (IOException e) {
                throw new GatewayException("INVALID_REQUEST", "the uploaded " + name + " could not be read");
            }
            String type = imageType(bytes);
            if (type == null) {
                throw new GatewayException("INVALID_REQUEST", name + " must be a PNG, JPEG or WebP image");
            }
            out.add(new ImageRequest.ImageFile(bytes, file.getOriginalFilename(), type));
        }
        return out;
    }

    /** The media type of a PNG, JPEG or WebP image by its first bytes; null for anything else. */
    static String imageType(byte[] b) {
        if (b.length >= 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') {
            return "image/png";
        }
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
            return "image/webp";
        }
        return null;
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
        if (sent.getImages() != null && !sent.getImages().isEmpty()) {
            // What the caller sent, by hash, so a disputed edit can be matched to its input without storing it.
            fields.put("input_image_sha256", sent.getImages().stream().map(i -> sha256(i.bytes())).toList());
            if (sent.getMask() != null) {
                fields.put("mask_sha256", sha256(sent.getMask().bytes()));
            }
        }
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

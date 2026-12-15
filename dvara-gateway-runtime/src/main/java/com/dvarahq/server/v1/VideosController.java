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
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.VideoJob;
import com.dvarahq.core.model.VideoRequest;
import com.dvarahq.core.provider.LlmProvider;
import com.dvarahq.core.ratelimit.RateLimiter;
import com.dvarahq.server.service.ChatExecutionService;
import com.dvarahq.server.service.ProviderDispatcher;
import com.dvarahq.server.v1.dto.VideoCreateRequest;
import com.dvarahq.server.v1.dto.VideoListResponse;
import com.dvarahq.server.v1.dto.VideoResponse;
import com.dvarahq.server.web.ApiKeyAuthFilter;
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
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code /v1/videos}: video jobs on a provider's video model, in the shape of OpenAI's Videos API. Starting a job
 * runs the prompt, and any starting image, through the same policy, PII and guardrail checks as a chat call; the
 * model works from the governed prompt.
 *
 * <p>The provider runs the job. The gateway keeps which provider holds it and which workspace started it, so a
 * later call reaches the right provider and another workspace's caller gets "not found". The call is metered
 * once, in seconds of video at a resolution, when the gateway first sees the job completed. The record of each
 * response carries the job and its parameters, and a SHA-256 of a starting image and of downloaded content; the
 * video itself is never stored.
 */
@RestController
@RequestMapping("/v1")
@Tag(name = "Videos", description = "Video generation")
public class VideosController {

    /** The model OpenAI uses when the request names none. */
    static final String DEFAULT_MODEL = "sora-2";
    static final Set<String> VARIANTS = Set.of("video", "thumbnail", "spritesheet");
    static final int MAX_LIST = 100;

    private final ProviderDispatcher dispatcher;
    private final RateLimiter rateLimiter;
    private final ChatExecutionService chatExecutionService;
    private final VideoJobs jobs;

    @org.springframework.beans.factory.annotation.Autowired
    public VideosController(ProviderDispatcher dispatcher, RateLimiter rateLimiter,
                            ChatExecutionService chatExecutionService) {
        this(dispatcher, rateLimiter, chatExecutionService, new VideoJobs());
    }

    VideosController(ProviderDispatcher dispatcher, RateLimiter rateLimiter,
                     ChatExecutionService chatExecutionService, VideoJobs jobs) {
        this.dispatcher = dispatcher;
        this.rateLimiter = rateLimiter;
        this.chatExecutionService = chatExecutionService;
        this.jobs = jobs;
    }

    @PostMapping(value = "/videos", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Create a video", description = "Starts a video job from a prompt.")
    @ApiResponse(responseCode = "200", description = "Job started")
    @ApiResponse(responseCode = "400", description = "Invalid request or no provider available")
    @ApiResponse(responseCode = "403", description = "Blocked by policy, PII or guardrail enforcement")
    @ApiResponse(responseCode = "402", description = "Budget cap or per-call cost ceiling exceeded")
    public ResponseEntity<VideoResponse> create(@Valid @RequestBody VideoCreateRequest body,
                                                HttpServletRequest httpRequest,
                                                HttpServletResponse httpResponse) {
        VideoRequest request = VideoRequest.builder()
                .model(blankToNull(body.getModel()) == null ? DEFAULT_MODEL : body.getModel())
                .prompt(body.getPrompt())
                .seconds(body.getSeconds() == null ? null : String.valueOf(body.getSeconds()))
                .size(blankToNull(body.getSize()))
                .build();
        return start(httpRequest, httpResponse, request);
    }

    @PostMapping(value = "/videos", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "Create a video from an image", description = "Starts a video job from a prompt and an image.")
    @ApiResponse(responseCode = "200", description = "Job started")
    public ResponseEntity<VideoResponse> createMultipart(MultipartHttpServletRequest multipart,
                                                         HttpServletResponse httpResponse) {
        String prompt = blankToNull(multipart.getParameter("prompt"));
        if (prompt == null) {
            throw new GatewayException("INVALID_REQUEST", "prompt is required");
        }
        String model = blankToNull(multipart.getParameter("model"));
        MultipartFile file = multipart.getFile("input_reference");
        VideoRequest.InputReference reference = null;
        if (file != null && !file.isEmpty()) {
            byte[] bytes;
            try {
                bytes = file.getBytes();
            } catch (IOException e) {
                throw new GatewayException("INVALID_REQUEST", "the uploaded input_reference could not be read");
            }
            String type = imageType(bytes);
            if (type == null) {
                throw new GatewayException("INVALID_REQUEST", "input_reference must be a PNG, JPEG or WebP image");
            }
            reference = new VideoRequest.InputReference(bytes, file.getOriginalFilename(), type);
        }
        VideoRequest request = VideoRequest.builder()
                .model(model == null ? DEFAULT_MODEL : model)
                .prompt(prompt)
                .seconds(blankToNull(multipart.getParameter("seconds")))
                .size(blankToNull(multipart.getParameter("size")))
                .inputReference(reference)
                .build();
        return start(multipart, httpResponse, request);
    }

    @GetMapping("/videos/{id}")
    @Operation(summary = "Retrieve a video job", description = "Returns the job as it stands.")
    @ApiResponse(responseCode = "200", description = "The job")
    @ApiResponse(responseCode = "404", description = "No such job for this caller")
    public ResponseEntity<VideoResponse> retrieve(@PathVariable String id, HttpServletRequest httpRequest) {
        VideoJobs.Job job = owned(id, httpRequest);
        dispatcher.stampVideoCall(job.provider, job.model);
        VideoJob state = provider(job).getVideo(job.model, job.providerJobId);
        meterIfDone(httpRequest, job, state);
        httpRequest.setAttribute(AuditResponseFilter.ATTR_VIDEOS, auditFields("retrieve", job, state, null));
        return ResponseEntity.ok().header(TraceIdFilter.HEADER, traceId(httpRequest)).body(external(job, state));
    }

    @GetMapping("/videos/{id}/content")
    @Operation(summary = "Download video content", description = "Streams a finished job's video, thumbnail or spritesheet.")
    @ApiResponse(responseCode = "200", description = "The content")
    @ApiResponse(responseCode = "404", description = "No such job for this caller")
    public void content(@PathVariable String id, @RequestParam(required = false) String variant,
                        HttpServletRequest httpRequest, HttpServletResponse httpResponse) throws IOException {
        String which = blankToNull(variant) == null ? "video" : variant;
        if (!VARIANTS.contains(which)) {
            throw new GatewayException("INVALID_REQUEST", "variant must be video, thumbnail or spritesheet");
        }
        VideoJobs.Job job = owned(id, httpRequest);
        dispatcher.stampVideoCall(job.provider, job.model);
        LlmProvider provider = provider(job);
        if (!job.metered) {
            meterIfDone(httpRequest, job, provider.getVideo(job.model, job.providerJobId));
        }
        MessageDigest digest = sha256();
        long[] written = {0};
        httpResponse.setHeader(TraceIdFilter.HEADER, traceId(httpRequest));
        provider.downloadVideo(job.model, job.providerJobId, which, (contentType, length) -> {
            httpResponse.setContentType(contentType != null ? contentType : "application/octet-stream");
            if (length >= 0) {
                httpResponse.setContentLengthLong(length);
            }
            OutputStream out = new DigestOutputStream(httpResponse.getOutputStream(), digest);
            return new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    out.write(b);
                    written[0]++;
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    out.write(b, off, len);
                    written[0] += len;
                }

                @Override
                public void flush() throws IOException {
                    out.flush();
                }
            };
        });
        Map<String, Object> fields = auditFields("content", job, null, null);
        fields.put("variant", which);
        fields.put("bytes", written[0]);
        fields.put("content_sha256", HexFormat.of().formatHex(digest.digest()));
        httpRequest.setAttribute(AuditResponseFilter.ATTR_VIDEOS, fields);
    }

    @GetMapping("/videos")
    @Operation(summary = "List video jobs", description = "The caller's jobs on this gateway, newest first.")
    @ApiResponse(responseCode = "200", description = "The jobs")
    public ResponseEntity<VideoListResponse> list(@RequestParam(required = false) Integer limit,
                                                  HttpServletRequest httpRequest) {
        int max = limit == null || limit <= 0 ? 20 : Math.min(limit, MAX_LIST);
        List<VideoJobs.Job> mine = jobs.list(workspace(httpRequest), max + 1);
        List<VideoResponse> data = new ArrayList<>();
        for (VideoJobs.Job job : mine.subList(0, Math.min(max, mine.size()))) {
            data.add(VideoResponse.builder().id(job.id).model(job.model)
                    .createdAt(job.created.getEpochSecond()).build());
        }
        return ResponseEntity.ok().header(TraceIdFilter.HEADER, traceId(httpRequest))
                .body(VideoListResponse.builder().data(data).hasMore(mine.size() > max).build());
    }

    @DeleteMapping("/videos/{id}")
    @Operation(summary = "Delete a video job", description = "Deletes the job and its content on the provider.")
    @ApiResponse(responseCode = "200", description = "Deleted")
    @ApiResponse(responseCode = "404", description = "No such job for this caller")
    public ResponseEntity<VideoResponse> delete(@PathVariable String id, HttpServletRequest httpRequest) {
        VideoJobs.Job job = owned(id, httpRequest);
        dispatcher.stampVideoCall(job.provider, job.model);
        VideoJob state = provider(job).deleteVideo(job.model, job.providerJobId);
        jobs.remove(job.id);
        httpRequest.setAttribute(AuditResponseFilter.ATTR_VIDEOS, auditFields("delete", job, state, null));
        VideoResponse body = VideoResponse.builder().id(job.id).model(job.model).deleted(true).build();
        return ResponseEntity.ok().header(TraceIdFilter.HEADER, traceId(httpRequest)).body(body);
    }

    private ResponseEntity<VideoResponse> start(HttpServletRequest httpRequest, HttpServletResponse httpResponse,
                                                VideoRequest request) {
        String traceId = traceId(httpRequest);
        List<ContentBlock> content = new ArrayList<>();
        content.add(new ContentBlock.TextBlock(request.getPrompt()));
        if (request.getInputReference() != null) {
            content.add(new ContentBlock.ImageBlock(request.getInputReference().contentType(),
                    Base64.getEncoder().encodeToString(request.getInputReference().bytes())));
        }
        ChatRequest governanceView = ChatRequest.builder()
                .model(request.getModel())
                .messages(List.of(MultimodalMessage.builder().role("user").content(content).build()))
                .build();
        // The seconds of video asked for, at the size asked; a request that names no length plans the default length.
        ChatExecutionService.planUnits(httpRequest, planned(request));
        ChatExecutionService.Prepared prep =
                chatExecutionService.prepare(governanceView, httpRequest, httpResponse, traceId);
        FilterContext ctx = prep.ctx();
        try {
            VideoRequest internal = request.toBuilder()
                    .model(prep.request().getModel())
                    .prompt(governedPrompt(prep.request(), request.getPrompt()))
                    .build();
            VideoJob started = dispatcher.createVideo(internal);
            String provider = (String) httpRequest.getAttribute(com.dvarahq.server.web.AccessLogFilter.ATTR_PROVIDER);
        VideoJobs.Job job = jobs.add(started.getId(), provider, internal.getModel(), workspace(httpRequest),
                    (String) httpRequest.getAttribute(ApiKeyAuthFilter.API_KEY_ID_ATTR));
            // The rate-limit filter reserved an estimate in tokens; a video uses none, so the reservation is freed.
            var settlement = ChatExecutionService.TokenSettlement.capture(httpRequest);
            if (settlement.reserved() > 0) {
                rateLimiter.reconcileTokens(settlement.limiterKey(), settlement.reserved(), 0,
                        settlement.reservationId());
            }
            meterIfDone(httpRequest, job, started);
            httpRequest.setAttribute(AuditResponseFilter.ATTR_VIDEOS,
                    auditFields("create", job, started, internal));
            return ResponseEntity.ok().header(TraceIdFilter.HEADER, traceId).body(external(job, started));
        } finally {
            chatExecutionService.releasePriority(ctx);
        }
    }

    /** Records the job's usage the first time the gateway sees it completed, and never again. */
    void meterIfDone(HttpServletRequest httpRequest, VideoJobs.Job job, VideoJob state) {
        if (state == null || !state.isCompleted() || job.metered) {
            return;
        }
        synchronized (job) {
            if (job.metered) {
                return;
            }
            job.metered = true;
        }
        UsageUnits units = new UsageUnits(0, 0, null, null, null, 0, null, seconds(state.getSeconds()),
                state.getSize(), 0);
        chatExecutionService.persistVideoUsage(httpRequest, ChatRequest.builder().model(job.model).build(),
                job.apiKeyId, units);
    }

    /** What the record of the response says about a video call. */
    static Map<String, Object> auditFields(String operation, VideoJobs.Job job, VideoJob state, VideoRequest sent) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("operation", operation);
        fields.put("job_id", job.id);
        fields.put("model", job.model);
        if (sent != null) {
            putIfSet(fields, "seconds", sent.getSeconds());
            putIfSet(fields, "size", sent.getSize());
            if (sent.getInputReference() != null) {
                // What the caller sent, by hash, so a disputed video can be matched to its input without storing it.
                fields.put("input_reference_sha256",
                        HexFormat.of().formatHex(sha256().digest(sent.getInputReference().bytes())));
            }
        }
        if (state != null) {
            putIfSet(fields, "status", state.getStatus());
            if (state.isCompleted()) {
                putIfSet(fields, "video_seconds", state.getSeconds());
                putIfSet(fields, "video_resolution", state.getSize());
            }
        }
        return fields;
    }

    static VideoResponse external(VideoJobs.Job job, VideoJob state) {
        VideoResponse.VideoResponseBuilder b = VideoResponse.builder()
                .id(job.id)
                .model(job.model)
                .status(state.getStatus())
                .progress(state.getProgress())
                .seconds(state.getSeconds())
                .size(state.getSize())
                .createdAt(state.getCreatedAt() != null ? state.getCreatedAt() : job.created.getEpochSecond())
                .completedAt(state.getCompletedAt())
                .expiresAt(state.getExpiresAt());
        if (state.getErrorCode() != null || state.getErrorMessage() != null) {
            b.error(new VideoResponse.Error(state.getErrorCode(), state.getErrorMessage()));
        }
        return b.build();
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

    private VideoJobs.Job owned(String id, HttpServletRequest httpRequest) {
        return jobs.find(id, workspace(httpRequest))
                .orElseThrow(() -> new GatewayException("VIDEO_NOT_FOUND", "No video job " + id));
    }

    private LlmProvider provider(VideoJobs.Job job) {
        return dispatcher.videoProvider(job.provider);
    }

    private static String workspace(HttpServletRequest httpRequest) {
        return (String) httpRequest.getAttribute("workspaceId");
    }

    private static String traceId(HttpServletRequest httpRequest) {
        return (String) httpRequest.getAttribute(TraceIdFilter.ATTR);
    }

    /**
     * The length a provider makes when a request names none. This endpoint follows OpenAI's Videos API, whose
     * default is 4 seconds, and every provider it serves keeps that default.
     */
    static final BigDecimal DEFAULT_SECONDS = new BigDecimal("4");

    /**
     * The video a job asks for, before it is started: its seconds at its size. A request that names no length plans
     * {@link #DEFAULT_SECONDS}, the length the provider will make. A length that is not a positive number plans none,
     * since the provider refuses it. The provider's answer is metered when the job completes.
     */
    static UsageUnits planned(VideoRequest request) {
        BigDecimal asked = request.getSeconds() == null || request.getSeconds().isBlank()
                ? DEFAULT_SECONDS
                : seconds(request.getSeconds());
        if (asked == null || asked.signum() <= 0) {
            return UsageUnits.NONE;
        }
        return new UsageUnits(0, 0, null, null, null, 0, null, asked, request.getSize(), 0);
    }

    private static BigDecimal seconds(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static void putIfSet(Map<String, Object> map, String key, Object value) {
        if (value != null && !(value instanceof String s && s.isBlank())) {
            map.put(key, value);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }
}

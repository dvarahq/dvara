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
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.TranscriptionRequest;
import com.dvarahq.core.model.TranscriptionResponse;
import com.dvarahq.core.ratelimit.RateLimiter;
import com.dvarahq.server.service.ChatExecutionService;
import com.dvarahq.server.service.ProviderDispatcher;
import com.dvarahq.server.web.AuditResponseFilter;
import com.dvarahq.server.web.TraceIdFilter;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;

import java.io.IOException;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@code POST /v1/audio/transcriptions}: speech to text, in the shape of OpenAI's Audio API.
 *
 * <p>The file must be audio, judged by its bytes: MP3, MP4 or M4A, WAV, WebM, Ogg or FLAC. Anything else is refused
 * before any call. The audio goes to the provider as sent; no text check can read it. The optional prompt runs
 * through the same policy, PII and guardrail checks as a chat message, via {@link ChatExecutionService#prepare}, and
 * the governed prompt is what the model gets.
 *
 * <p>The transcript is new text the workspace now holds, so it runs through the output checks a chat answer gets,
 * PII redaction and the output guardrails, before the caller sees it. A check that refuses it refuses the call.
 *
 * <p>The call is metered in audio seconds: the length the provider reports, or else the length read from the file's
 * header (WAV and MP3). When neither is known, no seconds are recorded and the call is left unpriced rather than
 * priced at zero. The audit record carries the model, the language, the length and a SHA-256 of the audio, never
 * the audio or the transcript. Streaming is not served here.
 */
@RestController
@RequestMapping("/v1")
@Tag(name = "Audio", description = "Speech to text")
public class AudioTranscriptionsController {

    /** The response formats served: OpenAI's json, text and verbose_json. */
    static final Set<String> FORMATS = Set.of("json", "text", "verbose_json");

    private static final Pattern LANGUAGE = Pattern.compile("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})?");

    private final ProviderDispatcher dispatcher;
    private final RateLimiter rateLimiter;
    private final ChatExecutionService chatExecutionService;

    public AudioTranscriptionsController(ProviderDispatcher dispatcher, RateLimiter rateLimiter,
                                         ChatExecutionService chatExecutionService) {
        this.dispatcher = dispatcher;
        this.rateLimiter = rateLimiter;
        this.chatExecutionService = chatExecutionService;
    }

    @PostMapping(value = "/audio/transcriptions", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(summary = "Transcribe audio", description = "Returns the text spoken in an audio file.")
    @ApiResponse(responseCode = "200", description = "Transcript returned")
    @ApiResponse(responseCode = "400", description = "Invalid request, not audio, or no provider available")
    @ApiResponse(responseCode = "403", description = "Blocked by policy, PII or guardrail enforcement")
    @ApiResponse(responseCode = "402", description = "Budget cap or per-call cost ceiling exceeded")
    public ResponseEntity<?> transcriptions(MultipartHttpServletRequest multipart,
                                            HttpServletResponse httpResponse) {
        if ("true".equalsIgnoreCase(param(multipart, "stream"))) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY",
                    "stream=true is not supported on /v1/audio/transcriptions; send the request without it.");
        }
        String model = param(multipart, "model");
        if (model == null) {
            throw new GatewayException("INVALID_REQUEST", "model is required");
        }
        String format = param(multipart, "response_format");
        format = format == null ? "json" : format.toLowerCase(java.util.Locale.ROOT);
        if ("srt".equals(format) || "vtt".equals(format)) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY",
                    "response_format=" + format + " is not served; use json, text or verbose_json.");
        }
        if (!FORMATS.contains(format)) {
            throw new GatewayException("INVALID_REQUEST", "response_format must be json, text or verbose_json");
        }
        if (multipart.getParameter("timestamp_granularities[]") != null
                || multipart.getParameter("timestamp_granularities") != null) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY",
                    "timestamp_granularities is not served; send the request without it.");
        }
        String language = param(multipart, "language");
        if (language != null && !LANGUAGE.matcher(language).matches()) {
            throw new GatewayException("INVALID_REQUEST", "language must be a language code, such as en");
        }
        Double temperature = temperature(param(multipart, "temperature"));
        TranscriptionRequest.AudioFile audio = audio(multipart);
        String prompt = param(multipart, "prompt");

        String traceId = (String) multipart.getAttribute(TraceIdFilter.ATTR);
        List<ContentBlock> content = new ArrayList<>();
        if (prompt != null) {
            content.add(new ContentBlock.TextBlock(prompt));
        }
        ChatRequest governanceView = ChatRequest.builder()
                .model(model)
                .messages(List.of(MultimodalMessage.builder().role("user").content(content).build()))
                .build();
        // The seconds of audio uploaded, when the file's header says (WAV and MP3); otherwise none are planned.
        BigDecimal headerSeconds = AudioFiles.durationSeconds(audio.bytes(), audio.contentType());
        ChatExecutionService.planUnits(multipart,
                new UsageUnits(0, 0, null, null, headerSeconds, 0, null, null, null, 0));
        ChatExecutionService.Prepared prep =
                chatExecutionService.prepare(governanceView, multipart, httpResponse, traceId);
        FilterContext ctx = prep.ctx();
        try {
            TranscriptionRequest internal = TranscriptionRequest.builder()
                    .model(prep.request().getModel())
                    .audio(audio)
                    .language(language)
                    .prompt(prompt == null ? null : GovernedText.firstText(prep.request(), prompt))
                    .temperature(temperature)
                    .build();
            TranscriptionResponse heard = dispatcher.transcribe(internal);
            String governedText = chatExecutionService.governOutputText(prep.request(), heard.getText(), ctx);
            String transcript = governedText != null ? governedText : "";

            BigDecimal seconds = heard.getDurationSeconds();
            String source = seconds != null ? "provider" : null;
            if (seconds == null) {
                seconds = headerSeconds;
                source = seconds != null ? "header" : null;
            }
            record(multipart, prep.request(), internal, heard, seconds, source, format);

            String spoken = heard.getLanguage() != null ? heard.getLanguage() : language;
            ResponseEntity.BodyBuilder ok = ResponseEntity.ok().header(TraceIdFilter.HEADER, traceId);
            return switch (format) {
                case "text" -> ok.contentType(MediaType.TEXT_PLAIN).body(transcript);
                case "verbose_json" -> {
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("task", "transcribe");
                    body.put("language", spoken);
                    body.put("duration", seconds);
                    body.put("text", transcript);
                    yield ok.contentType(MediaType.APPLICATION_JSON).body(body);
                }
                default -> ok.contentType(MediaType.APPLICATION_JSON).body(Map.of("text", transcript));
            };
        } finally {
            chatExecutionService.releasePriority(ctx);
        }
    }

    /**
     * Meters the call and leaves its audit fields for the record of the response. Seconds that nobody measured are
     * left out, so the call carries no audio seconds and is not priced, rather than priced at zero.
     */
    void record(HttpServletRequest httpRequest, ChatRequest governed, TranscriptionRequest sent,
                TranscriptionResponse heard, BigDecimal seconds, String source, String format) {
        UsageUnits units = new UsageUnits(0, 0, null, null, seconds, 0, null, null, null, 0);
        TranscriptionResponse.Usage tokens = heard.getUsage();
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
        chatExecutionService.persistTranscriptionUsage(httpRequest, governed, usage);
        httpRequest.setAttribute(AuditResponseFilter.ATTR_AUDIO, auditFields(sent, heard, seconds, source, format));
    }

    /** What the record of the response says about a transcription: never the audio, never the transcript. */
    static Map<String, Object> auditFields(TranscriptionRequest sent, TranscriptionResponse heard,
                                           BigDecimal seconds, String source, String format) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("operation", "transcription");
        fields.put("model", sent.getModel());
        putIfSet(fields, "language", heard.getLanguage() != null ? heard.getLanguage() : sent.getLanguage());
        fields.put("media_type", sent.getAudio().contentType());
        fields.put("audio_bytes", sent.getAudio().bytes().length);
        fields.put("audio_sha256", sha256(sent.getAudio().bytes()));
        fields.put("response_format", format);
        if (seconds != null) {
            fields.put("audio_seconds", seconds);
            fields.put("audio_seconds_source", source);
        } else {
            fields.put("audio_seconds_measured", false);
        }
        return fields;
    }

    /** The one file under {@code file}, which must be audio by its bytes. */
    static TranscriptionRequest.AudioFile audio(MultipartHttpServletRequest multipart) {
        List<MultipartFile> files = multipart.getFiles("file");
        if (files.size() != 1) {
            throw new GatewayException("INVALID_REQUEST", "exactly one file is required");
        }
        MultipartFile file = files.getFirst();
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new GatewayException("INVALID_REQUEST", "the uploaded file could not be read");
        }
        String type = AudioFiles.mediaType(bytes);
        if (type == null) {
            throw new GatewayException("INVALID_REQUEST",
                    "file must be audio: MP3, MP4 or M4A, WAV, WebM, Ogg or FLAC");
        }
        return new TranscriptionRequest.AudioFile(bytes, file.getOriginalFilename(), type);
    }

    private static Double temperature(String value) {
        if (value == null) {
            return null;
        }
        try {
            double t = Double.parseDouble(value);
            if (t < 0 || t > 1) {
                throw new NumberFormatException();
            }
            return t;
        } catch (NumberFormatException e) {
            throw new GatewayException("INVALID_REQUEST", "temperature must be a number from 0 to 1");
        }
    }

    private static String param(MultipartHttpServletRequest multipart, String name) {
        String value = multipart.getParameter(name);
        return value == null || value.isBlank() ? null : value;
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

    /** The first text of a governed request, as the checks left it. */
    static final class GovernedText {
        private GovernedText() {
        }

        static String firstText(ChatRequest governed, String original) {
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
    }
}

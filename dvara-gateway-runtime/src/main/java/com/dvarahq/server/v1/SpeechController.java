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
import com.dvarahq.core.model.SpeechRequest;
import com.dvarahq.core.model.SpeechResponse;
import com.dvarahq.server.service.ChatExecutionService;
import com.dvarahq.server.service.ProviderDispatcher;
import com.dvarahq.server.v1.dto.SpeechCreateRequest;
import com.dvarahq.server.web.AuditResponseFilter;
import com.dvarahq.server.web.TraceIdFilter;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code POST /v1/audio/speech}. The text runs through the same policy, PII and guardrail checks as a chat call,
 * via {@link ChatExecutionService#prepare}, and the governed text is what the model speaks.
 *
 * <p>The audio is passed on as it arrives, in chunks, so the caller hears the start before the provider has
 * finished. The call is metered as characters: the length of the text the model spoke. The audit record carries the
 * voice, the format and a SHA-256 of the audio, computed over the stream; neither the text nor the audio is stored.
 */
@RestController
@RequestMapping("/v1")
@Tag(name = "Audio", description = "Text to speech")
public class SpeechController {

    private static final Logger log = LoggerFactory.getLogger(SpeechController.class);

    /** The formats OpenAI's speech API names. A provider maps them to its own or refuses one it can't make. */
    static final Set<String> FORMATS = Set.of("mp3", "opus", "aac", "flac", "wav", "pcm");

    private final ProviderDispatcher dispatcher;
    private final ChatExecutionService chatExecutionService;

    public SpeechController(ProviderDispatcher dispatcher, ChatExecutionService chatExecutionService) {
        this.dispatcher = dispatcher;
        this.chatExecutionService = chatExecutionService;
    }

    @PostMapping("/audio/speech")
    @Operation(summary = "Create speech", description = "Returns audio of the text, streamed as it is made.")
    @ApiResponse(responseCode = "200", description = "Audio returned")
    @ApiResponse(responseCode = "400", description = "Invalid request or no provider available")
    @ApiResponse(responseCode = "403", description = "Blocked by policy, PII or guardrail enforcement")
    @ApiResponse(responseCode = "402", description = "Budget cap or per-call cost ceiling exceeded")
    public void speech(@Valid @RequestBody SpeechCreateRequest request,
                       HttpServletRequest httpRequest,
                       HttpServletResponse httpResponse) throws IOException {
        if (request.getStreamFormat() != null && !"audio".equalsIgnoreCase(request.getStreamFormat())) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY",
                    "stream_format=" + request.getStreamFormat() + " is not supported on /v1/audio/speech; "
                    + "leave it out, and the audio streams as it is made.");
        }
        String format = request.getResponseFormat();
        if (format != null && !FORMATS.contains(format)) {
            throw new GatewayException("INVALID_REQUEST",
                    "response_format must be one of " + FORMATS + ", not '" + format + "'.");
        }
        String traceId = (String) httpRequest.getAttribute(TraceIdFilter.ATTR);

        ChatRequest governanceView = ChatRequest.builder()
                .model(request.getModel())
                .messages(List.of(MultimodalMessage.user(request.getInput())))
                .build();
        // The characters the call sends to speech, before the checks; the spoken text is metered after the call.
        ChatExecutionService.planUnits(httpRequest,
                new UsageUnits(0, 0, null, null, null, request.getInput().length(), null, null, null, 0));
        ChatExecutionService.Prepared prep =
                chatExecutionService.prepare(governanceView, httpRequest, httpResponse, traceId);
        FilterContext ctx = prep.ctx();
        try {
            String spoken = governedText(prep.request(), request.getInput());
            SpeechRequest internal = SpeechRequest.builder()
                    .model(prep.request().getModel())
                    .input(spoken)
                    .voice(request.getVoice())
                    .responseFormat(format)
                    .speed(request.getSpeed())
                    .instructions(request.getInstructions())
                    .build();
            try (SpeechResponse audio = dispatcher.speech(internal)) {
                httpResponse.setStatus(HttpServletResponse.SC_OK);
                httpResponse.setContentType(audio.contentType() != null
                        ? audio.contentType() : contentTypeFor(format));
                httpResponse.setHeader(TraceIdFilter.HEADER, traceId);
                Relayed relayed = relay(audio.audio(), httpResponse.getOutputStream());
                UsageUnits units = new UsageUnits(0, 0, null, null, null, spoken.length(), null, null, null, 0);
                chatExecutionService.persistUnitUsage(httpRequest, prep.request(), units);
                httpRequest.setAttribute(AuditResponseFilter.ATTR_SPEECH,
                        auditFields(internal, relayed, units));
            }
        } finally {
            chatExecutionService.releasePriority(ctx);
        }
    }

    /** What was passed on: how many bytes, their SHA-256, and whether the provider's stream ended whole. */
    record Relayed(long bytes, String sha256, boolean complete) {}

    /**
     * Copies the audio to the caller as it arrives, flushing each chunk, and hashes it on the way. A caller who goes
     * away, or a provider stream that breaks, ends the copy; what was passed on is still recorded.
     */
    static Relayed relay(InputStream in, OutputStream out) {
        MessageDigest digest = sha256();
        byte[] buf = new byte[16 * 1024];
        long total = 0;
        boolean complete = true;
        try {
            int n;
            while ((n = in.read(buf)) != -1) {
                digest.update(buf, 0, n);
                out.write(buf, 0, n);
                out.flush();
                total += n;
            }
        } catch (IOException e) {
            complete = false;
            log.warn("Speech stream ended early after {} bytes: {}", total, e.getMessage());
        }
        return new Relayed(total, HexFormat.of().formatHex(digest.digest()), complete);
    }

    /** What the record of the response says about a speech call: the parameters, and a hash of the audio. */
    static Map<String, Object> auditFields(SpeechRequest sent, Relayed relayed, UsageUnits units) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("voice", sent.getVoice());
        if (sent.getResponseFormat() != null) {
            fields.put("response_format", sent.getResponseFormat());
        }
        if (sent.getSpeed() != null) {
            fields.put("speed", sent.getSpeed());
        }
        fields.putAll(units.asMap());
        fields.put("audio_bytes", relayed.bytes());
        fields.put("audio_sha256", relayed.sha256());
        if (!relayed.complete()) {
            fields.put("audio_complete", false);
        }
        return fields;
    }

    /** The text after the checks: the governed request's first text, or the caller's when it has none. */
    static String governedText(ChatRequest governed, String original) {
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

    /** The media type of {@code format}, for a provider that sends none; mp3 when the request named none. */
    static String contentTypeFor(String format) {
        return switch (format == null ? "mp3" : format) {
            case "opus" -> "audio/ogg";
            case "aac" -> "audio/aac";
            case "flac" -> "audio/flac";
            case "wav" -> "audio/wav";
            case "pcm" -> "audio/pcm";
            default -> "audio/mpeg";
        };
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }
}

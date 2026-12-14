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
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.server.service.ChatExecutionService;
import com.dvarahq.server.service.ProviderDispatcher;
import com.dvarahq.server.v1.dto.ModerationRequest;
import com.dvarahq.server.v1.dto.ModerationResponse;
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

import java.util.ArrayList;
import java.util.List;

/**
 * {@code POST /v1/moderations}: asks a provider's moderation model whether text is harmful.
 *
 * <p>The call runs the same governance as chat, through {@link ChatExecutionService#prepare}: policy, PII,
 * guardrails and the audit record. Each input string is one user message, and the text sent on is taken back
 * off the governed request, so a PII {@code REDACT} applies to what the moderation model sees.
 *
 * <p>Only text is accepted. An input array of image or text parts is refused rather than relayed, because
 * the parts a filter cannot read would reach the provider unchecked.
 *
 * <p>A moderation call reports no tokens, so it adds nothing to the token ledger or the token rate window.
 */
@RestController
@RequestMapping("/v1")
@Tag(name = "Moderations", description = "Content moderation")
public class ModerationController {

    /** The model OpenAI uses when the request names none. */
    static final String DEFAULT_MODEL = "omni-moderation-latest";

    private final ProviderDispatcher dispatcher;
    private final ChatExecutionService chatExecutionService;

    public ModerationController(ProviderDispatcher dispatcher, ChatExecutionService chatExecutionService) {
        this.dispatcher = dispatcher;
        this.chatExecutionService = chatExecutionService;
    }

    @PostMapping("/moderations")
    @Operation(summary = "Classify content", description = "Returns the provider's moderation verdict for each input.")
    @ApiResponse(responseCode = "200", description = "Moderation results returned")
    @ApiResponse(responseCode = "400", description = "Invalid request or no provider available")
    @ApiResponse(responseCode = "403", description = "Blocked by policy, PII or guardrail enforcement")
    public ResponseEntity<ModerationResponse> moderations(@Valid @RequestBody ModerationRequest request,
                                                          HttpServletRequest httpRequest,
                                                          HttpServletResponse httpResponse) {
        List<String> inputs = texts(request.getInput());
        String model = request.getModel() == null || request.getModel().isBlank()
                ? DEFAULT_MODEL : request.getModel();
        String traceId = (String) httpRequest.getAttribute(TraceIdFilter.ATTR);

        ChatRequest governanceView = ChatRequest.builder()
                .model(model)
                .messages(inputs.stream().map(MultimodalMessage::user).toList())
                .build();
        ChatExecutionService.Prepared prep =
                chatExecutionService.prepare(governanceView, httpRequest, httpResponse, traceId);
        FilterContext ctx = prep.ctx();

        List<String> governed = governedTexts(prep.request(), inputs);
        Object input = request.getInput() instanceof String ? governed.getFirst() : governed;
        try {
            com.dvarahq.core.model.ModerationResponse resp = dispatcher.moderate(
                    com.dvarahq.core.model.ModerationRequest.builder()
                            .model(prep.request().getModel())
                            .input(input)
                            .build());
            return ResponseEntity.ok()
                    .header(TraceIdFilter.HEADER, traceId)
                    .body(new ModerationResponse(resp.getId(), resp.getModel(), resp.getResults()));
        } finally {
            chatExecutionService.releasePriority(ctx);
        }
    }

    /** The input's texts, in order. Anything but a string or a non-empty array of strings is refused. */
    static List<String> texts(Object input) {
        if (input instanceof String s) {
            return List.of(s);
        }
        if (input instanceof List<?> list && !list.isEmpty() && list.stream().allMatch(e -> e instanceof String)) {
            return list.stream().map(String.class::cast).toList();
        }
        throw new GatewayException("UNSUPPORTED_CAPABILITY",
                "input must be a string or an array of strings; image and multi-part inputs are not accepted.");
    }

    /**
     * One text per message of the governed request. If the pipeline changed the number of messages, the
     * caller's texts are used, rather than pairing texts with the wrong inputs.
     */
    private static List<String> governedTexts(ChatRequest governed, List<String> original) {
        if (governed == null || governed.getMessages() == null || governed.getMessages().size() != original.size()) {
            return original;
        }
        List<String> out = new ArrayList<>(original.size());
        for (int i = 0; i < original.size(); i++) {
            MultimodalMessage m = governed.getMessages().get(i);
            String fallback = original.get(i);
            out.add(m == null || m.getContent() == null ? fallback : m.getContent().stream()
                    .filter(b -> b instanceof ContentBlock.TextBlock)
                    .map(b -> ((ContentBlock.TextBlock) b).text())
                    .filter(t -> t != null)
                    .findFirst()
                    .orElse(fallback));
        }
        return out;
    }
}

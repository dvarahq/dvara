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

import com.dvarahq.core.filter.FilterContext;
import com.dvarahq.core.metering.UsageUnits;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.server.service.ChatExecutionService;
import com.dvarahq.server.service.ProviderDispatcher;
import com.dvarahq.server.v1.dto.RerankRequest;
import com.dvarahq.server.v1.dto.RerankResponse;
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
 * {@code POST /v1/rerank}: orders documents by how well each answers a query, in Cohere's request and response
 * shape.
 *
 * <p>The call runs the same governance as chat, through {@link ChatExecutionService#prepare}: the query and each
 * document are one user message each, so policy, PII and guardrails read every one of them, and the texts sent on
 * are taken back off the governed request. A PII {@code REDACT} therefore applies to what the rerank model sees,
 * and a retrieved document that carries an injection is checked before it reaches the model.
 *
 * <p>A rerank call is billed in searches, not tokens: it adds a usage row with the searches the provider
 * reported, or one when it reported none, and nothing to the token rate window.
 */
@RestController
@RequestMapping("/v1")
@Tag(name = "Rerank", description = "Document reranking")
public class RerankController {

    private final ProviderDispatcher dispatcher;
    private final ChatExecutionService chatExecutionService;

    public RerankController(ProviderDispatcher dispatcher, ChatExecutionService chatExecutionService) {
        this.dispatcher = dispatcher;
        this.chatExecutionService = chatExecutionService;
    }

    @PostMapping("/rerank")
    @Operation(summary = "Rerank documents", description = "Returns the documents' indexes, most relevant first.")
    @ApiResponse(responseCode = "200", description = "Ranked results returned")
    @ApiResponse(responseCode = "400", description = "Invalid request or no provider available")
    @ApiResponse(responseCode = "403", description = "Blocked by policy, PII or guardrail enforcement")
    public ResponseEntity<RerankResponse> rerank(@Valid @RequestBody RerankRequest request,
                                                 HttpServletRequest httpRequest,
                                                 HttpServletResponse httpResponse) {
        String traceId = (String) httpRequest.getAttribute(TraceIdFilter.ATTR);
        List<String> texts = new ArrayList<>(request.getDocuments().size() + 1);
        texts.add(request.getQuery());
        texts.addAll(request.getDocuments());

        ChatRequest governanceView = ChatRequest.builder()
                .model(request.getModel())
                .messages(texts.stream().map(MultimodalMessage::user).toList())
                .build();
        ChatExecutionService.Prepared prep =
                chatExecutionService.prepare(governanceView, httpRequest, httpResponse, traceId);
        FilterContext ctx = prep.ctx();

        List<String> governed = governedTexts(prep.request(), texts);
        String query = governed.getFirst();
        List<String> documents = governed.subList(1, governed.size());
        try {
            com.dvarahq.core.model.RerankResponse resp = dispatcher.rerank(
                    com.dvarahq.core.model.RerankRequest.builder()
                            .model(prep.request().getModel())
                            .query(query)
                            .documents(documents)
                            .topN(request.getTopN())
                            .build());
            int searches = resp.getSearches() > 0 ? resp.getSearches() : 1;
            chatExecutionService.persistUnitUsage(httpRequest, prep.request(),
                    new UsageUnits(0, 0, null, null, null, 0, null, null, null, searches));

            boolean withDocuments = Boolean.TRUE.equals(request.getReturnDocuments());
            List<RerankResponse.Result> results = resp.getResults() == null ? List.of() : resp.getResults().stream()
                    .map(r -> new RerankResponse.Result(r.index(), r.relevanceScore(),
                            withDocuments && r.index() >= 0 && r.index() < documents.size()
                                    ? new RerankResponse.Document(documents.get(r.index())) : null))
                    .toList();
            return ResponseEntity.ok()
                    .header(TraceIdFilter.HEADER, traceId)
                    .body(new RerankResponse(resp.getId(), resp.getModel(), results,
                            new RerankResponse.Meta(new RerankResponse.BilledUnits(searches))));
        } finally {
            chatExecutionService.releasePriority(ctx);
        }
    }

    /**
     * One text per message of the governed request. If the pipeline changed the number of messages, the
     * caller's texts are used, rather than pairing texts with the wrong documents.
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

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

import com.dvarahq.autoconfigure.GatewayProperties;
import com.dvarahq.core.filter.FilterContext;
import com.dvarahq.core.metering.UsageUnits;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.SearchRequest;
import com.dvarahq.core.model.SearchResponse;
import com.dvarahq.server.service.ChatExecutionService;
import com.dvarahq.server.service.ProviderDispatcher;
import com.dvarahq.server.v1.dto.SearchCreateRequest;
import com.dvarahq.server.v1.dto.SearchResultResponse;
import com.dvarahq.server.web.AuditResponseFilter;
import com.dvarahq.server.web.TraceIdFilter;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code POST /v1/search}, a web search through the gateway.
 *
 * <p>The query runs through the same policy, PII and guardrail checks as a chat call, via
 * {@link ChatExecutionService#prepare}, and the governed query is what the provider searches for. The domain lists
 * the gateway is set with, narrowed by the caller's own, go to the provider, and every result is checked against
 * them again before it is returned. The titles, snippets and any written answer then run through the output checks a
 * chat answer gets, so a page that carries an injection is caught before it reaches the caller.
 *
 * <p>The call is metered as one search. The audit record carries a SHA-256 of the query, the domain lists, the
 * result count and the result URLs; never the query or the snippets.
 */
@RestController
@RequestMapping("/v1")
@Tag(name = "Search", description = "Web search")
public class SearchController {

    private final ProviderDispatcher dispatcher;
    private final ChatExecutionService chatExecutionService;
    private final ObjectProvider<GatewayProperties> properties;

    public SearchController(ProviderDispatcher dispatcher, ChatExecutionService chatExecutionService,
                            ObjectProvider<GatewayProperties> properties) {
        this.dispatcher = dispatcher;
        this.chatExecutionService = chatExecutionService;
        this.properties = properties;
    }

    @PostMapping("/search")
    @Operation(summary = "Search the web", description = "Returns web results, and a written answer when asked.")
    @ApiResponse(responseCode = "200", description = "Results returned")
    @ApiResponse(responseCode = "400", description = "Invalid request or no provider available")
    @ApiResponse(responseCode = "403", description = "Blocked by policy, PII or guardrail enforcement")
    @ApiResponse(responseCode = "402", description = "Budget cap or per-call cost ceiling exceeded")
    public SearchResultResponse search(@Valid @RequestBody SearchCreateRequest request,
                                       HttpServletRequest httpRequest,
                                       HttpServletResponse httpResponse) {
        GatewayProperties.SearchConfig defaults = properties.getIfAvailable() == null
                ? new GatewayProperties.SearchConfig() : properties.getIfAvailable().getSearch();
        SearchDomains domains = SearchDomains.merge(defaults.getIncludeDomains(), defaults.getExcludeDomains(),
                request.getIncludeDomains(), request.getExcludeDomains());
        String traceId = (String) httpRequest.getAttribute(TraceIdFilter.ATTR);

        ChatRequest governanceView = ChatRequest.builder()
                .model(request.getModel())
                .messages(List.of(MultimodalMessage.user(request.getQuery())))
                .build();
        ChatExecutionService.Prepared prep =
                chatExecutionService.prepare(governanceView, httpRequest, httpResponse, traceId);
        FilterContext ctx = prep.ctx();
        try {
            String query = governedText(prep.request(), request.getQuery());
            SearchRequest internal = SearchRequest.builder()
                    .model(prep.request().getModel())
                    .query(query)
                    .maxResults(request.getMaxResults())
                    .includeDomains(domains.include())
                    .excludeDomains(domains.exclude())
                    .includeAnswer(Boolean.TRUE.equals(request.getIncludeAnswer()))
                    .build();
            SearchResponse found = dispatcher.search(internal);

            List<SearchResponse.Result> kept = new ArrayList<>();
            for (SearchResponse.Result r : found.results()) {
                if (domains.allows(r.url())) {
                    kept.add(r);
                }
            }
            if (request.getMaxResults() != null && kept.size() > request.getMaxResults()) {
                kept = new ArrayList<>(kept.subList(0, request.getMaxResults()));
            }
            int dropped = found.results().size() - kept.size();
            String answer = found.answer();
            List<String> citations = found.citations().stream().filter(domains::allows).toList();

            ChatResponse checked = chatExecutionService.governOutput(prep.request(),
                    asOutput(prep.request().getModel(), kept, answer), ctx, httpRequest);
            SearchResultResponse response = fromOutput(request.getModel(), kept, answer, citations, checked);

            UsageUnits units = new UsageUnits(0, 0, null, null, null, 0, null, null, null, 1);
            chatExecutionService.persistUnitUsage(httpRequest, prep.request(), units);
            httpRequest.setAttribute(AuditResponseFilter.ATTR_SEARCH,
                    auditFields(internal, response, dropped, units));
            httpResponse.setHeader(TraceIdFilter.HEADER, traceId);
            return response;
        } finally {
            chatExecutionService.releasePriority(ctx);
        }
    }

    /**
     * The text the caller will see, as a chat answer the output checks can read: one choice per result holding its
     * title and its snippet, and one more for the written answer when there is one.
     */
    static ChatResponse asOutput(String model, List<SearchResponse.Result> results, String answer) {
        List<ChatResponse.Choice> choices = new ArrayList<>();
        for (int i = 0; i < results.size(); i++) {
            SearchResponse.Result r = results.get(i);
            choices.add(choice(i, List.of(text(r.title()), text(r.snippet()))));
        }
        if (answer != null) {
            choices.add(choice(results.size(), List.of(text(answer))));
        }
        return ChatResponse.builder().model(model).object("search.result").choices(choices).build();
    }

    /**
     * The response, with each title, snippet and answer as the output checks left it. A result whose text the checks
     * dropped is left out.
     */
    static SearchResultResponse fromOutput(String model, List<SearchResponse.Result> results, String answer,
                                           List<String> citations, ChatResponse checked) {
        List<ChatResponse.Choice> choices = checked == null || checked.getChoices() == null
                ? List.of() : checked.getChoices();
        List<SearchResultResponse.Result> out = new ArrayList<>();
        for (int i = 0; i < results.size(); i++) {
            List<String> texts = textsOf(choices, i);
            if (texts.size() < 2) {
                continue;
            }
            SearchResponse.Result r = results.get(i);
            out.add(SearchResultResponse.Result.builder()
                    .title(texts.get(0))
                    .url(r.url())
                    .snippet(texts.get(1))
                    .score(r.score())
                    .publishedAt(r.publishedAt())
                    .build());
        }
        String checkedAnswer = null;
        if (answer != null) {
            List<String> texts = textsOf(choices, results.size());
            checkedAnswer = texts.isEmpty() ? null : texts.getFirst();
        }
        return SearchResultResponse.builder()
                .model(model)
                .results(out)
                .answer(checkedAnswer)
                .citations(checkedAnswer == null || citations.isEmpty() ? null : citations)
                .build();
    }

    /** What the record of the response says about a search: never the query or the snippets. */
    static Map<String, Object> auditFields(SearchRequest sent, SearchResultResponse returned, int dropped,
                                           UsageUnits units) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("query_sha256", sha256(sent.getQuery()));
        if (!sent.getIncludeDomains().isEmpty()) {
            fields.put("include_domains", sent.getIncludeDomains());
        }
        if (!sent.getExcludeDomains().isEmpty()) {
            fields.put("exclude_domains", sent.getExcludeDomains());
        }
        fields.put("result_count", returned.getResults().size());
        fields.put("result_urls", returned.getResults().stream().map(SearchResultResponse.Result::getUrl).toList());
        if (dropped > 0) {
            fields.put("results_dropped", dropped);
        }
        if (returned.getAnswer() != null) {
            fields.put("answer", true);
        }
        fields.putAll(units.asMap());
        return fields;
    }

    /** The query after the checks: the governed request's first text, or the caller's when it has none. */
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

    private static ChatResponse.Choice choice(int index, List<ContentBlock> content) {
        return ChatResponse.Choice.builder()
                .index(index)
                .message(MultimodalMessage.builder().role("assistant").content(content).build())
                .finishReason("stop")
                .build();
    }

    private static ContentBlock text(String s) {
        return new ContentBlock.TextBlock(s == null ? "" : s);
    }

    /** The texts of the choice at {@code index}, in order, or none when the checks dropped it. */
    private static List<String> textsOf(List<ChatResponse.Choice> choices, int index) {
        for (ChatResponse.Choice c : choices) {
            if (c != null && c.getIndex() == index && c.getMessage() != null && c.getMessage().getContent() != null) {
                List<String> texts = new ArrayList<>();
                for (ContentBlock b : c.getMessage().getContent()) {
                    if (b instanceof ContentBlock.TextBlock t) {
                        texts.add(t.text() == null ? "" : t.text());
                    }
                }
                return texts;
            }
        }
        return List.of();
    }

    private static String sha256(String s) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((s == null ? "" : s).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }
}

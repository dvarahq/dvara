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
import com.dvarahq.core.model.OcrRequest;
import com.dvarahq.core.model.OcrResponse;
import com.dvarahq.server.service.ChatExecutionService;
import com.dvarahq.server.service.ProviderDispatcher;
import com.dvarahq.server.web.AuditResponseFilter;
import com.dvarahq.server.web.TraceIdFilter;
import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ResponseEntity;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code POST /v1/ocr}: a document or an image read as markdown, page by page, in the shape of Mistral's OCR API.
 *
 * <p>The document is named by {@code document_url} (a URL or a {@code data:} URL), {@code image_url}, or a provider
 * {@code file} id. A model no configured provider reads documents with is refused before any check or call. The
 * document goes to the provider as sent; no input check can read it. The call still runs the same policy, budget and
 * rate checks as a chat call, via {@link ChatExecutionService#prepare}.
 *
 * <p>The text read is new text the workspace now holds, so each page's markdown runs through the output checks a chat
 * answer gets, PII redaction and the output guardrails, before the caller sees it. A check that refuses it refuses the
 * call.
 *
 * <p>The call is metered in pages. When the request names its pages, that many are planned before the call, so a
 * budget or cost check can stop it; otherwise nothing is planned. Afterwards the pages the provider says it processed
 * are billed, or the pages it returned when it says nothing. The audit record carries the model, the document's type,
 * a SHA-256 of how it was named, and the pages, never the document or its text.
 */
@RestController
@RequestMapping("/v1")
@Tag(name = "OCR", description = "Document and image text")
public class OcrController {

    /** The fields of the request served. Any other is refused, so nothing the gateway cannot govern is sent on. */
    static final Set<String> FIELDS = Set.of("model", "document", "pages", "include_image_base64", "image_limit",
            "image_min_size", "id");

    /** The most pages one request may name. */
    static final int MAX_PAGES = 1000;

    private final ProviderDispatcher dispatcher;
    private final ChatExecutionService chatExecutionService;

    public OcrController(ProviderDispatcher dispatcher, ChatExecutionService chatExecutionService) {
        this.dispatcher = dispatcher;
        this.chatExecutionService = chatExecutionService;
    }

    @PostMapping("/ocr")
    @Operation(summary = "Read a document", description = "Returns the text of a document or an image, page by page.")
    @ApiResponse(responseCode = "200", description = "Pages returned")
    @ApiResponse(responseCode = "400", description = "Invalid request, or a model that does not read documents")
    @ApiResponse(responseCode = "403", description = "Blocked by policy, PII or guardrail enforcement")
    @ApiResponse(responseCode = "402", description = "Budget cap or per-call cost ceiling exceeded")
    public ResponseEntity<Map<String, Object>> ocr(@RequestBody(required = false) byte[] rawBody,
                                                   HttpServletRequest httpRequest,
                                                   HttpServletResponse httpResponse) {
        OcrRequest asked = parse(readJson(rawBody));
        if (!dispatcher.servesOcr(asked.getModel())) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY",
                    "model " + asked.getModel() + " does not read documents on any configured provider; "
                    + "name an OCR model, such as mistral-ocr-latest.");
        }
        String traceId = (String) httpRequest.getAttribute(TraceIdFilter.ATTR);
        ChatRequest governanceView = ChatRequest.builder()
                .model(asked.getModel())
                .messages(List.of(MultimodalMessage.builder().role("user").content(List.of()).build()))
                .build();
        int planned = asked.getPages() == null ? 0 : asked.getPages().size();
        ChatExecutionService.planUnits(httpRequest, UsageUnits.ofPages(planned));
        ChatExecutionService.Prepared prep =
                chatExecutionService.prepare(governanceView, httpRequest, httpResponse, traceId);
        FilterContext ctx = prep.ctx();
        try {
            OcrRequest internal = asked.toBuilder().model(prep.request().getModel()).build();
            OcrResponse read = dispatcher.ocr(internal);
            List<OcrResponse.Page> pages = read.getPages() == null ? List.of() : read.getPages();

            ChatResponse checked = chatExecutionService.governOutput(prep.request(),
                    asOutput(prep.request().getModel(), pages), ctx, httpRequest);
            List<OcrResponse.Page> governed = fromOutput(pages, checked);

            int billed = read.getPagesProcessed() != null ? read.getPagesProcessed() : pages.size();
            String source = read.getPagesProcessed() != null ? "provider" : "returned";
            UsageUnits units = UsageUnits.ofPages(Math.max(0, billed));
            chatExecutionService.persistUnitUsage(httpRequest, prep.request(), units);
            httpRequest.setAttribute(AuditResponseFilter.ATTR_OCR,
                    auditFields(internal, read, governed.size(), units, source));

            return ResponseEntity.ok().header(TraceIdFilter.HEADER, traceId)
                    .body(toWire(read, governed, billed));
        } finally {
            chatExecutionService.releasePriority(ctx);
        }
    }

    private static JsonNode readJson(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) {
            throw new GatewayException("INVALID_REQUEST", "the body must be a JSON object");
        }
        try {
            return com.dvarahq.core.util.JsonMapper.instance().readTree(rawBody);
        } catch (java.io.IOException e) {
            throw new GatewayException("INVALID_REQUEST", "the body must be a JSON object");
        }
    }

    /** The request, checked: the model, one document named one way, and pages that are distinct and not negative. */
    static OcrRequest parse(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new GatewayException("INVALID_REQUEST", "the body must be a JSON object");
        }
        for (var it = body.fieldNames(); it.hasNext(); ) {
            String field = it.next();
            if (!FIELDS.contains(field)) {
                throw new GatewayException("UNSUPPORTED_CAPABILITY",
                        field + " is not served on /v1/ocr; send the request without it.");
            }
        }
        String model = text(body, "model");
        if (model == null) {
            throw new GatewayException("INVALID_REQUEST", "model is required");
        }
        return OcrRequest.builder()
                .model(model)
                .document(document(body.get("document")))
                .pages(pages(body.get("pages")))
                .includeImageBase64(bool(body, "include_image_base64"))
                .imageLimit(positiveInt(body, "image_limit"))
                .imageMinSize(positiveInt(body, "image_min_size"))
                .build();
    }

    static OcrRequest.Document document(JsonNode d) {
        if (d == null || !d.isObject()) {
            throw new GatewayException("INVALID_REQUEST", "document is required");
        }
        String typeName = text(d, "type");
        OcrRequest.DocumentType type = OcrRequest.DocumentType.of(typeName);
        if (type == null) {
            throw new GatewayException("INVALID_REQUEST", "document.type must be document_url, image_url or file");
        }
        return switch (type) {
            case DOCUMENT_URL -> new OcrRequest.Document(type, url(d, "document_url"), null, text(d, "document_name"));
            case IMAGE_URL -> new OcrRequest.Document(type, url(d, "image_url"), null, null);
            case FILE -> {
                String id = text(d, "file_id");
                if (id == null) {
                    throw new GatewayException("INVALID_REQUEST", "document.file_id is required for type file");
                }
                yield new OcrRequest.Document(type, null, id, null);
            }
        };
    }

    /** A URL field: an http(s) URL or a {@code data:} URL. An {@code image_url} may also be an object with a url. */
    private static String url(JsonNode d, String field) {
        JsonNode v = d.get(field);
        String url = v != null && v.isObject() ? text(v, "url") : text(d, field);
        if (url == null) {
            throw new GatewayException("INVALID_REQUEST", "document." + field + " is required");
        }
        if (!(url.startsWith("https://") || url.startsWith("http://") || url.startsWith("data:"))) {
            throw new GatewayException("INVALID_REQUEST", "document." + field + " must be an http(s) or data: URL");
        }
        return url;
    }

    static List<Integer> pages(JsonNode v) {
        if (v == null || v.isNull()) {
            return null;
        }
        if (!v.isArray() || v.isEmpty()) {
            throw new GatewayException("INVALID_REQUEST", "pages must be a list of page numbers, from 0");
        }
        if (v.size() > MAX_PAGES) {
            throw new GatewayException("INVALID_REQUEST", "pages may name at most " + MAX_PAGES + " pages");
        }
        Set<Integer> seen = new LinkedHashSet<>();
        for (JsonNode p : v) {
            if (!p.isIntegralNumber() || p.asLong() < 0 || p.asLong() > Integer.MAX_VALUE) {
                throw new GatewayException("INVALID_REQUEST", "pages must be a list of page numbers, from 0");
            }
            seen.add(p.asInt());
        }
        return List.copyOf(seen);
    }

    /** Each page's markdown as one choice the output checks read. */
    static ChatResponse asOutput(String model, List<OcrResponse.Page> pages) {
        List<ChatResponse.Choice> choices = new ArrayList<>();
        for (int i = 0; i < pages.size(); i++) {
            String markdown = pages.get(i).markdown();
            choices.add(ChatResponse.Choice.builder()
                    .index(i)
                    .message(MultimodalMessage.builder().role("assistant")
                            .content(List.of(new ContentBlock.TextBlock(markdown == null ? "" : markdown))).build())
                    .finishReason("stop")
                    .build());
        }
        return ChatResponse.builder().model(model).object("ocr.result").choices(choices).build();
    }

    /** The pages with their text as the output checks left it. A page the checks dropped is left out. */
    static List<OcrResponse.Page> fromOutput(List<OcrResponse.Page> pages, ChatResponse checked) {
        List<ChatResponse.Choice> choices = checked == null || checked.getChoices() == null
                ? List.of() : checked.getChoices();
        List<OcrResponse.Page> out = new ArrayList<>();
        for (int i = 0; i < pages.size(); i++) {
            String text = textOf(choices, i);
            if (text != null) {
                out.add(pages.get(i).withMarkdown(text));
            }
        }
        return out;
    }

    private static String textOf(List<ChatResponse.Choice> choices, int index) {
        for (ChatResponse.Choice c : choices) {
            if (c != null && c.getIndex() == index && c.getMessage() != null) {
                String t = c.getMessage().textContent();
                return t == null ? "" : t;
            }
        }
        return null;
    }

    /** The answer in Mistral's shape. */
    static Map<String, Object> toWire(OcrResponse read, List<OcrResponse.Page> pages, int billed) {
        List<Map<String, Object>> outPages = new ArrayList<>();
        for (OcrResponse.Page p : pages) {
            Map<String, Object> page = new LinkedHashMap<>();
            page.put("index", p.index());
            page.put("markdown", p.markdown());
            List<Map<String, Object>> images = new ArrayList<>();
            for (OcrResponse.Image i : p.images()) {
                Map<String, Object> image = new LinkedHashMap<>();
                image.put("id", i.id());
                image.put("top_left_x", i.topLeftX());
                image.put("top_left_y", i.topLeftY());
                image.put("bottom_right_x", i.bottomRightX());
                image.put("bottom_right_y", i.bottomRightY());
                image.put("image_base64", i.imageBase64());
                images.add(image);
            }
            page.put("images", images);
            if (p.dimensions() != null) {
                Map<String, Object> dims = new LinkedHashMap<>();
                dims.put("dpi", p.dimensions().dpi());
                dims.put("height", p.dimensions().height());
                dims.put("width", p.dimensions().width());
                page.put("dimensions", dims);
            }
            outPages.add(page);
        }
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("pages_processed", billed);
        if (read.getDocSizeBytes() != null) {
            usage.put("doc_size_bytes", read.getDocSizeBytes());
        }
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("pages", outPages);
        wire.put("model", read.getModel());
        wire.put("usage_info", usage);
        return wire;
    }

    /** What the record of the response says about an OCR call: never the document, never its text. */
    static Map<String, Object> auditFields(OcrRequest sent, OcrResponse read, int pagesReturned, UsageUnits units,
                                           String source) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("operation", "ocr");
        fields.put("model", sent.getModel());
        OcrRequest.Document d = sent.getDocument();
        fields.put("document_type", d.type().wireName());
        fields.put("document_sha256", sha256(d.fileId() != null ? d.fileId() : d.url()));
        if (d.url() != null && d.url().startsWith("data:")) {
            fields.put("document_inline", true);
        }
        if (sent.getPages() != null) {
            fields.put("pages_requested", sent.getPages().size());
        }
        fields.put("pages_returned", pagesReturned);
        fields.put("pages_source", source);
        if (Boolean.TRUE.equals(sent.getIncludeImageBase64())) {
            fields.put("include_image_base64", true);
        }
        fields.putAll(units.asMap());
        return fields;
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        if (!v.isTextual()) {
            throw new GatewayException("INVALID_REQUEST", field + " must be a string");
        }
        return v.asText().isBlank() ? null : v.asText();
    }

    private static Boolean bool(JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        if (!v.isBoolean()) {
            throw new GatewayException("INVALID_REQUEST", field + " must be true or false");
        }
        return v.asBoolean();
    }

    private static Integer positiveInt(JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        if (!v.isIntegralNumber() || v.asLong() < 0 || v.asLong() > Integer.MAX_VALUE) {
            throw new GatewayException("INVALID_REQUEST", field + " must be a whole number, from 0");
        }
        return v.asInt();
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((s == null ? "" : s).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }
}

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
import com.dvarahq.core.model.DecisionRequest;
import com.dvarahq.core.model.DecisionResponse;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.ratelimit.RateLimiter;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.server.service.ChatExecutionService;
import com.dvarahq.server.service.ProviderDispatcher;
import com.dvarahq.server.web.AuditResponseFilter;
import com.dvarahq.server.web.TraceIdFilter;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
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
import java.util.Collections;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@code POST /v1/decisions}, also served at {@code POST /v1/systemone}: a decision model's answers to questions about
 * a state.
 *
 * <p>The body is {@code {model, state, questions}}. {@code state} is text, or any JSON; {@code questions} is an object
 * keyed by the caller's question ids. A decision model does not write text: it answers each question with a
 * probability, a yes or no ({@code noul}), one of several named options ({@code choice}) or a level on a scale
 * ({@code score}). Other question types, such as a region of an image, and any other field, such as a provider's
 * mode, reach the provider unchanged, so a provider's own extras work through the gateway. A model no configured
 * provider serves is refused before any check or call.
 *
 * <p><b>Input checks.</b> The call runs the same policy, budget, rate, PII and guardrail checks as a chat call, via
 * {@link ChatExecutionService#prepare}. The state is what they read, as a prompt is: each piece of text in it is one
 * message, so a PII rule that redacts changes the text the provider reads, and the JSON around it stays as it was.
 * The images a call carries ({@code assets} or {@code images}) are passed to the checks with the state, so a rule on
 * images applies to them as it does to a chat call's.
 *
 * <p><b>Answers.</b> The provider's answer is returned as it came, never rewritten: the answers are probabilities and
 * names the caller chose, not new text.
 *
 * <p><b>Metering.</b> A decision model is billed on its input tokens; its output tokens are free. The input tokens
 * the provider reports are written to the ledger and priced from the price table, as an embedding's are, and settled
 * against the rate limit's reservation. The audit record carries the model, a SHA-256 of the state, and each
 * question's id, type, chosen answer and confidence; never the state or the questions' text.
 */
@RestController
@RequestMapping("/v1")
@Tag(name = "Decisions", description = "Decision models: answers as probabilities")
public class DecisionsController {

    /** The two body fields every decision call needs besides {@code model}. */
    static final String STATE = "state";
    static final String QUESTIONS = "questions";

    /** The fields a provider takes images in: TypeSafe's {@code assets} and Cloudflare's {@code images}. */
    static final List<String> IMAGE_FIELDS = List.of("assets", "images");

    /** The prefix of the request headers passed on to the provider, such as TypeSafe's danger-zone switches. */
    static final String PROVIDER_HEADER_PREFIX = "typesafe-";

    private final ProviderDispatcher dispatcher;
    private final RateLimiter rateLimiter;
    private final ChatExecutionService chatExecutionService;

    public DecisionsController(ProviderDispatcher dispatcher, RateLimiter rateLimiter,
                               ChatExecutionService chatExecutionService) {
        this.dispatcher = dispatcher;
        this.rateLimiter = rateLimiter;
        this.chatExecutionService = chatExecutionService;
    }

    @PostMapping({"/decisions", "/systemone"})
    @Operation(summary = "Ask a decision model",
            description = "Returns a decision model's answers, as probabilities, to questions about a state.")
    @ApiResponse(responseCode = "200", description = "Answers returned")
    @ApiResponse(responseCode = "400", description = "Invalid request, or a model that is no decision model")
    @ApiResponse(responseCode = "403", description = "Blocked by policy, PII or guardrail enforcement")
    @ApiResponse(responseCode = "402", description = "Budget cap or per-call cost ceiling exceeded")
    public ResponseEntity<Map<String, Object>> decide(@RequestBody(required = false) byte[] rawBody,
                                           HttpServletRequest httpRequest,
                                           HttpServletResponse httpResponse) {
        ObjectNode body = parse(readJson(rawBody));
        String model = body.get("model").asText();
        if (!dispatcher.servesDecisions(model)) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY",
                    "model " + model + " is no decision model on any configured provider; "
                    + "name a decision model, such as typesafe/jev-latest.");
        }
        ObjectNode sent = body.deepCopy();
        sent.remove("model");

        List<JsonNode> leaves = textLeaves(sent.get(STATE));
        List<ContentBlock.ImageBlock> images = images(sent);
        String traceId = (String) httpRequest.getAttribute(TraceIdFilter.ATTR);
        ChatRequest governanceView = governanceView(model, leaves, images);
        ChatExecutionService.Prepared prep =
                chatExecutionService.prepare(governanceView, httpRequest, httpResponse, traceId);
        FilterContext ctx = prep.ctx();
        try {
            sent.set(STATE, governedState(sent.get(STATE), leaves, prep.request()));
            DecisionRequest internal = DecisionRequest.builder()
                    .model(prep.request().getModel())
                    .body(sent)
                    .headers(providerHeaders(httpRequest))
                    .build();
            DecisionResponse answered = dispatcher.decide(internal);

            int inputTokens = (int) Math.min(Integer.MAX_VALUE, Math.max(0, answered.getInputTokens()));
            if (inputTokens > 0) {
                // The rate-limit filter reserved an estimate for this call, as it does for an embedding, so the
                // input tokens are settled against that reservation rather than added on top of it.
                var settlement = ChatExecutionService.TokenSettlement.capture(httpRequest);
                rateLimiter.reconcileTokens(settlement.limiterKey(), settlement.reserved(), inputTokens,
                        settlement.reservationId());
            }
            // Output tokens are free on a decision model, so only the input tokens go on the ledger.
            chatExecutionService.persistEmbeddingUsage(httpRequest, prep.request(), inputTokens);

            ObjectNode out = answered.getBody() == null
                    ? JsonMapper.instance().createObjectNode() : answered.getBody();
            if (!out.hasNonNull("model")) {
                out.put("model", model);
            }
            httpRequest.setAttribute(AuditResponseFilter.ATTR_DECISIONS,
                    auditFields(internal, httpRequest.getRequestURI(), images.size(), answered));
            // As a map, so the web tier writes it as the JSON it is, whichever JSON library it runs on.
            @SuppressWarnings("unchecked")
            Map<String, Object> wire = JsonMapper.instance().convertValue(out, LinkedHashMap.class);
            return ResponseEntity.ok().header(TraceIdFilter.HEADER, traceId).body(wire);
        } finally {
            chatExecutionService.releasePriority(ctx);
        }
    }

    private static JsonNode readJson(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) {
            throw new GatewayException("INVALID_REQUEST", "the body must be a JSON object");
        }
        try {
            return JsonMapper.instance().readTree(rawBody);
        } catch (java.io.IOException e) {
            throw new GatewayException("INVALID_REQUEST", "the body must be a JSON object");
        }
    }

    /**
     * The body, checked: a model, a state, and questions as an object of question objects keyed by id. Any other
     * field is kept, to go to the provider as it is.
     */
    static ObjectNode parse(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new GatewayException("INVALID_REQUEST", "the body must be a JSON object");
        }
        JsonNode model = body.get("model");
        if (model == null || !model.isTextual() || model.asText().isBlank()) {
            throw new GatewayException("INVALID_REQUEST", "model is required");
        }
        JsonNode state = body.get(STATE);
        if (state == null || state.isNull()) {
            throw new GatewayException("INVALID_REQUEST", "state is required: text, or any JSON");
        }
        JsonNode questions = body.get(QUESTIONS);
        if (questions == null || !questions.isObject() || questions.isEmpty()) {
            throw new GatewayException("INVALID_REQUEST",
                    "questions is required: an object of questions keyed by their ids");
        }
        for (Iterator<Map.Entry<String, JsonNode>> it = questions.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> q = it.next();
            if (!q.getValue().isObject()) {
                throw new GatewayException("INVALID_REQUEST", "questions." + q.getKey() + " must be an object");
            }
            JsonNode type = q.getValue().get("type");
            if (type != null && !type.isTextual()) {
                throw new GatewayException("INVALID_REQUEST", "questions." + q.getKey() + ".type must be a string");
            }
        }
        return (ObjectNode) body;
    }

    /** Every piece of text in the state, in order: the state itself when it is text. */
    static List<JsonNode> textLeaves(JsonNode state) {
        List<JsonNode> out = new ArrayList<>();
        collect(state, out);
        return out;
    }

    private static void collect(JsonNode node, List<JsonNode> out) {
        if (node == null) {
            return;
        }
        if (node.isTextual()) {
            out.add(node);
        } else if (node.isContainerNode()) {
            for (JsonNode child : node) {
                collect(child, out);
            }
        }
    }

    /**
     * What the input checks read: one user message per piece of text in the state, then one with the call's images
     * when it carries any. A state with no text reads as one empty message.
     */
    static ChatRequest governanceView(String model, List<JsonNode> leaves, List<ContentBlock.ImageBlock> images) {
        List<MultimodalMessage> messages = new ArrayList<>();
        for (JsonNode leaf : leaves) {
            messages.add(MultimodalMessage.user(leaf.asText()));
        }
        if (!images.isEmpty()) {
            messages.add(MultimodalMessage.builder().role("user").content(List.copyOf(images)).build());
        }
        if (messages.isEmpty()) {
            messages.add(MultimodalMessage.builder().role("user").content(List.of()).build());
        }
        return ChatRequest.builder().model(model).messages(messages).build();
    }

    /**
     * The state with each piece of text as the input checks left it. When the checks returned a different number of
     * messages than were sent, nothing can be matched back, and the state goes as it was, as an embedding's input does.
     */
    static JsonNode governedState(JsonNode state, List<JsonNode> leaves, ChatRequest governed) {
        if (leaves.isEmpty() || governed == null || governed.getMessages() == null
                || governed.getMessages().size() < leaves.size()) {
            return state;
        }
        List<String> texts = new ArrayList<>(leaves.size());
        boolean changed = false;
        for (int i = 0; i < leaves.size(); i++) {
            String original = leaves.get(i).asText();
            String now = firstText(governed.getMessages().get(i), original);
            texts.add(now);
            changed |= !now.equals(original);
        }
        if (!changed) {
            return state;
        }
        if (state.isTextual()) {
            return TextNode.valueOf(texts.getFirst());
        }
        JsonNode copy = state.deepCopy();
        replaceLeaves(copy, texts.iterator());
        return copy;
    }

    /** Puts {@code texts} in place of the text leaves of {@code node}, in the order {@link #textLeaves} read them. */
    private static void replaceLeaves(JsonNode node, Iterator<String> texts) {
        if (node instanceof ObjectNode o) {
            for (Iterator<Map.Entry<String, JsonNode>> it = o.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> e = it.next();
                if (e.getValue().isTextual()) {
                    e.setValue(TextNode.valueOf(texts.next()));
                } else {
                    replaceLeaves(e.getValue(), texts);
                }
            }
        } else if (node instanceof ArrayNode a) {
            for (int i = 0; i < a.size(); i++) {
                if (a.get(i).isTextual()) {
                    a.set(i, TextNode.valueOf(texts.next()));
                } else {
                    replaceLeaves(a.get(i), texts);
                }
            }
        }
    }

    private static String firstText(MultimodalMessage m, String fallback) {
        if (m == null || m.getContent() == null) {
            return fallback;
        }
        return m.getContent().stream()
                .filter(b -> b instanceof ContentBlock.TextBlock)
                .map(b -> ((ContentBlock.TextBlock) b).text())
                .filter(t -> t != null)
                .findFirst()
                .orElse(fallback);
    }

    /**
     * The images a call carries, in {@code assets} or {@code images}: each a URL, a {@code data:} URL, bare base64,
     * or an object holding one of those.
     */
    static List<ContentBlock.ImageBlock> images(JsonNode body) {
        List<ContentBlock.ImageBlock> out = new ArrayList<>();
        for (String field : IMAGE_FIELDS) {
            JsonNode v = body.get(field);
            if (v == null || v.isNull()) {
                continue;
            }
            if (v.isArray()) {
                for (JsonNode item : v) {
                    addImage(item, out);
                }
            } else {
                addImage(v, out);
            }
        }
        return out;
    }

    private static void addImage(JsonNode item, List<ContentBlock.ImageBlock> out) {
        String s = imageText(item);
        if (s == null || s.isBlank()) {
            return;
        }
        if (s.startsWith("https://") || s.startsWith("http://")) {
            out.add(new ContentBlock.ImageBlock(ContentBlock.ImageBlock.URL_MEDIA_TYPE, s));
        } else if (s.startsWith("data:")) {
            int comma = s.indexOf(',');
            int semi = s.indexOf(';');
            String mediaType = semi > 5 && (comma < 0 || semi < comma) ? s.substring(5, semi) : "image/png";
            out.add(new ContentBlock.ImageBlock(mediaType, comma < 0 ? "" : s.substring(comma + 1)));
        } else {
            out.add(new ContentBlock.ImageBlock(sniff(s), s));
        }
    }

    private static String imageText(JsonNode item) {
        if (item == null) {
            return null;
        }
        if (item.isTextual()) {
            return item.asText();
        }
        if (item.isObject()) {
            for (String f : List.of("url", "image_url", "data", "image", "base64")) {
                JsonNode v = item.get(f);
                if (v != null && v.isTextual()) {
                    return v.asText();
                }
                if (v != null && v.isObject() && v.path("url").isTextual()) {
                    return v.get("url").asText();
                }
            }
        }
        return null;
    }

    /** The media type of bare base64 image bytes, from their first bytes; PNG when they say nothing known. */
    static String sniff(String base64) {
        if (base64.startsWith("/9j/")) {
            return "image/jpeg";
        }
        if (base64.startsWith("R0lGOD")) {
            return "image/gif";
        }
        if (base64.startsWith("UklGR")) {
            return "image/webp";
        }
        return "image/png";
    }

    /** The caller's request headers the provider reads, passed on as they are. */
    static Map<String, String> providerHeaders(HttpServletRequest request) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String name : Collections.list(request.getHeaderNames())) {
            if (name.toLowerCase(Locale.ROOT).startsWith(PROVIDER_HEADER_PREFIX)) {
                out.put(name, request.getHeader(name));
            }
        }
        return out;
    }

    /**
     * What the record of the response says about a decision call: the model, a hash of the state, each question's
     * id, type, chosen answer and confidence, and the tokens. Never the state, never a question's text.
     */
    static Map<String, Object> auditFields(DecisionRequest sent, String path, int images, DecisionResponse answered) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("operation", "decisions");
        fields.put("path", path != null && path.endsWith("/systemone") ? "/v1/systemone" : "/v1/decisions");
        fields.put("model", sent.getModel());
        JsonNode state = sent.getBody().get(STATE);
        fields.put("state_type", state.isTextual() ? "text" : state.isArray() ? "array" : state.isObject() ? "object"
                : "value");
        fields.put("state_sha256", sha256(state.isTextual() ? state.asText() : canonical(state)));
        if (images > 0) {
            fields.put("images", images);
        }
        JsonNode questions = sent.getBody().get(QUESTIONS);
        JsonNode answers = answered.getBody() == null ? null : answered.getBody().get("answers");
        List<Map<String, Object>> asked = new ArrayList<>();
        for (Iterator<Map.Entry<String, JsonNode>> it = questions.fields(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> q = it.next();
            asked.add(answerFields(q.getKey(), q.getValue(), answerFor(answers, q.getKey())));
        }
        fields.put("questions", asked);
        fields.put("input_tokens", answered.getInputTokens());
        fields.put("output_tokens", answered.getOutputTokens());
        fields.put("usage_source", answered.isUsageReported() ? "provider" : "none");
        return fields;
    }

    /** The answer to question {@code id}: from an object keyed by id, or a list whose entries carry their id. */
    static JsonNode answerFor(JsonNode answers, String id) {
        if (answers == null) {
            return null;
        }
        if (answers.isObject()) {
            return answers.get(id);
        }
        if (answers.isArray()) {
            for (JsonNode a : answers) {
                if (a.isObject() && id.equals(a.path("id").asText(null))) {
                    return a;
                }
            }
        }
        return null;
    }

    /**
     * One question in the record: its id and type, and what was chosen: a yes or no's probability, a choice's name, a
     * score's level, a box's corners; a span list is counted, never copied, since it holds the state's own words.
     */
    static Map<String, Object> answerFields(String id, JsonNode question, JsonNode answer) {
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("id", id);
        String type = answer != null && answer.path("type").isTextual() ? answer.get("type").asText()
                : question.path("type").asText(null);
        q.put("type", type);
        if (answer == null || !answer.isObject()) {
            q.put("answered", false);
            return q;
        }
        Object chosen = switch (type == null ? "" : type) {
            case "noul" -> number(answer.get("noul"));
            case "choice" -> answer.path("choice").isTextual() ? answer.get("choice").asText() : null;
            case "score" -> number(answer.get("score"));
            case "box" -> answer.path("box").isObject() ? JsonMapper.instance().convertValue(answer.get("box"), Map.class)
                    : null;
            case "locate" -> answer.path("spans").isArray() ? Map.of("spans", answer.get("spans").size()) : null;
            default -> null;
        };
        if (chosen != null) {
            q.put("answer", chosen);
        }
        Object confidence = number(answer.get("confidence"));
        if (confidence != null) {
            q.put("confidence", confidence);
        }
        return q;
    }

    private static Object number(JsonNode v) {
        return v != null && v.isNumber() ? v.numberValue() : null;
    }

    private static String canonical(JsonNode node) {
        try {
            return JsonMapper.instance().writeValueAsString(node);
        } catch (JsonProcessingException e) {
            return node.toString();
        }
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

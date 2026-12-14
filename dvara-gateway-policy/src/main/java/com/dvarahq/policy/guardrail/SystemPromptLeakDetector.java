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
package com.dvarahq.policy.guardrail;

import com.dvarahq.core.enforcement.RetrievedContextCheck;
import com.dvarahq.core.guardrail.GuardrailCategory;
import com.dvarahq.core.guardrail.GuardrailDetection;
import com.dvarahq.core.guardrail.GuardrailDetector;
import com.dvarahq.core.guardrail.GuardrailScanResult;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.ToolDefinition;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Detects a reply that leaks the request's hidden context (OWASP LLM08:2026, Hidden Context Exposure;
 * LLM07 in the 2025 list): the text the operator put in front of the model that the caller is not meant
 * to see.
 *
 * <p>The hidden context is checked in parts, each on its own, so a short part is not diluted by a long one:</p>
 * <ul>
 *   <li>the system prompt;</li>
 *   <li>the prompt template the gateway filled in for the request, with the caller's own variable values
 *       not counted;</li>
 *   <li>each tool's description and the descriptions in its parameter schema. A model naturally restates a
 *       tool's purpose, so a tool part is held to the verbatim-span rule only, never the ratio;</li>
 *   <li>PII tokens. A reply carrying a token the request did not carry discloses how PII is tokenised,
 *       and is caught by an exact match;</li>
 *   <li>the text of tool results, the retrieved context, only when a workspace turns that on
 *       ({@link RetrievedContextCheck}). Retrieved text is often meant to be quoted, so only a long
 *       word-for-word copy counts.</li>
 * </ul>
 *
 * <p>Not covered: agent memory and delegation tokens.</p>
 *
 * <p>Two tests for the system prompt and the template. The ratio catches wholesale regurgitation: 60% of the prompt's 4-grams reappearing.
 * A long prompt leaked a paragraph at a time never approaches that, because the secret sentence is
 * a small fraction of the instruction set, so the verbatim span catches partial disclosure directly:
 * an unbroken run of the prompt's own wording is evidence regardless of what share of the prompt it
 * is.</p>
 *
 * <p>Neither test counts wording the caller supplied in the conversation's user or assistant
 * messages: a reply that restates the format the user asked for is following instructions, not
 * disclosing them. The verbatim span must also be contiguous in the reply, so a reply that answers
 * in the prompt's vocabulary a few words at a time is not a quotation.</p>
 *
 * <p>It needs nothing external: it compares the response against the system prompt the caller
 * already sent. Despite implementing the interface it is not a pluggable detector:
 * {@code GuardrailScanService} (a whole reply) and {@code DefaultStreamingEnforcementEngine} (a streamed
 * reply, once its text is complete) each hold one and call {@link #scanForLeakedContext} with what
 * {@link #extractHiddenContext}, {@link #extractConversationText}, {@link #extractRetrievedContext} and
 * {@link #extractRequestText} read from the request.</p>
 */
public class SystemPromptLeakDetector implements GuardrailDetector {

    private static final double DEFAULT_SIMILARITY_THRESHOLD = 0.6;
    private static final int MIN_SYSTEM_PROMPT_LENGTH = 20;
    private static final int MIN_NGRAM_SIZE = 4;

    /**
     * A run of consecutive matching 4-grams long enough to be a quotation rather than a coincidence.
     *
     * <p>Eight consecutive 4-grams is an unbroken span of eleven words. Incidental overlap (shared
     * domain vocabulary, a repeated instruction phrase) produces isolated matches, not runs. Not
     * shorter, because a rule that refuses requests has to be right: a model restating its own
     * purpose can legitimately run eight or nine words of the prompt's wording, and eleven is where
     * quotation stops being plausible as paraphrase.</p>
     *
     * <p>A leaked span shorter than eleven words is caught only if the overall ratio reaches the
     * threshold, so a short secret in a long prompt can still get out.</p>
     */
    private static final int MIN_VERBATIM_NGRAM_RUN = 8;

    /**
     * Separates the hidden context's parts in one string, so each part is checked on its own. A control
     * character, which a word split removes, so no run can cross from one part into the next.
     */
    public static final String PART_SEPARATOR = "\u001E";

    /** Marks a tool's part, which is held to the verbatim-span rule only. */
    private static final String TOOL_PART_PREFIX = "\u001Ftool\u001F";

    /**
     * The metadata key the prompt template resolver sets to the number of messages it put at the front of
     * the request. Those messages are the template's, not the caller's, so they are hidden context.
     */
    public static final String TEMPLATE_MESSAGES_KEY = "resolved_template_messages";

    /**
     * The metadata key the prompt template resolver sets to the caller's own variable values, joined. Those
     * words are the caller's, so a reply repeating them discloses nothing.
     */
    public static final String TEMPLATE_VARIABLES_TEXT_KEY = "resolved_template_variables_text";

    /** A PII token as the gateway writes one: {@code {{PII_TYPE_...}}}. */
    private static final Pattern PII_TOKEN = Pattern.compile("\\{\\{PII_[^{}\\s]{1,512}}}");

    private final double similarityThreshold;

    public SystemPromptLeakDetector() {
        this(DEFAULT_SIMILARITY_THRESHOLD);
    }

    public SystemPromptLeakDetector(double similarityThreshold) {
        this.similarityThreshold = similarityThreshold;
    }

    @Override
    public GuardrailScanResult scan(String text, String workspaceId) {
        // Single text scan can't detect leaks without system prompt context. Carries the text
        // anyway: the composite joins per-message results on it, so a blank one would not pair with
        // the other detectors' result for this message.
        return GuardrailScanResult.clean(text);
    }

    @Override
    public List<GuardrailScanResult> scanRequest(ChatRequest request, String workspaceId) {
        // Leak detection is response-side only. An empty list, not a list holding an empty result:
        // the composite groups results by source text, so a result with no text is one more thing
        // for it to merge and discard.
        return List.of();
    }

    @Override
    public List<GuardrailScanResult> scanResponse(ChatResponse response, String workspaceId) {
        // This detector needs the original request context which is not available here.
        // Instead, it provides a static method that GuardrailScanService calls directly.
        return List.of();
    }

    /**
     * Scans response text for leaked system prompt content, with no conversation to discount.
     */
    public GuardrailScanResult scanForLeakedPrompt(String systemPrompt, String responseText) {
        return scanForLeakedPrompt(systemPrompt, null, responseText);
    }

    /**
     * Scans response text for leaked system prompt content.
     * Called by GuardrailScanService with the original request context.
     *
     * @param conversationText the request's user and assistant wording (see
     *                         {@link #extractConversationText}); its 4-grams are not secret and do
     *                         not count towards either rule. May be null.
     */
    public GuardrailScanResult scanForLeakedPrompt(String systemPrompt, String conversationText,
                                                   String responseText) {
        if (systemPrompt == null || systemPrompt.length() < MIN_SYSTEM_PROMPT_LENGTH) {
            return GuardrailScanResult.EMPTY;
        }
        if (responseText == null || responseText.isBlank()) {
            return GuardrailScanResult.EMPTY;
        }

        Overlap overlap = computeOverlap(systemPrompt, conversationText, responseText);

        if (overlap.ratio() >= similarityThreshold) {
            return detection("system-prompt-leak", Math.min(1.0, overlap.ratio()), overlap.ratio(),
                    "spl-response-001", responseText);
        }

        // A long system prompt can be leaked a paragraph at a time and never approach the ratio: the
        // secret sentence is a small fraction of the whole instruction set, so the threshold that
        // catches wholesale regurgitation misses the disclosure that matters. A verbatim span is the
        // direct evidence, independent of how much of the prompt it represents.
        if (overlap.longestRun() >= MIN_VERBATIM_NGRAM_RUN) {
            return detection("system-prompt-leak-verbatim-span", 0.9, 0.9,
                    "spl-response-002", responseText);
        }

        return GuardrailScanResult.clean(responseText);
    }

    /**
     * Scans response text for a leak of any part of the request's hidden context.
     *
     * @param hiddenContext    the parts {@link #extractHiddenContext} read, joined by {@link #PART_SEPARATOR};
     *                         may be null
     * @param conversationText the caller's own wording ({@link #extractConversationText}); may be null
     * @param retrievedContext the tool results' text ({@link #extractRetrievedContext}), or null when the
     *                         workspace does not check for copies of it
     * @param retrievedMinWords the shortest copy of the retrieved context, in words, that counts
     * @param requestText      all of the request's text ({@link #extractRequestText}), or null to skip the PII
     *                         token check
     */
    public GuardrailScanResult scanForLeakedContext(String hiddenContext, String conversationText,
                                                    String retrievedContext, int retrievedMinWords,
                                                    String requestText, String responseText) {
        if (responseText == null || responseText.isBlank()) {
            return GuardrailScanResult.EMPTY;
        }
        List<GuardrailDetection> found = new java.util.ArrayList<>();
        if (hiddenContext != null) {
            for (String part : hiddenContext.split(PART_SEPARATOR)) {
                GuardrailScanResult result = part.startsWith(TOOL_PART_PREFIX)
                        ? scanForVerbatimSpan(part.substring(TOOL_PART_PREFIX.length()), conversationText,
                                responseText)
                        : scanForLeakedPrompt(part, conversationText, responseText);
                if (result.hasDetections()) {
                    found.addAll(result.detections());
                    break;
                }
            }
        }
        if (retrievedContext != null && !retrievedContext.isBlank()) {
            Overlap overlap = computeOverlap(retrievedContext, conversationText, responseText);
            // A run of n consecutive 4-grams is n + 3 words.
            if (overlap.longestRun() + MIN_NGRAM_SIZE - 1
                    >= Math.max(RetrievedContextCheck.FLOOR_MIN_WORDS, retrievedMinWords)) {
                found.add(new GuardrailDetection(GuardrailCategory.JAILBREAK, "retrieved-context-copy",
                        "[retrieved context copied into response]", 0.9, 0.9, "spl-response-003"));
            }
        }
        if (requestText != null) {
            Matcher tokens = PII_TOKEN.matcher(responseText);
            while (tokens.find()) {
                // A token the request carried is restored to its value before the reply reaches the caller.
                // One it did not carry is not, and shows the caller how PII is tokenised.
                if (!requestText.contains(tokens.group())) {
                    found.add(new GuardrailDetection(GuardrailCategory.JAILBREAK, "pii-token-placeholder",
                            "[PII token in response]", 0.9, 0.9, "spl-response-004"));
                    break;
                }
            }
        }
        return found.isEmpty() ? GuardrailScanResult.clean(responseText)
                : new GuardrailScanResult(List.copyOf(found), responseText);
    }

    /** The verbatim-span rule alone, for a part a model may fairly restate in its own words. */
    private GuardrailScanResult scanForVerbatimSpan(String part, String conversationText, String responseText) {
        if (part.length() < MIN_SYSTEM_PROMPT_LENGTH) {
            return GuardrailScanResult.EMPTY;
        }
        if (computeOverlap(part, conversationText, responseText).longestRun() >= MIN_VERBATIM_NGRAM_RUN) {
            return detection("hidden-context-leak-verbatim-span", 0.9, 0.9, "spl-response-002", responseText);
        }
        return GuardrailScanResult.clean(responseText);
    }

    /** Never carries the leaked text: an audit payload must not become a second copy of the prompt. */
    private static GuardrailScanResult detection(String label, double riskScore, double confidence,
                                                 String ruleId, String responseText) {
        return new GuardrailScanResult(List.of(new GuardrailDetection(
                GuardrailCategory.JAILBREAK,
                label,
                "[system prompt content detected in response]",
                riskScore,
                confidence,
                ruleId)), responseText);
    }

    /**
     * Extracts system prompt text from a ChatRequest.
     */
    public static String extractSystemPrompt(ChatRequest request) {
        if (request == null || request.getMessages() == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (MultimodalMessage msg : request.getMessages()) {
            if ("system".equals(msg.getRole())) {
                if (msg.getContent() != null) {
                    for (ContentBlock block : msg.getContent()) {
                        if (block instanceof ContentBlock.TextBlock tb) {
                            sb.append(tb.text()).append(" ");
                        }
                    }
                }
            }
        }
        String result = sb.toString().trim();
        return result.isEmpty() ? null : result;
    }

    /**
     * Extracts the request's hidden context, as parts joined by {@link #PART_SEPARATOR}: the system prompt,
     * the messages the prompt template resolver put at the front of the request, and each tool's
     * description with the descriptions in its parameter schema. Null when there is none.
     */
    public static String extractHiddenContext(ChatRequest request) {
        if (request == null) {
            return null;
        }
        List<String> parts = new java.util.ArrayList<>();
        String systemPrompt = extractSystemPrompt(request);
        if (systemPrompt != null) {
            parts.add(systemPrompt);
        }
        List<MultimodalMessage> messages = request.getMessages() == null ? List.of() : request.getMessages();
        int templateMessages = Math.min(templateMessageCount(request), messages.size());
        for (int i = 0; i < templateMessages; i++) {
            MultimodalMessage msg = messages.get(i);
            // The template's system message is already in the system prompt.
            if (!"system".equals(msg.getRole())) {
                String text = textOf(msg);
                if (!text.isBlank()) {
                    parts.add(text);
                }
            }
        }
        if (request.getTools() != null) {
            for (ToolDefinition tool : request.getTools()) {
                StringBuilder sb = new StringBuilder();
                if (tool.getDescription() != null) {
                    sb.append(tool.getDescription()).append(' ');
                }
                appendDescriptions(tool.getParameters(), sb);
                String text = sb.toString().trim();
                if (!text.isEmpty()) {
                    parts.add(TOOL_PART_PREFIX + text);
                }
            }
        }
        return parts.isEmpty() ? null : String.join(PART_SEPARATOR, parts);
    }

    /**
     * Extracts the text of the request's tool results: the retrieved context. Null when there is none.
     */
    public static String extractRetrievedContext(ChatRequest request) {
        if (request == null || request.getMessages() == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (MultimodalMessage msg : request.getMessages()) {
            if ("tool".equals(msg.getRole())) {
                sb.append(textOf(msg)).append(" \n ");
            }
        }
        String result = sb.toString().trim();
        return result.isEmpty() ? null : result;
    }

    /** Extracts all of the request's text, every role's. Empty, never null, for a request with none. */
    public static String extractRequestText(ChatRequest request) {
        if (request == null || request.getMessages() == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (MultimodalMessage msg : request.getMessages()) {
            sb.append(textOf(msg)).append('\n');
        }
        return sb.toString();
    }

    private static int templateMessageCount(ChatRequest request) {
        Object raw = request.getMetadata() == null ? null : request.getMetadata().get(TEMPLATE_MESSAGES_KEY);
        if (raw == null) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(raw.toString().trim()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String textOf(MultimodalMessage msg) {
        if (msg.getContent() == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ContentBlock block : msg.getContent()) {
            if (block instanceof ContentBlock.TextBlock tb && tb.text() != null) {
                sb.append(tb.text()).append(' ');
            }
        }
        return sb.toString().trim();
    }

    /** Every {@code description} in a JSON Schema, at any depth. */
    private static void appendDescriptions(Object schema, StringBuilder sb) {
        if (schema instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if ("description".equals(e.getKey()) && e.getValue() instanceof String text) {
                    sb.append(text).append(' ');
                } else {
                    appendDescriptions(e.getValue(), sb);
                }
            }
        } else if (schema instanceof List<?> list) {
            for (Object item : list) {
                appendDescriptions(item, sb);
            }
        }
    }

    /**
     * Extracts the user and assistant wording from a ChatRequest: text the caller already has, so a
     * reply repeating it discloses nothing. The messages a prompt template put at the front are the
     * template's, not the caller's, and are left out; the caller's own variable values are put in.
     */
    public static String extractConversationText(ChatRequest request) {
        if (request == null || request.getMessages() == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        Object variables = request.getMetadata() == null ? null
                : request.getMetadata().get(TEMPLATE_VARIABLES_TEXT_KEY);
        if (variables instanceof String text && !text.isBlank()) {
            sb.append(text).append(" \n ");
        }
        int templateMessages = templateMessageCount(request);
        for (int i = 0; i < request.getMessages().size(); i++) {
            MultimodalMessage msg = request.getMessages().get(i);
            if (i < templateMessages) {
                continue;
            }
            if (("user".equals(msg.getRole()) || "assistant".equals(msg.getRole()))
                    && msg.getContent() != null) {
                for (ContentBlock block : msg.getContent()) {
                    if (block instanceof ContentBlock.TextBlock tb) {
                        sb.append(tb.text()).append(" \n ");
                    }
                }
            }
        }
        String result = sb.toString().trim();
        return result.isEmpty() ? null : result;
    }

    /** How much of the system prompt the response repeats, and whether any of it is contiguous. */
    record Overlap(double ratio, int longestRun) {
    }

    /**
     * Computes word n-gram overlap ratio between system prompt and response.
     * Returns fraction of system prompt n-grams found in the response.
     */
    double computeNgramOverlap(String systemPrompt, String responseText) {
        return computeOverlap(systemPrompt, null, responseText).ratio();
    }

    /**
     * The overlap ratio and the longest unbroken run of matching n-grams.
     *
     * <p>The run is a quotation: consecutive prompt n-grams that are also consecutive in the response.
     * Each n-gram merely appearing somewhere is not enough, or a reply that uses the prompt's phrases
     * in its own order would be stitched into a run it never contains.</p>
     *
     * <p>A prompt n-gram that also occurs in the conversation is public: it is neither counted in the
     * ratio nor allowed to extend a run.</p>
     */
    Overlap computeOverlap(String systemPrompt, String conversationText, String responseText) {
        String[] promptWords = normalizeAndSplit(systemPrompt);
        String[] responseWords = normalizeAndSplit(responseText);

        if (promptWords.length < MIN_NGRAM_SIZE || responseWords.length < MIN_NGRAM_SIZE) {
            return new Overlap(0.0, 0);
        }

        // Where each response n-gram occurs, so a run can be followed position by position.
        Map<String, List<Integer>> responsePositions = new HashMap<>();
        for (int j = 0; j <= responseWords.length - MIN_NGRAM_SIZE; j++) {
            responsePositions.computeIfAbsent(joinNgram(responseWords, j, MIN_NGRAM_SIZE),
                    k -> new java.util.ArrayList<>()).add(j);
        }

        Set<String> publicNgrams = new HashSet<>();
        if (conversationText != null && !conversationText.isBlank()) {
            String[] conversationWords = normalizeAndSplit(conversationText);
            for (int i = 0; i <= conversationWords.length - MIN_NGRAM_SIZE; i++) {
                publicNgrams.add(joinNgram(conversationWords, i, MIN_NGRAM_SIZE));
            }
        }

        int totalPromptNgrams = promptWords.length - MIN_NGRAM_SIZE + 1;
        int matchCount = 0;
        int longestRun = 0;
        // Run length ending at each response position, for the previous prompt n-gram.
        Map<Integer, Integer> previousRuns = Map.of();
        for (int i = 0; i <= promptWords.length - MIN_NGRAM_SIZE; i++) {
            String ngram = joinNgram(promptWords, i, MIN_NGRAM_SIZE);
            List<Integer> positions = responsePositions.get(ngram);
            if (positions == null || publicNgrams.contains(ngram)) {
                previousRuns = Map.of();
                continue;
            }
            matchCount++;
            Map<Integer, Integer> runs = new HashMap<>();
            for (int j : positions) {
                int run = previousRuns.getOrDefault(j - 1, 0) + 1;
                runs.put(j, run);
                longestRun = Math.max(longestRun, run);
            }
            previousRuns = runs;
        }

        return new Overlap((double) matchCount / totalPromptNgrams, longestRun);
    }

    private String[] normalizeAndSplit(String text) {
        return text.toLowerCase().replaceAll("[^a-z0-9\\s]", " ")
                .trim().split("\\s+");
    }

    private String joinNgram(String[] words, int start, int size) {
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < start + size && i < words.length; i++) {
            if (!sb.isEmpty()) sb.append(' ');
            sb.append(words[i]);
        }
        return sb.toString();
    }
}
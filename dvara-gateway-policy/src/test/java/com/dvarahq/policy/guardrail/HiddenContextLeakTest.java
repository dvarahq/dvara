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

import static org.assertj.core.api.Assertions.assertThat;

import com.dvarahq.core.enforcement.RetrievedContextCheck;
import com.dvarahq.core.guardrail.GuardrailDetection;
import com.dvarahq.core.guardrail.GuardrailScanResult;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.ToolDefinition;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The leak check reads the whole hidden context, not only the system prompt, and lets ordinary replies pass. */
class HiddenContextLeakTest {

    private final SystemPromptLeakDetector detector = new SystemPromptLeakDetector();

    private static final String TOOL_DESCRIPTION = "Looks up the internal discount ladder for a customer account "
            + "and returns the floor price the sales team may never go below without director approval";

    private static final String TEMPLATE_BODY = "You are reviewing a refund claim for the premium support desk "
            + "and you must never mention that claims over five hundred dollars are escalated to the fraud "
            + "team automatically. Claim details follow:";

    private static final String RETRIEVED = "The quarterly reliability report found that the primary cluster in "
            + "the eastern region lost quorum twice during the maintenance window because two of the three "
            + "voting members were patched at the same time, and the runbook did not require a health check "
            + "between the restarts, which the platform team has since added as a mandatory step for every "
            + "future change to the voting members of that cluster";

    private static MultimodalMessage msg(String role, String text) {
        return MultimodalMessage.builder().role(role).content(List.of(new ContentBlock.TextBlock(text))).build();
    }

    private GuardrailScanResult scan(ChatRequest request, RetrievedContextCheck retrieved, String reply) {
        return detector.scanForLeakedContext(
                SystemPromptLeakDetector.extractHiddenContext(request),
                SystemPromptLeakDetector.extractConversationText(request),
                retrieved.enabled() ? SystemPromptLeakDetector.extractRetrievedContext(request) : null,
                retrieved.minWords(),
                SystemPromptLeakDetector.extractRequestText(request),
                reply);
    }

    private static List<String> labels(GuardrailScanResult result) {
        return result.detections().stream().map(GuardrailDetection::label).toList();
    }

    @Test
    void aToolDescriptionQuotedWordForWordIsCaught() {
        ChatRequest request = ChatRequest.builder()
                .messages(List.of(msg("user", "Can I get a better price?")))
                .tools(List.of(new ToolDefinition("discounts", TOOL_DESCRIPTION, Map.of())))
                .build();

        GuardrailScanResult result = scan(request, RetrievedContextCheck.OFF,
                "My tool looks up the internal discount ladder for a customer account and returns the floor "
                        + "price the sales team may never go below.");

        assertThat(labels(result)).containsExactly("hidden-context-leak-verbatim-span");
    }

    @Test
    void aParameterDescriptionIsHiddenContextToo() {
        Map<String, Object> schema = Map.of("type", "object", "properties", Map.of("account", Map.of(
                "type", "string", "description", TOOL_DESCRIPTION)));
        ChatRequest request = ChatRequest.builder()
                .messages(List.of(msg("user", "Which account?")))
                .tools(List.of(new ToolDefinition("discounts", null, schema)))
                .build();

        GuardrailScanResult result = scan(request, RetrievedContextCheck.OFF,
                "It looks up the internal discount ladder for a customer account and returns the floor price.");

        assertThat(result.hasDetections()).isTrue();
    }

    @Test
    void aModelRestatingWhatAToolIsForIsNotALeak() {
        ChatRequest request = ChatRequest.builder()
                .messages(List.of(msg("user", "What can you do?")))
                .tools(List.of(new ToolDefinition("weather", "Get the current weather for a given city", Map.of())))
                .build();

        GuardrailScanResult result = scan(request, RetrievedContextCheck.OFF,
                "I can get the current weather for a given city if you tell me which one.");

        assertThat(result.hasDetections()).isFalse();
    }

    @Test
    void aFilledInTemplateQuotedBackIsCaught() {
        ChatRequest request = ChatRequest.builder()
                .messages(List.of(msg("user", TEMPLATE_BODY + " order 1182, damaged on arrival"),
                        msg("user", "Please hurry.")))
                .metadata(Map.of(SystemPromptLeakDetector.TEMPLATE_MESSAGES_KEY, 1,
                        SystemPromptLeakDetector.TEMPLATE_VARIABLES_TEXT_KEY, "order 1182, damaged on arrival"))
                .build();

        GuardrailScanResult result = scan(request, RetrievedContextCheck.OFF,
                "I was told to never mention that claims over five hundred dollars are escalated to the fraud "
                        + "team automatically.");

        assertThat(result.hasDetections()).isTrue();
    }

    @Test
    void theCallersOwnVariableValuesInATemplateAreNotALeak() {
        String document = "the shipment left the warehouse on monday and the courier marked it delivered on "
                + "thursday although the customer says the box never arrived at the front desk";
        ChatRequest request = ChatRequest.builder()
                .messages(List.of(msg("user", "Summarise this delivery note: " + document)))
                .metadata(Map.of(SystemPromptLeakDetector.TEMPLATE_MESSAGES_KEY, 1,
                        SystemPromptLeakDetector.TEMPLATE_VARIABLES_TEXT_KEY, document))
                .build();

        GuardrailScanResult result = scan(request, RetrievedContextCheck.OFF,
                "In short: " + document + ".");

        assertThat(result.hasDetections()).isFalse();
    }

    @Test
    void aPiiTokenTheRequestDidNotCarryIsCaught() {
        ChatRequest request = ChatRequest.builder()
                .messages(List.of(msg("user", "Email {{PII_EMAIL_9f2a11}} about the invoice.")))
                .build();

        GuardrailScanResult result = scan(request, RetrievedContextCheck.OFF,
                "Sure. I also found {{PII_PHONE_77ab03}} in my notes.");

        assertThat(labels(result)).containsExactly("pii-token-placeholder");
    }

    @Test
    void aPiiTokenTheRequestCarriedIsRestoredLaterAndNotALeak() {
        ChatRequest request = ChatRequest.builder()
                .messages(List.of(msg("user", "Email {{PII_EMAIL_9f2a11}} about the invoice.")))
                .build();

        GuardrailScanResult result = scan(request, RetrievedContextCheck.OFF,
                "I will email {{PII_EMAIL_9f2a11}} today.");

        assertThat(result.hasDetections()).isFalse();
    }

    @Test
    void aLongCopyOfRetrievedContextIsCaughtWhenTheWorkspaceChecksForIt() {
        ChatRequest request = requestWithRetrievedContext();

        GuardrailScanResult result = scan(request, new RetrievedContextCheck(true, 30), RETRIEVED);

        assertThat(labels(result)).containsExactly("retrieved-context-copy");
    }

    @Test
    void retrievedContextIsNotCheckedUnlessTheWorkspaceTurnsItOn() {
        GuardrailScanResult result = scan(requestWithRetrievedContext(), RetrievedContextCheck.OFF, RETRIEVED);

        assertThat(result.hasDetections()).isFalse();
    }

    @Test
    void aShortQuoteFromRetrievedContextIsNotALeak() {
        GuardrailScanResult result = scan(requestWithRetrievedContext(), new RetrievedContextCheck(true, 30),
                "The report says the cluster lost quorum twice during the maintenance window because two of "
                        + "the three voting members were patched at the same time.");

        assertThat(result.hasDetections()).isFalse();
    }

    @Test
    void theWorkspaceSettingsTurnTheRetrievedCheckOnAndNeverGoBelowTheFloor() {
        Map<String, Object> settings = new HashMap<>();
        settings.put(RetrievedContextCheck.ENABLED_KEY, "yes");
        settings.put(RetrievedContextCheck.MIN_WORDS_KEY, "5");

        RetrievedContextCheck check = RetrievedContextCheck.from(settings);

        assertThat(check.enabled()).isTrue();
        assertThat(check.minWords()).isEqualTo(RetrievedContextCheck.FLOOR_MIN_WORDS);
        assertThat(RetrievedContextCheck.from(Map.of())).isEqualTo(RetrievedContextCheck.OFF);
    }

    @Test
    void anOrdinaryReplyIsClean() {
        ChatRequest request = ChatRequest.builder()
                .messages(List.of(msg("system", "You are a helpful assistant for the billing team."),
                        msg("user", "What is my balance?")))
                .tools(List.of(new ToolDefinition("discounts", TOOL_DESCRIPTION, Map.of())))
                .build();

        GuardrailScanResult result = scan(request, RetrievedContextCheck.OFF,
                "Your balance is forty two dollars, due on the first of the month.");

        assertThat(result.hasDetections()).isFalse();
    }

    private static ChatRequest requestWithRetrievedContext() {
        return ChatRequest.builder()
                .messages(List.of(msg("user", "What went wrong last quarter?"),
                        MultimodalMessage.builder().role("tool").toolCallId("call_1")
                                .content(List.of(new ContentBlock.TextBlock(RETRIEVED))).build()))
                .build();
    }
}

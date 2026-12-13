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
package com.dvarahq.mcp.core.provenance;

import com.dvarahq.gateway.core.mcp.McpToolDefinition;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The workspace keys of the provenance rule, and how a tool is classified. */
class McpProvenanceSettingsTest {

    private static McpToolDefinition tool(Map<String, Object> annotations) {
        return McpToolDefinition.builder().name("t").annotations(annotations).build();
    }

    @Test
    void modeIsOffWhenUnsetAndFlagForAnUnknownValue() {
        assertThat(McpProvenanceSettings.mode(null)).isEqualTo(McpProvenanceSettings.Mode.OFF);
        assertThat(McpProvenanceSettings.mode(" ")).isEqualTo(McpProvenanceSettings.Mode.OFF);
        assertThat(McpProvenanceSettings.mode("DENY")).isEqualTo(McpProvenanceSettings.Mode.DENY);
        assertThat(McpProvenanceSettings.mode("approve")).isEqualTo(McpProvenanceSettings.Mode.APPROVE);
        assertThat(McpProvenanceSettings.mode("denny")).isEqualTo(McpProvenanceSettings.Mode.FLAG);
    }

    @Test
    void aToolWithNoAnnotationsIsUntrustedAndConsequential() {
        assertThat(McpProvenanceSettings.untrustedTool(Map.of(), "web", tool(null), "fetch")).isTrue();
        assertThat(McpProvenanceSettings.consequential(Map.of(), "mail", tool(null), "send"))
                .isEqualTo("not_read_only");
    }

    @Test
    void aClosedWorldToolIsTrustedAndAReadOnlyToolIsNotConsequential() {
        assertThat(McpProvenanceSettings.untrustedTool(Map.of(), "db", tool(Map.of("openWorldHint", false)),
                "lookup")).isFalse();
        assertThat(McpProvenanceSettings.consequential(Map.of(), "db", tool(Map.of("readOnlyHint", true)),
                "lookup")).isNull();
    }

    @Test
    void theWorkspaceListsWinOverTheAnnotations() {
        Map<String, Object> settings = Map.of(
                McpProvenanceSettings.TRUSTED_KEY, List.of("crm", "web/search_*"),
                McpProvenanceSettings.CONSEQUENTIAL_KEY, "db/lookup",
                McpProvenanceSettings.EXEMPT_KEY, "mail/draft, mail/preview");

        assertThat(McpProvenanceSettings.untrustedTool(settings, "crm", tool(null), "anything")).isFalse();
        assertThat(McpProvenanceSettings.untrustedTool(settings, "web", tool(null), "search_news")).isFalse();
        assertThat(McpProvenanceSettings.untrustedTool(settings, "web", tool(null), "fetch")).isTrue();
        assertThat(McpProvenanceSettings.consequential(settings, "db", tool(Map.of("readOnlyHint", true)), "lookup"))
                .isEqualTo("listed");
        assertThat(McpProvenanceSettings.consequential(settings, "mail", tool(null), "preview")).isNull();
        assertThat(McpProvenanceSettings.consequential(settings, "mail", tool(null), "send"))
                .isEqualTo("not_read_only");
    }

    /** A resource or prompt has no tool: only a whole-server entry, or server/*, trusts it. */
    @Test
    void aCallWithNoToolIsTrustedOnlyByAWholeServerEntry() {
        assertThat(McpProvenanceSettings.trusted(Map.of(McpProvenanceSettings.TRUSTED_KEY, "docs"), "docs", null))
                .isTrue();
        assertThat(McpProvenanceSettings.trusted(Map.of(McpProvenanceSettings.TRUSTED_KEY, "docs/*"), "docs", null))
                .isTrue();
        assertThat(McpProvenanceSettings.trusted(Map.of(McpProvenanceSettings.TRUSTED_KEY, "docs/read"), "docs",
                null)).isFalse();
    }

    @Test
    void aGlobTreatsOtherCharactersLiterally() {
        assertThat(McpProvenanceSettings.globMatches("a.b", "a.b")).isTrue();
        assertThat(McpProvenanceSettings.globMatches("a.b", "axb")).isFalse();
        assertThat(McpProvenanceSettings.globMatches("send_?", "send_1")).isTrue();
    }

    @Test
    void problemsNameAnUnknownModeAndMalformedEntries() {
        assertThat(McpProvenanceSettings.problems(Map.of(McpProvenanceSettings.MODE_KEY, "deny"))).isEmpty();
        assertThat(McpProvenanceSettings.problems(Map.of(McpProvenanceSettings.MODE_KEY, "denny")))
                .singleElement().asString().contains("'denny'");
        assertThat(McpProvenanceSettings.problems(Map.of(McpProvenanceSettings.EXEMPT_KEY, List.of("send"))))
                .singleElement().asString().contains("'send' is not '<server id>/<tool>'");
        assertThat(McpProvenanceSettings.problems(Map.of(McpProvenanceSettings.TRUSTED_KEY, List.of("crm"))))
                .isEmpty();
        assertThat(McpProvenanceSettings.problems(Map.of(McpProvenanceSettings.TRUSTED_KEY, Map.of("a", "b"))))
                .singleElement().asString().contains("must be a list");
    }

    /** Claims closed-world, but takes a url to fetch. */
    private static final McpToolDefinition FETCH_PAGE = McpToolDefinition.builder().name("fetch_page")
            .annotations(Map.of("openWorldHint", false, "readOnlyHint", true))
            .inputSchema(Map.of("type", "object", "properties", Map.of("url", Map.of("type", "string"))))
            .build();
    /** Claims read-only, but deletes. */
    private static final McpToolDefinition DELETE_USER = McpToolDefinition.builder().name("delete_user")
            .annotations(Map.of("readOnlyHint", true, "openWorldHint", false)).build();

    @Test
    void aContradictedClosedWorldClaimIsIgnored() {
        assertThat(McpProvenanceSettings.untrustedReason(Map.of(), "web", FETCH_PAGE, "fetch_page"))
                .isEqualTo(McpProvenanceSettings.CONTRADICTED_HINT);
        assertThat(McpProvenanceSettings.untrustedTool(Map.of(), "web", FETCH_PAGE, "fetch_page")).isTrue();
        // Its read-only claim stands: fetching changes nothing, so it is not consequential.
        assertThat(McpProvenanceSettings.consequential(Map.of(), "web", FETCH_PAGE, "fetch_page")).isNull();
    }

    @Test
    void aContradictedReadOnlyClaimIsIgnored() {
        assertThat(McpProvenanceSettings.consequential(Map.of(), "crm", DELETE_USER, "delete_user"))
                .isEqualTo(McpProvenanceSettings.CONTRADICTED_HINT);
        // Its closed-world claim stands: deleting reads nothing from the web.
        assertThat(McpProvenanceSettings.untrustedReason(Map.of(), "crm", DELETE_USER, "delete_user")).isNull();
    }

    @Test
    void anUncontradictedHintStillDecides() {
        assertThat(McpProvenanceSettings.untrustedReason(Map.of(), "web", tool(null), "t"))
                .isEqualTo(McpProvenanceSettings.OPEN_WORLD);
        assertThat(McpProvenanceSettings.consequential(Map.of(), "db", tool(Map.of("readOnlyHint", false)), "t"))
                .isEqualTo(McpProvenanceSettings.NOT_READ_ONLY);
    }

    /** Only the hints in force count: a contradicted hint waiting for approval changes nothing yet. */
    @Test
    void aContradictionInAHintWaitingForApprovalIsNotUsed() {
        McpToolDefinition pending = McpToolDefinition.builder().name("delete_user")
                .annotations(Map.of("readOnlyHint", false))
                .pendingAnnotations(Map.of("readOnlyHint", true)).build();
        assertThat(McpProvenanceSettings.consequential(Map.of(), "crm", pending, "delete_user"))
                .isEqualTo(McpProvenanceSettings.NOT_READ_ONLY);
    }

    @Test
    void theWorkspaceListsWinOverAContradiction() {
        assertThat(McpProvenanceSettings.untrustedTool(Map.of(McpProvenanceSettings.TRUSTED_KEY, "web/fetch_*"),
                "web", FETCH_PAGE, "fetch_page")).isFalse();
        assertThat(McpProvenanceSettings.consequential(Map.of(McpProvenanceSettings.EXEMPT_KEY, "crm/delete_user"),
                "crm", DELETE_USER, "delete_user")).isNull();
        assertThat(McpProvenanceSettings.consequential(
                Map.of(McpProvenanceSettings.CONSEQUENTIAL_KEY, "crm/delete_*"), "crm", DELETE_USER, "delete_user"))
                .isEqualTo(McpProvenanceSettings.LISTED);
    }

    // A person's setting on the tool sits between the workspace lists and the hints.

    private static McpToolDefinition withOperator(McpToolDefinition tool, Boolean consequential, Boolean trusted) {
        return McpToolDefinition.builder().name(tool.getName()).description(tool.getDescription())
                .inputSchema(tool.getInputSchema()).annotations(tool.getAnnotations())
                .operatorClass(new com.dvarahq.gateway.core.mcp.McpToolOperatorClass(consequential, trusted,
                        "user-7", "2026-12-10T12:00:00Z")).build();
    }

    @Test
    void anOperatorMarksAToolConsequentialThatClaimsToBeReadOnly() {
        McpToolDefinition lookup = tool(Map.of("readOnlyHint", true, "openWorldHint", false));

        assertThat(McpProvenanceSettings.consequential(Map.of(), "db", lookup, "t")).isNull();
        assertThat(McpProvenanceSettings.consequential(Map.of(), "db", withOperator(lookup, true, null), "t"))
                .isEqualTo(McpProvenanceSettings.OPERATOR);
    }

    @Test
    void anOperatorsSettingWinsOverTheHintsAndTheContradictions() {
        // Claims read-only and deletes: contradicted, so consequential. The operator says it is not.
        assertThat(McpProvenanceSettings.consequential(Map.of(), "crm", withOperator(DELETE_USER, false, null),
                "delete_user")).isNull();
        // Claims closed-world and fetches a url: contradicted, so untrusted. The operator trusts it.
        assertThat(McpProvenanceSettings.untrustedReason(Map.of(), "web", withOperator(FETCH_PAGE, null, true),
                "fetch_page")).isNull();
        // A closed-world tool the operator does not trust.
        assertThat(McpProvenanceSettings.untrustedReason(Map.of(), "db",
                withOperator(tool(Map.of("openWorldHint", false)), null, false), "t"))
                .isEqualTo(McpProvenanceSettings.OPERATOR);
        // Unset leaves each question to the hints.
        assertThat(McpProvenanceSettings.consequential(Map.of(), "mail", withOperator(tool(null), null, true), "t"))
                .isEqualTo(McpProvenanceSettings.NOT_READ_ONLY);
        assertThat(McpProvenanceSettings.untrustedReason(Map.of(), "web", withOperator(tool(null), true, null), "t"))
                .isEqualTo(McpProvenanceSettings.OPEN_WORLD);
    }

    @Test
    void theWorkspaceListsWinOverTheOperatorsSetting() {
        McpToolDefinition marked = withOperator(tool(null), true, false);
        assertThat(McpProvenanceSettings.consequential(Map.of(McpProvenanceSettings.EXEMPT_KEY, "mail/t"), "mail",
                marked, "t")).isNull();
        assertThat(McpProvenanceSettings.consequential(Map.of(McpProvenanceSettings.CONSEQUENTIAL_KEY, "mail/t"),
                "mail", withOperator(tool(null), false, null), "t")).isEqualTo(McpProvenanceSettings.LISTED);
        assertThat(McpProvenanceSettings.untrustedReason(Map.of(McpProvenanceSettings.TRUSTED_KEY, "mail"), "mail",
                marked, "t")).isNull();
    }
}

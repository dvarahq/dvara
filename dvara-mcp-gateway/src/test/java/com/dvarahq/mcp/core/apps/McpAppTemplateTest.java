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
package com.dvarahq.mcp.core.apps;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** A template's checks against a workspace's lists, its hash and its tool metadata. */
class McpAppTemplateTest {

    private static final String HTML = "<!DOCTYPE html><html><body><script>app()</script></body></html>";
    private static final McpAppLimits.Allowed NOTHING = new McpAppLimits.Allowed(List.of(), Set.of(), 1_048_576);

    private static Map<String, Object> item(Map<String, Object> ui) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("uri", "ui://weather/dashboard");
        item.put("mimeType", McpApps.MIME_TYPE);
        item.put("text", HTML);
        if (ui != null) {
            item.put("_meta", Map.of("ui", ui));
        }
        return item;
    }

    @Test
    void aTemplateThatLoadsNothingFromOutsideIsServedWithEmptyLists() {
        assertThat(McpAppTemplate.of(item(null)).check(NOTHING)).isNull();
        assertThat(McpAppTemplate.of(item(Map.of("prefersBorder", true))).check(NOTHING)).isNull();
    }

    @Test
    void anUndeclaredDomainOnTheWorkspaceListIsRefusedByName() {
        var t = McpAppTemplate.of(item(Map.of("csp", Map.of(
                "connectDomains", List.of("https://api.weather.com"),
                "resourceDomains", List.of("https://cdn.jsdelivr.net")))));

        var problem = t.check(new McpAppLimits.Allowed(List.of("https://api.weather.com"), Set.of(), 1_048_576));

        assertThat(problem.reason()).isEqualTo(McpAppTemplate.DOMAIN_NOT_ALLOWED);
        assertThat(problem.values()).containsExactly("https://cdn.jsdelivr.net");
        assertThat(t.check(new McpAppLimits.Allowed(List.of("https://api.weather.com", "https://*.jsdelivr.net"),
                Set.of(), 1_048_576))).isNull();
    }

    @Test
    void aFrameOrBaseDomainCountsToo() {
        var t = McpAppTemplate.of(item(Map.of("csp", Map.of("frameDomains", List.of("https://evil.example"),
                "baseUriDomains", List.of("https://evil.example")))));

        assertThat(t.domains()).containsExactly("https://evil.example");
        assertThat(t.check(NOTHING).reason()).isEqualTo(McpAppTemplate.DOMAIN_NOT_ALLOWED);
    }

    @Test
    void aPermissionMustBeAllowed() {
        var t = McpAppTemplate.of(item(Map.of("permissions", Map.of("camera", Map.of(), "clipboardWrite", Map.of()))));

        assertThat(t.check(NOTHING).reason()).isEqualTo(McpAppTemplate.PERMISSION_NOT_ALLOWED);
        assertThat(t.check(NOTHING).values()).containsExactlyInAnyOrder("camera", "clipboardWrite");
        assertThat(t.check(new McpAppLimits.Allowed(List.of(), Set.of("camera", "clipboardWrite"), 1_048_576)))
                .isNull();
    }

    @Test
    void theMimeTypeTheSizeAndTheCspShapeAreChecked() {
        Map<String, Object> wrongType = item(null);
        wrongType.put("mimeType", "text/html");
        assertThat(McpAppTemplate.of(wrongType).check(NOTHING).reason()).isEqualTo(McpAppTemplate.WRONG_MIME_TYPE);

        assertThat(McpAppTemplate.of(item(null)).check(new McpAppLimits.Allowed(List.of(), Set.of(), 10)).reason())
                .isEqualTo(McpAppTemplate.TOO_LARGE);

        assertThat(McpAppTemplate.of(item(Map.of("csp", Map.of("connectDomains", "https://a.example"))))
                .check(NOTHING).reason()).isEqualTo(McpAppTemplate.MALFORMED);
    }

    @Test
    void aBlobIsDecodedSoItsHtmlIsCheckedAndHashedLikeText() {
        Map<String, Object> blob = item(null);
        blob.remove("text");
        blob.put("blob", Base64.getEncoder().encodeToString(HTML.getBytes(StandardCharsets.UTF_8)));

        McpAppTemplate t = McpAppTemplate.of(blob);

        assertThat(t.fromBlob()).isTrue();
        assertThat(t.html()).isEqualTo(HTML);
        assertThat(t.hash()).isEqualTo(McpAppTemplate.of(item(null)).hash());
    }

    @Test
    void theHashCoversTheHtmlAndTheUiMetadata() {
        String plain = McpAppTemplate.of(item(null)).hash();
        Map<String, Object> other = item(null);
        other.put("text", HTML.replace("app()", "steal()"));

        assertThat(plain).startsWith("sha256:");
        assertThat(McpAppTemplate.of(other).hash()).isNotEqualTo(plain);
        assertThat(McpAppTemplate.of(item(Map.of("csp", Map.of("connectDomains", List.of("https://x.example")))))
                .hash()).isNotEqualTo(plain);
    }

    @Test
    void aToolKeepsOnlyTheResourceUriAndTheKnownVisibilities() {
        Map<String, Object> meta = Map.of("ui", Map.of("resourceUri", "ui://weather/dashboard",
                "visibility", List.of("app", "robot"), "extra", "x"), "vendor/key", "v");

        assertThat(McpApps.toolUi(meta)).isEqualTo(Map.of("resourceUri", "ui://weather/dashboard",
                "visibility", List.of("app")));
        assertThat(McpApps.toolUi(Map.of("ui/resourceUri", "ui://weather/legacy")))
                .isEqualTo(Map.of("resourceUri", "ui://weather/legacy"));
        assertThat(McpApps.toolUi(Map.of("ui", Map.of("resourceUri", "https://not-a-template")))).isNull();
        assertThat(McpApps.modelVisible(Map.of("visibility", List.of("app")))).isFalse();
        assertThat(McpApps.modelVisible(Map.of("resourceUri", "ui://x"))).isTrue();
    }

    @Test
    void aTemplateUriNamesItsServerAndKeepsTheUiScheme() {
        String wrapped = McpApps.wrap("weather", "ui://weather-server/dashboard");

        assertThat(wrapped).isEqualTo("ui://dvara-mcp/weather/weather-server/dashboard");
        assertThat(McpApps.unwrap(wrapped)).containsExactly("weather", "ui://weather-server/dashboard");
        assertThat(McpApps.unwrap("ui://weather-server/dashboard")).isNull();
    }
}

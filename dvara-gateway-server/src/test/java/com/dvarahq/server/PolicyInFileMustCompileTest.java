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
package com.dvarahq.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A policy in {@code gateway.yaml} that does not compile stops the gateway at startup, as any other mistake in
 * the file does. Logged and skipped, it would leave the gateway serving without the rule its author wrote.
 */
class PolicyInFileMustCompileTest {

    @TempDir
    Path dir;

    @AfterEach
    void clearConfigPath() {
        System.clearProperty("DVARA_CONFIG_FILE");
    }

    @Test
    void aConditionFieldTheConditionDoesNotTakeStopsTheGateway() throws Exception {
        Path file = dir.resolve("gateway.yaml");
        Files.writeString(file, """
                providers:
                  - type: mock

                workspaces:
                  - id: default
                    name: Default
                    status: ACTIVE

                policies:
                  - id: output-ceiling
                    workspace: default
                    status: ACTIVE
                    dsl: |
                      version: "1"
                      rules:
                        - id: max-reply
                          conditions:
                            max_tokens:
                              max: 1000
                          action: DENY
                """);
        System.setProperty("DVARA_CONFIG_FILE", file.toString());

        assertThatThrownBy(() -> {
            try (ConfigurableApplicationContext ignored = new SpringApplicationBuilder(GatewayServerApplication.class)
                    .run("--server.port=0", "--dvara.audit.file.path=" + dir.resolve("audit.log"),
                            "--dvara.audit.hmac-secret=policy-in-file-test-secret-of-32-chars-or-more")) {
                // started: the assertion below fails
            }
        }).satisfies(e -> assertThat(rootMessage(e))
                .contains("gateway.yaml is not valid")
                .contains("policy 'output-ceiling' does not compile: Rule 'max-reply': the condition 'max_tokens' "
                        + "has no field 'max'")
                .contains("The fields it takes: limit."));
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t.getMessage();
    }
}

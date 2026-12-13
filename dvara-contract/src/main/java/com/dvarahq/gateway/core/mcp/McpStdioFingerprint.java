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
package com.dvarahq.gateway.core.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Objects;

/**
 * What a STDIO MCP server runs (OWASP MCP04): taken from its command and arguments before the process starts,
 * without a network call.
 *
 * <ul>
 *   <li>{@link Kind#FILE}: the SHA-256 of the file that is the server: the executable, or the script an interpreter
 *       ({@code node}, {@code python3}, ...) is given.</li>
 *   <li>{@link Kind#PACKAGE}: a package a launcher ({@code npx}, {@code uvx}, ...) fetches, named with an exact version.
 *       npm and PyPI never let a published version change, so the exact version names fixed content.</li>
 *   <li>{@link Kind#IMAGE}: a container image named by its {@code @sha256:} digest.</li>
 * </ul>
 *
 * <p>The fingerprint is taken for one {@link #command} and {@link #args}. A pin taken for other ones does not apply:
 * the server's command was edited since, and the next start pins it again ({@link #takenFor}).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class McpStdioFingerprint {

    public enum Kind { FILE, PACKAGE, IMAGE }

    private Kind kind;

    /** The file hashed (its absolute path), the package ({@code npm:name@1.2.3}) or the image reference. */
    private String subject;

    /** The file's SHA-256 in hex; null for a package or an image, whose name is the pin. */
    private String sha256;

    /** The command the fingerprint was taken for. */
    private String command;

    /** The arguments it was taken for. */
    private List<String> args;

    /** Whether this fingerprint was taken for the command and arguments given. */
    public boolean takenFor(String command, List<String> args) {
        return Objects.equals(this.command, command) && Objects.equals(normal(this.args), normal(args));
    }

    /**
     * Whether two fingerprints say the same thing runs. A file is compared by its hash only, so the same server file
     * found at another path on another host still matches; a package or an image is compared by its name.
     */
    public boolean sameAs(McpStdioFingerprint other) {
        if (other == null || kind != other.kind) {
            return false;
        }
        return kind == Kind.FILE ? Objects.equals(sha256, other.sha256) : Objects.equals(subject, other.subject);
    }

    /** {@code FILE /opt/mcp/server sha256:abcd1234...}, for a log line or a page. */
    @Override
    public String toString() {
        return kind + " " + subject + (sha256 != null ? " sha256:" + sha256 : "");
    }

    private static List<String> normal(List<String> args) {
        return args == null || args.isEmpty() ? List.of() : args;
    }
}

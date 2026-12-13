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
package com.dvarahq.mcp.core.upstream;

import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerPins;
import com.dvarahq.gateway.core.mcp.McpStdioFingerprint;
import com.dvarahq.gateway.core.mcp.McpTransport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What a STDIO command runs is read from the command and its arguments, with no network call. What cannot be
 * pinned says why, so the page can warn.
 */
class StdioFingerprintsTest {

    @TempDir
    Path dir;

    @Test
    void npxWithAnExactVersionIsPinnedByPackage() {
        var seen = StdioFingerprints.observe("npx", List.of("-y", "@acme/files-mcp@1.2.0", "--root", "/data"));
        assertThat(seen.fingerprint().getKind()).isEqualTo(McpStdioFingerprint.Kind.PACKAGE);
        assertThat(seen.fingerprint().getSubject()).isEqualTo("npm:@acme/files-mcp@1.2.0");
        assertThat(seen.unpinned()).isNull();
    }

    @Test
    void npxWithLatestARangeOrNoVersionCannotBePinned() {
        assertThat(StdioFingerprints.observe("npx", List.of("-y", "@acme/files-mcp@latest")).unpinned())
                .contains("no exact version").contains("@acme/files-mcp@<version>");
        assertThat(StdioFingerprints.observe("npx", List.of("@acme/files-mcp@^1.2.0")).fingerprint()).isNull();
        assertThat(StdioFingerprints.observe("/usr/local/bin/npx", List.of("@acme/files-mcp")).fingerprint())
                .isNull();
    }

    @Test
    void theOtherNpmLaunchersAreRead() {
        assertThat(StdioFingerprints.observe("pnpm", List.of("dlx", "srv@2.0.1")).fingerprint().getSubject())
                .isEqualTo("npm:srv@2.0.1");
        assertThat(StdioFingerprints.observe("npm", List.of("exec", "--package=srv@2.0.1", "--", "srv"))
                .fingerprint().getSubject()).isEqualTo("npm:srv@2.0.1");
    }

    @Test
    void uvxWithAnExactVersionIsPinnedAndWithoutOneIsNot() {
        assertThat(StdioFingerprints.observe("uvx", List.of("mcp-server-git==0.6.2")).fingerprint().getSubject())
                .isEqualTo("pypi:mcp-server-git==0.6.2");
        assertThat(StdioFingerprints.observe("uvx", List.of("--from", "mcp-server-git@0.6.2", "mcp-server-git"))
                .fingerprint().getSubject()).isEqualTo("pypi:mcp-server-git==0.6.2");
        assertThat(StdioFingerprints.observe("uvx", List.of("mcp-server-git")).unpinned())
                .contains("mcp-server-git==<version>");
    }

    @Test
    void dockerRunIsPinnedByDigestOnly() {
        String digest = "ghcr.io/acme/mcp@sha256:" + "a".repeat(64);
        var pinned = StdioFingerprints.observe("docker",
                List.of("run", "-i", "--rm", "-e", "TOKEN", "--name", "mcp", digest, "--stdio"));
        assertThat(pinned.fingerprint().getKind()).isEqualTo(McpStdioFingerprint.Kind.IMAGE);
        assertThat(pinned.fingerprint().getSubject()).isEqualTo(digest);
        assertThat(StdioFingerprints.observe("docker", List.of("run", "-i", "ghcr.io/acme/mcp:1.2")).unpinned())
                .contains("by a tag").contains("ghcr.io/acme/mcp@sha256:");
    }

    @Test
    void anExecutableIsPinnedByItsHash_andAChangeIsADifferentFingerprint() throws Exception {
        Path server = Files.writeString(dir.resolve("server"), "#!/bin/sh\necho one\n");
        var first = StdioFingerprints.observe(server.toString(), List.of());
        assertThat(first.fingerprint().getKind()).isEqualTo(McpStdioFingerprint.Kind.FILE);
        assertThat(first.fingerprint().getSha256()).hasSize(64);

        Files.writeString(server, "#!/bin/sh\necho two\n");
        var second = StdioFingerprints.observe(server.toString(), List.of());
        assertThat(second.fingerprint().sameAs(first.fingerprint())).isFalse();
    }

    @Test
    void anInterpretersScriptIsHashed_notTheInterpreter() throws Exception {
        Path script = Files.writeString(dir.resolve("server.py"), "print('hi')\n");
        var seen = StdioFingerprints.observe("python3", List.of("-u", script.toString(), "--stdio"));
        assertThat(seen.fingerprint().getSubject()).isEqualTo(script.toRealPath().toString());
        assertThat(StdioFingerprints.observe("python3", List.of("-m", "mcp_server")).unpinned()).contains("-m");
    }

    @Test
    void aCommandThatIsNotFoundCannotBePinned() {
        assertThat(StdioFingerprints.observe("no-such-mcp-server-" + System.nanoTime(), List.of()).unpinned())
                .contains("was not found");
    }

    /** The same file at another path (another host) still matches: a file is compared by its hash. */
    @Test
    void aFileIsComparedByHashNotPath() throws Exception {
        Path a = Files.writeString(dir.resolve("a"), "same");
        Path b = Files.writeString(dir.resolve("b"), "same");
        assertThat(StdioFingerprints.observe(a.toString(), List.of()).fingerprint()
                .sameAs(StdioFingerprints.observe(b.toString(), List.of()).fingerprint())).isTrue();
    }

    /** A pin taken for this command is kept; an edited command is read again; another transport has none. */
    @Test
    void refreshKeepsAPinForTheSameCommandAndRetakesItForAnother() throws Exception {
        Path server = Files.writeString(dir.resolve("srv"), "v1");
        McpServer s = McpServer.builder().transport(McpTransport.STDIO).command(server.toString())
                .args(List.of("--x")).build();
        s.setPins(StdioFingerprints.refresh(s));
        McpStdioFingerprint pinned = s.getPins().getStdio();

        Files.writeString(server, "v2");
        assertThat(StdioFingerprints.refresh(s).getStdio()).as("same command: the pin is kept").isSameAs(pinned);

        s.setArgs(List.of("--y"));
        assertThat(StdioFingerprints.refresh(s).getStdio().sameAs(pinned)).as("edited: read again").isFalse();

        s.setTransport(McpTransport.STREAMABLE_HTTP);
        s.setPins(McpServerPins.builder().stdio(pinned).tlsKeySha256("k").build());
        assertThat(StdioFingerprints.refresh(s).getStdio()).isNull();
    }

    // --- the control plane pins only what reads the same on every host -----------------------------------------------

    /** A package with an exact version and an image by digest are pinned from the command alone, as on a gateway. */
    @Test
    void offHostAPackageAndAnImageArePinnedAsOnAGateway() {
        var npx = StdioFingerprints.observeOffHost("npx", List.of("-y", "@acme/files-mcp@1.2.0"));
        assertThat(npx.fingerprint().getSubject()).isEqualTo("npm:@acme/files-mcp@1.2.0");
        var uvx = StdioFingerprints.observeOffHost("uvx", List.of("mcp-server-git==0.6.2"));
        assertThat(uvx.fingerprint().getSubject()).isEqualTo("pypi:mcp-server-git==0.6.2");
        String digest = "ghcr.io/acme/mcp@sha256:" + "a".repeat(64);
        var image = StdioFingerprints.observeOffHost("docker", List.of("run", "-i", "--rm", digest));
        assertThat(image.fingerprint().getKind()).isEqualTo(McpStdioFingerprint.Kind.IMAGE);
        assertThat(image.fingerprint().sameAs(StdioFingerprints.observe("docker", List.of("run", "-i", "--rm", digest))
                .fingerprint())).isTrue();
    }

    /** A script is left for a gateway, even when this host has a file at that path: no file is read here. */
    @Test
    void offHostAScriptIsLeftForAGatewayAndNoFileIsRead() throws Exception {
        Path script = Files.writeString(dir.resolve("server.py"), "print('hi')");

        var seen = StdioFingerprints.observeOffHost("python3", List.of("-u", script.toString()));

        assertThat(seen.fingerprint()).isNull();
        assertThat(StdioFingerprints.awaitsGateway(seen.unpinned())).isTrue();
        assertThat(seen.unpinned()).contains(script.toString()).contains("gateway's host");
    }

    /** An executable is left for a gateway too, whether or not this host has one by that name. */
    @Test
    void offHostAnExecutableIsLeftForAGateway() throws Exception {
        Path executable = Files.writeString(dir.resolve("files-server"), "#!/bin/sh\n");
        executable.toFile().setExecutable(true);

        for (String command : List.of(executable.toString(), "uname", "no-such-mcp-server-" + System.nanoTime())) {
            var seen = StdioFingerprints.observeOffHost(command, List.of());
            assertThat(seen.fingerprint()).as(command).isNull();
            assertThat(StdioFingerprints.awaitsGateway(seen.unpinned())).as(command).isTrue();
        }
    }

    /** What no host can pin is said as before, and is not left for a gateway. */
    @Test
    void offHostWhatNoHostCanPinIsNotLeftForAGateway() {
        for (var seen : List.of(StdioFingerprints.observeOffHost("npx", List.of("@acme/files-mcp@latest")),
                StdioFingerprints.observeOffHost("docker", List.of("run", "ghcr.io/acme/mcp:1.2")),
                StdioFingerprints.observeOffHost("python3", List.of("-m", "mcp_server")))) {
            assertThat(seen.fingerprint()).isNull();
            assertThat(StdioFingerprints.awaitsGateway(seen.unpinned())).as(seen.unpinned()).isFalse();
        }
        assertThat(StdioFingerprints.awaitsGateway(null)).isFalse();
    }

    /** refreshOffHost keeps a pin already held for this command, whoever took it, and records the wait otherwise. */
    @Test
    void refreshOffHostKeepsAHeldPinAndOtherwiseWaitsForAGateway() throws Exception {
        Path server = Files.writeString(dir.resolve("srv"), "v1");
        McpServer s = McpServer.builder().transport(McpTransport.STDIO).command(server.toString())
                .args(List.of("--x")).build();

        s.setPins(StdioFingerprints.refreshOffHost(s));
        assertThat(s.getPins().getStdio()).isNull();
        assertThat(StdioFingerprints.awaitsGateway(s.getPins().getStdioUnpinned())).isTrue();

        s.setPins(StdioFingerprints.refresh(s));   // the gateway's sync, adopted
        McpStdioFingerprint pinned = s.getPins().getStdio();
        assertThat(StdioFingerprints.refreshOffHost(s).getStdio()).as("a held pin is kept").isSameAs(pinned);

        s.setArgs(List.of("--y"));
        McpServerPins edited = StdioFingerprints.refreshOffHost(s);
        assertThat(edited.getStdio()).as("an edited command waits for a gateway again").isNull();
        assertThat(StdioFingerprints.awaitsGateway(edited.getStdioUnpinned())).isTrue();
    }

    @Test
    void hostDependentIsAScriptOrAnExecutableOnASTDIOServer() {
        McpServer script = McpServer.builder().transport(McpTransport.STDIO).command("node")
                .args(List.of("server.js")).build();
        McpServer executable = McpServer.builder().transport(McpTransport.STDIO).command("files-server").build();
        McpServer pkg = McpServer.builder().transport(McpTransport.STDIO).command("npx")
                .args(List.of("srv@1.0.0")).build();
        McpServer http = McpServer.builder().transport(McpTransport.STREAMABLE_HTTP).command("node").build();

        assertThat(StdioFingerprints.hostDependent(script)).isTrue();
        assertThat(StdioFingerprints.hostDependent(executable)).isTrue();
        assertThat(StdioFingerprints.hostDependent(pkg)).isFalse();
        assertThat(StdioFingerprints.hostDependent(http)).isFalse();
        assertThat(StdioFingerprints.hostDependent(null)).isFalse();
    }

    /** An option's value is not the script; a Java class path or module is not one file. */
    @Test
    void interpreterOptionValuesAreNotTheScript() throws Exception {
        Path script = Files.writeString(dir.resolve("server.py"), "print('hi')");
        var python = StdioFingerprints.observe("python3", List.of("-W", "ignore", script.toString()));
        assertThat(python.fingerprint()).as(python.unpinned()).isNotNull();
        assertThat(python.fingerprint().getSubject()).endsWith("server.py");

        Path js = Files.writeString(dir.resolve("server.js"), "1");
        var node = StdioFingerprints.observe("node", List.of("--require", "./otel.js", js.toString()));
        assertThat(node.fingerprint().getSubject()).endsWith("server.js");

        for (List<String> args : List.of(List.of("-cp", "/opt/lib/*", "com.acme.Main"),
                List.of("--class-path=/opt/lib", "com.acme.Main"), List.of("-m", "com.acme/com.acme.Main"))) {
            var java = StdioFingerprints.observe("java", args);
            assertThat(java.fingerprint()).isNull();
            assertThat(java.unpinned()).as(args.toString()).contains("not one file");
        }
        Path jar = Files.writeString(dir.resolve("server.jar"), "PK");
        assertThat(StdioFingerprints.observe("java", List.of("-jar", jar.toString())).fingerprint().getKind())
                .isEqualTo(McpStdioFingerprint.Kind.FILE);
    }
}

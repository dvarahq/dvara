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

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What a STDIO MCP server's command runs, read from the command and its arguments with no network
 * call and no process started.
 *
 * <ul>
 *   <li>A package launcher ({@code npx}, {@code bunx}, {@code pnpm dlx}, {@code npm exec}, {@code uvx},
 *       {@code pipx run}): the package, when it is named with an exact version. npm and PyPI never let a published
 *       version change, so the name and version fix the content. A tag ({@code @latest}), a range or no version cannot
 *       be pinned: the launcher picks what to run when it starts.</li>
 *   <li>{@code docker run} or {@code podman run}: the image, when it is named by its {@code @sha256:} digest. A tag
 *       can be moved to other content, so it cannot be pinned.</li>
 *   <li>An interpreter ({@code node}, {@code python3}, {@code deno}, ...) given a script: the script file's SHA-256.
 *       {@code python -m module} cannot be pinned: the module comes from the environment.</li>
 *   <li>Anything else: the SHA-256 of the executable, found as the operating system would find it.</li>
 * </ul>
 *
 * <p>What cannot be pinned is said, so the page can warn and recommend an exact version or a digest.
 *
 * <p><b>Where it is read.</b> A package with an exact version and an image by digest read the same on any
 * host: they are the host-free pins. A script and an executable do not: their hash is of a file on the host that reads
 * them, and the command runs on a gateway's host. So the control plane takes only the host-free pins ({@link #refreshOffHost});
 * for a script or an executable it reads no file and records {@link #TAKEN_BY_A_GATEWAY}, and the first gateway that
 * syncs the server takes the pin where the command runs ({@link #refresh}), which the control plane adopts
 * ({@code McpToolSyncChecks}). Until then a gateway starts no such command ({@link #hostDependent}).
 */
public final class StdioFingerprints {

    /** What was read: a fingerprint, or why there is none. */
    public record Observation(McpStdioFingerprint fingerprint, String unpinned) {
    }

    private static final Set<String> NPM_LAUNCHERS = Set.of("npx", "bunx", "pnpx");
    private static final Set<String> PYPI_LAUNCHERS = Set.of("uvx");
    private static final Set<String> CONTAINER_RUNNERS = Set.of("docker", "podman", "nerdctl");
    private static final Set<String> INTERPRETERS = Set.of("node", "nodejs", "deno", "bun", "python", "python3",
            "ruby", "perl", "php", "bash", "sh", "java", "tsx", "ts-node");

    /** {@code 1.2.3}, {@code 1.2.3-rc.1}, {@code 1.2.3+build}: one exact version, not a tag or a range. */
    private static final Pattern EXACT_VERSION = Pattern.compile("\\d+\\.\\d+\\.\\d+(?:[-+][0-9A-Za-z.+-]+)?");
    private static final Pattern IMAGE_DIGEST = Pattern.compile(".+@sha256:[0-9a-f]{64}");

    /**
     * — interpreter options that take a value as the next argument, so that value is not read as the script:
     * {@code python -W ignore server.py}, {@code node --require ./otel.js server.js}.
     */
    private static final java.util.Map<String, Set<String>> OPTIONS_WITH_VALUE = java.util.Map.of(
            "python", Set.of("-W", "-X"),
            "node", Set.of("-r", "--require", "--import", "--loader", "--experimental-loader", "--env-file",
                    "--title", "--inspect-port"),
            "java", Set.of("--add-opens", "--add-exports", "--add-modules", "--enable-native-access"));

    /**
     * — options after which an interpreter runs code that is not one file: a module or a class path. Such a
     * command cannot be hashed, so it is not pinned and not held for a gateway pin.
     */
    private static final Set<String> NOT_ONE_FILE = Set.of("-m", "-c", "-e", "--eval");
    private static final Set<String> JAVA_NOT_ONE_FILE = Set.of("-cp", "-classpath", "--class-path", "-p",
            "--module-path", "--module");

    /** {@code docker run} options that take a value as the next argument; the image is the first argument after. */
    private static final Set<String> RUN_OPTIONS_WITH_VALUE = Set.of("-e", "--env", "--env-file", "-v", "--volume",
            "--mount", "--name", "-p", "--publish", "--network", "--net", "-w", "--workdir", "-u", "--user",
            "--entrypoint", "-l", "--label", "--label-file", "-h", "--hostname", "--platform", "--pull", "-m",
            "--memory", "--cpus", "--add-host", "--cap-add", "--cap-drop", "--device", "--dns", "--security-opt",
            "--tmpfs", "--ulimit", "--log-driver", "--log-opt", "--restart", "--runtime", "--shm-size", "--stop-signal",
            "--gpus", "--ipc", "--pid", "--userns", "--cidfile", "-a", "--attach", "--group-add", "--expose");

    /**
     * — how the reason the control plane records for a script or an executable starts: its pin is taken where the
     * command runs, by the first gateway that syncs the server.
     */
    public static final String TAKEN_BY_A_GATEWAY = "to be pinned by the first gateway that syncs it";

    private StdioFingerprints() {
    }

    /** What the server's command runs, as {@link #observe(String, List)}. */
    public static Observation observe(McpServer server) {
        return observe(server.getCommand(), server.getArgs());
    }

    /** What {@code command} with {@code args} runs, read on this host. A gateway reads it so; the control plane does not. */
    public static Observation observe(String command, List<String> args) {
        return observe(command, args, true);
    }

    /**
     * — what {@code command} with {@code args} runs, read from the command alone: no file on this host is read.
     * A package with an exact version and an image by digest are pinned as {@link #observe(String, List)} pins them; a
     * script or an executable is not, and the reason starts with {@link #TAKEN_BY_A_GATEWAY}.
     */
    public static Observation observeOffHost(String command, List<String> args) {
        return observe(command, args, false);
    }

    /** Whether {@code unpinned}, a recorded reason, says a gateway is to take the pin, not that none can be. */
    public static boolean awaitsGateway(String unpinned) {
        return unpinned != null && unpinned.startsWith(TAKEN_BY_A_GATEWAY);
    }

    /**
     * — whether the server's command is pinned by the hash of a file on the host that runs it: a script given to
     * an interpreter, or an executable. Such a command has no host-free pin, so a gateway starts it only once a pin is
     * held for it. Read from the command alone; false for a server that is not STDIO.
     */
    public static boolean hostDependent(McpServer server) {
        return server != null && server.getTransport() == McpTransport.STDIO
                && awaitsGateway(observeOffHost(server.getCommand(), server.getArgs()).unpinned());
    }

    private static Observation observe(String command, List<String> args, boolean onThisHost) {
        if (command == null || command.isBlank()) {
            return new Observation(null, "the server has no command");
        }
        List<String> a = args == null ? List.of() : args;
        String name = baseName(command);
        if (NPM_LAUNCHERS.contains(name)) {
            return npm(command, a, name, a);
        }
        if ((name.equals("pnpm") || name.equals("yarn")) && !a.isEmpty() && a.getFirst().equals("dlx")) {
            return npm(command, a, name + " dlx", a.subList(1, a.size()));
        }
        if (name.equals("npm") && !a.isEmpty() && (a.getFirst().equals("exec") || a.getFirst().equals("x"))) {
            return npm(command, a, "npm exec", a.subList(1, a.size()));
        }
        if (PYPI_LAUNCHERS.contains(name)) {
            return pypi(command, a, name, a);
        }
        if (name.equals("uv") && a.size() > 1 && a.get(0).equals("tool") && a.get(1).equals("run")) {
            return pypi(command, a, "uv tool run", a.subList(2, a.size()));
        }
        if (name.equals("pipx") && !a.isEmpty() && a.getFirst().equals("run")) {
            return pypi(command, a, "pipx run", a.subList(1, a.size()));
        }
        if (CONTAINER_RUNNERS.contains(name) && !a.isEmpty() && a.getFirst().equals("run")) {
            return image(command, a, name);
        }
        if (INTERPRETERS.contains(name) || name.matches("python3\\.\\d+")) {
            return script(command, a, name, onThisHost);
        }
        if (!onThisHost) {
            return new Observation(null, TAKEN_BY_A_GATEWAY + ": '" + command + "' is hashed on the gateway's host, "
                    + "where it runs, not on the control plane's");
        }
        Path executable = resolve(command);
        if (executable == null) {
            return new Observation(null, "'" + command + "' was not found on this host, so it could not be hashed");
        }
        return file(command, a, executable);
    }

    /**
     * The pins to keep for a STDIO server whose command may have changed: its current pin while that was taken for
     * this command and these arguments, else a fresh reading. Not a STDIO server: its pins without a STDIO pin.
     *
     * @return the pins to store; null when there is nothing to store
     */
    public static McpServerPins refresh(McpServer server) {
        return refresh(server, true);
    }

    /**
     * — {@link #refresh(McpServer)} for the control plane, which does not run the command: a fresh reading is
     * {@link #observeOffHost}, so a script or an executable is left for the first gateway that syncs the server. A pin
     * already held for this command and these arguments is kept, whoever took it.
     */
    public static McpServerPins refreshOffHost(McpServer server) {
        return refresh(server, false);
    }

    private static McpServerPins refresh(McpServer server, boolean onThisHost) {
        McpServerPins pins = server.getPins() != null ? server.getPins() : new McpServerPins();
        if (server.getTransport() != McpTransport.STDIO) {
            pins.setStdio(null);
            pins.setStdioUnpinned(null);
            return pins.isEmpty() ? null : pins;
        }
        if (pins.getStdio() != null && pins.getStdio().takenFor(server.getCommand(), server.getArgs())) {
            return pins;
        }
        Observation seen = observe(server.getCommand(), server.getArgs(), onThisHost);
        pins.setStdio(seen.fingerprint());
        pins.setStdioUnpinned(seen.unpinned());
        return pins.isEmpty() ? null : pins;
    }

    private static Observation npm(String command, List<String> args, String launcher, List<String> rest) {
        String spec = null;
        for (int i = 0; i < rest.size(); i++) {
            String t = rest.get(i);
            if ((t.equals("-p") || t.equals("--package")) && i + 1 < rest.size()) {
                spec = rest.get(i + 1);
                break;
            }
            if (t.startsWith("--package=")) {
                spec = t.substring("--package=".length());
                break;
            }
            if (t.equals("--")) {
                spec = i + 1 < rest.size() ? rest.get(i + 1) : null;
                break;
            }
            if (!t.startsWith("-")) {
                spec = t;
                break;
            }
        }
        if (spec == null) {
            return new Observation(null, launcher + " names no package");
        }
        int at = spec.lastIndexOf('@');
        String version = at > 0 ? spec.substring(at + 1) : null;
        if (version == null || !EXACT_VERSION.matcher(version).matches()) {
            return new Observation(null, launcher + " runs '" + spec + "' with no exact version, so it fetches "
                    + "whatever is current when it starts; name it as " + (at > 0 ? spec.substring(0, at) : spec)
                    + "@<version> to pin it");
        }
        return new Observation(McpStdioFingerprint.builder().kind(McpStdioFingerprint.Kind.PACKAGE)
                .subject("npm:" + spec).command(command).args(copy(args)).build(), null);
    }

    private static Observation pypi(String command, List<String> args, String launcher, List<String> rest) {
        String spec = null;
        for (int i = 0; i < rest.size(); i++) {
            String t = rest.get(i);
            if (t.equals("--from") && i + 1 < rest.size()) {
                spec = rest.get(i + 1);
                break;
            }
            if (t.startsWith("--from=")) {
                spec = t.substring("--from=".length());
                break;
            }
            if (!t.startsWith("-")) {
                spec = t;
                break;
            }
        }
        if (spec == null) {
            return new Observation(null, launcher + " names no package");
        }
        String[] parts = spec.contains("==") ? spec.split("==", 2) : spec.split("@", 2);
        if (parts.length < 2 || !EXACT_VERSION.matcher(parts[1]).matches()) {
            return new Observation(null, launcher + " runs '" + spec + "' with no exact version, so it fetches "
                    + "whatever is current when it starts; name it as " + parts[0] + "==<version> to pin it");
        }
        return new Observation(McpStdioFingerprint.builder().kind(McpStdioFingerprint.Kind.PACKAGE)
                .subject("pypi:" + parts[0] + "==" + parts[1]).command(command).args(copy(args)).build(), null);
    }

    private static Observation image(String command, List<String> args, String runner) {
        String image = null;
        for (int i = 1; i < args.size(); i++) {
            String t = args.get(i);
            if (t.startsWith("-")) {
                if (!t.contains("=") && RUN_OPTIONS_WITH_VALUE.contains(t)) {
                    i++;
                }
                continue;
            }
            image = t;
            break;
        }
        if (image == null) {
            return new Observation(null, runner + " run names no image");
        }
        if (!IMAGE_DIGEST.matcher(image).matches()) {
            return new Observation(null, runner + " runs the image '" + image + "' by a tag, which can be moved to "
                    + "other content; name it by its digest (" + image.split("[:@]", 2)[0]
                    + "@sha256:...) to pin it");
        }
        return new Observation(McpStdioFingerprint.builder().kind(McpStdioFingerprint.Kind.IMAGE)
                .subject(image).command(command).args(copy(args)).build(), null);
    }

    private static Observation script(String command, List<String> args, String interpreter, boolean onThisHost) {
        for (int i = 0; i < args.size(); i++) {
            String t = args.get(i);
            boolean java = interpreter.equals("java");
            if (NOT_ONE_FILE.contains(t) || java && (JAVA_NOT_ONE_FILE.contains(t) || t.startsWith("--class-path=")
                    || t.startsWith("--module=") || t.startsWith("--module-path="))) {
                return new Observation(null, interpreter + " " + t + " runs code that is not one file, so it cannot "
                        + "be hashed; run a script file to pin it");
            }
            if (OPTIONS_WITH_VALUE.getOrDefault(family(interpreter), Set.of()).contains(t)) {
                i++;   // the option's value is not the script
                continue;
            }
            if (t.startsWith("-") || (interpreter.equals("deno") || interpreter.equals("bun")) && t.equals("run")) {
                continue;
            }
            if (!onThisHost) {
                return new Observation(null, TAKEN_BY_A_GATEWAY + ": the script '" + t + "' is read on the gateway's "
                        + "host, where it runs, not on the control plane's");
            }
            Path file = regularFile(t);
            if (file != null) {
                return file(command, args, file);
            }
            return new Observation(null, "the script '" + t + "' was not found on this host, so it could not be "
                    + "hashed");
        }
        return new Observation(null, interpreter + " is given no script file, so there is nothing to hash");
    }

    private static Observation file(String command, List<String> args, Path file) {
        try {
            Path real = file.toRealPath();
            return new Observation(McpStdioFingerprint.builder().kind(McpStdioFingerprint.Kind.FILE)
                    .subject(real.toString()).sha256(sha256(real)).command(command).args(copy(args)).build(), null);
        } catch (IOException e) {
            return new Observation(null, "'" + file + "' could not be read, so it could not be hashed");
        }
    }

    /** The command as the operating system finds it: a path as given, else the first match on {@code PATH}. */
    static Path resolve(String command) {
        if (command.contains("/") || command.contains(java.io.File.separator)) {
            return regularFile(command);
        }
        String path = System.getenv("PATH");
        if (path == null) {
            return null;
        }
        for (String dir : path.split(java.io.File.pathSeparator)) {
            if (dir.isBlank()) {
                continue;
            }
            Path candidate = regularFile(dir + java.io.File.separator + command);
            if (candidate != null && Files.isExecutable(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static Path regularFile(String path) {
        try {
            Path p = Path.of(path);
            return Files.isRegularFile(p) ? p : null;
        } catch (InvalidPathException e) {
            return null;
        }
    }

    static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new DigestInputStream(Files.newInputStream(file), digest)) {
                in.transferTo(java.io.OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The option family of an interpreter: {@code python3.12} and {@code python3} read options as {@code python}. */
    private static String family(String interpreter) {
        if (interpreter.startsWith("python")) {
            return "python";
        }
        return interpreter.equals("nodejs") ? "node" : interpreter;
    }

    private static String baseName(String command) {
        String name = command.strip();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        name = slash >= 0 ? name.substring(slash + 1) : name;
        String lower = name.toLowerCase(Locale.ROOT);
        for (String suffix : List.of(".exe", ".cmd", ".bat")) {
            if (lower.endsWith(suffix)) {
                return lower.substring(0, lower.length() - suffix.length());
            }
        }
        return lower;
    }

    private static List<String> copy(List<String> args) {
        return args == null ? null : new ArrayList<>(args);
    }
}

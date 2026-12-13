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

import com.dvarahq.gateway.core.net.ResponseTooLargeException;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * The gateway's STDIO transport holds each message from the server to a byte limit, and refuses one that
 * passes it as soon as it does, without reading the rest.
 */
class BoundedStdioClientTransportTest {

    private static final McpJsonMapper JSON = new JacksonMcpJsonMapperSupplier().get();

    /**
     * A server that writes one 16 MiB line. The read stops one chunk past the limit at most and the refusal is
     * reported; without the bound the whole line was held and read to its end.
     */
    @Test
    void aHugeLineIsRefusedOnceItPassesTheLimit() {
        AtomicReference<ResponseTooLargeException> refused = new AtomicReference<>();
        BoundedStdioClientTransport transport = transport(4096, refused);
        AtomicLong served = new AtomicLong();
        long size = 16L * 1024 * 1024;
        InputStream huge = new InputStream() {
            @Override
            public int read() {
                if (served.get() >= size) {
                    return -1;
                }
                served.incrementAndGet();
                return 'x';
            }

            @Override
            public int read(byte[] b, int off, int len) {
                int n = (int) Math.min(len, size - served.get());
                if (n <= 0) {
                    return -1;
                }
                java.util.Arrays.fill(b, off, off + n, (byte) 'x');
                served.addAndGet(n);
                return n;
            }
        };

        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> transport.readMessages(huge));

        assertThat(refused.get()).isNotNull();
        assertThat(refused.get().limitBytes()).isEqualTo(4096);
        assertThat(refused.get().streamed()).isFalse();
        assertThat(served.get()).isLessThanOrEqualTo(4096 + BoundedStdioClientTransport.CHUNK);
    }

    /**
     * A line of exactly the limit (the message and its CR) is served, though it spans several reads; the next line,
     * one byte longer, is refused. The limit counts bytes up to the line feed.
     */
    @Test
    void aMessageAtTheLimitIsServedAndOneByteMoreIsRefused() throws Exception {
        String atLimit = message(20_000);
        int limit = atLimit.getBytes(StandardCharsets.UTF_8).length + 1;
        String overLimit = message(20_002);
        AtomicReference<ResponseTooLargeException> refused = new AtomicReference<>();
        BoundedStdioClientTransport transport = transport(limit, refused);
        List<McpSchema.JSONRPCMessage> read = new java.util.concurrent.CopyOnWriteArrayList<>();
        transport.messagesForTests().subscribe(read::add);

        transport.readMessages(new ByteArrayInputStream(
                (atLimit + "\r\n\n" + overLimit + "\n").getBytes(StandardCharsets.UTF_8)));

        assertThat(read).hasSize(1);
        assertThat(((McpSchema.JSONRPCResponse) read.getFirst()).id()).isEqualTo(1);
        assertThat(refused.get()).isNotNull();
        assertThat(refused.get().limitBytes()).isEqualTo(limit);
    }

    /** A line that is not a message is skipped, not the end of reading: the message after it is served. */
    @Test
    void aLineThatIsNotAMessageIsSkipped() throws Exception {
        BoundedStdioClientTransport transport = transport(4096, new AtomicReference<>());
        List<McpSchema.JSONRPCMessage> read = new java.util.concurrent.CopyOnWriteArrayList<>();
        transport.messagesForTests().subscribe(read::add);

        transport.readMessages(new ByteArrayInputStream(("starting up\n" + message(10) + "\n")
                .getBytes(StandardCharsets.UTF_8)));

        assertThat(read).hasSize(1);
    }

    /** Set on the test JVM by this module's surefire configuration; a STDIO child must not see it. */
    private static final String MARKER = "DVARA_STDIO_PARENT_MARKER";

    /** The names the MCP SDK passes from the parent on a non-Windows host. */
    private static final java.util.Set<String> ALLOWED =
            java.util.Set.of("HOME", "LOGNAME", "PATH", "SHELL", "TERM", "USER");

    /** Names the shell that writes the file adds to its own environment. */
    private static final java.util.Set<String> SHELL_ADDS = java.util.Set.of("PWD", "OLDPWD", "SHLVL", "_");

    /**
     * A STDIO child starts from an empty environment. It gets the allow-list from the parent and its own
     * {@code env} entries, and nothing else, so a secret the parent holds does not reach it.
     */
    @Test
    void theChildGetsOnlyTheAllowListAndItsOwnEnv(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        assertThat(System.getenv(MARKER)).as("the marker must be set on the test JVM by surefire").isNotNull();

        java.util.Map<String, String> child = childEnvironment(dir, java.util.Map.of("SERVER_TOKEN", "abc"));

        // Names only, never values, so a failure does not print the environment into the build log.
        assertThat(child.keySet()).doesNotContain(MARKER);
        assertThat(child.get("SERVER_TOKEN")).isEqualTo("abc");
        assertThat(child.get("PATH")).as("PATH comes from the parent").isEqualTo(System.getenv("PATH"));
        java.util.Set<String> unexpected = new java.util.TreeSet<>(child.keySet());
        unexpected.removeAll(ALLOWED);
        unexpected.removeAll(SHELL_ADDS);
        unexpected.removeAll(java.util.Set.of("SERVER_TOKEN", "OUT"));
        assertThat(unexpected).as("variables the child should not have").isEmpty();
    }

    /** The server's own entry wins over an allow-listed name taken from the parent. */
    @Test
    void theServersOwnEntryWinsOverTheAllowList(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        java.util.Map<String, String> child = childEnvironment(dir, java.util.Map.of("HOME", "/server-home"));

        assertThat(child.get("HOME")).isEqualTo("/server-home");
        assertThat(child.keySet()).doesNotContain(MARKER);
    }

    /**
     * Starts {@code /bin/sh}, which writes its environment to a file, through the transport, and reads it back.
     * The file is named in the server's {@code env}, so the child knows where to write.
     */
    private static java.util.Map<String, String> childEnvironment(java.nio.file.Path dir,
                                                                  java.util.Map<String, String> env)
            throws Exception {
        java.nio.file.Path out = dir.resolve("env.txt");
        java.util.Map<String, String> all = new java.util.HashMap<>(env);
        all.put("OUT", out.toString());
        ServerParameters params = ServerParameters.builder("/bin/sh")
                .args("-c", "/usr/bin/env > \"$OUT\"")
                .env(all)
                .build();
        BoundedStdioClientTransport transport = new BoundedStdioClientTransport(params, JSON, 4096, null);
        java.util.concurrent.CountDownLatch ended = new java.util.concurrent.CountDownLatch(1);
        transport.onEnd(ended::countDown);
        try {
            transport.connect(message -> message).block(Duration.ofSeconds(10));
            assertThat(ended.await(10, java.util.concurrent.TimeUnit.SECONDS)).as("the child exits").isTrue();
        } finally {
            transport.closeGracefully().block(Duration.ofSeconds(10));
        }
        java.util.Map<String, String> read = new java.util.HashMap<>();
        for (String line : java.nio.file.Files.readAllLines(out)) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                read.put(line.substring(0, eq), line.substring(eq + 1));
            }
        }
        return read;
    }

    private static BoundedStdioClientTransport transport(int limit,
                                                         AtomicReference<ResponseTooLargeException> refused) {
        return new BoundedStdioClientTransport(ServerParameters.builder("unused").build(), JSON, limit, refused::set);
    }

    /** A JSON-RPC result with id 1 and a text of {@code chars} x's. */
    private static String message(int chars) {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"text\":\"" + "x".repeat(chars) + "\"}}";
    }
}

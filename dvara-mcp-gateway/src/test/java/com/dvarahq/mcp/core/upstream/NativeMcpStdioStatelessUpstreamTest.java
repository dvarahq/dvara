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

import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpTransport;
import com.dvarahq.gateway.core.net.ResponseLimitResolver;
import com.dvarahq.gateway.core.net.ResponseLimits;
import com.dvarahq.mcp.core.extension.McpExtensionRelays;
import com.dvarahq.mcp.core.tasks.McpTasks;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapperSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A STDIO MCP server that speaks {@code 2026-07-28} is called on it, over the gateway's bounded STDIO transport,
 * and one that does not is called through {@code initialize}, as before. Each test starts
 * {@link StatelessStdioStub} in its own JVM and reads what it was sent from the stub's log.
 */
class NativeMcpStdioStatelessUpstreamTest {

    private static final McpJsonMapper JSON = new JacksonMcpJsonMapperSupplier().get();
    private static final Map<String, Object> TASKS = Map.of(McpTasks.EXTENSION_ID, Map.of());

    private NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector();
    private final List<Path> logs = new ArrayList<>();

    @AfterEach
    void stop() throws Exception {
        connector.evictAll();
        for (Path log : logs) {
            Files.deleteIfExists(log);
        }
    }

    // --- choosing the revision ---------------------------------------------------------------------------------------

    /** A STDIO server that speaks only 2026-07-28 is reached, with no initialize: it once could not be. */
    @Test
    void aStdioServerOnlyOn2026_07_28IsCalledOnIt() throws Exception {
        McpServer server = server("modern");
        McpRequest request = toolCall(server, "echo", Map.of());

        McpResponse response = connector.forward(request);

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getBody())).isEqualTo(200);
        assertThat(response.getBody().toString()).contains("modern echo");
        assertThat(request.getUpstreamProtocolVersion()).isEqualTo("2026-07-28");
        assertThat(methods(server)).containsExactly("server/discover", "tools/call");
    }

    /** "All request metadata for the stdio transport is carried inline": the revision, capabilities and identity. */
    @Test
    void eachRequestCarriesTheClientMeta() throws Exception {
        McpServer server = server("modern");

        connector.forward(toolCall(server, "echo", Map.of()));

        Map<String, Object> meta = meta(last(server, "tools/call"));
        assertThat(meta).containsEntry("io.modelcontextprotocol/protocolVersion", "2026-07-28")
                .containsEntry("io.modelcontextprotocol/clientCapabilities", Map.of())
                .containsKey("io.modelcontextprotocol/clientInfo");
        assertThat(meta(last(server, "server/discover")))
                .containsEntry("io.modelcontextprotocol/protocolVersion", "2026-07-28");
    }

    /** One process per server per pod, shared by every call, and the revision is not asked again while it runs. */
    @Test
    void oneProcessServesEveryCall() throws Exception {
        McpServer server = server("modern");

        for (int i = 0; i < 3; i++) {
            assertThat(connector.forward(toolCall(server, "echo", Map.of())).getHttpStatus()).isEqualTo(200);
        }

        assertThat(starts(server)).isEqualTo(1);
        assertThat(methods(server)).containsExactly("server/discover", "tools/call", "tools/call", "tools/call");
    }

    /** A dual-era STDIO server stays on 2026-07-28: "The stdio probe returns a DiscoverResult ... stays modern". */
    @Test
    void aDualEraStdioServerIsCalledOn2026_07_28() throws Exception {
        McpServer server = server("dual");
        McpRequest request = toolCall(server, "echo", Map.of());

        McpResponse response = connector.forward(request);

        assertThat(response.getBody().toString()).contains("modern echo");
        assertThat(request.getUpstreamProtocolVersion()).isEqualTo("2026-07-28");
        assertThat(methods(server)).doesNotContain("initialize");
    }

    /**
     * A STDIO server on a handshake revision answers the probe with an error; the gateway falls back to
     * initialize, on a fresh process, as before. The probe's process is stopped.
     */
    @Test
    void aHandshakeStdioServerFallsBackToInitialize() throws Exception {
        McpServer server = server("legacy");
        McpRequest request = toolCall(server, "echo", Map.of());

        McpResponse response = connector.forward(request);

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getBody())).isEqualTo(200);
        assertThat(response.getBody().toString()).contains("legacy echo");
        assertThat(request.getUpstreamProtocolVersion()).isNotEqualTo("2026-07-28").isNotNull();
        assertThat(methods(server)).startsWith("server/discover", "initialize").contains("tools/call");
        assertThat(starts(server)).isEqualTo(2);

        // The kept answer: the next call is not probed again.
        connector.forward(toolCall(server, "echo", Map.of()));
        assertThat(methods(server).stream().filter("server/discover"::equals).count()).isEqualTo(1);
        awaitProcesses(server, 1);
    }

    /**
     * "does not respond within a reasonable timeout: the server is legacy". The product's wait (10 s) also covers
     * a server's start-up; this test's 1.5 s does not cover a new JVM's start on a busy machine. So the stub's
     * process is started first and the probe is sent once it is reading: the wait then counts only the silence.
     */
    @Test
    void aStdioServerSilentBeforeInitializeFallsBackAfterTheProbeWait() throws Exception {
        connector.stdioProbeTimeoutForTests(Duration.ofMillis(1500));
        McpServer server = server("silent");
        connector.startStdioForTests(server);
        awaitStarts(server, 1);
        McpRequest request = toolCall(server, "echo", Map.of());

        McpResponse response = connector.forward(request);

        assertThat(response.getHttpStatus()).as(String.valueOf(response.getBody())).isEqualTo(200);
        assertThat(response.getBody().toString()).contains("legacy echo");
        assertThat(methods(server)).as("stub log %s", lines(server)).startsWith("server/discover");
        // The unanswered probe was cancelled, as the STDIO binding requires.
        assertThat(methods(server)).as("stub log %s", lines(server)).contains("notifications/cancelled", "initialize");
        // The probe's process and the handshake's fresh one.
        assertThat(starts(server)).as("stub log %s", lines(server)).isEqualTo(2);
    }

    // --- what 2026-07-28 brings, on STDIO ---------------------------------------------------------------------------

    /** MRTR: the input request goes back to the caller, and the retry carries the exact requestState, on a new id. */
    @Test
    void aMultiRoundTripCallWorksOverStdio() throws Exception {
        McpServer server = server("modern");
        McpRequest first = toolCall(server, "ask", Map.of());
        first.setInputRequestsRelayable(true);
        first.setMcpClientCapabilities(List.of("elicitation"));

        McpResponse asked = connector.forward(first);

        assertThat(asked.getBody()).containsEntry("resultType", "input_required")
                .containsEntry("requestState", "stdio-state-1").containsKey("inputRequests");
        Object firstId = last(server, "tools/call").get("id");

        McpRequest retry = toolCall(server, "ask", Map.of());
        retry.setBody(Map.of("name", "ask", "arguments", Map.of(),
                "inputResponses", Map.of("login", Map.of("action", "accept", "content", Map.of("name", "ada"))),
                "requestState", "stdio-state-1"));
        retry.setInputRequestsRelayable(true);

        McpResponse answered = connector.forward(retry);

        assertThat(answered.getBody().toString()).contains("thanks {name=ada}");
        assertThat(last(server, "tools/call").get("id")).isNotEqualTo(firstId);
    }

    /** Tasks and extensions: declared by the server's discover, negotiated per call. */
    @Test
    void aTaskIsCreatedAndPolledOverStdio() throws Exception {
        connector.setRelays(new McpExtensionRelays(List.of(McpTasks.RELAY)));
        McpServer server = server("modern", "tasks");
        McpRequest call = toolCall(server, "slow", Map.of());
        call.setGrantedExtensions(TASKS);

        McpResponse created = connector.forward(call);

        assertThat(created.getHttpStatus()).as(String.valueOf(created.getBody())).isEqualTo(200);
        assertThat(call.getNegotiatedExtensions()).containsExactly(McpTasks.EXTENSION_ID);
        assertThat(created.getBody()).containsEntry("resultType", "task").containsEntry("taskId", "stdio-task-1");

        McpRequest poll = McpRequest.builder().workspaceId("ws-1").serverId("stdio").operation(McpTasks.GET)
                .body(new java.util.LinkedHashMap<>(Map.of("taskId", "stdio-task-1"))).resolvedServer(server)
                .grantedExtensions(TASKS).build();
        McpResponse polled = connector.forward(poll);

        assertThat(polled.getBody()).containsEntry("status", "completed").containsKey("result");
    }

    /** The server's caching hints are kept beside the tool list, not passed on in it. */
    @Test
    void toolSyncReadsTheHintsOverStdio() throws Exception {
        McpServer server = server("modern", "tasks");

        NativeMcpUpstreamConnector.ToolList listed = connector.listToolsWithCacheHints(server, null);

        assertThat(listed.result().tools()).extracting(t -> t.name()).containsExactly("echo", "ask");
        assertThat(listed.ttlMs()).isEqualTo(60_000L);
        assertThat(listed.cacheScope()).isEqualTo("private");
        assertThat(listed.extensions()).containsKey(McpTasks.EXTENSION_ID);
        assertThat(methods(server)).doesNotContain("initialize");
    }

    /** Progress for the call's token reaches it, read from the one shared channel. */
    @Test
    void progressReachesTheCallOverStdio() throws Exception {
        McpServer server = server("modern");
        List<String> seen = new CopyOnWriteArrayList<>();
        McpRequest request = toolCall(server, "progress", Map.of());
        request.setProgressListener((progress, total, message) -> seen.add(message));

        McpResponse response = connector.forward(request);

        assertThat(response.getBody().toString()).contains("progressed");
        assertThat(seen).containsExactly("step 1", "step 2", "step 3");
        assertThat(meta(last(server, "tools/call")).get("progressToken")).asString().startsWith("dvara-progress-");
    }

    /** The health check asks server/discover, as for an HTTP server on 2026-07-28 (2026-07-28 removed ping). */
    @Test
    void theHealthProbeUsesDiscoverOverStdio() throws Exception {
        McpServer server = server("modern");

        assertThat(connector.ping(server, null)).isTrue();

        assertThat(methods(server)).containsOnly("server/discover").doesNotContain("ping", "initialize");
    }

    // --- the limits of ---------------------------------------------------------------------------------------

    /** A message over max-body-bytes is refused at once, the process is stopped, and the next call starts a new one. */
    @Test
    void anOversizedAnswerIsRefusedAtOnceAndTheNextCallIsServed() throws Exception {
        connector = new NativeMcpUpstreamConnector(ResponseLimitResolver.fleetOnly(new ResponseLimits(4096, 1_000_000)));
        McpServer server = server("modern");
        long started = System.nanoTime();

        McpResponse refused = connector.forward(toolCall(server, "big", Map.of("size", 1_000_000)));

        McpResponseSizeLimitTest.assertRefused(refused);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
        awaitProcesses(server, 0);

        McpResponse served = connector.forward(toolCall(server, "big", Map.of("size", 100)));
        assertThat(served.getHttpStatus()).as(String.valueOf(served.getBody())).isEqualTo(200);
        assertThat(starts(server)).isEqualTo(2);
    }

    /** A process that exits mid-call fails the call at once, not at the 30-second timeout; the next call restarts it. */
    @Test
    void aProcessThatExitsFailsTheCallAtOnce() throws Exception {
        McpServer server = server("modern");
        long started = System.nanoTime();

        McpResponse failed = connector.forward(toolCall(server, "exit", Map.of()));

        assertThat(failed.getHttpStatus()).isEqualTo(502);
        assertThat(failed.getErrorCode()).isEqualTo("mcp_server_unavailable");
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));

        McpResponse served = connector.forward(toolCall(server, "echo", Map.of()));
        assertThat(served.getBody().toString()).contains("modern echo");
        assertThat(starts(server)).isEqualTo(2);
    }

    /**
     * The same on a handshake revision. The pooled process exits while a call waits; the call fails at once with
     * the unavailable error, not at the SDK's 30-second request timeout, and the next call starts a new process.
     */
    @Test
    void aHandshakeProcessThatExitsFailsTheCallAtOnce() throws Exception {
        McpServer server = server("legacy");
        assertThat(connector.forward(toolCall(server, "echo", Map.of())).getHttpStatus()).isEqualTo(200);
        long started = System.nanoTime();

        McpResponse failed = connector.forward(toolCall(server, "exit", Map.of()));

        assertThat(failed.getHttpStatus()).as(String.valueOf(failed.getBody())).isEqualTo(502);
        assertThat(failed.getErrorCode()).isEqualTo("mcp_server_unavailable");
        assertThat(failed.getErrorMessage()).contains("could not be reached");
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
        awaitProcesses(server, 0);

        McpResponse served = connector.forward(toolCall(server, "echo", Map.of()));
        assertThat(served.getHttpStatus()).as(String.valueOf(served.getBody())).isEqualTo(200);
        assertThat(served.getBody().toString()).contains("legacy echo");
        awaitProcesses(server, 1);
    }

    // --- helpers -----------------------------------------------------------------------------------------------------

    private McpServer server(String... modeAndFlags) throws Exception {
        Path log = Files.createTempFile("stdio-stateless-", ".log");
        logs.add(log);
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> args = new ArrayList<>(List.of("-cp", System.getProperty("java.class.path"),
                StatelessStdioStub.class.getName(), modeAndFlags[0], log.toString()));
        args.addAll(List.of(modeAndFlags).subList(1, modeAndFlags.length));
        return McpServer.builder().id("row-stdio-" + log.getFileName()).serverId("stdio").workspaceId("ws-1")
                .transport(McpTransport.STDIO).command(javaBin).args(args).build();
    }

    private static McpRequest toolCall(McpServer server, String tool, Map<String, Object> args) {
        return McpRequest.builder().workspaceId("ws-1").serverId("stdio").operation("tools/call").toolName(tool)
                .body(new java.util.LinkedHashMap<>(Map.of("name", tool, "arguments", args)))
                .resolvedServer(server).build();
    }

    private static Path log(McpServer server) {
        return Path.of(server.getArgs().get(4));
    }

    private static List<String> lines(McpServer server) throws Exception {
        return Files.readAllLines(log(server));
    }

    private static long starts(McpServer server) throws Exception {
        return lines(server).stream().filter(l -> l.startsWith("START ")).count();
    }

    /** The methods the stub read, in order, notifications among them. */
    private static List<String> methods(McpServer server) throws Exception {
        List<String> methods = new ArrayList<>();
        for (Map<String, Object> message : messages(server)) {
            methods.add(String.valueOf(message.get("method")));
        }
        return methods.stream().filter(m -> !"notifications/initialized".equals(m)).toList();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> messages(McpServer server) throws Exception {
        List<Map<String, Object>> messages = new ArrayList<>();
        for (String line : lines(server)) {
            if (!line.startsWith("START ")) {
                messages.add(JSON.readValue(line, Map.class));
            }
        }
        return messages;
    }

    private static Map<String, Object> last(McpServer server, String method) throws Exception {
        List<Map<String, Object>> sent = messages(server).stream().filter(m -> method.equals(m.get("method")))
                .toList();
        assertThat(sent).as("%s sent", method).isNotEmpty();
        return sent.getLast();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> meta(Map<String, Object> message) {
        return (Map<String, Object>) ((Map<String, Object>) message.get("params")).get("_meta");
    }

    /** Waits until {@code count} of this stub's processes have reached their read loop and logged {@code START}. */
    private static void awaitStarts(McpServer server, int count) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (starts(server) < count && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(starts(server)).as("stub processes started, log %s", lines(server)).isEqualTo(count);
    }

    /**
     * Waits until exactly {@code count} of this stub's processes are running. Each writes its pid to the log when it
     * starts; a command line is not read, since Linux may not show all of a long one.
     */
    private static void awaitProcesses(McpServer server, int count) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        long running;
        do {
            running = lines(server).stream().filter(l -> l.startsWith("START "))
                    .map(l -> ProcessHandle.of(Long.parseLong(l.substring(6).trim())))
                    .filter(h -> h.isPresent() && h.get().isAlive()).count();
            if (running == count) {
                return;
            }
            Thread.sleep(50);
        } while (System.nanoTime() < deadline);
        assertThat(running).as("stub processes running").isEqualTo(count);
    }
}

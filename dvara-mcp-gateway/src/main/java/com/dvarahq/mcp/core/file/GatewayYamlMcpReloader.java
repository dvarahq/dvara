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
package com.dvarahq.mcp.core.file;

import com.dvarahq.gateway.core.canonical.CanonicalJson;
import com.dvarahq.gateway.core.mcp.McpConfigChanges;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The MCP plane's changes on a gateway that runs alone: {@code gateway.yaml}, checked every few seconds.
 *
 * <p>When the file's text changes, its {@code mcp} section is read and checked. If it is valid, the servers, virtual
 * servers and sign-in settings take it, and each subscriber hears {@link McpConfigChanges#SERVERS}. If it is not, the
 * plane keeps what it has and the problems are logged once, until the file changes again. A store another source
 * supplies (null here) is left alone. A file that disappears
 * changes nothing. Values from the environment are read as they were at the change.
 */
public class GatewayYamlMcpReloader implements McpConfigChanges, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(GatewayYamlMcpReloader.class);

    private final Function<String, String> env;
    private final Path path;
    private final FileMcpServerRepository servers;
    private final FileVirtualMcpServerRepository virtualServers;
    private final FileMcpSignInSettingsRepository signIn;
    private final List<Consumer<String>> subscribers = new CopyOnWriteArrayList<>();
    private volatile String lastSeen;
    private ScheduledExecutorService timer;

    public GatewayYamlMcpReloader(Function<String, String> env, FileMcpServerRepository servers,
                                  FileVirtualMcpServerRepository virtualServers, FileMcpSignInSettingsRepository signIn) {
        this.env = env;
        this.path = GatewayYamlMcp.configPath(env);
        this.servers = servers;
        this.virtualServers = virtualServers;
        this.signIn = signIn;
        this.lastSeen = fingerprint(read());
    }

    @Override
    public void subscribe(Consumer<String> onChange) {
        subscribers.add(onChange);
    }

    /** Checks the file every {@code interval}, on one daemon thread. */
    public synchronized void start(Duration interval) {
        if (timer != null) {
            return;
        }
        timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("mcp-gateway-yaml")
                .factory());
        long ms = interval.toMillis();
        timer.scheduleWithFixedDelay(this::checkQuietly, ms, ms, TimeUnit.MILLISECONDS);
        log.info("The MCP plane checks {} for changes every {}", path, interval);
    }

    /** Reads the file now; true when the plane took a change. */
    public synchronized boolean checkNow() {
        String text = read();
        if (text == null) {
            return false;
        }
        String seen = fingerprint(text);
        if (seen.equals(lastSeen)) {
            return false;
        }
        lastSeen = seen;
        GatewayYamlMcp mcp;
        try {
            mcp = GatewayYamlMcp.parse(GatewayYamlMcp.resolveEnv(text, env), path.toString());
        } catch (IllegalStateException e) {
            log.error("{} changed and its MCP section is not valid, so the MCP plane keeps the configuration it has. "
                    + "{}", path, e.getMessage());
            return false;
        }
        if (servers != null) {
            servers.replaceAll(mcp.servers());
        }
        if (virtualServers != null) {
            virtualServers.replaceAll(mcp.virtualServers());
        }
        if (signIn != null) {
            signIn.replace(mcp.signIn());
        }
        log.info("The MCP plane took a change to {}: {} server(s), {} virtual server(s), {} sign-in provider(s)",
                path, mcp.servers().size(), mcp.virtualServers().size(), mcp.signIn().providers().size());
        for (Consumer<String> subscriber : subscribers) {
            try {
                subscriber.accept(SERVERS);
            } catch (RuntimeException e) {
                log.warn("An MCP configuration subscriber failed: {}", e.getMessage());
            }
        }
        return true;
    }

    private void checkQuietly() {
        try {
            checkNow();
        } catch (RuntimeException e) {
            log.warn("Checking {} for MCP changes failed: {}", path, e.getMessage());
        }
    }

    private String read() {
        try {
            return Files.exists(path) ? Files.readString(path) : null;
        } catch (IOException e) {
            log.warn("Could not read {}: {}", path, e.getMessage());
            return null;
        }
    }

    private static String fingerprint(String text) {
        return text == null ? "" : CanonicalJson.sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public synchronized void close() {
        if (timer != null) {
            timer.shutdownNow();
            timer = null;
        }
    }
}

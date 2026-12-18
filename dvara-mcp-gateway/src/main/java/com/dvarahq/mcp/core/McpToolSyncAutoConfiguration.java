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
package com.dvarahq.mcp.core;

import com.dvarahq.gateway.core.mcp.McpToolSyncService;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.mcp.core.sync.DefaultMcpToolSyncService;
import com.dvarahq.mcp.core.upstream.NativeMcpUpstreamConnector;
import com.dvarahq.mcp.core.upstream.OpenApiToolSynthesizer;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.guardrail.GuardrailDetector;
import com.dvarahq.mcp.core.sync.ToolPoisoningScanner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.web.client.RestClient;

/**
 * The tool-catalog half of the MCP plane, split out from {@link McpGatewayAutoConfiguration} so it
 * can register in a process that is not an MCP data plane.
 *
 * <p><b>The problem this fixes.</b> {@code POST /v1/admin/mcp/servers/{id}/tools/sync} — and the
 * buttons on the control plane's pages behind it — are served by <b>the control plane</b>. The only implementation
 * of {@link McpToolSyncService} lived in this module, registered by an autoconfiguration
 * that only ever loaded in the MCP gateway app. The control plane did not depend on the module at all, so
 * every sync entry point resolved the unconditional NoOp and answered {@code MCP_NOT_AVAILABLE} on
 * a fully configured install. Nothing was mis-configured and no licence changed it: the code was
 * shipped, tested, and could not be reached from the process that exposes it.</p>
 *
 * <p><b>Why the catalog is written by the control plane.</b> A sync is a config-plane write — it
 * ends in {@code mcp_servers.tool_catalog} — and the control plane is the process that owns the database.
 * Fetching on the data plane and shipping the result back would mean a new internal RPC
 * for a once-in-a-while admin action.</p>
 *
 * <p><b>The cost, stated plainly.</b> It puts the outbound fetch to a workspace-supplied URL on the
 * control plane. That is outbound egress, now originating from the process with the
 * most database privilege — so egress validation is a precondition for
 * this arrangement rather than a nice-to-have, and the two should land together.</p>
 */
@AutoConfiguration
public class McpToolSyncAutoConfiguration {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(McpToolSyncAutoConfiguration.class);

    @Bean
    public OpenApiToolSynthesizer openApiToolSynthesizer() {
        return new OpenApiToolSynthesizer();
    }

    /**
     * Also used by the routing filter on the data plane. It lives here rather than in the proxy
     * autoconfiguration because a native sync needs a real MCP session, and the connector is what
     * owns the handshake and the client pool — one pool per process, shared by the proxy and by
     * sync, rather than a second one opened per catalog fetch.
     */
    @Bean
    public NativeMcpUpstreamConnector nativeMcpUpstreamConnector(
            ObjectProvider<com.dvarahq.core.workspace.WorkspaceRepository> workspaces,
            @org.springframework.beans.factory.annotation.Value(
                    "${dvara.mcp-gateway.response-limits.max-body-bytes:4194304}") long maxBodyBytes,
            @org.springframework.beans.factory.annotation.Value(
                    "${dvara.mcp-gateway.response-limits.max-stream-bytes:16777216}") long maxStreamBytes,
            @org.springframework.beans.factory.annotation.Value(
                    "${dvara.mcp-gateway.timeout-default:30}") int requestTimeoutSeconds,
            ObjectProvider<com.dvarahq.gateway.core.net.RegisteredUpstreamEgress> egress,
            com.dvarahq.mcp.core.extension.McpExtensionRelays extensionRelays,
            ObjectProvider<com.dvarahq.gateway.core.aws.AwsClockSkew> clockSkew,
            @org.springframework.beans.factory.annotation.Value(
                    "${" + com.dvarahq.mcp.core.upstream.StdioSwitch.PROPERTY + ":true}") boolean stdioEnabled) {
        // Every answer is held to the plane's response limits, the workspace's own where it sets them. Read
        // by value, because this configuration also loads in the control plane, which does not bind the plane's properties.
        // And every connection checks the address it connects to.
        NativeMcpUpstreamConnector connector = new NativeMcpUpstreamConnector(
                new com.dvarahq.gateway.core.net.ResponseLimitResolver(
                        new com.dvarahq.gateway.core.net.ResponseLimits(maxBodyBytes, maxStreamBytes),
                        workspaces.getIfAvailable(), com.dvarahq.gateway.core.net.ResponseLimits.MCP_KEY_PREFIX),
                upstreamEgress(egress), java.time.Duration.ofSeconds(requestTimeoutSeconds));
        // A result type an extension adds is accepted on a call where that extension is in use.
        connector.setRelays(extensionRelays);
        connector.setClockSkew(clockSkew.getIfAvailable());
        // A workspace may refuse servers that are not pinned; every start and connection asks first.
        connector.setUnpinnedRefusal(new com.dvarahq.mcp.core.upstream.UnpinnedServerRefusal(workspaces.getIfAvailable()));
        // The operator may turn STDIO servers off; while they are on, the gateway warns once.
        connector.setStdioEnabled(stdioEnabled);
        com.dvarahq.mcp.core.upstream.StdioSwitch.logAtStartup(stdioEnabled);
        return connector;
    }

    /**
     * The MCP extensions the gateway relays between a caller and an upstream server, one
     * {@link com.dvarahq.mcp.core.extension.McpExtensionRelay} bean each. Tasks is relayed when the gateway can
     * seal task handles, which needs the audit HMAC secret every pod shares. MCP Apps is relayed always; it is
     * still granted only where a workspace's allow-list allows it.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public com.dvarahq.mcp.core.extension.McpExtensionRelays mcpExtensionRelays(
            ObjectProvider<com.dvarahq.mcp.core.extension.McpExtensionRelay> relays,
            com.dvarahq.mcp.core.tasks.McpTaskHandles taskHandles) {
        java.util.List<com.dvarahq.mcp.core.extension.McpExtensionRelay> all =
                new java.util.ArrayList<>(relays.orderedStream().toList());
        all.add(com.dvarahq.mcp.core.apps.McpApps.RELAY);
        if (taskHandles.available()) {
            all.add(com.dvarahq.mcp.core.tasks.McpTasks.RELAY);
        } else {
            log.warn("MCP Tasks ({}) is not relayed: dvara.audit.hmac-secret is not set, so task ids cannot be sealed.",
                    com.dvarahq.mcp.core.tasks.McpTasks.EXTENSION_ID);
        }
        return new com.dvarahq.mcp.core.extension.McpExtensionRelays(all);
    }

    /**
     * The gateway's own MCP task ids, sealed with a key derived from the audit HMAC secret, honoured for
     * {@code dvara.mcp-gateway.tasks.max-age} (7 days by default) after the task was created.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public com.dvarahq.mcp.core.tasks.McpTaskHandles mcpTaskHandles(
            @org.springframework.beans.factory.annotation.Value("${dvara.audit.hmac-secret:}") String auditSecret,
            @org.springframework.beans.factory.annotation.Value("${dvara.mcp-gateway.tasks.max-age:P7D}")
            java.time.Duration maxAge) {
        return com.dvarahq.mcp.core.tasks.McpTaskHandles.fromAuditSecret(auditSecret, maxAge,
                java.time.Clock.systemUTC());
    }

    /**
     * The address check for calls to registered MCP servers: private networks allowed, loopback, link-local
     * and metadata, the any-address and multicast refused at connect time. A test context registers a
     * {@link com.dvarahq.gateway.core.net.RegisteredUpstreamEgress} bean to let its loopback servers through.
     */
    static com.dvarahq.gateway.core.net.RegisteredUpstreamEgress upstreamEgress(
            ObjectProvider<com.dvarahq.gateway.core.net.RegisteredUpstreamEgress> egress) {
        return egress.getIfAvailable(() -> com.dvarahq.gateway.core.net.RegisteredUpstreamEgress.STANDARD);
    }

    /** A request factory that never follows a redirect and checks the address connected to. */
    static org.springframework.http.client.ClientHttpRequestFactory guardedRequests(
            ObjectProvider<com.dvarahq.gateway.core.net.RegisteredUpstreamEgress> egress) {
        return upstreamEgress(egress).http().connectTimeout(null).readTimeout(null).build().requestFactory();
    }

    /**
     * The catalog scanner. Both dependencies are optional: with no {@link GuardrailDetector} it says
     * so once and scans nothing, which is the Community-Edition posture (the guardrail engine there
     * is the NoOp). Registering it unconditionally means the wiring is one place rather than a
     * condition each caller has to get right.
     */
    @Bean
    @ConditionalOnMissingBean
    public ToolPoisoningScanner mcpToolPoisoningScanner(ObjectProvider<GuardrailDetector> detector,
                                                       ObjectProvider<AuditWriter> auditWriter) {
        return new ToolPoisoningScanner(detector.getIfAvailable(), auditWriter.getIfAvailable());
    }

    /**
     * {@code SecretProvider} is injected via {@link ObjectProvider} because this autoconfiguration
     * loads in more contexts than the gateway, and a sync against a server with no
     * {@code credential_ref} does not need one. A hard dependency would make the presence of a
     * secret backend a precondition for listing tools.
     */
    /**
     * The health check behind the control plane's button. It lived in the data-plane
     * configuration, which the control plane does not load, so there every server read "The MCP gateway is not available
     * in this build" and a working server was shown as unreachable. Never follows a redirect.
     */
    @Bean
    @Primary
    public com.dvarahq.gateway.core.mcp.McpServerHealthChecker mcpServerHealthChecker(
            RestClient.Builder restClientBuilder,
            ObjectProvider<com.dvarahq.gateway.core.net.RegisteredUpstreamEgress> egress) {
        return new com.dvarahq.mcp.core.health.DefaultMcpServerHealthChecker(restClientBuilder
                .requestFactory(guardedRequests(egress)).build());
    }

    @Bean
    @Primary
    public McpToolSyncService mcpToolSyncService(RestClient.Builder restClientBuilder,
                                                          OpenApiToolSynthesizer synthesizer,
                                                          NativeMcpUpstreamConnector nativeConnector,
                                                          ObjectProvider<SecretProvider> secretProvider,
                                                          ObjectProvider<ToolPoisoningScanner> poisoningScanner,
                                                          ObjectProvider<com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver> ownedCredentials,
                                                          ObjectProvider<com.dvarahq.core.audit.AuditWriter> auditWriter,
                                                          @org.springframework.beans.factory.annotation.Value(
                                                                  "${dvara.mcp-gateway.legacy-sse-sunset:2027-07-28}")
                                                          java.time.LocalDate legacySseSunset,
                                                          @org.springframework.beans.factory.annotation.Value(
                                                                  "${dvara.mcp-gateway.response-limits.max-body-bytes:4194304}")
                                                          long maxBodyBytes,
                                                          ObjectProvider<com.dvarahq.gateway.core.net.RegisteredUpstreamEgress> egress,
                                                          @org.springframework.beans.factory.annotation.Value(
                                                                  "${dvara.mcp-gateway.extensions.allowed:}")
                                                          java.util.List<String> extensionsAllowed,
                                                          ObjectProvider<com.dvarahq.core.workspace.WorkspaceRepository> workspaces,
                                                          ObjectProvider<com.dvarahq.gateway.core.mcp.McpServerRepository> servers,
                                                          ObjectProvider<com.dvarahq.gateway.core.oauth.UpstreamOAuthTokenClient> tokenClient,
                                                          ObjectProvider<com.dvarahq.gateway.core.aws.AwsGatewayCredentials> gatewayCredentials,
                                                          ObjectProvider<com.dvarahq.gateway.core.aws.AwsClockSkew> clockSkew,
                                                          ObjectProvider<com.dvarahq.gateway.core.mcp.McpCatalogPull> catalogPull,
                                                          ObjectProvider<com.dvarahq.gateway.core.mcp.McpNewToolHold> newToolHold,
                                                          ObjectProvider<com.dvarahq.gateway.core.mcp.McpServerQuarantine> quarantine) {
        DefaultMcpToolSyncService service = new DefaultMcpToolSyncService(
                // Tool sync fetches a caller-supplied URL on the control plane; never follow a redirect.
                // And the catalog it fetches is held to the plane's whole-answer limit.
                // And the address connected to is checked.
                restClientBuilder.requestFactory(guardedRequests(egress))
                        .requestInterceptor(new com.dvarahq.gateway.core.net.ResponseLimitInterceptor(
                                new com.dvarahq.gateway.core.net.ResponseLimits(maxBodyBytes, 0)))
                        // A sync of a SigV4 server is signed; any other passes untouched
                        .requestInterceptor(new com.dvarahq.gateway.core.aws.UpstreamSigV4Interceptor())
                        .build(),
                synthesizer, nativeConnector,
                secretProvider.getIfAvailable(), poisoningScanner.getIfAvailable());
        service.setOwnedCredentials(ownedCredentials.getIfAvailable());
        service.setTokenClient(tokenClient.getIfAvailable());
        service.setGatewayCredentials(gatewayCredentials.getIfAvailable());
        service.setClockSkew(clockSkew.getIfAvailable());
        service.setCatalogPull(catalogPull.getIfAvailable());   // an add-on may supply it
        // A re-sync that changes a tool's risk hints is held for an operator's approval.
        service.setAnnotationGuard(new com.dvarahq.mcp.core.sync.ToolAnnotationChangeGuard(auditWriter.getIfAvailable()));
        // A risk hint that contradicts what the tool does is flagged and audited at every sync.
        service.setContradictionCheck(
                new com.dvarahq.mcp.core.sync.ToolAnnotationContradictionCheck(auditWriter.getIfAvailable()));
        // A re-sync that changes a tool's description or schemas is held for approval the same way.
        service.setDefinitionGuard(new com.dvarahq.mcp.core.sync.ToolDefinitionChangeGuard(auditWriter.getIfAvailable()));
        // Where the workspace turns the hold on, a tool a later sync finds waits for approval. An add-on
        // may supply the hold. Without it a sync that finds such a tool fails, never pins it.
        com.dvarahq.gateway.core.mcp.McpNewToolHold hold = newToolHold.getIfAvailable();
        if (hold == null) {
            log.info("MCP tool sync: no new-tool hold is installed; a sync that finds a new tool on a server whose "
                    + "workspace holds new tools fails, and the server keeps the tools it had");
            hold = new com.dvarahq.mcp.core.sync.McpNewToolHoldNotInstalled(workspaces.getIfAvailable());
        }
        service.setNewToolGuard(hold);
        // A tool keeps its MCP Apps metadata where the workspace allows the extension, and its template is pinned.
        service.setAppCatalog(new com.dvarahq.mcp.core.apps.McpAppCatalog(
                com.dvarahq.mcp.core.extension.McpExtensionAllowList.parse(extensionsAllowed),
                workspaces.getIfAvailable(), auditWriter.getIfAvailable(), java.time.Clock.systemUTC()));
        // A re-sync where the server reports a different name or version is held for approval too.
        service.setIdentityGuard(new com.dvarahq.mcp.core.sync.ServerIdentityChangeGuard(auditWriter.getIfAvailable()));
        // A server whose command or TLS key is not what it is pinned to is quarantined, stored and recorded.
        // Quarantine comes from an add-on; without it a mismatch is refused and recorded, nothing is held.
        service.setPinGuard(new com.dvarahq.mcp.core.sync.ServerPinMismatchGuard(auditWriter.getIfAvailable(),
                quarantine.getIfAvailable(() -> com.dvarahq.gateway.core.mcp.McpServerQuarantine.NONE)),
                servers.getIfAvailable());
        // A sync over the legacy HTTP+SSE transport is recorded until the sunset and refused from it.
        service.setLegacyTransportSunset(new com.dvarahq.mcp.core.upstream.LegacyTransportSunset(
                legacySseSunset, auditWriter.getIfAvailable(), java.time.Clock.systemUTC()));
        return service;
    }

    // The gateway job handlers (tool sync, STDIO tool sync, health) come from an add-on.
}

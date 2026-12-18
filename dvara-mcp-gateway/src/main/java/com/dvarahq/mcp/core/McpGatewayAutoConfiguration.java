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

import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.gateway.core.cost.BudgetEnforcer;
import com.dvarahq.core.guardrail.GuardrailDetector;
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpGatewayService;
import com.dvarahq.gateway.core.mcp.McpServerAlternativeFinder;
import com.dvarahq.gateway.core.mcp.McpSessionTracker;
import com.dvarahq.gateway.core.mcp.McpToolCallRepository;
import com.dvarahq.gateway.core.mcp.McpServerRepository;
import com.dvarahq.core.ratelimit.RateLimiter;
import com.dvarahq.core.pii.PiiDetector;
import com.dvarahq.core.policy.PolicyEngine;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.core.workspace.WorkspaceRepository;
import com.dvarahq.gateway.core.tier.McpUsageThresholdEmitter;
import org.springframework.beans.factory.ObjectProvider;
import com.dvarahq.mcp.core.filter.McpAuthFilter;
import com.dvarahq.mcp.core.filter.McpAuditPreFilter;
import com.dvarahq.mcp.core.filter.McpBudgetFilter;
import com.dvarahq.mcp.core.filter.McpCallCapFilter;
import com.dvarahq.mcp.core.filter.McpInjectionFilter;
import com.dvarahq.mcp.core.filter.McpPiiArgsFilter;
import com.dvarahq.mcp.core.filter.McpPolicyFilter;
import com.dvarahq.mcp.core.filter.McpRateLimitFilter;
import com.dvarahq.mcp.core.filter.McpRegistryFilter;
import com.dvarahq.mcp.core.filter.McpRoutingFilter;
import com.dvarahq.mcp.core.upstream.NativeMcpUpstreamConnector;
import com.dvarahq.mcp.core.upstream.OpenApiToolSynthesizer;
import com.dvarahq.mcp.core.upstream.RestBridgeUpstreamConnector;
import com.dvarahq.mcp.core.upstream.RestMcpUpstreamConnector;
import com.dvarahq.mcp.core.filter.McpWorkspaceContextFilter;
import com.dvarahq.gateway.core.mcp.McpServerCache;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.web.client.RestClient;

import java.util.List;

/**
 * The MCP data-plane governance chain.
 *
 * <p><b>{@code @ConditionalOnMcpDataPlane} is load-bearing.</b> This module is now also on
 * the control plane's classpath, so that the tool catalog can be populated by the process that owns the
 * database. Without this gate, adding that dependency would also start the filter chain, the
 * routing, the proxy service and the session tracker inside the control plane — where no
 * controller serves {@code /mcp/**} and nothing would ever call them.</p>
 *
 * <p>The catalog-sync beans it used to own now live in {@link McpToolSyncAutoConfiguration}, which
 * carries no such gate because writing the catalog is a control-plane job. This class consumes
 * {@code OpenApiToolSynthesizer} and {@code NativeMcpUpstreamConnector} from there — hence the
 * {@code after}, without which the injection points below race the beans they need.</p>
 *
 * <p><b>No licence is needed (1.8.2).</b> The plane registers on every install; an install
 * without a licence is limited by whatever {@code McpCallCap} the build installs (none in the open build), not by
 * a missing plane.</p>
 */
@AutoConfiguration(after = McpToolSyncAutoConfiguration.class)
@ConditionalOnMcpDataPlane
@EnableConfigurationProperties({McpGatewayProperties.class, McpPiiProperties.class,
        com.dvarahq.mcp.core.auth.McpOAuthProperties.class,
        com.dvarahq.mcp.core.schema.McpToolSchemaProperties.class,
        com.dvarahq.mcp.core.input.McpInputRequestProperties.class,
        com.dvarahq.mcp.core.auth.McpUserTokenVerifier.Issuers.class})
public class McpGatewayAutoConfiguration {

    /**
     * The servers the registry filter looks up, held for {@code dvara.mcp-gateway.registry-cache-ttl-seconds}. This
     * default holds them in this gateway's memory; a build that shares them across gateways installs its own cache,
     * and this one backs off.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean(McpServerCache.class)
    public McpServerCache mcpServerCache(McpServerRepository repository, McpGatewayProperties properties) {
        return McpServerCache.thisGatewayOnly(repository::findByServerIdAndWorkspaceId,
                java.time.Duration.ofSeconds(properties.getRegistryCacheTtlSeconds()));
    }

    /**
     * Who a bearer credential belongs to, for the native endpoint's guard and the chain's auth
     * filter alike. API keys only unless {@code dvara.mcp-gateway.oauth.enabled}; a misconfigured OAuth
     * block fails startup rather than accepting the wrong tokens.
     */
    @Bean
    public com.dvarahq.mcp.core.auth.McpManagedIdentityProviders mcpManagedIdentityProviders(
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.mcp.signin.McpSignInSettingsRepository> signInSettings) {
        // The identity providers set in the control plane, read from the config bundle. None without one.
        return new com.dvarahq.mcp.core.auth.McpManagedIdentityProviders(signInSettings.getIfAvailable(
                () -> com.dvarahq.gateway.core.mcp.signin.McpSignInSettingsRepository.NONE));
    }

    @Bean
    public com.dvarahq.mcp.core.auth.McpCallerAuthenticator mcpCallerAuthenticator(
            ApiKeyRepository apiKeyRepository, com.dvarahq.mcp.core.auth.McpOAuthProperties oauth,
            AuditWriter auditWriter,
            com.dvarahq.mcp.core.auth.McpManagedIdentityProviders managedProviders,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.mcp.signin.McpSignInSettingsRepository> signInSettings,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.auth.ServiceTokenVerifier> serviceTokens,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.auth.UserTokenVerifier> userTokens) {
        // On a gateway that reads the control plane's sign-in settings, every issuer may come from there.
        oauth.validate(signInSettings.getIfAvailable() != null);
        if (!oauth.isEnabled()) {
            var keysOnly = new com.dvarahq.mcp.core.auth.McpCallerAuthenticator(apiKeyRepository, oauth, null);
            keysOnly.setAuditWriter(auditWriter);   // a revoked key is recorded
            keysOnly.setServiceTokens(serviceTokens.getIfAvailable());
            keysOnly.setUserTokens(userTokens.getIfAvailable());   // one delegated user for list, call, audit
            return keysOnly;
        }
        var resolver = com.dvarahq.mcp.core.auth.AuthorizationServerMetadataResolver.http(
                oauth.getMetadataTimeout(), oauth.isRequirePkce());
        var validator = new com.dvarahq.mcp.core.auth.McpAccessTokenValidator(oauth,
                com.dvarahq.mcp.core.auth.McpAccessTokenValidator.remoteKeys(oauth, resolver));
        validator.setAdditionalServers(managedProviders::authorizationServers);
        validator.warmUp();
        var authenticator = new com.dvarahq.mcp.core.auth.McpCallerAuthenticator(apiKeyRepository, oauth, validator);
        authenticator.setAuditWriter(auditWriter);   // a refused client is recorded; a revoked key
        authenticator.setServiceTokens(serviceTokens.getIfAvailable());
        authenticator.setUserTokens(userTokens.getIfAvailable());
        return authenticator;
    }

    /**
     * Service tokens as the caller on {@code /v1}, {@code /mcp} and {@code /a2a}: The control plane's for an enrolled
     * Agent runtime (an issuer of {@code dvara.user-tokens.issuers} with {@code service-tokens: true}) and an
     * identity provider's listed clients ({@code service-clients}). Checked over the user tokens' issuers and keys.
     */
    @Bean
    public com.dvarahq.gateway.core.auth.ServiceTokenVerifier serviceTokenVerifier(
            com.dvarahq.gateway.core.auth.UserTokenVerifier userTokenVerifier) {
        if (userTokenVerifier instanceof com.dvarahq.mcp.core.auth.McpUserTokenVerifier mcp) {
            return mcp.services();
        }
        return token -> new com.dvarahq.gateway.core.auth.ServiceTokenVerifier.NotService();
    }

    /**
     * Checks a user's token sent on the user's behalf (A2A {@code X-Dvara-Delegated-Authorization}), for
     * allowed users and A2A policy: the MCP plane's authorization servers, the control plane's MCP sign-in providers, and
     * {@code dvara.user-tokens.issuers}. Built whether or not MCP OAuth is on. No audience check: the token names the
     * user. Keys are fetched from each issuer's {@code jwk-set-uri}, else its metadata.
     */
    @Bean
    public com.dvarahq.gateway.core.auth.UserTokenVerifier userTokenVerifier(
            com.dvarahq.mcp.core.auth.McpOAuthProperties oauth,
            com.dvarahq.mcp.core.auth.McpUserTokenVerifier.Issuers userIssuers,
            com.dvarahq.mcp.core.auth.McpManagedIdentityProviders managedProviders) {
        var props = new com.dvarahq.mcp.core.auth.McpOAuthProperties();
        java.util.List<com.dvarahq.mcp.core.auth.McpOAuthProperties.AuthorizationServer> servers =
                new java.util.ArrayList<>(userIssuers.getIssuers());
        if (oauth.isEnabled()) {
            servers.addAll(oauth.getAuthorizationServers());
        }
        props.setAuthorizationServers(servers);
        props.setClockSkew(oauth.getClockSkew());
        props.setMetadataTimeout(oauth.getMetadataTimeout());
        // A user token must name an audience of its issuer; the MCP plane's resource counts for the MCP
        // servers and the control plane's sign-in providers, never for a user-token-only issuer.
        props.setResource(oauth.getResource());
        props.setWorkspaceClaim(oauth.getWorkspaceClaim());
        var resolver = com.dvarahq.mcp.core.auth.AuthorizationServerMetadataResolver.http(
                oauth.getMetadataTimeout(), false);
        var validator = new com.dvarahq.mcp.core.auth.McpAccessTokenValidator(props,
                com.dvarahq.mcp.core.auth.McpAccessTokenValidator.remoteKeys(props, resolver));
        validator.setAdditionalServers(managedProviders::authorizationServers);
        validator.setUserTokenOnlyIssuers(userIssuers.getIssuers().stream()
                .map(com.dvarahq.mcp.core.auth.McpOAuthProperties.AuthorizationServer::getIssuer)
                .filter(java.util.Objects::nonNull).toList());
        validator.userAudiencesByIssuer().forEach((issuer, audiences) -> {
            if (audiences.isEmpty()) {   // fail safe: said once at start, refused on every call
                org.slf4j.LoggerFactory.getLogger(McpGatewayAutoConfiguration.class).warn(
                        "User tokens from {} are refused: no audience is configured for that issuer. Set "
                                + "dvara.user-tokens.issuers[n].audiences (or the MCP plane's resource) to the "
                                + "audience its tokens for this gateway carry.", issuer);
            }
        });
        return new com.dvarahq.mcp.core.auth.McpUserTokenVerifier(validator, oauth.getGroupsClaim());
    }

    @Bean
    public McpAuthFilter mcpAuthFilter(com.dvarahq.mcp.core.auth.McpCallerAuthenticator mcpCallerAuthenticator,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.mcp.McpBusinessTasks> checks) {
        var filter = new McpAuthFilter(mcpCallerAuthenticator);
        filter.setBusinessTasks(checks.getIfAvailable());
        return filter;
    }

    @Bean
    public McpRateLimitFilter mcpRateLimitFilter(RateLimiter rateLimiter,
                                                   org.springframework.beans.factory.ObjectProvider<McpServerAlternativeFinder> alternativeFinder,
                                                   org.springframework.beans.factory.ObjectProvider<McpToolCallRepository> toolCalls) {
        // An add-on may supply the finder; without it the 429 names no alternative server.
        McpRateLimitFilter filter = new McpRateLimitFilter(rateLimiter, alternativeFinder.getIfAvailable());
        filter.setToolCallRepository(toolCalls.getIfAvailable());   // a refused call has its row
        return filter;
    }

    @Bean
    public McpWorkspaceContextFilter mcpWorkspaceContextFilter(WorkspaceRepository workspaceRepository,
                                                                org.springframework.beans.factory.ObjectProvider<AuditWriter> auditWriter) {
        McpWorkspaceContextFilter filter = new McpWorkspaceContextFilter(workspaceRepository);
        filter.setAuditWriter(auditWriter.getIfAvailable());
        return filter;
    }

    @Bean
    public McpRegistryFilter mcpRegistryFilter(McpServerCache serverCache, SecretProvider secretProvider,
                                                ObservationRegistry observationRegistry,
                                                org.springframework.beans.factory.ObjectProvider<
                                                        com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver> ownedCredentials,
                                                org.springframework.beans.factory.ObjectProvider<AuditWriter> auditWriter,
                                                org.springframework.beans.factory.ObjectProvider<
                                                        com.dvarahq.gateway.core.oauth.UpstreamOAuthTokenClient> tokenClient,
                                                org.springframework.beans.factory.ObjectProvider<
                                                        com.dvarahq.gateway.core.aws.AwsGatewayCredentials> gatewayCredentials,
                                                org.springframework.beans.factory.ObjectProvider<
                                                        com.dvarahq.gateway.core.auth.UserTokenVerifier> userTokens,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.mcp.McpBusinessTasks> businessTasks,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.a2a.DelegationChainReader> chainReader) {
        McpRegistryFilter filter = new McpRegistryFilter(serverCache, secretProvider, observationRegistry);
        filter.setChainReader(chainReader.getIfAvailable());
        filter.setBusinessTasks(businessTasks.getIfAvailable());
        filter.setUserTokens(userTokens.getIfAvailable());
        filter.setGatewayCredentials(gatewayCredentials.getIfAvailable());
        filter.setOwnedCredentials(ownedCredentials.getIfAvailable());
        filter.setTokenClient(tokenClient.getIfAvailable());
        filter.setAuditWriter(auditWriter.getIfAvailable());
        return filter;
    }

    @Bean
    public McpBudgetFilter mcpBudgetFilter(ObjectProvider<BudgetEnforcer> budgetEnforcer) {
        return new McpBudgetFilter(budgetEnforcer.getIfAvailable());
    }

    /**
     * The cap check, at order 440 in the chain collected above. It asks the context's {@code McpCallCap}; with none,
     * {@code McpCallCap.NONE}, so every call goes on and nothing is counted. A build with add-ons may install its own
     * caps as that bean.
     */
    @Bean
    public McpCallCapFilter mcpCallCapFilter(
            ObjectProvider<com.dvarahq.gateway.core.mcp.McpCallCap> cap) {
        return new McpCallCapFilter(cap.getIfAvailable(() -> com.dvarahq.gateway.core.mcp.McpCallCap.NONE));
    }

    @Bean
    public McpPolicyFilter mcpPolicyFilter(PolicyEngine policyEngine, AuditWriter auditWriter,
                                            ObservationRegistry observationRegistry,
                                            org.springframework.beans.factory.ObjectProvider<
                                                    com.dvarahq.gateway.core.mcp.McpToolCallRepository> toolCalls,
                                            org.springframework.beans.factory.ObjectProvider<WorkspaceRepository> workspaces,
                                            org.springframework.beans.factory.ObjectProvider<
                                                    com.dvarahq.gateway.core.mcp.McpPolicyProvenance> sessionProvenance) {
        // A denied call gets its tool-call row, with policy_decision DENY.
        McpPolicyFilter filter = new McpPolicyFilter(policyEngine, auditWriter, observationRegistry,
                toolCalls.getIfAvailable());
        // Context.mcp_tool.consequential and context.provenance on a tools/call.
        filter.setWorkspaces(workspaces::getIfAvailable);
        // A call that carries out a model's proposal an after-the-answer rule denied or held. An add-on
        // may supply the session provenance; without it context.provenance reads empty and no proposal is joined.
        filter.setSessionProvenance(sessionProvenance.getIfAvailable());
        return filter;
    }

    /**
     * A tools/call whose arguments are larger than the plane's limit is refused (410), before the schema check,
     * policy, the PII scan and the upstream. A workspace can set its own limit.
     */
    /**
     * Asks for the user's consent before a client uses a server or tool, for tokens from an identity provider
     * set in the control plane with consent on. Passes everything else untouched.
     */
    @Bean
    public com.dvarahq.mcp.core.filter.McpConsentFilter mcpConsentFilter(
            com.dvarahq.mcp.core.auth.McpManagedIdentityProviders managedProviders,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.mcp.signin.McpConsentGrantRepository> grants,
            AuditWriter auditWriter) {
        return new com.dvarahq.mcp.core.filter.McpConsentFilter(managedProviders,
                grants.getIfAvailable(() -> com.dvarahq.gateway.core.mcp.signin.McpConsentGrantRepository.NONE),
                auditWriter);
    }

    @Bean
    public com.dvarahq.mcp.core.filter.McpArgumentsSizeFilter mcpArgumentsSizeFilter(McpGatewayProperties properties,
            org.springframework.beans.factory.ObjectProvider<WorkspaceRepository> workspaces, AuditWriter auditWriter,
            org.springframework.beans.factory.ObjectProvider<McpToolCallRepository> toolCalls) {
        return new com.dvarahq.mcp.core.filter.McpArgumentsSizeFilter(properties.getLimits().getMaxArgumentsBytes(),
                workspaces.getIfAvailable(), auditWriter, toolCalls.getIfAvailable());
    }

    /** JSON Schema 2020-12 (and the older dialects a schema names) for tool arguments and results. */
    @Bean
    public com.dvarahq.mcp.core.schema.McpToolSchemaValidator mcpToolSchemaValidator(
            com.dvarahq.mcp.core.schema.McpToolSchemaProperties properties) {
        return new com.dvarahq.mcp.core.schema.McpToolSchemaValidator(
                properties.getMaxSchemaDepth(), properties.getMaxSchemaNodes());
    }

    /** Arguments against the tool's inputSchema, before policy (480). */
    @Bean
    public com.dvarahq.mcp.core.filter.McpToolInputSchemaFilter mcpToolInputSchemaFilter(
            com.dvarahq.mcp.core.schema.McpToolSchemaValidator validator,
            com.dvarahq.mcp.core.schema.McpToolSchemaProperties properties, AuditWriter auditWriter) {
        return new com.dvarahq.mcp.core.filter.McpToolInputSchemaFilter(validator, properties, auditWriter);
    }

    /**
     * A server's multi round-trip input requests, just inside routing (795): sampling is refused unless the
     * workspace has the gateway answer it through the LLM plane, elicitation and roots follow the workspace,
     * and requestState is bounded.
     */
    @Bean
    public com.dvarahq.mcp.core.input.McpInputRequestFilter mcpInputRequestFilter(
            com.dvarahq.mcp.core.input.McpInputRequestProperties properties,
            org.springframework.beans.factory.ObjectProvider<WorkspaceRepository> workspaces,
            org.springframework.beans.factory.ObjectProvider<PolicyEngine> policyEngine,
            org.springframework.beans.factory.ObjectProvider<AuditWriter> auditWriter,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.mcp.core.input.McpSamplingExecutor> sampling,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.mcp.core.input.McpSampledToolChecks> toolChecks) {
        return new com.dvarahq.mcp.core.input.McpInputRequestFilter(properties, workspaces.getIfAvailable(),
                policyEngine.getIfAvailable(), auditWriter.getIfAvailable(), sampling.getIfAvailable(),
                toolChecks.getIfAvailable());
    }

    /**
     * Checks a tool in a sampling exchange through the same MCP filters as a {@code tools/call}: the tools a server
     * offers the model, and each tool call the model asks for. The filters are read at each check, so this bean does
     * not depend on the filter list it is part of.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public com.dvarahq.mcp.core.input.McpSampledToolChecks mcpSampledToolChecks(
            org.springframework.beans.factory.ObjectProvider<McpFilter> filters,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.mcp.core.filter.McpApprovalHolds> holds) {
        return new com.dvarahq.mcp.core.input.McpSampledToolChecks(() -> filters.orderedStream().toList(),
                holds.getIfAvailable());
    }

    /**
     * The model call for a server's sampling request, made through this gateway's own LLM plane
     * ({@code /v1/chat/completions}) with the caller's key. Used only for a workspace that set
     * {@code mcp.input_requests.sampling: gateway}. Where the LLM plane is: {@code llm-base-url}, else this server on
     * {@code 127.0.0.1} and the port it started on ({@code local.server.port}).
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean(
            com.dvarahq.mcp.core.input.McpSamplingExecutor.class)
    public com.dvarahq.mcp.core.input.McpSamplingExecutor mcpSamplingExecutor(
            com.dvarahq.mcp.core.input.McpInputRequestProperties properties,
            org.springframework.core.env.Environment environment,
            com.dvarahq.mcp.core.input.McpSamplingTickets tickets) {
        var sampling = properties.getSampling();
        java.util.function.Supplier<String> baseUrl = () -> {
            if (sampling.getLlmBaseUrl() != null && !sampling.getLlmBaseUrl().isBlank()) {
                return sampling.getLlmBaseUrl().trim();
            }
            String port = environment.getProperty("local.server.port");
            return port != null ? "http://127.0.0.1:" + port : null;
        };
        java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
                .connectTimeout(java.time.Duration.ofSeconds(5))
                .followRedirects(java.net.http.HttpClient.Redirect.NEVER)
                .build();
        return new com.dvarahq.mcp.core.input.LoopbackSamplingExecutor(http, baseUrl, sampling.getTimeout(), tickets);
    }

    /**
     * The one-call tickets that let the LLM plane's {@code GATEWAY_RESPONSE} record name the MCP server a
     * sampling model call was made for ({@code McpSamplingOriginFilter}).
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public com.dvarahq.mcp.core.input.McpSamplingTickets mcpSamplingTickets() {
        return new com.dvarahq.mcp.core.input.McpSamplingTickets();
    }

    /**
     * An upstream's extension data reaches the caller only for an extension in use on the call, just inside
     * routing (797). Removals are recorded as MCP_EXTENSION_UNDECLARED.
     */
    @Bean
    public com.dvarahq.mcp.core.filter.McpExtensionRelayFilter mcpExtensionRelayFilter(
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.mcp.core.extension.McpExtensionRelays> relays,
            org.springframework.beans.factory.ObjectProvider<AuditWriter> auditWriter) {
        return new com.dvarahq.mcp.core.filter.McpExtensionRelayFilter(
                relays.getIfAvailable(() -> com.dvarahq.mcp.core.extension.McpExtensionRelays.NONE),
                auditWriter.getIfAvailable(), java.time.Clock.systemUTC());
    }

    /**
     * What an MCP App's template may ask the host for, per workspace: the CSP domains and browser permissions
     * on the workspace's lists ({@code mcp.apps.allowed-domains}, {@code mcp.apps.allowed-permissions}), else the
     * fleet's, both empty by default; and its size.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
    public com.dvarahq.mcp.core.apps.McpAppLimits mcpAppLimits(
            @org.springframework.beans.factory.annotation.Value("${dvara.mcp-gateway.apps.allowed-domains:}")
            java.util.List<String> allowedDomains,
            @org.springframework.beans.factory.annotation.Value("${dvara.mcp-gateway.apps.allowed-permissions:}")
            java.util.List<String> allowedPermissions,
            @org.springframework.beans.factory.annotation.Value("${dvara.mcp-gateway.apps.max-resource-bytes:1048576}")
            long maxResourceBytes,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.core.workspace.WorkspaceRepository> workspaces) {
        return new com.dvarahq.mcp.core.apps.McpAppLimits(allowedDomains, allowedPermissions, maxResourceBytes,
                workspaces.getIfAvailable());
    }

    /**
     * MCP Apps: a {@code ui://} template is served only with the extension in use, approved (its pinned hash)
     * and inside the workspace's lists; an app-only tool is called only with the extension. At 796, just inside the
     * extension relay. Refusals are MCP_APP_REFUSED.
     */
    @Bean
    public com.dvarahq.mcp.core.apps.McpAppFilter mcpAppFilter(com.dvarahq.mcp.core.apps.McpAppLimits limits,
            org.springframework.beans.factory.ObjectProvider<AuditWriter> auditWriter) {
        return new com.dvarahq.mcp.core.apps.McpAppFilter(limits, auditWriter.getIfAvailable(),
                java.time.Clock.systemUTC());
    }

    /** Each template served is recorded as MCP_APP_RESOURCE_SERVED (595, the body the caller receives). */
    @Bean
    public com.dvarahq.mcp.core.apps.McpAppProvenanceFilter mcpAppProvenanceFilter(
            org.springframework.beans.factory.ObjectProvider<AuditWriter> auditWriter) {
        return new com.dvarahq.mcp.core.apps.McpAppProvenanceFilter(auditWriter.getIfAvailable(),
                java.time.Clock.systemUTC());
    }

    /**
     * The MCP Tasks extension: a task the server creates gets the gateway's sealed handle, and a task is used
     * only by the caller that created it. Just after authentication (110).
     *
     * <p>And its governance across the task's life: the task registry (the gateways' cluster cache when there
     * is a cluster, else this process's memory), an audit record per status change, a per-task call budget
     * ({@code dvara.mcp-gateway.tasks.max-calls}), and cancelling on a session kill or a cancel from the control plane.</p>
     *
     * <p>Kills and cancels come from the context's {@code McpSessionKills}; with none, this gateway's own kills
     * only. An add-on may install a fleet-wide kill index instead.</p>
     */
    @Bean
    public com.dvarahq.mcp.core.filter.McpTaskFilter mcpTaskFilter(
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.mcp.core.tasks.McpTaskHandles> handles,
            org.springframework.beans.factory.ObjectProvider<AuditWriter> auditWriter,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.mcp.task.McpTaskRegistry> registry,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.mcp.McpSessionKills> kills,
            @org.springframework.beans.factory.annotation.Value("${dvara.mcp-gateway.tasks.max-calls:1000}")
            long maxCalls,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.mcp.McpApprovals> approvals,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.mcp.LoopDetector> loopDetector,
            org.springframework.beans.factory.ObjectProvider<McpSessionTracker> sessionTracker,
            org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meters,
            org.springframework.beans.factory.ObjectProvider<McpServerCache> serverCache,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.mcp.core.filter.McpApprovalHolds> holds) {
        var filter = new com.dvarahq.mcp.core.filter.McpTaskFilter(
                handles.getIfAvailable(() -> com.dvarahq.mcp.core.tasks.McpTaskHandles.UNAVAILABLE),
                auditWriter.getIfAvailable(), java.time.Clock.systemUTC(),
                registry.getIfAvailable(com.dvarahq.gateway.core.mcp.task.InMemoryMcpTaskRegistry::new),
                kills.getIfAvailable(com.dvarahq.gateway.core.mcp.McpSessionKills::thisGatewayOnly), maxCalls);
        // An approval a task's call was allowed under is bound to that task, and each call on it is checked.
        // An add-on may supply the approval step; without it, none.
        com.dvarahq.gateway.core.mcp.McpApprovals installed = approvals.getIfAvailable();
        if (installed != null) {
            filter.setApprovals(installed, installed.taskMaxAge());
        } else {
            // Without it, a task call whose tool needs approval is refused, never run.
            filter.setHoldsWithoutApprovals(holds.getIfAvailable());
        }
        // That check reads the task's server and its synced catalog, as a call does.
        McpServerCache cache = serverCache.getIfAvailable();
        if (cache != null) {
            filter.setServers(cache::get);
        }
        // A task's answers and its caller's task creations are judged for loops, across the task's life.
        if (loopDetector.getIfAvailable() instanceof com.dvarahq.gateway.core.mcp.task.McpTaskLoopCheck loops) {
            filter.setLoopCheck(loops, sessionTracker.getIfAvailable(), meters.getIfAvailable());
        }
        return filter;
    }

    /** Structured results against the tool's outputSchema, just inside routing (790). */
    @Bean
    public com.dvarahq.mcp.core.filter.McpToolOutputSchemaFilter mcpToolOutputSchemaFilter(
            com.dvarahq.mcp.core.schema.McpToolSchemaValidator validator,
            com.dvarahq.mcp.core.schema.McpToolSchemaProperties properties, AuditWriter auditWriter) {
        return new com.dvarahq.mcp.core.filter.McpToolOutputSchemaFilter(validator, properties, auditWriter);
    }

    /** Keeps only the fields of a tool result a workspace lists for the tool (780). Off unless set. */
    @Bean
    public com.dvarahq.mcp.core.projection.McpResponseProjectionFilter mcpResponseProjectionFilter(
            org.springframework.beans.factory.ObjectProvider<WorkspaceRepository> workspaces) {
        return new com.dvarahq.mcp.core.projection.McpResponseProjectionFilter(workspaces.getIfAvailable());
    }

    // Session provenance (sessionProvenance, mcpProvenanceFilter) comes from an add-on.
    // Without it no session is marked and no consequential call is flagged, held or refused for untrusted content.

    /**
     * Personal data in arguments and answers (600). {@code TOKENIZE} asks the context's {@code McpPiiTokens};
     * with none, {@code McpPiiTokens.UNAVAILABLE}, so a {@code TOKENIZE} call is refused, as on the LLM plane with no
     * token vault. An add-on may install reversible tokens from a token store.
     */
    @Bean
    public McpPiiArgsFilter mcpPiiArgsFilter(PiiDetector piiDetector,
                                              org.springframework.beans.factory.ObjectProvider<
                                                      com.dvarahq.gateway.core.mcp.McpPiiTokens> tokens,
                                              AuditWriter auditWriter, WorkspaceRepository workspaceRepository,
                                              McpPiiProperties piiProperties,
                                              ObservationRegistry observationRegistry,
                                              org.springframework.beans.factory.ObjectProvider<
                                                      com.dvarahq.core.workspace.settings.PiiSettingsRepository> piiSettings) {
        McpPiiArgsFilter filter = new McpPiiArgsFilter(piiDetector,
                tokens.getIfAvailable(() -> com.dvarahq.gateway.core.mcp.McpPiiTokens.UNAVAILABLE), auditWriter,
                workspaceRepository,
                piiProperties, observationRegistry);
        // ObjectProvider: the typed store registers with a datasource; without one the filter reads the map.
        filter.setPiiSettings(piiSettings.getIfAvailable());
        return filter;
    }

    /** Shell, path and null-byte injection in tool arguments, per argument from the pinned schema. */
    @Bean
    public com.dvarahq.mcp.core.filter.McpCommandInjectionFilter mcpCommandInjectionFilter(
            AuditWriter auditWriter, WorkspaceRepository workspaceRepository, MeterRegistry meterRegistry) {
        return new com.dvarahq.mcp.core.filter.McpCommandInjectionFilter(auditWriter, workspaceRepository,
                meterRegistry);
    }

    @Bean
    public McpInjectionFilter mcpInjectionFilter(GuardrailDetector guardrailDetector,
                                                   AuditWriter auditWriter,
                                                   WorkspaceRepository workspaceRepository,
                                                   MeterRegistry meterRegistry,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.core.workspace.settings.GuardrailSettingsRepository> guardrailSettingsForInjection) {
        var filter = new McpInjectionFilter(guardrailDetector, auditWriter, workspaceRepository, meterRegistry);
        filter.setGuardrailSettings(guardrailSettingsForInjection.getIfAvailable());
        return filter;
    }

    /**
     * The rules that would hold an MCP call for a person, read as the approval step reads them, for the plane's
     * refusal when no approval step is installed.
     */
    @Bean
    public com.dvarahq.mcp.core.filter.McpApprovalHolds mcpApprovalHolds(
            org.springframework.beans.factory.ObjectProvider<WorkspaceRepository> workspaces,
            org.springframework.beans.factory.ObjectProvider<
                    com.dvarahq.gateway.core.workspace.settings.GovernanceRuleRepository> rules,
            @org.springframework.beans.factory.annotation.Value("${dvara.mcp-gateway.agentic.enabled:true}")
            boolean agenticEnabled,
            @org.springframework.beans.factory.annotation.Value("${dvara.mcp-gateway.agentic.approval.enabled:true}")
            boolean approvalEnabled) {
        return new com.dvarahq.mcp.core.filter.McpApprovalHolds(workspaces.getIfAvailable(), rules.getIfAvailable(),
                agenticEnabled && approvalEnabled);
    }

    /**
     * A call that must wait for a person is refused, never run, when no approval step is installed (an
     * approvals add-on). With the add-on this filter lets every call through. Logs one line at
     * start-up when the add-on is absent.
     */
    @Bean
    public com.dvarahq.mcp.core.filter.McpApprovalStepMissingFilter mcpApprovalStepMissingFilter(
            com.dvarahq.mcp.core.filter.McpApprovalHolds holds,
            org.springframework.beans.factory.ObjectProvider<AuditWriter> auditWriter,
            org.springframework.beans.factory.ObjectProvider<com.dvarahq.gateway.core.mcp.McpApprovals> approvals) {
        boolean installed = approvals.getIfAvailable() != null;
        if (!installed) {
            org.slf4j.LoggerFactory.getLogger(McpGatewayAutoConfiguration.class).warn(
                    "No MCP approval step is installed: an MCP call that "
                            + "must wait for a person's approval is refused with {}",
                    com.dvarahq.mcp.core.filter.McpApprovalStepMissingFilter.CODE);
        }
        return new com.dvarahq.mcp.core.filter.McpApprovalStepMissingFilter(holds, auditWriter.getIfAvailable(),
                installed);
    }

    // NOTE: there is exactly ONE approval filter, and it is McpApprovalGateFilter (order 550). It is
    // registered by an approvals add-on, not here:
    // without that add-on the plane holds no call for approval. It refuses one instead
    // (McpApprovalStepMissingFilter below, also at 550, which holds nothing and does nothing when the add-on is there).
    //
    // A second one, McpApprovalFilter (order 600), was registered here as well. Both evaluated the
    // same rules, both called registerPending and both blocked on awaitDecision — so one tool call
    // parked TWICE. A reviewer approved, the call did not resume, and an identical request appeared
    // in the queue about a second later; only after approving both did the call complete. Deny hid
    // it, because the first refusal short-circuits the chain and the second gate never runs.
    //
    // If a second approval gate is ever wanted, it must not be a near-duplicate of this one.

    @Bean
    public McpAuditPreFilter mcpAuditPreFilter(AuditWriter auditWriter,
                                                // Optional. With no tool-call store installed the filter
                                                // writes the audit record and no tool-call row.
                                                ObjectProvider<McpToolCallRepository> toolCallRepository,
                                                ObjectProvider<McpUsageThresholdEmitter> mcpThresholdEmitter,
                                                MeterRegistry meterRegistry) {
        // The registry MUST be passed here. McpMetrics no-ops on a null one, so forgetting
        // it would leave the metrics absent exactly as they were, with the emit code present and
        // looking correct. That is the shape of the bug being fixed, not a safe default.
        return new McpAuditPreFilter(auditWriter, toolCallRepository.getIfAvailable(),
                mcpThresholdEmitter.getIfAvailable(() -> McpUsageThresholdEmitter.NOOP),
                meterRegistry);
    }

    /** Records the tool call's result once the PII and injection filters have acted on the response. */
    @Bean
    public com.dvarahq.mcp.core.filter.McpAuditResultFilter mcpAuditResultFilter() {
        return new com.dvarahq.mcp.core.filter.McpAuditResultFilter();
    }

    @Bean
    public RestMcpUpstreamConnector restMcpUpstreamConnector(RestClient.Builder restClientBuilder,
                                                             McpGatewayProperties properties,
                                                             org.springframework.beans.factory.ObjectProvider<WorkspaceRepository> workspaces,
                                                             org.springframework.beans.factory.ObjectProvider<
                                                                     com.dvarahq.gateway.core.net.RegisteredUpstreamEgress> egress,
                                                             org.springframework.beans.factory.ObjectProvider<
                                                                     com.dvarahq.gateway.core.aws.AwsClockSkew> clockSkew) {
        // The upstream URL is caller-supplied, so a redirect is never followed.
        // And its answer is held to the plane's response limits, the workspace's own where it sets them.
        // And the address connected to is checked.
        RestMcpUpstreamConnector connector = new RestMcpUpstreamConnector(restClientBuilder
                .requestFactory(McpToolSyncAutoConfiguration.guardedRequests(egress))
                // The call's trace context, never the caller's baggage
                .requestInterceptor(com.dvarahq.mcp.core.upstream.McpUpstreamTracing.interceptor())
                // A call to a SigV4 server is signed last; any other passes untouched
                .requestInterceptor(new com.dvarahq.gateway.core.aws.UpstreamSigV4Interceptor()).build(),
                responseLimits(properties, workspaces));
        connector.setClockSkew(clockSkew.getIfAvailable());
        return connector;
    }

    /** The MCP plane's response limits: the fleet values, with each workspace's own laid over them. */
    static com.dvarahq.gateway.core.net.ResponseLimitResolver responseLimits(McpGatewayProperties properties,
            org.springframework.beans.factory.ObjectProvider<WorkspaceRepository> workspaces) {
        return new com.dvarahq.gateway.core.net.ResponseLimitResolver(properties.getResponseLimits().toLimits(),
                workspaces.getIfAvailable(), com.dvarahq.gateway.core.net.ResponseLimits.MCP_KEY_PREFIX);
    }

    // nativeMcpUpstreamConnector + openApiToolSynthesizer moved to McpToolSyncAutoConfiguration
    // — a native catalog sync needs the same session and the same client pool, and that
    // autoconfiguration loads on the control plane too. They are injected below.

    @Bean
    public RestBridgeUpstreamConnector restBridgeUpstreamConnector(RestClient.Builder restClientBuilder,
                                                                   OpenApiToolSynthesizer synthesizer,
                                                                   McpGatewayProperties properties,
                                                                   org.springframework.beans.factory.ObjectProvider<WorkspaceRepository> workspaces,
                                                                   org.springframework.beans.factory.ObjectProvider<
                                                                           com.dvarahq.gateway.core.net.RegisteredUpstreamEgress> egress,
                                                                   org.springframework.beans.factory.ObjectProvider<
                                                                           com.dvarahq.gateway.core.aws.AwsClockSkew> clockSkew) {
        // The address connected to is checked; redirects are never followed.
        RestBridgeUpstreamConnector connector = new RestBridgeUpstreamConnector(restClientBuilder
                .requestFactory(McpToolSyncAutoConfiguration.guardedRequests(egress))
                // The call's trace context, never the caller's baggage
                .requestInterceptor(com.dvarahq.mcp.core.upstream.McpUpstreamTracing.interceptor())
                // A call to a SigV4 server is signed last; any other passes untouched
                .requestInterceptor(new com.dvarahq.gateway.core.aws.UpstreamSigV4Interceptor()).build(),
                synthesizer, responseLimits(properties, workspaces));
        connector.setClockSkew(clockSkew.getIfAvailable());
        return connector;
    }

    @Bean
    public McpRoutingFilter mcpRoutingFilter(RestMcpUpstreamConnector restConnector,
                                             NativeMcpUpstreamConnector nativeConnector,
                                             RestBridgeUpstreamConnector restBridgeConnector,
                                             ObservationRegistry observationRegistry,
                                             McpGatewayProperties properties,
                                             org.springframework.beans.factory.ObjectProvider<AuditWriter> auditWriter,
                                             com.dvarahq.mcp.core.upstream.McpUpstreamTracing mcpUpstreamTracing) {
        McpRoutingFilter filter = new McpRoutingFilter(restConnector, nativeConnector, restBridgeConnector,
                observationRegistry);
        filter.setTracing(mcpUpstreamTracing);
        // A call refused because the server is not what it is pinned to is recorded, and the control plane
        // quarantines the server when the record lands.
        com.dvarahq.mcp.core.sync.ServerPinMismatchGuard pinGuard =
                new com.dvarahq.mcp.core.sync.ServerPinMismatchGuard(auditWriter.getIfAvailable());
        nativeConnector.setPinMismatchListener(pinGuard::refused);
        // A start refused because a script or an executable has no pin yet is recorded too; nothing is held.
        nativeConnector.setNotPinnedListener(pinGuard::refusedNotPinned);
        // A call over the legacy HTTP+SSE transport is recorded until the sunset and refused from it.
        filter.setLegacyTransportSunset(new com.dvarahq.mcp.core.upstream.LegacyTransportSunset(
                properties.getLegacySseSunset(), auditWriter.getIfAvailable(), java.time.Clock.systemUTC()));
        return filter;
    }

    /**
     * W3C Trace Context on every call to an upstream MCP server: a span per call, and its context sent to the
     * server. With no tracer on the classpath (or a no-op one), calls are sent as before.
     */
    @Bean
    public com.dvarahq.mcp.core.upstream.McpUpstreamTracing mcpUpstreamTracing(
            org.springframework.beans.factory.ObjectProvider<io.micrometer.tracing.Tracer> tracer,
            org.springframework.beans.factory.ObjectProvider<io.micrometer.tracing.propagation.Propagator> propagator) {
        return new com.dvarahq.mcp.core.upstream.McpUpstreamTracing(tracer.getIfAvailable(),
                propagator.getIfAvailable());
    }

    @Bean
    @Primary
    public McpGatewayService mcpGatewayService(List<McpFilter> filters) {
        return new DefaultMcpGatewayService(filters);
    }

    // The server health checker and the tool sync service are registered by McpToolSyncAutoConfiguration.

    // Add-ons may register more MCP filters: session recording (without it nothing is recorded beyond the audit
    // record and the tool-call row), the session kill and loop detection filters (without them a killed session is
    // not refused at 420 and no loop is detected on tools/call), and the webhook approval endpoint with its token
    // validator (without it the plane receives no webhook decision).
}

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
package com.dvarahq.mcp.core.filter;

import com.dvarahq.gateway.core.mcp.McpAuthMode;
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.gateway.core.mcp.McpServer;
import com.dvarahq.gateway.core.mcp.McpServerStatus;
import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.id.Ids;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.gateway.core.mcp.McpServerCache;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

public class McpRegistryFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpRegistryFilter.class);

    /** The error code of a {@code tools/call} naming a tool the server's synced catalog does not list. */
    public static final String TOOL_NOT_FOUND = "MCP_TOOL_NOT_FOUND";
    /** The audit event that records that refusal. */
    public static final String TOOL_NOT_IN_CATALOG_EVENT = "MCP_TOOL_NOT_IN_CATALOG";

    private final McpServerCache serverCache;
    private com.dvarahq.gateway.core.mcp.McpBusinessTasks businessTasks;

    public void setBusinessTasks(com.dvarahq.gateway.core.mcp.McpBusinessTasks businessTasks) {
        this.businessTasks = businessTasks;
    }
    private final SecretProvider secretProvider;
    private final ObservationRegistry observationRegistry;

    /** Null resolves nothing for a workspace-owned server, which is the safe reading of "absent". */
    private com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver ownedCredentials;

    /**
     * Where a refusal of a server that is not ACTIVE is recorded, as {@code MCP_SERVER_UNAVAILABLE}. Null
     * records nothing; the refusal itself does not depend on it.
     */
    private AuditWriter auditWriter;

    /**
     * The fingerprint of the stored credential this pod last sent to each server, by workspace and server
     * record id. A different one, or the first since the pod started, writes {@code MCP_CREDENTIAL_IN_USE}. One
     * entry per server, so the map is as large as the registry.
     */
    private final java.util.concurrent.ConcurrentHashMap<String, String> credentialInUse =
            new java.util.concurrent.ConcurrentHashMap<>();

    public void setAuditWriter(AuditWriter auditWriter) {
        this.auditWriter = auditWriter;
    }

    /** The gateway's own AWS identity, for SigV4 servers that sign with it. Null refuses those servers' calls. */
    private com.dvarahq.gateway.core.aws.AwsGatewayCredentials gatewayCredentials;

    public void setGatewayCredentials(com.dvarahq.gateway.core.aws.AwsGatewayCredentials gatewayCredentials) {
        this.gatewayCredentials = gatewayCredentials;
    }

    /** Obtains OAuth tokens for servers that use client credentials. Null refuses those servers' calls. */
    private com.dvarahq.gateway.core.oauth.UpstreamOAuthTokenClient tokenClient;

    public void setTokenClient(com.dvarahq.gateway.core.oauth.UpstreamOAuthTokenClient tokenClient) {
        this.tokenClient = tokenClient;
    }

    public void setOwnedCredentials(com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver ownedCredentials) {
        this.ownedCredentials = ownedCredentials;
    }

    public McpRegistryFilter(McpServerCache serverCache, SecretProvider secretProvider,
                              ObservationRegistry observationRegistry) {
        this.serverCache = serverCache;
        this.secretProvider = secretProvider;
        this.observationRegistry = observationRegistry;
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        Observation obs = Observation.createNotStarted("mcp.filter.registry", observationRegistry)
                .lowCardinalityKeyValue("server_id", request.getServerId() != null ? request.getServerId() : "unknown");
        obs.start();
        try {
            Optional<McpServer> found = serverCache.get(request.getServerId(), request.getWorkspaceId());

            if (found.isEmpty()) {
                log.warn("MCP server not found: serverId={} workspaceId={} trace_id={}",
                        request.getServerId(), request.getWorkspaceId(), request.getTraceId());
                return errorResponse(404, "MCP_SERVER_NOT_FOUND",
                        "MCP server not found: " + request.getServerId());
            }

            McpServer server = found.get();
            if (businessTasks != null && (businessTasks.protects(server.getServerId())
                    || request.getBusinessVerifiedServer() != null)
                    && (!server.getServerId().equals(request.getBusinessVerifiedServer())
                        || request.getBusinessTaskId() == null || server.getAuthMode() == McpAuthMode.DELEGATED)) {
                return errorResponse(403, "MCP_BUSINESS_AUTHORITY_REQUIRED",
                        "Current business task authority is required for this server");
            }
            if (server.getStatus() != McpServerStatus.ACTIVE) {
                // Refused here, before any filter that could reach the upstream. The message names the
                // state, because "quarantined by an admin" and "never existed" are different answers for a
                // caller and for whoever reads the audit trail afterwards.
                McpServerStatus status = server.getStatus() == null ? McpServerStatus.DISABLED : server.getStatus();
                log.warn("MCP server unavailable: serverId={} status={} trace_id={}",
                        request.getServerId(), status, request.getTraceId());
                writeUnavailableEvent(request, status);
                return errorResponse(503, "MCP_SERVER_UNAVAILABLE",
                        "MCP server '" + request.getServerId() + "' is " + status.name().toLowerCase(Locale.ROOT));
            }

            // The synced catalog is the allow-list. A tools/call naming a tool it does not list is refused
            // here, before any credential is resolved and before any filter that could reach the upstream. That
            // covers every surface, because REST, /mcp on each revision, virtual servers, MRTR retries and calls
            // that create a task all come through this chain. A call with no name is left to the connectors,
            // which already refuse it as an invalid request.
            if (isUncataloguedToolCall(request, server)) {
                log.warn("MCP tool not in the catalog: serverId={} tool={} trace_id={}",
                        request.getServerId(), request.getToolName(), request.getTraceId());
                writeToolNotInCatalogEvent(request, server);
                return errorResponse(404, TOOL_NOT_FOUND, "Unknown tool: " + request.getToolName());
            }

            // A delegated user token for another workspace, or (where the user is needed) another app.
            String[] tokenRefused = com.dvarahq.mcp.core.auth.McpCallerAccess.tokenRefusal(request, server, userTokens);
            if (tokenRefused != null) {
                writeUserTokenRefusedEvent(request, tokenRefused[0], tokenRefused[1]);
                return errorResponse(tokenRefused[0].endsWith("AUDIENCE") ? 401 : 403, tokenRefused[0],
                        tokenRefused[1]);
            }
            // The caller must be on the server's allowed users; an unlisted caller reaches nothing upstream.
            if (com.dvarahq.gateway.core.registry.AllowedCallers.restricts(server.getAllowedUsers())) {
                var caller = com.dvarahq.mcp.core.auth.McpCallerAccess.of(request, userTokens);
                if (!runtimeCatalogueListing(request)
                        && !com.dvarahq.mcp.core.auth.McpCallerAccess.admits(server, caller)) {
                    log.info("MCP caller not allowed: serverId={} trace_id={}", request.getServerId(),
                            request.getTraceId());
                    writeCallerNotAllowedEvent(request, server, caller);
                    return errorResponse(403, com.dvarahq.mcp.core.auth.McpCallerAccess.CODE,
                            "The caller is not on the allowed users of MCP server '" + request.getServerId() + "'");
                }
            }

            // A run's runtime calling with the agent's own token passes on the chain the gateway signed: a bad
            // chain is refused as on /a2a, and the caller it records must be allowed too. It only narrows.
            if (!runtimeCatalogueListing(request)) {
                McpResponse chainRefused = recordedCallerRefusal(request, server);
                if (chainRefused != null) {
                    return chainRefused;
                }
            }

            var stream = request.getBusinessStreamActor();
            if (stream != null && !stream.streamCurrent().getAsBoolean()) {
                return errorResponse(403, "MCP_BUSINESS_AUTHORITY_REQUIRED", "Current business stream authority is required");
            }
            request.setResolvedServer(server);
            if (request.getSampledToolCheck() != null) {
                // A tool in a sampling exchange is checked, never sent: the server runs it. Its catalog entry, the
                // server's state and the caller's access are what count; no credential is resolved for it.
                return chain.doFilter(request);
            }

            // DELEGATED (on-behalf-of) — forward the caller's own token instead of the server's
            // stored credential, so the upstream enforces that end user's permissions. The connectors
            // are transport-agnostic: they forward whatever resolvedCredential holds.
            if (server.getAuthMode() == McpAuthMode.DELEGATED) {
                McpResponse refused = resolveDelegated(request, server);
                if (refused != null) {
                    return refused;
                }
            } else if (com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.applies(server)) {
                // The credential is a token from the server's token endpoint. A server with OAuth has no
                // stored credential, so a token that cannot be obtained refuses the call: nothing is sent instead.
                var outcome = com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.obtain(server, tokenClient,
                        ref -> com.dvarahq.gateway.core.credential.CredentialReferences
                                .resolve(server.getWorkspaceId(), ref, secretProvider, ownedCredentials));
                if (outcome instanceof com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.Refused refused) {
                    log.warn("MCP upstream OAuth refused: serverId={} reason={} trace_id={}",
                            request.getServerId(), refused.reason(), request.getTraceId());
                    request.setResolvedCredential(null);
                    writeUpstreamAuthRefusedEvent(request, server, refused.reason(), null);
                    return errorResponse(502, com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.FAILED_CODE,
                            refused.message());
                }
                request.setResolvedCredential(
                        ((com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.Obtained) outcome).token());
            } else if (server.getCredentialRef() != null && !server.getCredentialRef().isBlank()) {
                // A workspace's server resolves only a credential that workspace owns. This was
                // secretProvider.getSecret(ref) — install-wide, so a workspace user could name a platform
                // key and have it sent as a Bearer token to the URL they registered.
                com.dvarahq.gateway.core.credential.CredentialReferences
                        .resolve(server.getWorkspaceId(), server.getCredentialRef(), secretProvider, ownedCredentials)
                        .ifPresent(request::setResolvedCredential);
            }

            // A SigV4 server's credential is the AWS key every request is signed with: the stored one resolved
            // above, or the gateway's own identity. Credentials that cannot be had refuse the call here, before anything
            // is sent; the transports sign each request and never send one unsigned.
            if (com.dvarahq.mcp.core.upstream.McpUpstreamSigV4.applies(server)) {
                var outcome = com.dvarahq.mcp.core.upstream.McpUpstreamSigV4.prepare(server,
                        request.getResolvedCredential(), gatewayCredentials);
                if (outcome instanceof com.dvarahq.gateway.core.aws.UpstreamSigV4Access.Refused refused) {
                    log.warn("MCP upstream SigV4 refused: serverId={} reason={} trace_id={}",
                            request.getServerId(), refused.reason(), request.getTraceId());
                    request.setResolvedCredential(null);
                    writeUpstreamAuthRefusedEvent(request, server, refused.reason(), null);
                    return errorResponse(502, com.dvarahq.mcp.core.upstream.McpUpstreamSigV4.FAILED_CODE,
                            refused.message());
                }
                request.setResolvedCredential(
                        ((com.dvarahq.gateway.core.aws.UpstreamSigV4Access.Ready) outcome).credential());
            }

            // A credential is bound to the authorization server that issued it. One minted elsewhere is
            // refused here, before any filter can send it upstream.
            var mismatch = com.dvarahq.mcp.core.auth.CredentialIssuerBinding.check(
                    server.getCredentialIssuer(), request.getResolvedCredential());
            if (mismatch.isPresent()) {
                boolean delegated = server.getAuthMode() == McpAuthMode.DELEGATED;
                log.warn("MCP credential refused: serverId={} auth_mode={} {} trace_id={}", request.getServerId(),
                        delegated ? "delegated" : "stored", mismatch.get().reason(), request.getTraceId());
                request.setResolvedCredential(null);
                writeCredentialRefusedEvent(request, server, mismatch.get());
                // Delegated: the caller's token is wrong, and the caller can fix it. Stored: the server's own
                // credential no longer matches its authorization server, which only an administrator can fix.
                return errorResponse(delegated ? 403 : 502, "MCP_CREDENTIAL_ISSUER_MISMATCH",
                        "The credential for MCP server '" + request.getServerId() + "' was refused: "
                                + mismatch.get().reason());
            }

            // The extra headers this call sends, worked out once. One that cannot be sent refuses the call here,
            // before anything reaches the server. The server the connectors see is a copy carrying them; the cached
            // one is never changed.
            if (server.getUpstreamAuth() != null && !server.getUpstreamAuth().isEmpty()) {
                var resolution = com.dvarahq.mcp.core.upstream.McpUpstreamAuthHeaders.resolve(server, request,
                        request.getResolvedCredential(), ref -> com.dvarahq.gateway.core.credential
                                .CredentialReferences.resolve(server.getWorkspaceId(), ref, secretProvider,
                                        ownedCredentials),
                        tokenClient != null && tokenClient.authorizationCodeAvailable());
                if (resolution instanceof com.dvarahq.mcp.core.upstream.McpUpstreamAuthHeaders.Refused refused) {
                    log.warn("MCP upstream headers refused: serverId={} reason={} header={} trace_id={}",
                            request.getServerId(), refused.reason(), refused.header(), request.getTraceId());
                    request.setResolvedCredential(null);
                    writeUpstreamAuthRefusedEvent(request, server, refused.reason(), refused.header());
                    return errorResponse(refused.status(),
                            com.dvarahq.mcp.core.upstream.McpUpstreamAuthHeaders.REFUSED_CODE, refused.message());
                }
                Map<String, String> headers =
                        ((com.dvarahq.mcp.core.upstream.McpUpstreamAuthHeaders.Resolved) resolution).headers();
                request.setResolvedServer(server.toBuilder().callHeaders(headers).build());
            }

            if (server.getAuthMode() != McpAuthMode.DELEGATED && request.getResolvedCredential() != null) {
                recordCredentialInUse(request, server);
            }

            return chain.doFilter(request);
        } catch (Exception e) {
            obs.error(e);
            throw e;
        } finally {
            obs.stop();
        }
    }

    /** Catalogue-only operations an enrolled the control plane runtime may perform without becoming an allowed user. */
    static boolean runtimeCatalogueListing(McpRequest request) {
        if (request == null || !request.isRuntimeCatalogueDiscovery()) {
            return false;
        }
        String operation = request.getOperation();
        if (operation == null) {
            return false;
        }
        return switch (operation) {
            case "tools/list", "prompts/list", "resources/list", "resources/templates/list" -> true;
            default -> false;
        };
    }

    /**
     * The credential of a DELEGATED server's call: a token that acts for the caller. The server says how it
     * gets there: the caller's token exchanged at the server's token endpoint (RFC 8693), or, by the operator's
     * explicit choice, the caller's own token passed through unchanged. A server that chose neither is refused before
     * anything is sent, as is a failed exchange: nothing is sent in place of the exchanged token. Null on success.
     */
    private McpResponse resolveDelegated(McpRequest request, McpServer server) {
        var auth = server.getUpstreamAuth();
        String choice = com.dvarahq.gateway.core.mcp.McpUpstreamAuthRules.delegationProblem(auth,
                server.getAuthMode(), server.isDelegatedPassthrough());
        if (choice != null) {
            log.warn("Delegated MCP server refused: no delegation chosen: serverId={} trace_id={}",
                    request.getServerId(), request.getTraceId());
            writeUpstreamAuthRefusedEvent(request, server, "delegation_not_chosen", null);
            return errorResponse(502, com.dvarahq.mcp.core.upstream.McpUpstreamAuthHeaders.REFUSED_CODE,
                    "MCP server '" + request.getServerId() + "' cannot be called: " + choice);
        }
        boolean exchange = com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.exchanges(server);
        boolean callerToken = exchange && auth.getOauth().effectiveSubjectTokenSource()
                == com.dvarahq.gateway.core.oauth.UpstreamOAuthSubjectSource.CALLER_OAUTH_TOKEN;
        String subject;
        if (callerToken) {
            // The OAuth access token the caller presented to the gateway, which McpAuthFilter verified. An API
            // key is never a subject token: it is the caller's DVARA credential, not a token for the upstream.
            subject = com.dvarahq.mcp.core.auth.McpCaller.Method.OAUTH.value().equals(request.getAuthMethod())
                    ? request.getApiKey() : null;
            if (subject == null || subject.isBlank()) {
                log.warn("MCP token exchange needs an OAuth caller: serverId={} trace_id={}", request.getServerId(),
                        request.getTraceId());
                writeUpstreamAuthRefusedEvent(request, server, "exchange_subject_token_missing", null);
                return errorResponse(401, "MCP_DELEGATED_TOKEN_REQUIRED", "Server '" + request.getServerId()
                        + "' exchanges the caller's OAuth access token; call it with an OAuth access token, not an "
                        + "API key");
            }
        } else {
            subject = request.getDelegatedToken();
            if (subject == null || subject.isBlank()) {
                log.warn("Delegated MCP server called without a delegated token: serverId={} trace_id={}",
                        request.getServerId(), request.getTraceId());
                if (exchange) {
                    writeUpstreamAuthRefusedEvent(request, server, "exchange_subject_token_missing", null);
                }
                return errorResponse(401, "MCP_DELEGATED_TOKEN_REQUIRED",
                        "Server '" + request.getServerId() + "' uses delegated auth; supply the "
                                + "X-Dvara-Delegated-Authorization header with the upstream token");
            }
        }
        if (!exchange) {
            request.setDelegationMode(com.dvarahq.gateway.core.oauth.TokenExchangeAudit.PASSTHROUGH);
            request.setResolvedCredential(subject);
            return null;
        }
        String callerKey = request.getApiKeyId() != null ? "key:" + request.getApiKeyId()
                : "oauth:" + request.getAuthIssuer() + "\u0000" + request.getUserId() + "\u0000" + request.getClientId();
        var outcome = com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.exchange(server, tokenClient,
                ref -> com.dvarahq.gateway.core.credential.CredentialReferences
                        .resolve(server.getWorkspaceId(), ref, secretProvider, ownedCredentials), subject, callerKey);
        if (outcome instanceof com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.Refused refused) {
            boolean denied = "exchange_invalid_grant".equals(refused.reason());
            log.warn("MCP token exchange refused: serverId={} reason={} subject_token_fingerprint={} trace_id={}",
                    request.getServerId(), refused.reason(),
                    com.dvarahq.gateway.core.oauth.TokenExchangeAudit.fingerprint(subject), request.getTraceId());
            request.setResolvedCredential(null);
            request.setDelegationMode(com.dvarahq.gateway.core.oauth.TokenExchangeAudit.EXCHANGE);
            writeUpstreamAuthRefusedEvent(request, server, refused.reason(), null,
                    com.dvarahq.gateway.core.oauth.TokenExchangeAudit.fingerprint(subject));
            // The caller can fix a refused token (403); only an administrator can fix anything else (502).
            return errorResponse(denied ? 403 : 502, denied
                    ? com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.EXCHANGE_DENIED_CODE
                    : com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.FAILED_CODE, refused.message());
        }
        var exchanged = (com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.Exchanged) outcome;
        // The subject is named only when the gateway verified it: the caller's own OAuth token, never a header.
        request.setTokenExchange(callerToken ? exchanged.audit().withSubject(request.getUserId()) : exchanged.audit());
        request.setDelegationMode(com.dvarahq.gateway.core.oauth.TokenExchangeAudit.EXCHANGE);
        request.setResolvedCredential(exchanged.token());
        return null;
    }

    @Override
    public int order() {
        return 400;
    }

    /**
     * A tool a server offers a model in sampling, and each tool call the model asks for, must be a tool of that
     * server, in its catalog, which the caller may call.
     */
    @Override
    public boolean checksSampledToolOffers() {
        return true;
    }

    @Override
    public boolean checksSampledToolCalls() {
        return true;
    }

    /**
     * Whether this is a {@code tools/call} for a tool the server's synced catalog does not list. A server never
     * synced has no catalog, so none of its tools can be called: {@code tools/list} shows none of them either. A tool
     * the server added upstream since the last sync is not callable until the next sync stores it.
     */
    static boolean isUncataloguedToolCall(McpRequest request, McpServer server) {
        String name = request.getToolName();
        if (!"tools/call".equals(request.getOperation()) || name == null || name.isBlank()) {
            return false;
        }
        if (server.getToolCatalog() == null) {
            return true;
        }
        return server.getToolCatalog().stream().noneMatch(t -> t != null && name.equals(t.getName()));
    }

    /**
     * The refusal on the audit chain. Best-effort, like {@code MCP_SERVER_UNAVAILABLE}: the refusal does not
     * depend on it. The server's catalog is not recorded, only the name the caller sent.
     */
    /** The user token check for allowed users; null verifies none. */
    private com.dvarahq.gateway.core.auth.UserTokenVerifier userTokens;

    /** Reads a delegation chain a run's runtime passes on; null when the gateway has no A2A plane. */
    private com.dvarahq.gateway.core.a2a.DelegationChainReader chainReader;

    public void setChainReader(com.dvarahq.gateway.core.a2a.DelegationChainReader chainReader) {
        this.chainReader = chainReader;
    }

    /** The error code and audit event of a call whose chain records a caller the server does not allow. */
    public static final String RECORDED_CALLER_CODE = "MCP_RECORDED_CALLER_NOT_ALLOWED";

    private McpResponse recordedCallerRefusal(McpRequest request, McpServer server) {
        String token = request.getDelegationChainToken();
        if (chainReader == null || token == null || token.isBlank()) {
            return null;   // A1: no chain, the agent's rights alone
        }
        var read = chainReader.read(token, request.getWorkspaceId(), request.getCallingAgent());
        if (read instanceof com.dvarahq.gateway.core.a2a.DelegationChainReader.Invalid invalid) {
            log.info("MCP delegation chain refused: reason={} serverId={} trace_id={}", invalid.reason(),
                    request.getServerId(), request.getTraceId());
            writeChainEvent(request, server, com.dvarahq.gateway.core.a2a.DelegationChainReader.INVALID_CODE,
                    invalid.reason(), null);
            return errorResponse(403, com.dvarahq.gateway.core.a2a.DelegationChainReader.INVALID_CODE,
                    "The delegation chain is not valid: " + invalid.reason());
        }
        if (!(read instanceof com.dvarahq.gateway.core.a2a.DelegationChainReader.Valid valid)
                || valid.chain().caller() == null
                || !com.dvarahq.gateway.core.registry.AllowedCallers.restricts(server.getAllowedUsers())) {
            return null;
        }
        var recorded = valid.chain().caller();
        var caller = new com.dvarahq.gateway.core.registry.AllowedCallers.Caller(recorded.subject(), null,
                recorded.groups(), null, null);
        if (com.dvarahq.gateway.core.registry.AllowedCallers.admittedBy(server.getAllowedUsers(), caller) != null) {
            return null;
        }
        log.info("MCP recorded caller not allowed: serverId={} trace_id={}", request.getServerId(),
                request.getTraceId());
        writeChainEvent(request, server, RECORDED_CALLER_CODE, null, recorded);
        return errorResponse(403, RECORDED_CALLER_CODE, "The caller the run acts for is not on the allowed users of MCP"
                + " server '" + request.getServerId() + "'");
    }

    private void writeChainEvent(McpRequest request, McpServer server, String code, String reason,
                                 com.dvarahq.gateway.core.a2a.A2aDelegationChain.Caller recorded) {
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("server_id", request.getServerId());
            payload.put("operation", request.getOperation());
            payload.put("tool_name", request.getToolName());
            payload.put("api_key_id", request.getApiKeyId());
            payload.put("acting_agent_id", request.getCallingAgent());
            payload.put("reason", reason);
            if (recorded != null) {
                payload.put("on_behalf_of", recorded.subject());
                payload.put("on_behalf_of_issuer", recorded.issuer());
                payload.put("caller_groups", recorded.groups().size());
                payload.put("allowed_users", server.getAllowedUsers().summary());
            }
            payload.put("policy_decision", "DENY");
            payload.put("error_code", code);
            payload.put("trace_id", request.getTraceId());
            payload.values().removeIf(java.util.Objects::isNull);
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(), code, payload));
        } catch (Exception e) {
            log.warn("Failed to write {} audit event: {}", code, e.getMessage());
        }
    }

    public void setUserTokens(com.dvarahq.gateway.core.auth.UserTokenVerifier userTokens) {
        this.userTokens = userTokens;
    }

    /** {@code USER_TOKEN_WRONG_AUDIENCE} or {@code USER_TOKEN_WRONG_WORKSPACE} on the MCP plane. */
    private void writeUserTokenRefusedEvent(McpRequest request, String code, String reason) {
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("plane", "mcp");
            payload.put("server_id", request.getServerId());
            payload.put("operation", request.getOperation());
            payload.put("api_key_id", request.getApiKeyId());
            payload.put("reason", reason);
            payload.put("policy_decision", "DENY");
            payload.put("error_code", code);
            payload.put("trace_id", request.getTraceId());
            payload.values().removeIf(java.util.Objects::isNull);
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(), code, payload));
        } catch (Exception e) {
            log.warn("Failed to write {} audit event: {}", code, e.getMessage());
        }
    }

    /** {@code MCP_CALLER_NOT_ALLOWED}: who called and how many entries each list holds, never a token. */
    private void writeCallerNotAllowedEvent(McpRequest request, McpServer server,
                                            com.dvarahq.gateway.core.registry.AllowedCallers.Caller caller) {
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("server_id", request.getServerId());
            payload.put("operation", request.getOperation());
            payload.put("tool_name", request.getToolName());
            payload.put("api_key_id", caller.apiKeyId());
            payload.put("auth_sub", caller.userId());
            payload.put("caller_groups", caller.groups().size());
            payload.put("allowed_users", server.getAllowedUsers().summary());
            payload.put("policy_decision", "DENY");
            payload.put("error_code", com.dvarahq.mcp.core.auth.McpCallerAccess.CODE);
            payload.put("trace_id", request.getTraceId());
            payload.values().removeIf(java.util.Objects::isNull);
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(),
                    com.dvarahq.mcp.core.auth.McpCallerAccess.CODE, payload));
        } catch (Exception e) {
            log.warn("Failed to write MCP_CALLER_NOT_ALLOWED audit event: {}", e.getMessage());
        }
    }

    private void writeToolNotInCatalogEvent(McpRequest request, McpServer server) {
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("server_id", request.getServerId());
            payload.put("operation", request.getOperation());
            payload.put("tool_name", request.getToolName());
            payload.put("catalog_synced", server.getToolCatalog() != null);
            payload.put("policy_decision", "DENY");
            if (request.getUserId() != null) {
                payload.put("user_id", request.getUserId());
            }
            if (request.getSessionId() != null) {
                payload.put("session_id", request.getSessionId());
            }
            payload.put("trace_id", request.getTraceId());
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(),
                    TOOL_NOT_IN_CATALOG_EVENT, payload));
        } catch (Exception e) {
            log.warn("Failed to write MCP_TOOL_NOT_IN_CATALOG audit event: {}", e.getMessage());
        }
    }

    /** The audit event of a call refused because its upstream headers could not be sent. */
    public static final String UPSTREAM_AUTH_REFUSED_EVENT = "MCP_UPSTREAM_AUTH_REFUSED";

    /**
     * A call refused because a header could not be sent. Names the header and the reason, never a value.
     * Best-effort: the refusal does not depend on it.
     */
    private void writeUpstreamAuthRefusedEvent(McpRequest request, McpServer server, String reason, String header) {
        writeUpstreamAuthRefusedEvent(request, server, reason, header, null);
    }

    /** {@code subjectFingerprint}: the fingerprint of the caller's token an exchange was refused for. */
    private void writeUpstreamAuthRefusedEvent(McpRequest request, McpServer server, String reason, String header,
                                               String subjectFingerprint) {
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("server_id", request.getServerId());
            payload.put("operation", request.getOperation());
            if (request.getToolName() != null) {
                payload.put("tool_name", request.getToolName());
            }
            var upstream = server.getUpstreamAuth() != null ? server.getUpstreamAuth()
                    : new com.dvarahq.gateway.core.mcp.McpUpstreamAuth();
            var sigv4 = upstream.getSigv4();
            payload.put("upstream_auth", upstream.hasSigV4() ? "sigv4"
                    : upstream.effectivePlacement().name().toLowerCase(Locale.ROOT));
            if (server.getAuthMode() == McpAuthMode.DELEGATED) {
                // How the caller's token was to reach the server, and which token was refused; never a token
                payload.put("auth_mode", "delegated");
                if (upstream.hasTokenExchange()) {
                    payload.put("delegation_mode", com.dvarahq.gateway.core.oauth.TokenExchangeAudit.EXCHANGE);
                    payload.put("credential_source", com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.EXCHANGE_SOURCE);
                    payload.put("actor", upstream.getOauth().getClientId());
                    if (upstream.getOauth().getAudience() != null) {
                        payload.put("audience", upstream.getOauth().getAudience());
                    }
                    if (upstream.getOauth().getResource() != null) {
                        payload.put("resource", upstream.getOauth().getResource());
                    }
                }
                if (subjectFingerprint != null) {
                    payload.put("subject_token_fingerprint", subjectFingerprint);
                }
            } else if (upstream.hasSigV4()) {
                // The region, service and where the key comes from; never the key
                payload.put("credential_source", sigv4CredentialSource(server));
                payload.put("aws_region", sigv4.getRegion());
                payload.put("aws_service", sigv4.getService());
            } else if (upstream.hasOAuth()) {
                payload.put("credential_source", com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.credentialSource(server));
            }
            payload.put("reason", reason);
            if (header != null) {
                payload.put("header_name", header);
            }
            payload.put("policy_decision", "DENY");
            if (request.getUserId() != null) {
                payload.put("user_id", request.getUserId());
            }
            payload.put("trace_id", request.getTraceId());
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(),
                    UPSTREAM_AUTH_REFUSED_EVENT, payload));
        } catch (Exception e) {
            log.warn("Failed to write MCP_UPSTREAM_AUTH_REFUSED audit event: {}", e.getMessage());
        }
    }

    /** Best-effort, like {@code MCP_POLICY_DENIED}: the 503 is the contract, the record is not allowed to break it. */
    private void writeUnavailableEvent(McpRequest request, McpServerStatus status) {
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("server_id", request.getServerId());
            payload.put("operation", request.getOperation());
            if (request.getToolName() != null) {
                payload.put("tool_name", request.getToolName());
            }
            payload.put("server_status", status.name());
            payload.put("trace_id", request.getTraceId());
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(),
                    "MCP_SERVER_UNAVAILABLE", payload));
        } catch (Exception e) {
            log.warn("Failed to write MCP_SERVER_UNAVAILABLE audit event: {}", e.getMessage());
        }
    }

    /** The refusal, the expected and presented issuers, and a fingerprint; never the credential. */
    private void writeCredentialRefusedEvent(McpRequest request, McpServer server,
                                             com.dvarahq.mcp.core.auth.CredentialIssuerBinding.Mismatch mismatch) {
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("server_id", request.getServerId());
            payload.put("operation", request.getOperation());
            if (request.getToolName() != null) {
                payload.put("tool_name", request.getToolName());
            }
            payload.put("auth_mode", server.getAuthMode() == McpAuthMode.DELEGATED ? "delegated" : "stored");
            payload.put("expected_issuer", server.getCredentialIssuer());
            if (mismatch.presentedIssuer() != null) {
                payload.put("presented_issuer", mismatch.presentedIssuer());
            }
            payload.put("reason", mismatch.reason());
            if (request.getUserId() != null) {
                payload.put("user_id", request.getUserId());
            }
            payload.put("trace_id", request.getTraceId());
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(),
                    "MCP_CREDENTIAL_REFUSED", payload));
        } catch (Exception e) {
            log.warn("Failed to write MCP_CREDENTIAL_REFUSED audit event: {}", e.getMessage());
        }
    }

    /**
     * The evidence that a rotated credential took effect on this pod: written the first time the pod sends a
     * stored credential to a server, and each time the credential it sends changes (a new bundle, or the credential
     * cache emptied by the revocation list). With the {@code credential_fingerprint} on each tool-call row it shows
     * when each pod stopped sending the old credential. Fingerprints only; never the credential.
     */
    private void recordCredentialInUse(McpRequest request, McpServer server) {
        String fingerprint = com.dvarahq.core.credential.CredentialFingerprint.of(request.getResolvedCredential());
        if (fingerprint == null) {
            return;
        }
        String key = (server.getWorkspaceId() == null ? "" : server.getWorkspaceId()) + '\u0000'
                + (server.getId() != null ? server.getId() : server.getServerId());
        String previous = credentialInUse.put(key, fingerprint);
        if (fingerprint.equals(previous) || auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("mcp_server_id", server.getId());
            payload.put("server_id", server.getServerId());
            boolean oauth = com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.applies(server);
            // The gateway's own AWS identity renews itself (STS); a new key is a new fingerprint
            boolean gatewayKey = com.dvarahq.mcp.core.upstream.McpUpstreamSigV4.applies(server)
                    && com.dvarahq.gateway.core.aws.UpstreamSigV4Access.GATEWAY_SOURCE.equals(
                            sigv4CredentialSource(server));
            if (com.dvarahq.mcp.core.upstream.McpUpstreamSigV4.applies(server)) {
                payload.put("credential_source", sigv4CredentialSource(server));
                if (!gatewayKey) {
                    payload.put("credential_ref", server.getCredentialRef() == null ? null
                            : server.getCredentialRef().trim());
                }
            } else if (oauth) {
                // The credential is a token the gateway obtained; a new token is a new fingerprint.
                payload.put("credential_source", com.dvarahq.mcp.core.upstream.McpUpstreamOAuth.credentialSource(server));
                payload.put("client_secret_ref", server.getUpstreamAuth().getOauth().getClientSecretRef().trim());
                if (server.getUpstreamAuth().getOauth().isAuthorizationCode()) {
                    // The connection whose access the control plane gave; never the grant or the access
                    payload.put("connection_ref", server.getUpstreamAuth().getOauth().getRefreshTokenRef());
                }
            } else {
                payload.put("credential_ref", server.getCredentialRef() == null ? null
                        : server.getCredentialRef().trim());
            }
            payload.put("previous_fingerprint", previous);
            payload.put("new_fingerprint", fingerprint);
            payload.put("reason", previous == null ? "first_use_since_start"
                    : oauth || gatewayKey ? "token_renewed" : "credential_changed");
            payload.put("trace_id", request.getTraceId());
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), request.getWorkspaceId(),
                    "MCP_CREDENTIAL_IN_USE", payload));
        } catch (Exception e) {
            log.warn("Failed to write MCP_CREDENTIAL_IN_USE audit event: {}", e.getMessage());
        }
    }

    /** Where a SigV4 server's AWS key comes from, as records name it. */
    private static String sigv4CredentialSource(McpServer server) {
        return server.getUpstreamAuth().getSigv4().effectiveCredentials()
                == com.dvarahq.gateway.core.aws.UpstreamSigV4.Source.GATEWAY
                ? com.dvarahq.gateway.core.aws.UpstreamSigV4Access.GATEWAY_SOURCE
                : com.dvarahq.gateway.core.aws.UpstreamSigV4Access.STORED_SOURCE;
    }

    private McpResponse errorResponse(int status, String code, String message) {
        return McpResponse.builder()
                .httpStatus(status)
                .body(Map.of("error", Map.of(
                        "message", message,
                        "type", "mcp_error",
                        "code", code.toLowerCase())))
                .errorCode(code)
                .errorMessage(message)
                .build();
    }
}

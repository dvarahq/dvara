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

import com.dvarahq.core.apikey.ApiKeyRepository;
import com.dvarahq.gateway.core.apikey.DelegatedCredential;
import com.dvarahq.gateway.core.mcp.McpFilter;
import com.dvarahq.gateway.core.mcp.McpFilterChain;
import com.dvarahq.gateway.core.mcp.McpRequest;
import com.dvarahq.gateway.core.mcp.McpResponse;
import com.dvarahq.mcp.core.auth.McpAuthOutcome;
import com.dvarahq.mcp.core.auth.McpCaller;
import com.dvarahq.mcp.core.auth.McpCallerAuthenticator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Optional;

public class McpAuthFilter implements McpFilter {

    private static final Logger log = LoggerFactory.getLogger(McpAuthFilter.class);

    /** The error code when the delegated header holds a DVARA credential: 400, the caller can fix it. */
    public static final String TOKEN_PASSTHROUGH = "MCP_TOKEN_PASSTHROUGH";

    private final McpCallerAuthenticator authenticator;
    private com.dvarahq.gateway.core.mcp.McpBusinessTasks businessTasks;

    public void setBusinessTasks(com.dvarahq.gateway.core.mcp.McpBusinessTasks businessTasks) {
        this.businessTasks = businessTasks;
    }

    public McpAuthFilter(ApiKeyRepository apiKeyRepository) {
        this(new McpCallerAuthenticator(apiKeyRepository));
    }

    public McpAuthFilter(McpCallerAuthenticator authenticator) {
        this.authenticator = authenticator;
    }

    @Override
    public McpResponse filter(McpRequest request, McpFilterChain chain) {
        if (businessTasks != null && businessTasks.protects(request.getServerId())) {
            var stream = request.getBusinessStreamActor();
            var actor = stream == null ? businessTasks.authorize(request)
                    : Optional.of(stream).filter(value -> value.streamCurrent() != null && value.streamCurrent().getAsBoolean());
            request.setBusinessAuthorization(null);
            request.setBusinessProof(null);
            request.setApiKey(null);
            if (actor.isEmpty()) {
                return McpResponse.builder().httpStatus(403)
                        .body(Map.of("error", Map.of("code", "MCP_BUSINESS_AUTHORITY_REQUIRED",
                                "message", "Current business task authority is required"))).build();
            }
            var verified = actor.orElseThrow();
            request.setBusinessVerifiedServer(request.getServerId());
            request.setBusinessTaskId(verified.taskId());
            request.setWorkspaceId(verified.workspaceId());
            request.setUserId(verified.actorId());
            request.setAuthSubject(verified.actorId());
            request.setCallingAgent(verified.agentId().toString());
            request.setCallerPrincipal(verified.agentId().toString());
            request.setAttribution(com.dvarahq.gateway.core.attribution.CallerAttribution.NONE);
            request.setInputRequestsRelayable(false);
            request.setAuthMethod("business_task");
            return chain.doFilter(request);
        }
        request.setBusinessAuthorization(null);
        request.setBusinessProof(null);
        McpAuthOutcome outcome = authenticator.authenticate(request.getApiKey(), request.getTraceId());
        if (outcome instanceof McpAuthOutcome.Refused refused) {
            // Never the credential: it is a live key or token. The trace id is enough to find the request.
            log.warn("MCP auth failed: {} for trace_id={}", refused.code(), request.getTraceId());
            return errorResponse(refused);
        }
        McpCaller caller = ((McpAuthOutcome.Authenticated) outcome).caller();

        // A key with scopes may do only what its scopes name, on this plane as on the LLM one. Until
        // this check existed the planes were ungoverned by scopes -- not because the answer came back
        // empty, but because nothing asked: the LLM plane's filter is selected on the /v1 prefix and
        // never runs here. A key with no scopes at all stays unrestricted. An OAuth token is held to
        // its scopes: see McpCallerAuthenticator#authorize.
        //
        // 403 rather than another 401: the caller authenticated, and is refused for what the key may
        // do. That is the same distinction the LLM plane draws.
        var scopeRefusal = authenticator.authorize(caller, request.getOperation());
        if (scopeRefusal.isPresent()) {
            log.warn("MCP scope refusal: method={} key id={} issuer={} scopes={} operation={} trace_id={}",
                    caller.method().value(), caller.apiKeyId(), caller.issuer(), caller.scopes(),
                    request.getOperation(), request.getTraceId());
            // Recorded, so an agent probing what it may not call shows in the audit trail.
            authenticator.recordScopeRefusal(caller, request.getOperation(), request.getToolName(),
                    scopeRefusal.get().requiredScope(), "chain", request.getTraceId());
            return errorResponse(scopeRefusal.get());
        }

        // MCP 2026-07-28, Access Token Privilege Restriction: "The MCP server MUST NOT pass through the
        // token it received from the MCP client." A DELEGATED server forwards the on-behalf-of header; a
        // caller who puts the gateway credential there would have it sent upstream verbatim.
        // Any other DVARA API key or personal access token there is refused too, by its shape.
        var passthrough = DelegatedCredential.refusalReason(request.getApiKey(), request.getDelegatedToken());
        if (passthrough.isPresent()) {
            String reason = passthrough.get();
            log.warn("MCP request refused: the delegated token is {}, key id={} trace_id={}",
                    DelegatedCredential.DVARA_CREDENTIAL.equals(reason)
                            ? "a DVARA API key or access token" : "the gateway credential",
                    caller.apiKeyId(), request.getTraceId());
            authenticator.recordTokenPassthroughRefusal(caller, reason, request.getOperation(), request.getTraceId());
            return errorResponse(new McpAuthOutcome.Refused(400, TOKEN_PASSTHROUGH,
                    DelegatedCredential.DVARA_CREDENTIAL.equals(reason)
                            ? "The delegated token must not be a DVARA API key or personal access token; "
                                    + "it would be passed through to the upstream server"
                            : "The delegated token must not be the credential presented to the gateway; "
                                    + "it would be passed through to the upstream server", null, null));
        }

        // The user the caller acts for, read once, for allowed users, narrow scopes and the audit alike.
        caller = authenticator.withDelegatedUser(caller, request.getDelegatedToken());
        if ("tools/call".equals(request.getOperation())) {
            var toolRefusal = authenticator.authorizeTool(caller, request.getServerId(), request.getToolName());
            if (toolRefusal.isPresent()) {
                log.warn("MCP tool scope refusal: method={} server={} tool={} trace_id={}", caller.method().value(),
                        request.getServerId(), request.getToolName(), request.getTraceId());
                authenticator.recordScopeRefusal(caller, request.getOperation(), request.getToolName(),
                        toolRefusal.get().requiredScope(), "chain", request.getTraceId());
                return errorResponse(toolRefusal.get());
            }
        }

        request.setWorkspaceId(caller.workspaceId());
        request.setUserId(caller.principal());
        request.setCallingAgent(caller.agentId());
        request.setRuntimeCatalogueDiscovery(caller.runtimeCatalogueDiscovery());
        var user = caller.delegatedUser();
        if (user != null) {
            // The person the call is made for is its user; the credential stays named beside it.
            request.setUserId(user.subject());
            request.setCallerPrincipal(caller.principal());
            request.setDelegatedUserId(user.subject());
            request.setDelegatedUserEmail(user.email());
            request.setDelegatedUserGroups(user.groups().isEmpty() ? null : user.groups());
            request.setDelegatedUserIssuer(user.issuer());
            request.setDelegatedUserScopes(user.scopes().isEmpty() ? null : user.scopes());
        }
        // The id, so everything downstream of authentication can name the key without holding it.
        request.setApiKeyId(caller.apiKeyId());
        request.setAuthMethod(caller.method().value());
        request.setAuthIssuer(caller.issuer());
        request.setAuthScopes(caller.scopes().isEmpty() ? null : caller.scopes());
        // Who the verified user token names, and its groups, for policy. A service or API-key caller may
        // carry that verified token in X-Dvara-Delegated-Authorization; in that case policy must see the delegated
        // person just as allowed-users and audit do. Using the service caller here left context.auth.groups empty and
        // denied legitimate agent calls even though the same request was audited with the person's groups.
        request.setAuthSubject(user != null ? user.subject()
                : caller.method() == McpCaller.Method.OAUTH ? caller.subject() : null);
        java.util.List<String> policyGroups = user != null ? user.groups() : caller.groups();
        request.setAuthGroups(policyGroups.isEmpty() ? null : policyGroups);
        // What an upstream header may be templated from. Claims, never the token.
        request.setCallerClaims(caller.claims().isEmpty() ? null : caller.claims());
        if (caller.client() != null) {
            // The OAuth client, on every call, for audit and for policy.
            request.setClientId(caller.client().clientId());
            request.setClientRegistration(caller.client().registration().value());
            request.setClientDeprecated(caller.client().deprecated());
        }

        return chain.doFilter(request);
    }

    @Override
    public int order() {
        return 100;
    }

    private McpResponse errorResponse(McpAuthOutcome.Refused refused) {
        McpResponse.McpResponseBuilder response = McpResponse.builder()
                .httpStatus(refused.status())
                .body(Map.of("error", Map.of(
                        "message", refused.message(),
                        "type", "mcp_error",
                        "code", refused.code().toLowerCase())))
                .errorCode(refused.code())
                .errorMessage(refused.message());
        authenticator.challenge(refused).ifPresent(value -> response.headers(Map.of("WWW-Authenticate", value)));
        return response.build();
    }
}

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
package com.dvarahq.a2a.core.upstream;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.core.audit.AuditWriter;
import com.dvarahq.core.id.Ids;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aUpstreamOAuthRules;
import com.dvarahq.gateway.core.credential.CredentialReferences;
import com.dvarahq.gateway.core.credential.WorkspaceCredentialResolver;
import com.dvarahq.gateway.core.oauth.UpstreamOAuthTokenClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The peer credential of an A2A agent that obtains it with OAuth 2.0 client credentials, for every place a hop
 * resolves one: the registry filter, the streaming and task services, and the extended Agent Card fetch. And
 * the credential of a hop to a DELEGATED agent ({@link #delegated}): the caller's token exchanged (RFC 8693) or, by
 * explicit choice, passed through.
 *
 * <p>The client secret is resolved like the agent's own credential reference: only a credential the agent's workspace
 * owns. Any failure refuses the hop with {@value #FAILED_CODE} and writes {@value #REFUSED_EVENT}; there is no stored
 * token to fall back to, and the caller's own token is never sent in its place.
 */
public class A2aUpstreamOAuth {

    private static final Logger log = LoggerFactory.getLogger(A2aUpstreamOAuth.class);

    /** The error code of a hop refused because no token could be obtained. */
    public static final String FAILED_CODE = "A2A_UPSTREAM_OAUTH_FAILED";

    /** The audit event of that refusal. Names the reason, never a secret or a token. */
    public static final String REFUSED_EVENT = "A2A_UPSTREAM_OAUTH_REFUSED";

    /** The error code of a hop whose caller token the authorization server refused (403). */
    public static final String EXCHANGE_DENIED_CODE = "A2A_TOKEN_EXCHANGE_DENIED";

    /** The error code of a hop to a DELEGATED agent with neither exchange nor passthrough chosen. */
    public static final String NOT_CHOSEN_CODE = "A2A_AUTH_CONFIG_INVALID";

    /**
     * The error code of a hop to an agent AgentRun runs whose setting names no identity provider, so it would
     * get its credential from the control plane's exchange. The gateway never asks the control plane for a credential.
     */
    public static final String IDENTITY_PROVIDER_REQUIRED_CODE = "A2A_IDENTITY_PROVIDER_REQUIRED";

    /**
     * {@code delegation_mode} of a hop for a caller with only an API key, to an agent AgentRun runs: the gateway
     * signed in at the customer's identity provider as its own client (client credentials) and sent that token. It
     * never acts as a person.
     */
    public static final String GATEWAY_CLIENT = "gateway_client";

    /**
     * How a hop to a DELEGATED agent gets its credential: a token that acts for the caller, or a refusal.
     */
    public sealed interface Delegated permits Credential, Refusal {
    }

    /**
     * The token to send as Bearer.
     *
     * @param mode  {@code exchange} or {@code passthrough}
     * @param audit set when exchanged; never a token
     */
    public record Credential(String token, String mode,
                             com.dvarahq.gateway.core.oauth.TokenExchangeAudit audit) implements Delegated {
        @Override
        public String toString() {
            return "Credential[mode=" + mode + ", audit=" + audit + "]";   // never the token
        }
    }

    /** No credential: the hop is refused with this status and code, and nothing is sent. */
    public record Refusal(int status, String code, String message) implements Delegated {
    }

    /**
     * The credential of a hop to a DELEGATED agent. The caller's {@code X-Dvara-Delegated-Authorization} token is
     * exchanged at the agent's token endpoint (RFC 8693) when the agent says so, or passed through unchanged when the
     * operator chose that explicitly; an agent with neither is refused. A failed exchange refuses the hop (403 when the
     * authorization server refused the caller's token, else 502) and writes {@value #REFUSED_EVENT}; nothing is sent in
     * place of the exchanged token. Every place a hop resolves its credential calls this one method.
     *
     * @param delegated the caller's delegated bearer token, or null
     * @param apiKeyId  the caller's API key id: part of the exchange cache key
     */
    public Delegated delegated(A2aAgent agent, String delegated, String apiKeyId, String traceId) {
        return delegated(agent, delegated, apiKeyId, traceId, null);
    }

    /** The form parameter naming the calling agent the gateway verified, read by the control plane's exchange. */
    public static final String CALLING_AGENT_PARAM = "dvara_calling_agent";

    /** The form parameter naming the calling API key id, read by the control plane's exchange. */
    public static final String CALLING_API_KEY_PARAM = "dvara_calling_api_key";

    /**
     * As {@link #delegated(A2aAgent, String, String, String)}, telling the control plane's exchange which agent and
     * key call, so an agent's allowed {@code agents} and {@code apiKeys} lists count there as on the gateway. Sent only
     * to an exchange for a DVARA agent resource ({@code urn:dvara:a2a:...}), never to another authorization server.
     *
     * @param callingAgent the calling agent the gateway verified (bound key or verified chain); null for none
     */
    public Delegated delegated(A2aAgent agent, String delegated, String apiKeyId, String traceId, String callingAgent) {
        return delegated(agent, delegated, apiKeyId, traceId, callingAgent, false);
    }

    /**
     * As {@link #delegated(A2aAgent, String, String, String, String)}, for a caller that may have signed in at
     * the identity provider. Such a caller's token is sent on unchanged to an agent AgentRun runs (one whose exchange
     * names a DVARA agent resource, {@code urn:dvara:a2a:...}), instead of being swapped at the control plane: the gateway
     * checked it already, and the runtime checks it again (ADR AGENT-RUN-SIGN-IN-IDENTITY-PROVIDER §2.3, §13). 
     * for any other caller of such an agent the credential comes only from the customer's identity provider: with no
     * caller token, the gateway's own client credentials token ({@value #GATEWAY_CLIENT}); with one, the identity
     * provider's exchange. A setting that names no identity provider (the control plane's exchange) is refused with
     * {@value #IDENTITY_PROVIDER_REQUIRED_CODE}, and nothing is sent to the control plane. An exchange at any other
     * authorization server is unchanged.
     *
     * @param callerSignedIn whether {@code delegated} is the caller's own token from the identity provider
     */
    public Delegated delegated(A2aAgent agent, String delegated, String apiKeyId, String traceId, String callingAgent,
                               boolean callerSignedIn) {
        String choice = A2aUpstreamOAuthRules.delegationProblem(agent);
        if (choice != null) {
            log.warn("A2A delegated agent refused: no delegation chosen: agentId={} trace_id={}", agent.getAgentId(),
                    traceId);
            return new Refusal(502, NOT_CHOSEN_CODE, "A2A agent '" + agent.getAgentId() + "' cannot be called: "
                    + choice);
        }
        if (agent.usesTokenExchange() && isDvaraAgentResource(agent) && !callerSignedIn) {
            // An agent AgentRun runs, for a caller that did not sign in at the identity provider: the
            // credential comes only from the customer's identity provider, never from the control plane's exchange.
            if (agent.getUpstreamOAuth().getIdentityProvider() == null) {
                Refused refused = new Refused("identity_provider_not_set", "A2A agent '" + agent.getAgentId()
                        + "' gets its credential from the control plane's exchange, which the gateway does not call. Name the "
                        + "customer's identity provider in the agent's upstream OAuth setting (identityProvider).");
                log.warn("A2A hop refused: no identity provider set: agentId={} trace_id={}", agent.getAgentId(),
                        traceId);
                record(agent, refused, traceId, com.dvarahq.gateway.core.oauth.TokenExchangeAudit
                        .fingerprint(delegated), null, null);
                return new Refusal(502, IDENTITY_PROVIDER_REQUIRED_CODE, refused.message());
            }
            if (delegated == null || delegated.isBlank()) {
                return asGateway(agent, traceId);
            }
        }
        if (delegated == null || delegated.isBlank()) {
            if (agent.usesTokenExchange()) {
                record(agent, new Refused("exchange_subject_token_missing", "no caller token"), traceId, null);
            }
            return new Refusal(401, "A2A_DELEGATED_TOKEN_REQUIRED", "Agent '" + agent.getAgentId()
                    + "' uses delegated auth; supply the X-Dvara-Delegated-Authorization header with the upstream token");
        }
        if (!agent.usesTokenExchange() || (callerSignedIn && isDvaraAgentResource(agent))) {
            return new Credential(delegated, com.dvarahq.gateway.core.oauth.TokenExchangeAudit.PASSTHROUGH, null);
        }
        String subjectFingerprint = com.dvarahq.gateway.core.oauth.TokenExchangeAudit.fingerprint(delegated);
        String secret = agent.getUpstreamOAuth().getClientSecretRef() != null ? secret(agent) : null;
        Refused refused = null;
        String providerError = null;
        List<String> problems = A2aUpstreamOAuthRules.problems(agent, true);
        if (!problems.isEmpty()) {
            refused = new Refused("exchange_invalid_settings", "The token exchange settings of A2A agent '"
                    + agent.getAgentId() + "' are not valid: " + String.join(" ", problems));
        } else if (client == null) {
            refused = new Refused("exchange_unavailable", "A2A agent '" + agent.getAgentId()
                    + "' exchanges the caller's token, and this gateway cannot obtain tokens");
        } else if (secret == null || secret.isBlank()) {
            refused = new Refused("exchange_client_secret_unresolved", "The OAuth client secret of A2A agent '"
                    + agent.getAgentId() + "' could not be resolved");
        } else {
            var outcome = client.exchange(owner(agent), agent.getUpstreamOAuth(), secret, delegated,
                    apiKeyId == null ? "" : "key:" + apiKeyId, callerForm(agent, apiKeyId, callingAgent));
            if (outcome instanceof UpstreamOAuthTokenClient.Exchanged ex) {
                return new Credential(ex.accessToken(), com.dvarahq.gateway.core.oauth.TokenExchangeAudit.EXCHANGE,
                        ex.audit());
            }
            var failure = (UpstreamOAuthTokenClient.Failure) outcome;
            providerError = UpstreamOAuthTokenClient.providerError(failure);
            refused = new Refused("exchange_" + failure.reason(), "No exchanged token for A2A agent '"
                    + agent.getAgentId() + "': " + failure.message());
        }
        log.warn("A2A token exchange refused: agentId={} reason={} subject_token_fingerprint={} trace_id={}",
                agent.getAgentId(), refused.reason(), subjectFingerprint, traceId);
        record(agent, refused, traceId, subjectFingerprint, null, providerError);
        boolean denied = "exchange_invalid_grant".equals(refused.reason());
        return new Refusal(denied ? 403 : 502, denied ? EXCHANGE_DENIED_CODE : FAILED_CODE, refused.message());
    }

    /**
     * The credential of a hop for a caller with only an API key, to an agent AgentRun runs: a token the
     * customer's identity provider issues to the gateway's own client (client credentials), for the agent's audience.
     * It names the gateway, never a person. The setting's token URL, client, secret, scopes, audience and resource are
     * used; for Entra only the scopes, as its on-behalf-of flow does. A failure refuses the hop with {@value #FAILED_CODE}
     * (502) and writes {@value #REFUSED_EVENT} with the identity provider's error code.
     */
    private Delegated asGateway(A2aAgent agent, String traceId) {
        String secret = agent.getUpstreamOAuth().getClientSecretRef() != null ? secret(agent) : null;
        Refused refused;
        String providerError = null;
        List<String> problems = A2aUpstreamOAuthRules.problems(agent, true);
        if (!problems.isEmpty()) {
            refused = new Refused("gateway_client_invalid_settings", "The OAuth settings of A2A agent '"
                    + agent.getAgentId() + "' are not valid: " + String.join(" ", problems));
        } else if (client == null) {
            refused = new Refused("gateway_client_unavailable", "A2A agent '" + agent.getAgentId()
                    + "' needs a token from the identity provider, and this gateway cannot obtain tokens");
        } else if (secret == null || secret.isBlank()) {
            refused = new Refused("gateway_client_secret_unresolved", "The OAuth client secret of A2A agent '"
                    + agent.getAgentId() + "' could not be resolved");
        } else {
            var outcome = client.token(owner(agent) + "\u0000gateway", gatewayClientSetting(agent.getUpstreamOAuth()),
                    secret);
            if (outcome instanceof UpstreamOAuthTokenClient.Token token) {
                return new Credential(token.accessToken(), GATEWAY_CLIENT, null);
            }
            var failure = (UpstreamOAuthTokenClient.Failure) outcome;
            providerError = UpstreamOAuthTokenClient.providerError(failure);
            refused = new Refused("gateway_client_" + failure.reason(), "No token from the identity provider for A2A "
                    + "agent '" + agent.getAgentId() + "': " + failure.message());
        }
        log.warn("A2A gateway client token refused: agentId={} reason={} provider_error={} trace_id={}",
                agent.getAgentId(), refused.reason(), providerError, traceId);
        record(agent, refused, traceId, null, GATEWAY_CLIENT, providerError);
        return new Refusal(502, FAILED_CODE, refused.message());
    }

    /**
     * The client credentials request made from an agent's token exchange setting: the same identity provider,
     * client and secret, and what the agent's audience is named by. Entra names it by scope alone.
     */
    static com.dvarahq.gateway.core.oauth.UpstreamOAuth gatewayClientSetting(
            com.dvarahq.gateway.core.oauth.UpstreamOAuth exchange) {
        boolean entra = exchange.getIdentityProvider() != null && exchange.getIdentityProvider().usesOnBehalfOf();
        return com.dvarahq.gateway.core.oauth.UpstreamOAuth.builder()
                .grant(com.dvarahq.gateway.core.oauth.UpstreamOAuth.CLIENT_CREDENTIALS)
                .tokenUrl(exchange.getTokenUrl()).clientId(exchange.getClientId())
                .clientSecretRef(exchange.getClientSecretRef()).clientAuth(exchange.getClientAuth())
                .scopes(exchange.getScopes())
                .audience(entra ? null : exchange.getAudience())
                .resource(entra ? null : exchange.getResource())
                .build();
    }

    /** The outcome of {@link #obtain}. */
    public sealed interface Outcome permits Obtained, Refused {
    }

    /** A token to send as {@code Authorization: Bearer}. */
    public record Obtained(String token, boolean cached) implements Outcome {
        @Override
        public String toString() {
            return "Obtained[cached=" + cached + "]";   // never the token
        }
    }

    /** No token; the hop is refused with {@link #FAILED_CODE} (502). */
    public record Refused(String reason, String message) implements Outcome {
    }

    private final UpstreamOAuthTokenClient client;
    private final SecretProvider secretProvider;
    private final WorkspaceCredentialResolver ownedCredentials;
    private final AuditWriter auditWriter;

    /**
     * @param client           null refuses every OAuth agent's hop
     * @param ownedCredentials null resolves nothing for a workspace-owned agent
     * @param auditWriter      null records nothing; the refusal does not depend on it
     */
    public A2aUpstreamOAuth(UpstreamOAuthTokenClient client, SecretProvider secretProvider,
                            WorkspaceCredentialResolver ownedCredentials, AuditWriter auditWriter) {
        this.client = client;
        this.secretProvider = secretProvider;
        this.ownedCredentials = ownedCredentials;
        this.auditWriter = auditWriter;
    }

    /**
     * The token for a hop to {@code agent}, from the pod's memory or the peer's token endpoint.
     *
     * @param traceId the hop's trace id for the record, or null
     */
    public Outcome obtain(A2aAgent agent, String traceId) {
        if (agent.getUpstreamOAuth() != null && agent.getUpstreamOAuth().isAuthorizationCode()) {
            return authorizationCode(agent, traceId);
        }
        String secret = agent.getUpstreamOAuth() != null && agent.getUpstreamOAuth().getClientSecretRef() != null
                ? secret(agent) : null;
        Refused refused = refusal(agent, secret);
        if (refused == null) {
            var outcome = client.token(owner(agent), agent.getUpstreamOAuth(), secret);
            if (outcome instanceof UpstreamOAuthTokenClient.Token token) {
                return new Obtained(token.accessToken(), token.cached());
            }
            var failure = (UpstreamOAuthTokenClient.Failure) outcome;
            refused = new Refused("oauth_" + failure.reason(), "No OAuth token for A2A agent '" + agent.getAgentId()
                    + "': " + failure.message());
        }
        log.warn("A2A upstream OAuth refused: agentId={} reason={} trace_id={}", agent.getAgentId(),
                refused.reason(), traceId);
        record(agent, refused, traceId, null);
        return refused;
    }

    /**
     * The access of an agent connected with the authorization code grant: the control plane holds and renews the grant
     * and gives the access; this pod keeps it in memory. Only a gateway with that channel accepts the grant. A failure
     * refuses the hop with {@value #FAILED_CODE} and writes {@value #REFUSED_EVENT}; nothing is sent instead.
     */
    private Outcome authorizationCode(A2aAgent agent, String traceId) {
        boolean available = client != null && client.authorizationCodeAvailable();
        List<String> problems = A2aUpstreamOAuthRules.problems(agent, true, available);
        Refused refused = null;
        if (!problems.isEmpty()) {
            refused = new Refused("oauth_invalid_settings", "The OAuth settings of A2A agent '" + agent.getAgentId()
                    + "' are not valid: " + String.join(" ", problems));
        } else {
            var outcome = client.authorizationCode(owner(agent), agent.getWorkspaceId(), agent.getUpstreamOAuth());
            if (outcome instanceof UpstreamOAuthTokenClient.Token token) {
                return new Obtained(token.accessToken(), token.cached());
            }
            var failure = (UpstreamOAuthTokenClient.Failure) outcome;
            refused = new Refused("oauth_" + failure.reason(), "No access for A2A agent '" + agent.getAgentId()
                    + "': " + failure.message());
        }
        log.warn("A2A upstream OAuth refused: agentId={} reason={} trace_id={}", agent.getAgentId(),
                refused.reason(), traceId);
        record(agent, refused, traceId, null);
        return refused;
    }

    private Refused refusal(A2aAgent agent, String secret) {
        List<String> problems = A2aUpstreamOAuthRules.problems(agent, true);
        if (!problems.isEmpty()) {
            return new Refused("oauth_invalid_settings", "The OAuth settings of A2A agent '" + agent.getAgentId()
                    + "' are not valid: " + String.join(" ", problems));
        }
        if (client == null) {
            return new Refused("oauth_unavailable", "A2A agent '" + agent.getAgentId()
                    + "' uses OAuth, and this gateway cannot obtain tokens");
        }
        if (secret == null || secret.isBlank()) {
            return new Refused("oauth_client_secret_unresolved", "The OAuth client secret of A2A agent '"
                    + agent.getAgentId() + "' could not be resolved");
        }
        return null;
    }

    private String secret(A2aAgent agent) {
        // A granted entry exchanges as the owner's agent does, with the client secret the owner workspace
        // holds; the control plane's exchange then checks that a grant lets the caller's workspace use the agent.
        String owner = agent.getGrantedFrom() != null && agent.usesTokenExchange()
                ? agent.getGrantedFrom().ownerWorkspaceId() : agent.getWorkspaceId();
        try {
            return CredentialReferences.resolve(owner,
                    agent.getUpstreamOAuth().getClientSecretRef().trim(), secretProvider, ownedCredentials)
                    .orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void record(A2aAgent agent, Refused refused, String traceId, String subjectFingerprint) {
        record(agent, refused, traceId, subjectFingerprint, null, null);
    }

    /**
     * @param mode          {@value #GATEWAY_CLIENT} for the gateway's own client credentials; null otherwise
     * @param providerError the identity provider's OAuth error code, or null
     */
    private void record(A2aAgent agent, Refused refused, String traceId, String subjectFingerprint, String mode,
                        String providerError) {
        if (auditWriter == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("agent_id", agent.getAgentId());
            payload.put("auth_scheme", agent.getAuthScheme() == null ? null : agent.getAuthScheme().name());
            if (GATEWAY_CLIENT.equals(mode)) {
                // The gateway, signed in as its own client at the identity provider, for no person
                payload.put("auth_mode", "delegated");
                payload.put("delegation_mode", GATEWAY_CLIENT);
                payload.put("credential_source", "oauth_client_credentials");
                payload.put("actor", agent.getUpstreamOAuth().getClientId());
                payload.put("identity_provider", agent.getUpstreamOAuth().getIdentityProvider().name());
                if (agent.getUpstreamOAuth().getAudience() != null) {
                    payload.put("audience", agent.getUpstreamOAuth().getAudience());
                }
            } else if (agent.usesTokenExchange()) {
                // Who was to act for whom, toward which peer; the caller's token by fingerprint only
                payload.put("auth_mode", "delegated");
                payload.put("delegation_mode", com.dvarahq.gateway.core.oauth.TokenExchangeAudit.EXCHANGE);
                payload.put("credential_source", "oauth_token_exchange");
                payload.put("actor", agent.getUpstreamOAuth().getClientId());
                if (agent.getUpstreamOAuth().getAudience() != null) {
                    payload.put("audience", agent.getUpstreamOAuth().getAudience());
                }
                if (agent.getUpstreamOAuth().getResource() != null) {
                    payload.put("resource", agent.getUpstreamOAuth().getResource());
                }
                if (subjectFingerprint != null) {
                    payload.put("subject_token_fingerprint", subjectFingerprint);
                }
            } else if (agent.getUpstreamOAuth() != null && agent.getUpstreamOAuth().isAuthorizationCode()) {
                // The access the control plane gives for a connected agent; the connection by name, never a grant
                payload.put("credential_source", "oauth_authorization_code");
                payload.put("connection_ref", agent.getUpstreamOAuth().getRefreshTokenRef());
            } else {
                payload.put("credential_source", "oauth_client_credentials");
            }
            payload.put("reason", refused.reason());
            if (providerError != null) {
                payload.put("provider_error", providerError);   // The token endpoint's own error code
            }
            payload.put("policy_decision", "DENY");
            payload.put("trace_id", traceId);
            auditWriter.write(new AuditEvent(Ids.newId(), Instant.now(), agent.getWorkspaceId(), REFUSED_EVENT,
                    payload));
        } catch (Exception e) {
            log.warn("Failed to write {} audit event: {}", REFUSED_EVENT, e.getMessage());
        }
    }

    /** The wired instance, or one with no token client (which refuses every exchange and OAuth hop). */
    public static A2aUpstreamOAuth orUnwired(A2aUpstreamOAuth wired, SecretProvider secretProvider,
                                             WorkspaceCredentialResolver ownedCredentials) {
        return wired != null ? wired : new A2aUpstreamOAuth(null, secretProvider, ownedCredentials, null);
    }

    /** Sets a delegated hop's credential and what it is recorded as. */
    public static void apply(com.dvarahq.gateway.core.a2a.A2aRequest request, Credential credential) {
        request.setResolvedCredential(credential.token());
        request.setDelegationMode(credential.mode());
        request.setTokenExchange(credential.audit());
    }

    /** The resource prefix of an exchange for a DVARA agent, the one the control plane's exchange serves. */
    static final String DVARA_AGENT_RESOURCE_PREFIX = "urn:dvara:a2a:";

    /** Whether {@code agent}'s exchange is for a DVARA agent resource, so at the control plane. */
    /**
     * Whether a DELEGATED hop to {@code agent} goes with no exchanged or passed-through token: the hop carries the
     * calling runtime's verified agent-call field, and the agent is one AgentRun runs (a DVARA agent resource). The field
     * names the person instead, and nothing is swapped at the control plane (ADR AGENT-RUN-SIGN-IN-IDENTITY-PROVIDER,
     * decision 4). Any other DELEGATED agent still needs the caller's token.
     */
    public static boolean carriedByAgentCall(A2aAgent agent, com.dvarahq.gateway.core.a2a.A2aRequest request) {
        return request.getAgentCall() != null && isDvaraAgentResource(agent);
    }

    static boolean isDvaraAgentResource(A2aAgent agent) {
        String resource = agent.getUpstreamOAuth() == null ? null : agent.getUpstreamOAuth().getResource();
        return resource != null && resource.trim().startsWith(DVARA_AGENT_RESOURCE_PREFIX);
    }

    /** The calling agent and key, for a DVARA agent resource only. */
    static Map<String, String> callerForm(A2aAgent agent, String apiKeyId, String callingAgent) {
        if (!isDvaraAgentResource(agent)) {
            return Map.of();
        }
        Map<String, String> form = new LinkedHashMap<>();
        if (callingAgent != null && !callingAgent.isBlank()) {
            form.put(CALLING_AGENT_PARAM, callingAgent);
        }
        if (apiKeyId != null && !apiKeyId.isBlank()) {
            form.put(CALLING_API_KEY_PARAM, apiKeyId);
        }
        return form;
    }

    /** The token client's owner key: the workspace and the agent's record, so no two agents share a token. */
    static String owner(A2aAgent agent) {
        return "a2a\u0000" + (agent.getWorkspaceId() == null ? "" : agent.getWorkspaceId()) + "\u0000"
                + (agent.getId() != null ? agent.getId() : agent.getAgentId());
    }
}

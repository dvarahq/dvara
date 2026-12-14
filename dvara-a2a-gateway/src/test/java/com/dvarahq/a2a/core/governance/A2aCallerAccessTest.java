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
package com.dvarahq.a2a.core.governance;

import com.dvarahq.core.audit.AuditEvent;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.auth.UserTokenVerifier;
import com.dvarahq.gateway.core.registry.AllowedCallers;
import com.dvarahq.a2a.core.filter.A2aCallerAccessFilter;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The allowed users check every A2A doorway runs. Allowed by group, by user, by agent and by key; an
 * empty list changes nothing; a caller on no list, and a caller whose user token is missing or does not verify, are
 * refused with A2A_CALLER_NOT_ALLOWED and its event. The verified user is stamped for policy either way.
 */
class A2aCallerAccessTest {

    private static final String PRIYA = "token-priya";
    private static final String FORGED = "token-forged";
    private static final String OTHER_APP = "token-other-app";
    private static final String OTHER_WORKSPACE = "token-other-workspace";

    private final List<AuditEvent> events = new ArrayList<>();
    private final A2aAuditWriter audit = events::add;
    private final UserTokenVerifier verifier = token -> PRIYA.equals(token)
            ? new UserTokenVerifier.Verified(new UserTokenVerifier.VerifiedUser("http://localhost:8000", "u-priya",
                    "priya@bank.example", List.of("lending-officers"), "ws", List.of("ws")))
            : OTHER_APP.equals(token) ? new UserTokenVerifier.WrongAudience("http://localhost:8000", "aud is mcp")
            : OTHER_WORKSPACE.equals(token)
                    ? new UserTokenVerifier.Verified(new UserTokenVerifier.VerifiedUser("http://localhost:8000",
                            "u-x", "x@bank.example", List.of("lending-officers"), "ws-other", List.of("ws-other")))
                    : new UserTokenVerifier.NoUser("not trusted");
    private final A2aCallerAccess access = new A2aCallerAccess(verifier, audit);

    @Test
    void allowedByGroupUserAgentAndKey() {
        assertThat(access.admit(hop(PRIYA, null, "k-app"), agent(lists(List.of("lending-officers"), null, null,
                null)))).isEmpty();
        assertThat(access.admit(hop(PRIYA, null, "k-app"), agent(lists(null, List.of("PRIYA@bank.example"), null,
                null)))).isEmpty();
        assertThat(access.admit(hop(null, "loan-onboarding", "k-agent"), agent(lists(null, null,
                List.of("loan-onboarding"), null)))).isEmpty();
        assertThat(access.admit(hop(null, null, "k-app"), agent(lists(null, null, null, List.of("k-app")))))
                .isEmpty();
        assertThat(events).isEmpty();
    }

    @Test
    void refusedByGroupUserAndAgent_withTheEvent() {
        var refused = access.admit(hop(PRIYA, "other-agent", "k-app"), agent(lists(List.of("tellers"),
                List.of("meena@bank.example"), List.of("loan-onboarding"), List.of("k-other"))));

        assertThat(refused).isPresent();
        assertThat(refused.get().getHttpStatus()).isEqualTo(403);
        assertThat(refused.get().getErrorCode()).isEqualTo("A2A_CALLER_NOT_ALLOWED");
        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.eventType()).isEqualTo("A2A_CALLER_NOT_ALLOWED");
            assertThat(e.payload()).containsEntry("target_agent_id", "fraud-check")
                    .containsEntry("auth_sub", "u-priya").containsEntry("source_agent_id", "other-agent")
                    .containsEntry("user_token_verified", true);
            assertThat(e.payload().toString()).doesNotContain(PRIYA);
        });
    }

    @Test
    void noOrUnverifiedUserTokenWithAUserListIsRefused() {
        AllowedCallers byGroup = lists(List.of("lending-officers"), List.of("priya@bank.example"), null, null);
        assertThat(access.admit(hop(null, null, "k-app"), agent(byGroup))).isPresent();
        A2aRequest forged = hop(FORGED, null, "k-app");
        assertThat(access.admit(forged, agent(byGroup))).isPresent();
        assertThat(forged.getAuthSubject()).isNull();
        assertThat(events).hasSize(2).allSatisfy(e ->
                assertThat(e.payload()).containsEntry("user_token_verified", false));
    }

    /**
     * A user token for another workspace is refused even with no list; one issued for another app is refused
     * where the user is needed (a users or groups list), and gives no user elsewhere.
     */
    @Test
    void aTokenForAnotherWorkspaceOrAnotherAppIsRefused() {
        var wrongWorkspace = access.admit(hop(OTHER_WORKSPACE, null, "k-app"), agent(null));
        assertThat(wrongWorkspace).isPresent();
        assertThat(wrongWorkspace.get().getErrorCode()).isEqualTo("USER_TOKEN_WRONG_WORKSPACE");
        assertThat(wrongWorkspace.get().getHttpStatus()).isEqualTo(403);

        var wrongApp = access.admit(hop(OTHER_APP, null, "k-app"),
                agent(lists(List.of("lending-officers"), null, null, null)));
        assertThat(wrongApp).isPresent();
        assertThat(wrongApp.get().getErrorCode()).isEqualTo("USER_TOKEN_WRONG_AUDIENCE");
        assertThat(wrongApp.get().getHttpStatus()).isEqualTo(401);
        assertThat(events).extracting(AuditEvent::eventType)
                .containsExactly("USER_TOKEN_WRONG_WORKSPACE", "USER_TOKEN_WRONG_AUDIENCE");

        A2aRequest passthrough = hop(OTHER_APP, null, "k-app");
        assertThat(access.admit(passthrough, agent(null))).as("no list: the token may be meant for the peer").isEmpty();
        assertThat(passthrough.getAuthSubject()).isNull();
        assertThat(access.admit(hop(OTHER_APP, null, "k-app"), agent(lists(null, null, null, List.of("k-app")))))
                .as("a keys-only list does not need the user").isEmpty();
    }

    @Test
    void anEmptyListChangesNothing_butTheUserIsStampedForPolicy() {
        A2aRequest hop = hop(PRIYA, null, "k-app");
        assertThat(access.admit(hop, agent(null))).isEmpty();
        assertThat(access.admit(hop(null, null, null), agent(AllowedCallers.NONE))).isEmpty();
        assertThat(hop.getAuthSubject()).isEqualTo("u-priya");
        assertThat(hop.getAuthGroups()).containsExactly("lending-officers");
        assertThat(hop.getAuthEmail()).isEqualTo("priya@bank.example");
        assertThat(events).isEmpty();
    }

    @Test
    void theFilterRefusesBeforeTheRestOfTheChain() {
        A2aRequest hop = hop(null, null, "k-app");
        hop.setResolvedAgent(agent(lists(null, null, null, List.of("k-other"))));
        var filter = new A2aCallerAccessFilter(access);
        boolean[] reached = {false};
        var response = filter.filter(hop, r -> {
            reached[0] = true;
            return null;
        });
        assertThat(reached[0]).isFalse();
        assertThat(response.getErrorCode()).isEqualTo("A2A_CALLER_NOT_ALLOWED");
        assertThat(filter.order()).isGreaterThan(430).isLessThan(450);
        // The credential (a token exchange among them) is resolved only after the caller check
        assertThat(new com.dvarahq.a2a.core.filter.A2aCredentialFilter(null).order()).isGreaterThan(filter.order())
                .isLessThan(450);
    }

    /** A hop made by an agent with its own key, carrying a chain that records Priya and her groups. */
    private static A2aRequest agentHopFor(String boundAgent, List<String> recordedGroups) {
        A2aRequest hop = hop(null, null, "k-agent");
        hop.setBoundAgentId(boundAgent);
        if (recordedGroups != null) {
            hop.setDelegation(com.dvarahq.gateway.core.a2a.A2aDelegationChain.root("ws", "s1",
                    com.dvarahq.gateway.core.a2a.A2aDelegationChain.Hop.of("loan-onboarding", null), 0L, 3600L,
                    com.dvarahq.gateway.core.a2a.A2aDelegationChain.Caller.of("u-priya", "http://localhost:8000",
                            recordedGroups)));
        }
        return hop;
    }

    /** BR-001 — the run's recorded caller narrows a hop the agent alone may make; it never widens one. */
    @Test
    void theRecordedCallerOnlyNarrowsAnAgentsHop() {
        AllowedCallers agentOrLending = lists(List.of("lending-officers"), null, List.of("loan-onboarding"), null);

        assertThat(access.admit(agentHopFor("loan-onboarding", List.of("lending-officers")), agent(agentOrLending)))
                .as("agent and recorded caller both allowed").isEmpty();
        assertThat(access.admit(agentHopFor("loan-onboarding", null), agent(agentOrLending)))
                .as("A1: no chain, the agent's rights alone").isEmpty();
        assertThat(events).isEmpty();

        var refused = access.admit(agentHopFor("loan-onboarding", List.of("tellers")), agent(agentOrLending));
        assertThat(refused).isPresent();
        assertThat(refused.get().getErrorCode()).isEqualTo(A2aCallerAccess.CALLER_CODE);
        assertThat(events).singleElement().satisfies(e -> assertThat(e.payload())
                .containsEntry("acting_agent_id", "loan-onboarding").containsEntry("on_behalf_of", "u-priya")
                .containsEntry("policy_decision", "DENY"));

        AllowedCallers lendingOnly = lists(List.of("lending-officers"), null, null, null);
        assertThat(access.admit(agentHopFor("loan-onboarding", List.of("lending-officers")), agent(lendingOnly)))
                .as("the recorded groups never admit an agent its own rights refuse").isPresent();
    }

    /** A chain the key is not bound to never stands for its caller; an unrestricted target is unchanged. */
    @Test
    void anUnboundKeysChainAndAnOpenTargetAreUnchanged() {
        AllowedCallers byKey = lists(null, null, null, List.of("k-agent"));
        assertThat(access.admit(agentHopFor(null, List.of("tellers")), agent(byKey))).isEmpty();
        assertThat(access.admit(agentHopFor("loan-onboarding", List.of("tellers")), agent(AllowedCallers.NONE)))
                .isEmpty();
    }

    private static AllowedCallers lists(List<String> g, List<String> u, List<String> a, List<String> k) {
        return new AllowedCallers(g, u, a, k);
    }

    private static A2aAgent agent(AllowedCallers allowed) {
        return A2aAgent.builder().id("a1").agentId("fraud-check").workspaceId("ws").allowedUsers(allowed).build();
    }

    private static A2aRequest hop(String userToken, String sourceAgent, String apiKeyId) {
        return A2aRequest.builder().workspaceId("ws").targetAgentId("fraud-check").operation("message/send")
                .delegatedToken(userToken).sourceAgentId(sourceAgent).apiKeyId(apiKeyId).build();
    }
}

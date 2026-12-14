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
package com.dvarahq.a2a.core.delegation;

import com.dvarahq.a2a.core.chain.DefaultA2aFilterChain;
import com.dvarahq.a2a.core.filter.A2aDelegationChainFilter;
import com.dvarahq.a2a.core.filter.A2aDelegationFilter;
import com.dvarahq.a2a.core.filter.A2aSessionHopBudgetFilter;
import com.dvarahq.a2a.core.A2aErrors;
import com.dvarahq.gateway.core.a2a.A2aAuditWriter;
import com.dvarahq.gateway.core.a2a.A2aDelegationChain;
import com.dvarahq.gateway.core.a2a.A2aDelegationSettings;
import com.dvarahq.gateway.core.a2a.A2aFilter;
import com.dvarahq.gateway.core.a2a.A2aFilterChain;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aResponse;
import com.dvarahq.gateway.core.session.InMemorySessionHopBudgetStore;
import com.dvarahq.gateway.core.session.SessionHopBudgetStore;
import com.dvarahq.gateway.core.tier.GovernedCallAdmission;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * An optional safety budget on the hops one session forwards, counted apart from billing. Through the real
 * chain (415), guard (520) and budget (560) filters, with a terminal that reaches the peer as the connector does.
 */
class SessionHopBudgetTest {

    private static final String WS = "acme-travel";

    private final A2aDelegationSigner signer =
            A2aDelegationSigner.fromSecrets("delegation-key-for-tests-0123456789abcdef", null);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private A2aDelegationProperties properties;
    private A2aDelegation delegation;
    private SessionHopBudgetStore store = new InMemorySessionHopBudgetStore();
    /** What the peer answers; null reaches it and answers 200. */
    private A2aResponse later;

    @BeforeEach
    void setUp() {
        properties = new A2aDelegationProperties();
        delegation = new A2aDelegation(signer, properties, mock(A2aAuditWriter.class));
        delegation.setMeterRegistry(registry);
        // Reads the current store, so a test can swap it.
        delegation.setHopBudgetStore(new SessionHopBudgetStore() {
            @Override
            public Reservation reserve(String key, long limit) {
                return store.reserve(key, limit);
            }

            @Override
            public void release(String key) {
                store.release(key);
            }
        });
    }

    private void workspace(String... pairs) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            metadata.put(pairs[i], pairs[i + 1]);
        }
        delegation.setWorkspaceSettings(ws -> A2aDelegationSettings.over(metadata, properties.defaults()));
    }

    private static A2aRequest hop(String session, String target) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("parts", List.of(Map.of("kind", "text", "text", "work")));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("message", message);
        return A2aRequest.builder().workspaceId(WS).apiKeyId("k-app").sessionId(session).traceId("tr")
                .targetAgentId(target).skill("s").operation("message/send").params(params).build();
    }

    private A2aResponse send(A2aRequest request) {
        List<A2aFilter> filters = new ArrayList<>(List.of(new A2aDelegationChainFilter(delegation),
                new A2aDelegationFilter(delegation), new A2aSessionHopBudgetFilter(delegation)));
        filters.add(new A2aFilter() {
            @Override
            public A2aResponse filter(A2aRequest r, A2aFilterChain c) {
                if (later != null) {
                    return later;   // refused after the budget, before the peer (approval denied, say)
                }
                GovernedCallAdmission.reached();
                return A2aResponse.builder().httpStatus(200).build();
            }

            @Override
            public int order() {
                return 1000;
            }
        });
        return new DefaultA2aFilterChain(filters).doFilter(request);
    }

    private List<String> outcomes(String session, int hops) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < hops; i++) {
            A2aResponse r = send(hop(session, "agent-" + i));
            out.add(r.getErrorCode() != null ? r.getErrorCode() : String.valueOf(r.getHttpStatus()));
        }
        return out;
    }

    @Test
    void offByDefault() {
        workspace();
        assertThat(outcomes("s-default", 300)).containsOnly("200");
    }

    @Test
    void aSetBudgetRefusesTheHopPastIt_withAStableCode() {
        workspace("a2a.delegation.max-hops-per-session", "3");
        assertThat(outcomes("s-3", 5)).containsExactly("200", "200", "200",
                "A2A_DELEGATION_HOP_BUDGET_EXCEEDED", "A2A_DELEGATION_HOP_BUDGET_EXCEEDED");
        A2aResponse refused = send(hop("s-3", "x"));
        assertThat(refused.getHttpStatus()).isEqualTo(409);
        assertThat(outcomes("another-session", 1)).as("per session").containsExactly("200");
    }

    @Test
    void aHopRefusedAfterTheBudgetGivesItsPlaceBack() {
        workspace("a2a.delegation.max-hops-per-session", "2");
        later = A2aErrors.error(403, "A2A_APPROVAL_DENIED", "denied");
        assertThat(outcomes("s-back", 3)).containsOnly("A2A_APPROVAL_DENIED");
        later = null;
        assertThat(outcomes("s-back", 3)).as("none of the refused hops counted")
                .containsExactly("200", "200", "A2A_DELEGATION_HOP_BUDGET_EXCEEDED");
    }

    @Test
    void aHopThatThrowsAfterTheBudgetGivesItsPlaceBack() {
        workspace("a2a.delegation.max-hops-per-session", "1");
        A2aFilter throwing = new A2aFilter() {
            @Override
            public A2aResponse filter(A2aRequest r, A2aFilterChain c) {
                throw new IllegalStateException("session killed while it waited");
            }

            @Override
            public int order() {
                return 600;
            }
        };
        List<A2aFilter> filters = List.of(new A2aDelegationChainFilter(delegation), new A2aDelegationFilter(delegation),
                new A2aSessionHopBudgetFilter(delegation), throwing);
        try {
            new DefaultA2aFilterChain(filters).doFilter(hop("s-throw", "a"));
        } catch (IllegalStateException expected) {
            // the refusal
        }
        assertThat(outcomes("s-throw", 1)).containsExactly("200");
    }

    @Test
    void theMonthlyCapStillSeesTheHopReachItsPeer() {
        workspace("a2a.delegation.max-hops-per-session", "5");
        AtomicBoolean counted = new AtomicBoolean();
        GovernedCallAdmission.run(() -> send(hop("s-cap", "a")), () -> counted.set(true));
        assertThat(counted).as("the cap's scope, around the budget's, is told the hop was reached").isTrue();
    }

    @Test
    void observeModeRecordsTheWouldRefuseAndLetsTheHopThrough() {
        workspace("a2a.delegation.max-hops-per-session", "1", "a2a.delegation.mode", "observe");
        send(hop("s-observe", "a"));
        A2aRequest second = hop("s-observe", "b");
        assertThat(send(second).getHttpStatus()).isEqualTo(200);
        assertThat(second.getDelegationWouldRefuse()).isEqualTo("hop_budget_exceeded");
    }

    @Test
    void theHardenedPresetHasABudgetOfItsOwn_andAWorkspacesOwnWins() {
        workspace("a2a.delegation.preset", "hardened");
        assertThat(delegation.settings(WS).maxHopsPerSession())
                .isEqualTo(A2aDelegationSettings.HARDENED_MAX_HOPS_PER_SESSION);
        workspace("a2a.delegation.preset", "hardened", "a2a.delegation.max-hops-per-session", "2");
        assertThat(outcomes("s-hardened", 3)).containsExactly("200", "200", "A2A_DELEGATION_HOP_BUDGET_EXCEEDED");
    }

    @Test
    void anUnreadableCountIsRefusedUnderTheHardenedPreset() {
        store = new SessionHopBudgetStore() {
            @Override
            public Reservation reserve(String key, long limit) {
                return Reservation.unavailable();
            }

            @Override
            public void release(String key) {
            }
        };
        workspace("a2a.delegation.preset", "hardened");
        A2aResponse r = send(hop("s-down", "a"));
        assertThat(r.getHttpStatus()).isEqualTo(503);
        assertThat(r.getErrorCode()).isEqualTo("A2A_DELEGATION_HOP_BUDGET_UNAVAILABLE");
        assertThat(registry.get("dvara_a2a_hop_budget_unavailable_total").tag("outcome", "refused").counter().count())
                .isEqualTo(1);
    }

    @Test
    void anUnreadableCountLetsTheHopThroughElsewhere_andIsCounted() {
        store = new SessionHopBudgetStore() {
            @Override
            public Reservation reserve(String key, long limit) {
                throw new IllegalStateException("cluster down");
            }

            @Override
            public void release(String key) {
            }
        };
        workspace("a2a.delegation.max-hops-per-session", "2");
        assertThat(outcomes("s-down-standard", 3)).containsOnly("200");
        assertThat(registry.get("dvara_a2a_hop_budget_unavailable_total").tag("outcome", "allowed").counter().count())
                .isEqualTo(3);
    }

    /** BR-4 — forwarding never renews a chain's lifetime: it runs from the root hop. */
    @Test
    void forwardingNeverRenewsTheRootLifetime() {
        workspace();
        long root = Instant.now().getEpochSecond() - 600;   // the root hop was ten minutes ago
        String inbound = signer.sign(new A2aDelegationChain(2, WS, "s-ttl",
                List.of(A2aDelegationChain.Hop.of("planner", "plan")), root, root + 900));
        A2aRequest request = hop("s-ttl", "budget");
        request.setDelegationToken(inbound);
        List<A2aRequest> forwarded = new ArrayList<>();
        List<A2aFilter> filters = List.of(new A2aDelegationChainFilter(delegation), new A2aDelegationFilter(delegation),
                new A2aFilter() {
                    @Override
                    public A2aResponse filter(A2aRequest r, A2aFilterChain c) {
                        forwarded.add(r);
                        return A2aResponse.builder().httpStatus(200).build();
                    }

                    @Override
                    public int order() {
                        return 1000;
                    }
                });
        new DefaultA2aFilterChain(filters).doFilter(request);

        A2aDelegationChain out = signer.verify(forwarded.getFirst().getOutboundDelegation()).chain();
        assertThat(out.issuedAt()).isEqualTo(root);
        assertThat(out.expiresAt()).as("still 15 minutes from the root, not from this hop").isEqualTo(root + 900);
    }

    // --- a minimum cluster size for the count ---

    private static SessionHopBudgetStore belowQuorum() {
        return new SessionHopBudgetStore() {
            @Override
            public Reservation reserve(String key, long limit) {
                return Reservation.belowQuorum();
            }

            @Override
            public void release(String key) {
            }
        };
    }

    @Test
    void belowQuorum_theHardenedPresetRefusesWithItsOwnCode() {
        store = belowQuorum();
        workspace("a2a.delegation.preset", "hardened");
        A2aResponse r = send(hop("s-split", "a"));
        assertThat(r.getHttpStatus()).isEqualTo(503);
        assertThat(r.getErrorCode()).isEqualTo("A2A_DELEGATION_HOP_BUDGET_BELOW_QUORUM");
        assertThat(r.getErrorMessage()).contains("too few gateways");
        assertThat(registry.get("dvara_a2a_delegation_refused_total").tag("reason", "hop_budget_below_quorum")
                .counter().count()).isEqualTo(1);
    }

    @Test
    void belowQuorum_otherPresetsLetTheHopThroughUncounted() {
        store = belowQuorum();
        workspace("a2a.delegation.max-hops-per-session", "2");
        assertThat(outcomes("s-split-standard", 3)).containsOnly("200");
        assertThat(registry.get("dvara_a2a_hop_budget_unavailable_total").tag("outcome", "allowed").counter().count())
                .isEqualTo(3);
    }

    @Test
    void belowQuorum_observeModeUnderHardenedLetsTheHopThrough() {
        store = belowQuorum();
        workspace("a2a.delegation.preset", "hardened", "a2a.delegation.mode", "observe");
        assertThat(send(hop("s-split-observe", "a")).getHttpStatus()).isEqualTo(200);
    }

    @Test
    void aMinimumClusterSizeWithNoClusterStopsTheGateway() {
        properties.setHopBudgetMinClusterSize(2);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> com.dvarahq.a2a.core.A2aGatewayAutoConfiguration
                        .requireSharedHopBudget(properties, new InMemorySessionHopBudgetStore()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("a2a.delegation.hop-budget-min-cluster-size is 2");
        // Off (0) and 1 need no cluster; a shared store is accepted at any size.
        properties.setHopBudgetMinClusterSize(1);
        com.dvarahq.a2a.core.A2aGatewayAutoConfiguration.requireSharedHopBudget(properties,
                new InMemorySessionHopBudgetStore());
        properties.setHopBudgetMinClusterSize(3);
        com.dvarahq.a2a.core.A2aGatewayAutoConfiguration.requireSharedHopBudget(properties, new SessionHopBudgetStore() {
            @Override
            public Reservation reserve(String key, long limit) {
                return Reservation.unavailable();
            }

            @Override
            public void release(String key) {
            }

            @Override
            public boolean shared() {
                return true;
            }
        });
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> properties.setHopBudgetMinClusterSize(-1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theStatusPageNamesTheScope() {
        var status = new A2aDelegationGuardStatus(signer, properties, null);
        assertThat(status.value()).extracting("hopBudget")
                .isEqualTo(Map.of("scope", "local", "clusterSize", 1, "minClusterSize", 0));
        status.setHopBudgetStore(new SessionHopBudgetStore() {
            @Override
            public Reservation reserve(String key, long limit) {
                return Reservation.belowQuorum();
            }

            @Override
            public void release(String key) {
            }

            @Override
            public Scope scope() {
                return new Scope(Scope.SPLIT, 1, 2);
            }
        });
        assertThat(status.value()).extracting("hopBudget")
                .isEqualTo(Map.of("scope", "split", "clusterSize", 1, "minClusterSize", 2));
        assertThat(status.warnings()).singleElement().asString()
                .contains("sees 1 of the 2 gateways").contains("A2A_DELEGATION_HOP_BUDGET_BELOW_QUORUM");
    }
}

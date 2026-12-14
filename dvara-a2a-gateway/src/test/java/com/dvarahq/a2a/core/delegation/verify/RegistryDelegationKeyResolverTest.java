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
package com.dvarahq.a2a.core.delegation.verify;

import com.dvarahq.a2a.core.delegation.block.DelegationBlock;
import com.dvarahq.a2a.core.delegation.block.DelegationCodec;
import com.dvarahq.a2a.core.delegation.verify.DelegationRefusedException.Reason;
import com.dvarahq.a2a.core.delegation.verify.TestDelegations.Agent;
import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.a2a.A2aAgentRepository;
import com.dvarahq.gateway.core.a2a.A2aAgentStatus;
import com.dvarahq.gateway.core.a2a.A2aCardTrustState;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.NOW;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.WORKSPACE;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.block;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.claims;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.grant;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.policy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Key resolution over the agent registry (design § 7, § 7.1): the identifier chooses the row, the pinned key is
 * the key, the {@code kid} must name it, and a self-signed card's key is never used.
 */
class RegistryDelegationKeyResolverTest {

    // RFC 8032 § 7.1 TEST 1; RFC 8037 § A.3 gives its JWK thumbprint.
    private static final Agent ORCHESTRATOR = Agent.fixed("orchestrator", "orchestrator-2026-10",
            "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a");
    private static final String TEST1_X = "11qYAYKxCrfVS_7TyWQHOg7hcvPapiMlrwIaaPcHURo";
    private static final String TEST1_THUMBPRINT = "kPrK_qmxVWaYVA9wwBF6Iuo3vVzz7TxHCTwXBygrS4k";

    private static final class InMemoryAgents implements A2aAgentRepository {
        private final List<A2aAgent> rows = new ArrayList<>();

        @Override public Optional<A2aAgent> findById(String id) {
            return rows.stream().filter(a -> id.equals(a.getId())).findFirst();
        }
        @Override public List<A2aAgent> findAll() { return List.copyOf(rows); }
        @Override public List<A2aAgent> findByWorkspaceId(String t) {
            return rows.stream().filter(a -> t.equals(a.getWorkspaceId())).toList();
        }
        @Override public Optional<A2aAgent> findByAgentIdAndWorkspaceId(String agentId, String t) {
            return rows.stream().filter(a -> agentId.equals(a.getAgentId()) && t.equals(a.getWorkspaceId())).findFirst();
        }
        @Override public A2aAgent save(A2aAgent agent) { rows.add(agent); return agent; }
        @Override public boolean deleteById(String id) { return rows.removeIf(a -> id.equals(a.getId())); }
    }

    private static A2aAgent row(String agentId, String workspace, String publicKey) {
        return A2aAgent.builder().id(agentId + "@" + workspace).agentId(agentId).workspaceId(workspace)
                .agentPublicKey(publicKey).status(A2aAgentStatus.ACTIVE).build();
    }

    private static String jwk(String x, String kid) {
        return "{\"kty\":\"OKP\",\"crv\":\"Ed25519\",\"x\":\"" + x + "\"" + (kid == null ? "" : ",\"kid\":\"" + kid + "\"") + "}";
    }

    private static String spkiBase64(Agent agent) {
        return Base64.getEncoder().encodeToString(agent.publicKey().getEncoded());
    }

    private static String pem(Agent agent) {
        return "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(agent.publicKey().getEncoded()) + "\n-----END PUBLIC KEY-----\n";
    }

    @Test
    void aRegistryIdChoosesTheRowByAgentId_andTheJwkKidNamesTheKey() {
        InMemoryAgents agents = new InMemoryAgents();
        agents.save(row("orchestrator", WORKSPACE, jwk(TEST1_X, "orchestrator-2026-10")));
        RegistryDelegationKeyResolver resolver = new RegistryDelegationKeyResolver(agents);

        Optional<DelegationKey> key = resolver.resolve("orchestrator-2026-10", "orchestrator", WORKSPACE);
        assertThat(key).get().satisfies(k -> {
            assertThat(k.source()).isEqualTo(DelegationKey.Source.PINNED);
            assertThat(k.key().getEncoded()).isEqualTo(ORCHESTRATOR.publicKey().getEncoded());
        });
        assertThat(resolver.resolve("orchestrator-2025-01", "orchestrator", WORKSPACE)).isEmpty();
        assertThat(resolver.resolve("orchestrator-2026-10", "orchestrator", "ws-other")).isEmpty();
        assertThat(resolver.resolve("orchestrator-2026-10", "Orchestrator", WORKSPACE)).isEmpty();
    }

    @Test
    void aKeyWithNoKid_isNamedByItsJwkThumbprint_inEveryForm() {
        for (String form : List.of(jwk(TEST1_X, null), pem(ORCHESTRATOR), spkiBase64(ORCHESTRATOR))) {
            InMemoryAgents agents = new InMemoryAgents();
            agents.save(row("orchestrator", WORKSPACE, form));
            RegistryDelegationKeyResolver resolver = new RegistryDelegationKeyResolver(agents);

            assertThat(resolver.resolve(TEST1_THUMBPRINT, "orchestrator", WORKSPACE)).as(form).isPresent();
            assertThat(resolver.resolve("orchestrator-2026-10", "orchestrator", WORKSPACE)).as(form).isEmpty();
        }
    }

    @Test
    void aSpiffeOrWimseIssuerChoosesTheRowByWorkloadIdentity_neverByAgentId() {
        InMemoryAgents agents = new InMemoryAgents();
        A2aAgent orchestrator = row("orchestrator", WORKSPACE, jwk(TEST1_X, "k1"));
        orchestrator.setWorkloadIdentity("spiffe://acme.example/ns/ops/sa/orchestrator");
        agents.save(orchestrator);
        RegistryDelegationKeyResolver resolver = new RegistryDelegationKeyResolver(agents);

        assertThat(resolver.resolve("k1", "spiffe://acme.example/ns/ops/sa/orchestrator", WORKSPACE)).isPresent();
        assertThat(resolver.resolve("k1", "wimse://acme.example/orchestrator", WORKSPACE)).isEmpty();
        assertThat(resolver.resolve("k1", "spiffe://acme.example/ns/ops/sa/orchestrator/", WORKSPACE)).isEmpty();
    }

    @Test
    void noRow_noKey_aNonEd25519Key_oraSuspendedAgent_resolvesNothing() throws Exception {
        InMemoryAgents agents = new InMemoryAgents();
        agents.save(row("keyless", WORKSPACE, null));
        agents.save(row("rsa", WORKSPACE, Base64.getEncoder().encodeToString(
                KeyPairGenerator.getInstance("RSA").generateKeyPair().getPublic().getEncoded())));
        agents.save(row("ec-jwk", WORKSPACE, "{\"kty\":\"EC\",\"crv\":\"P-256\",\"x\":\"a\",\"y\":\"b\",\"kid\":\"k1\"}"));
        agents.save(row("garbage", WORKSPACE, "not a key"));
        A2aAgent suspended = row("suspended", WORKSPACE, jwk(TEST1_X, "k1"));
        suspended.setStatus(A2aAgentStatus.SUSPENDED);
        agents.save(suspended);
        RegistryDelegationKeyResolver resolver = new RegistryDelegationKeyResolver(agents);

        for (String issuer : List.of("missing", "keyless", "rsa", "ec-jwk", "garbage", "suspended")) {
            assertThat(resolver.resolve("k1", issuer, WORKSPACE)).as(issuer).isEmpty();
        }
        assertThat(resolver.resolve("k1", "spiffe://acme.example", WORKSPACE)).as("not a valid identifier").isEmpty();
    }

    /** Design § 7: a SELF_SIGNED card proves nothing about who holds its key, so a chain rooted in it is refused. */
    @Test
    void aSelfSignedCardsOwnKey_isNeverARootOfTrust() {
        Agent root = Agent.generate("orchestrator");
        String embeddedJwk = jwk(Base64.getUrlEncoder().withoutPadding().encodeToString(raw(root)), root.kid());
        String protectedHeader = Base64.getUrlEncoder().withoutPadding().encodeToString(
                ("{\"alg\":\"EdDSA\",\"jwk\":" + embeddedJwk + "}").getBytes(StandardCharsets.UTF_8));
        A2aAgent selfSigned = row("orchestrator", WORKSPACE, null);
        selfSigned.setCardTrustState(A2aCardTrustState.SELF_SIGNED);
        selfSigned.setAgentCard(Map.of("name", "orchestrator",
                "signatures", List.of(Map.of("protected", protectedHeader, "signature", "AAAA"))));
        InMemoryAgents agents = new InMemoryAgents();
        agents.save(selfSigned);
        DelegationBlock b0 = block(root, claims("orchestrator", "billing-agent", List.of("payments-eu"),
                List.of(grant("payments-*", "*")), null, "b0"));

        assertThatThrownBy(() -> ChainVerifier.verify(List.of(b0.compactString()),
                new RegistryDelegationKeyResolver(agents), NOW, policy()))
                .isInstanceOfSatisfying(DelegationRefusedException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.UNRESOLVED_KEY));

        // Pinning the same key on the row is what makes it trusted.
        selfSigned.setAgentPublicKey(embeddedJwk);
        assertThat(ChainVerifier.verify(List.of(b0.compactString()), new RegistryDelegationKeyResolver(agents), NOW,
                policy()).leafSubject()).isEqualTo("billing-agent");
    }

    @Test
    void aMixedChainVerifiesThroughTheRegistry_aSpiffeRootThenARegistryId() {
        Agent root = Agent.generate("spiffe://acme.example/ns/ops/sa/orchestrator");
        Agent billing = Agent.generate("billing-agent");
        InMemoryAgents agents = new InMemoryAgents();
        A2aAgent rootRow = row("orchestrator", WORKSPACE, pem(root));
        rootRow.setWorkloadIdentity(root.id());
        agents.save(rootRow);
        agents.save(row("billing-agent", WORKSPACE, spkiBase64(billing)));
        Agent rootByThumbprint = new Agent(root.id(), thumbprint(root), root.privateKey(), root.publicKey());
        Agent billingByThumbprint = new Agent(billing.id(), thumbprint(billing), billing.privateKey(), billing.publicKey());
        DelegationBlock b0 = block(rootByThumbprint, claims(root.id(), "billing-agent", List.of("payments-eu"),
                List.of(grant("payments-*", "*")), null, "b0"));
        DelegationBlock b1 = block(billingByThumbprint, claims("billing-agent", "refund-worker", List.of("payments-eu"),
                List.of(grant("payments-eu", "refund")), DelegationCodec.parentDigest(b0), "b1"));

        VerifiedDelegation v = ChainVerifier.verify(List.of(b0.compactString(), b1.compactString()),
                new RegistryDelegationKeyResolver(agents), NOW, policy());

        assertThat(v.depth()).isEqualTo(2);
        assertThat(v.leafSubject()).isEqualTo("refund-worker");
    }

    /**
     * Revocation in v1 is key rotation (design § 16.4): the row is read on every hop and nothing caches a key,
     * so clearing, replacing or suspending any issuer in the chain refuses the chain from the next hop on, and putting
     * the row back admits it again. The same holds on a gateway served from the bundle, once the bundle that carries
     * the change is applied (the control plane half is {@code A2aDelegationBundleTwoProcessWiringTest}).
     */
    @Test
    void theV1RevocationPath_clearingReplacingOrSuspendingAnyIssuer_refusesItsChainsFromTheNextHop() {
        Agent root = Agent.generate("orchestrator");
        Agent billing = Agent.generate("billing-agent");
        InMemoryAgents agents = new InMemoryAgents();
        A2aAgent rootRow = row("orchestrator", WORKSPACE, spkiBase64(root));
        A2aAgent billingRow = row("billing-agent", WORKSPACE, spkiBase64(billing));
        agents.save(rootRow);
        agents.save(billingRow);
        Agent rootByThumbprint = new Agent(root.id(), thumbprint(root), root.privateKey(), root.publicKey());
        Agent billingByThumbprint = new Agent(billing.id(), thumbprint(billing), billing.privateKey(), billing.publicKey());
        DelegationBlock b0 = block(rootByThumbprint, claims("orchestrator", "billing-agent", List.of("payments-eu"),
                List.of(grant("payments-*", "*")), null, "b0"));
        DelegationBlock b1 = block(billingByThumbprint, claims("billing-agent", "refund-worker", List.of("payments-eu"),
                List.of(grant("payments-eu", "refund")), DelegationCodec.parentDigest(b0), "b1"));
        List<String> chain = List.of(b0.compactString(), b1.compactString());
        RegistryDelegationKeyResolver resolver = new RegistryDelegationKeyResolver(agents);
        Agent replacement = Agent.generate("orchestrator");

        assertThat(ChainVerifier.verify(chain, resolver, NOW, policy()).leafSubject()).isEqualTo("refund-worker");

        // The root's key replaced: the old kid names no key any more.
        rootRow.setAgentPublicKey(spkiBase64(replacement));
        refused(chain, resolver, Reason.UNRESOLVED_KEY);
        // Replaced under the same kid (a JWK that claims the old kid): the signature no longer verifies.
        rootRow.setAgentPublicKey(jwk(Base64.getUrlEncoder().withoutPadding().encodeToString(raw(replacement)),
                thumbprint(root)));
        refused(chain, resolver, Reason.BAD_SIG);
        rootRow.setAgentPublicKey(spkiBase64(root));
        assertThat(ChainVerifier.verify(chain, resolver, NOW, policy()).depth()).isEqualTo(2);

        // A link in the middle cleared: every chain through it goes, whatever the root says.
        billingRow.setAgentPublicKey(null);
        refused(chain, resolver, Reason.UNRESOLVED_KEY);
        billingRow.setAgentPublicKey(spkiBase64(billing));

        // The root suspended: it issues nothing, the key still on the row.
        rootRow.setStatus(A2aAgentStatus.SUSPENDED);
        refused(chain, resolver, Reason.UNRESOLVED_KEY);
        rootRow.setStatus(A2aAgentStatus.ACTIVE);

        assertThat(ChainVerifier.verify(chain, resolver, NOW, policy()).leafSubject()).isEqualTo("refund-worker");
    }

    private static void refused(List<String> chain, DelegationKeyResolver resolver, Reason reason) {
        assertThatThrownBy(() -> ChainVerifier.verify(chain, resolver, NOW, policy()))
                .isInstanceOfSatisfying(DelegationRefusedException.class,
                        e -> assertThat(e.reason()).as(e.getMessage()).isEqualTo(reason));
    }

    private static byte[] raw(Agent agent) {
        byte[] spki = agent.publicKey().getEncoded();
        return java.util.Arrays.copyOfRange(spki, spki.length - 32, spki.length);
    }

    private static String thumbprint(Agent agent) {
        try {
            return DelegationPublicKeys.thumbprint(raw(agent));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void theThumbprintIsRfc8037sValueForTheRfc8032Test1Key() throws Exception {
        assertThat(DelegationPublicKeys.thumbprint(raw(ORCHESTRATOR))).isEqualTo(TEST1_THUMBPRINT);
        assertThat(DelegationPublicKeys.parse(jwk(TEST1_X, null))).get()
                .extracting(DelegationPublicKeys.PinnedKey::keyId).isEqualTo(TEST1_THUMBPRINT);
    }
}

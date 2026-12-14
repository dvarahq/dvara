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
import com.dvarahq.a2a.core.delegation.block.DelegationChain;
import com.dvarahq.a2a.core.delegation.block.DelegationCodec;
import com.dvarahq.a2a.core.delegation.block.DelegationGrant;
import com.dvarahq.a2a.core.delegation.verify.DelegationRefusedException.Reason;
import com.dvarahq.a2a.core.delegation.verify.TestDelegations.Agent;
import com.dvarahq.a2a.core.delegation.verify.TestDelegations.MapResolver;
import com.dvarahq.gateway.core.a2a.A2aSkillResolution;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.EXP;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.NBF;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.NOW;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.WORKSPACE;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.block;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.claims;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.grant;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.header;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.policy;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.rawBlock;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The chain verifier of design § 6: every check, every refusal reason, and the § 12.1 chain.
 *
 * <p>Each refusal test builds a chain that is valid but for one fault, and asserts the typed reason, so a check that
 * stopped running would let the chain through and fail the test.
 */
class ChainVerifierTest {

    // The § 12.1 example: RFC 8032 § 7.1 TEST 1 and TEST 2 keys, and the chain the design prints.
    private static final Agent ORCHESTRATOR = Agent.fixed("orchestrator", "orchestrator-2026-10",
            "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a");
    private static final Agent BILLING = Agent.fixed("billing-agent", "billing-agent-2026-10",
            "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb",
            "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c");
    private static final String EXAMPLE_BLOCK_0 = "eyJhbGciOiJFZERTQSIsInR5cCI6ImR2YXJhLWRlbGVnK2p3dCIsImtpZCI6Im9yY2hlc3RyYXRvci0yMDI2LTEwIn0." + "eyJ2ZXIiOjEsImlzcyI6Im9yY2hlc3RyYXRvciIsInN1YiI6ImJpbGxpbmctYWdlbnQiLCJhdWQiOlsicGF5bWVudHMtZXUiLCJwYXltZW50cy11cyJdLCJhdXRob3JpemF0aW9uX2RldGFpbHMiOlt7InR5cGUiOiJkdmFyYS1hMmEtc2tpbGwiLCJ0YXJnZXQiOiJwYXltZW50cy0qIiwic2tpbGwiOiIqIn1dLCJuYmYiOjE3OTE1MDQwMDAsImV4cCI6MTc5MTUwNDkwMCwianRpIjoiYmxrLTAwMDEifQ.fLjUlVDfqlyyDF9Wrno1vtWvNpk8wNaOxaEoTs0HbozlzamoHvGb_yrTqdeEppvmDNpMQlVonD9bt-YFOumaAg";
    private static final String EXAMPLE_BLOCK_1 = "eyJhbGciOiJFZERTQSIsInR5cCI6ImR2YXJhLWRlbGVnK2p3dCIsImtpZCI6ImJpbGxpbmctYWdlbnQtMjAyNi0xMCJ9." + "eyJ2ZXIiOjEsImlzcyI6ImJpbGxpbmctYWdlbnQiLCJzdWIiOiJyZWZ1bmQtd29ya2VyIiwiYXVkIjpbInBheW1lbnRzLWV1Il0sImF1dGhvcml6YXRpb25fZGV0YWlscyI6W3sidHlwZSI6ImR2YXJhLWEyYS1za2lsbCIsInRhcmdldCI6InBheW1lbnRzLWV1Iiwic2tpbGwiOiJyZWZ1bmQifV0sIm5iZiI6MTc5MTUwNDAwMCwiZXhwIjoxNzkxNTA0OTAwLCJwZGlnIjoiTGFwQ3hJc0k4NWplTmFLQS1RMlB0bmhna0NiRVQxejdXS3hjc0Vtd25aSSIsImp0aSI6ImJsay0wMDAyIn0.bYloN3DjdrvjbWHJxFp7JFl9GL1WrNKixC2msGkklmeqG8KSDk3x7Uwz5WI2N3XsmpP1SuFFU-O244UweWd7DA";
    private static final String EXAMPLE_CHAIN_DIGEST = "Jahjt2SlaJiqTF35FdZ7wj57h0UyoEX2fkO9z5BAsVc";

    private static MapResolver exampleKeys() {
        return new MapResolver().pin(ORCHESTRATOR).pin(BILLING);
    }

    private static VerifiedDelegation verify(List<String> compacts, DelegationKeyResolver resolver) {
        return ChainVerifier.verify(compacts, resolver, NOW, policy());
    }

    private static void refused(ThrowingCallable call, Reason reason) {
        assertThatThrownBy(call).isInstanceOfSatisfying(DelegationRefusedException.class,
                e -> assertThat(e.reason()).as(e.getMessage()).isEqualTo(reason));
    }

    // --- The § 12.1 chain --------------------------------------------------------------------------------------------

    @Test
    void theDesignExampleChainVerifies_withTheResultTheDesignDescribes() {
        VerifiedDelegation v = verify(List.of(EXAMPLE_BLOCK_0, EXAMPLE_BLOCK_1), exampleKeys());

        assertThat(v.leafSubject()).isEqualTo("refund-worker");
        assertThat(v.effectiveGrants()).containsExactly(grant("payments-eu", "refund"));
        assertThat(v.audience()).containsExactly("payments-eu");
        assertThat(v.depth()).isEqualTo(2);
        assertThat(v.chainDigest()).isEqualTo(EXAMPLE_CHAIN_DIGEST);
        assertThat(v.path()).containsExactly(List.of(grant("payments-*", "*")), List.of(grant("payments-eu", "refund")));
        assertThat(v.chain().blocks()).extracting(DelegationBlock::compactString)
                .containsExactly(EXAMPLE_BLOCK_0, EXAMPLE_BLOCK_1);
    }

    @Test
    void theDesignExampleHop_isInTheAudienceAndAdmitted_andTheDesignsRefusalsHold() {
        VerifiedDelegation v = verify(List.of(EXAMPLE_BLOCK_0, EXAMPLE_BLOCK_1), exampleKeys());

        ChainVerifier.requireAudience(v, "payments-eu", null);
        assertThat(v.admits("payments-eu", A2aSkillResolution.RESOLVED, "refund")).isTrue();
        // § 12: the root allowed payments-us, but the leaf narrowed aud to payments-eu.
        refused(() -> ChainVerifier.requireAudience(v, "payments-us", null), Reason.WRONG_AUDIENCE);
        // § 4: a hop that names no skill is refused by skill: refund; an ambiguous one by every grant.
        assertThat(v.admits("payments-eu", A2aSkillResolution.ABSENT, null)).isFalse();
        assertThat(v.admits("payments-eu", null, null)).isFalse();
        assertThat(v.admits("payments-eu", A2aSkillResolution.AMBIGUOUS, null)).isFalse();
        assertThat(v.admits("payments-eu", A2aSkillResolution.RESOLVED, "refund-all")).isFalse();
        // A task operation invokes no skill: the target alone decides.
        assertThat(v.admitsTaskOperation("payments-eu")).isTrue();
        assertThat(v.admitsTaskOperation("payments-us")).isFalse();
    }

    @Test
    void theDesignExampleHeaderValueVerifiesAfterDecoding() {
        DelegationChain chain = DelegationChain.of(DelegationCodec.parse(EXAMPLE_BLOCK_0), DelegationCodec.parse(EXAMPLE_BLOCK_1));
        String value = DelegationCodec.encodeHeaderValue(chain);
        List<String> compacts = DelegationCodec.decodeHeaderValue(value, DelegationCodec.DEFAULT_MAX_BLOCKS,
                DelegationCodec.DEFAULT_MAX_HEADER_BYTES);

        assertThat(verify(compacts, exampleKeys()).chainDigest()).isEqualTo(EXAMPLE_CHAIN_DIGEST);
        assertThat(ChainVerifier.verify(chain, exampleKeys(), NOW, policy()).chainDigest()).isEqualTo(EXAMPLE_CHAIN_DIGEST);
    }

    /** ABSENT is admitted only by a grant whose skill is exactly {@code *}. */
    @Test
    void aHopWithNoSkillIsAdmittedOnlyByAStarSkillGrant() {
        Agent root = Agent.generate("orchestrator");
        DelegationBlock b0 = block(root, claims("orchestrator", "billing-agent", List.of("payments-eu"),
                List.of(grant("payments-*", "*")), null, "b0"));
        VerifiedDelegation v = verify(List.of(b0.compactString()), new MapResolver().pin(root));

        assertThat(v.admits("payments-eu", A2aSkillResolution.ABSENT, null)).isTrue();
        assertThat(v.admits("identity-eu", A2aSkillResolution.ABSENT, null)).isFalse();
        assertThat(v.admits("payments-eu", A2aSkillResolution.AMBIGUOUS, null)).isFalse();
        assertThat(v.admits("payments-eu", A2aSkillResolution.RESOLVED, "anything")).isTrue();
    }

    // --- Valid chains of length 1 to N ---------------------------------------------------------------------------

    /** A chain of {@code length} blocks, agent-0 → agent-1 → …, each narrowing (or keeping) its parent. */
    private static List<String> chainOf(int length, List<Agent> agents) {
        List<String> compacts = new ArrayList<>();
        DelegationBlock parent = null;
        for (int i = 0; i < length; i++) {
            Agent issuer = agents.get(i);
            // The grants narrow at the last block; the aud narrows from two targets to one at block 1.
            List<DelegationGrant> grants = i == length - 1 && length > 1
                    ? List.of(grant("payments-eu", "refund")) : List.of(grant("payments-*", "*"));
            List<String> aud = i == 0 ? List.of("payments-eu", "payments-us") : List.of("payments-eu");
            DelegationBlock b = block(issuer, claims(issuer.id(), "agent-" + (i + 1), aud, grants,
                    parent == null ? null : DelegationCodec.parentDigest(parent), "blk-" + i));
            compacts.add(b.compactString());
            parent = b;
        }
        return compacts;
    }

    private static List<Agent> agents(int count, MapResolver resolver) {
        List<Agent> agents = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Agent a = Agent.generate("agent-" + i);
            agents.add(a);
            resolver.pin(a);
        }
        return agents;
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 5, 8})
    void aNarrowOnlyChainOfAnyAllowedLengthVerifies(int length) {
        MapResolver resolver = new MapResolver();
        List<String> compacts = chainOf(length, agents(length, resolver));

        VerifiedDelegation v = verify(compacts, resolver);

        assertThat(v.depth()).isEqualTo(length);
        assertThat(v.leafSubject()).isEqualTo("agent-" + length);
        assertThat(v.path()).hasSize(length);
        assertThat(v.chainDigest()).isEqualTo(DelegationCodec.chainDigest(
                DelegationChain.of(compacts.stream().map(DelegationCodec::parse).toList())));
    }

    @Test
    void aChainLongerThanTheBoundIsRefusedBeforeAnyKeyIsLookedUp() {
        MapResolver resolver = new MapResolver();
        List<String> compacts = chainOf(3, agents(3, resolver));
        DelegationKeyResolver counting = (kid, iss, ws) -> {
            throw new AssertionError("no key lookup before the bounds");
        };

        refused(() -> ChainVerifier.verify(compacts, counting, NOW, new VerifyPolicy(WORKSPACE, 2, Duration.ofMinutes(15))),
                Reason.MALFORMED);
        refused(() -> verify(List.of(), resolver), Reason.MALFORMED);
        assertThat(ChainVerifier.verify(compacts, resolver, NOW, new VerifyPolicy(WORKSPACE, 3, Duration.ofMinutes(15)))
                .depth()).isEqualTo(3);
    }

    // --- Signatures and keys -----------------------------------------------------------------------------------------

    @Test
    void oneChangedClaimByte_isABadSignature() {
        // The root's grant widened from payments-* to *, the signature kept: § 12.1's tamper case.
        String[] parts = EXAMPLE_BLOCK_0.split("\\.");
        String claims = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8)
                .replace("payments-*", "*");
        String tampered = parts[0] + "." + TestDelegations.B64.encodeToString(claims.getBytes(StandardCharsets.UTF_8))
                + "." + parts[2];

        refused(() -> verify(List.of(tampered), exampleKeys()), Reason.BAD_SIG);
    }

    @Test
    void aFlippedSignatureBit_isABadSignature() {
        byte[] sig = Base64.getUrlDecoder().decode(EXAMPLE_BLOCK_1.substring(EXAMPLE_BLOCK_1.lastIndexOf('.') + 1));
        sig[0] ^= 1;
        String flipped = EXAMPLE_BLOCK_1.substring(0, EXAMPLE_BLOCK_1.lastIndexOf('.') + 1)
                + TestDelegations.B64.encodeToString(sig);

        refused(() -> verify(List.of(EXAMPLE_BLOCK_0, flipped), exampleKeys()), Reason.BAD_SIG);
    }

    @Test
    void aBlockSignedWithAnotherAgentsKey_isABadSignature() {
        // billing-agent's block, signed by the orchestrator's key: each block is checked with its own issuer's key.
        Agent impostor = new Agent("billing-agent", BILLING.kid(), ORCHESTRATOR.privateKey(), ORCHESTRATOR.publicKey());
        DelegationBlock b0 = DelegationCodec.parse(EXAMPLE_BLOCK_0);
        DelegationBlock b1 = block(impostor, claims("billing-agent", "refund-worker", List.of("payments-eu"),
                List.of(grant("payments-eu", "refund")), DelegationCodec.parentDigest(b0), "blk-0002"));

        refused(() -> verify(List.of(EXAMPLE_BLOCK_0, b1.compactString()), exampleKeys()), Reason.BAD_SIG);
    }

    @Test
    void anIssuerWithNoKey_orAKidThatDoesNotNameIt_isUnresolved() {
        refused(() -> verify(List.of(EXAMPLE_BLOCK_0, EXAMPLE_BLOCK_1), new MapResolver().pin(ORCHESTRATOR)),
                Reason.UNRESOLVED_KEY);
        refused(() -> verify(List.of(EXAMPLE_BLOCK_0, EXAMPLE_BLOCK_1), new MapResolver().pin(BILLING)),
                Reason.UNRESOLVED_KEY);
        MapResolver wrongKid = new MapResolver().pin(ORCHESTRATOR)
                .withKey("billing-agent", "billing-agent-2025-01", BILLING.publicKey());
        refused(() -> verify(List.of(EXAMPLE_BLOCK_0, EXAMPLE_BLOCK_1), wrongKid), Reason.UNRESOLVED_KEY);
        // Keys are per workspace: the same keys in another workspace resolve nothing.
        refused(() -> ChainVerifier.verify(List.of(EXAMPLE_BLOCK_0), exampleKeys(), NOW,
                new VerifyPolicy("ws-other", 8, Duration.ofMinutes(15))), Reason.UNRESOLVED_KEY);
    }

    @Test
    void aSelfSignedCardKey_isNeverTrusted_atTheRootOrFurtherIn() {
        MapResolver selfSignedRoot = new MapResolver()
                .with(ORCHESTRATOR, DelegationKey.Source.SELF_SIGNED_CARD).pin(BILLING);
        refused(() -> verify(List.of(EXAMPLE_BLOCK_0, EXAMPLE_BLOCK_1), selfSignedRoot), Reason.UNRESOLVED_KEY);

        MapResolver selfSignedLeaf = new MapResolver()
                .pin(ORCHESTRATOR).with(BILLING, DelegationKey.Source.SELF_SIGNED_CARD);
        refused(() -> verify(List.of(EXAMPLE_BLOCK_0, EXAMPLE_BLOCK_1), selfSignedLeaf), Reason.UNRESOLVED_KEY);

        // A VERIFIED card key is a source of trust (design § 7, source 2).
        MapResolver verifiedCard = new MapResolver()
                .with(ORCHESTRATOR, DelegationKey.Source.VERIFIED_CARD).pin(BILLING);
        assertThat(verify(List.of(EXAMPLE_BLOCK_0, EXAMPLE_BLOCK_1), verifiedCard).depth()).isEqualTo(2);
    }

    @Test
    void aKeyThatIsNotEd25519_isUnresolved() throws Exception {
        MapResolver rsa = new MapResolver().withKey("orchestrator", "orchestrator-2026-10",
                KeyPairGenerator.getInstance("RSA").generateKeyPair().getPublic());
        refused(() -> verify(List.of(EXAMPLE_BLOCK_0), rsa), Reason.UNRESOLVED_KEY);
    }

    // --- Linkage ---------------------------------------------------------------------------------------------------

    @Test
    void aChildWhoseIssuerIsNotItsParentsSubject_isABrokenChain() {
        Agent stranger = Agent.generate("stranger");
        DelegationBlock b0 = DelegationCodec.parse(EXAMPLE_BLOCK_0);
        DelegationBlock b1 = block(stranger, claims("stranger", "refund-worker", List.of("payments-eu"),
                List.of(grant("payments-eu", "refund")), DelegationCodec.parentDigest(b0), "blk-0002"));

        refused(() -> verify(List.of(EXAMPLE_BLOCK_0, b1.compactString()), exampleKeys().pin(stranger)),
                Reason.BROKEN_CHAIN);
    }

    @Test
    void aSplicedParent_isABrokenChain() {
        // A second root by the same orchestrator, same claims but another jti: the leaf's pdig names the first.
        DelegationBlock other = block(ORCHESTRATOR, claims("orchestrator", "billing-agent",
                List.of("payments-eu", "payments-us"), List.of(grant("payments-*", "*")), null, "blk-other"));

        refused(() -> verify(List.of(other.compactString(), EXAMPLE_BLOCK_1), exampleKeys()), Reason.BROKEN_CHAIN);
    }

    @Test
    void theRootWithAPdig_orAChildWithout_isMalformed() {
        DelegationBlock b0 = DelegationCodec.parse(EXAMPLE_BLOCK_0);
        // Reordered: the leaf (which has a pdig) first.
        refused(() -> verify(List.of(EXAMPLE_BLOCK_1, EXAMPLE_BLOCK_0), exampleKeys()), Reason.MALFORMED);
        DelegationBlock rootless = block(BILLING, claims("billing-agent", "refund-worker", List.of("payments-eu"),
                List.of(grant("payments-eu", "refund")), null, "blk-0002"));
        refused(() -> verify(List.of(b0.compactString(), rootless.compactString()), exampleKeys()), Reason.MALFORMED);
    }

    // --- Attenuation -----------------------------------------------------------------------------------------------

    private static void childRefused(List<String> aud, DelegationGrant childGrant, Reason reason) {
        DelegationBlock b0 = DelegationCodec.parse(EXAMPLE_BLOCK_0);
        DelegationBlock b1 = block(BILLING, claims("billing-agent", "refund-worker", aud, List.of(childGrant),
                DelegationCodec.parentDigest(b0), "blk-0002"));
        refused(() -> verify(List.of(EXAMPLE_BLOCK_0, b1.compactString()), exampleKeys()), reason);
    }

    @Test
    void aWidenedGrant_isRefusedAsScopeWidened() {
        // § 12: identity-* is not inside payments-*.
        childRefused(List.of("payments-eu"), grant("identity-*", "refund"), Reason.SCOPE_WIDENED);
        // A shorter prefix widens: p* admits more than payments-*.
        childRefused(List.of("payments-eu"), grant("p*", "refund"), Reason.SCOPE_WIDENED);
        childRefused(List.of("payments-eu"), grant("*", "refund"), Reason.SCOPE_WIDENED);
    }

    @Test
    void aWidenedSkill_isRefusedAsScopeWidened() {
        Agent root = Agent.generate("orchestrator");
        Agent mid = Agent.generate("billing-agent");
        DelegationBlock b0 = block(root, claims("orchestrator", "billing-agent", List.of("payments-eu"),
                List.of(grant("payments-eu", "refund")), null, "b0"));
        DelegationBlock b1 = block(mid, claims("billing-agent", "refund-worker", List.of("payments-eu"),
                List.of(grant("payments-eu", "refund*")), DelegationCodec.parentDigest(b0), "b1"));

        refused(() -> verify(List.of(b0.compactString(), b1.compactString()), new MapResolver().pin(root).pin(mid)),
                Reason.SCOPE_WIDENED);
    }

    @Test
    void oneWidenedGrantAmongNarrowOnes_isStillAWiden() {
        DelegationBlock b0 = DelegationCodec.parse(EXAMPLE_BLOCK_0);
        DelegationBlock b1 = block(BILLING, claims("billing-agent", "refund-worker", List.of("payments-eu"),
                List.of(grant("payments-eu", "refund"), grant("ledger", "read")), DelegationCodec.parentDigest(b0),
                "blk-0002"));

        refused(() -> verify(List.of(EXAMPLE_BLOCK_0, b1.compactString()), exampleKeys()), Reason.SCOPE_WIDENED);
    }

    @Test
    void anAudEntryTheParentDoesNotName_isAWiden_evenWhenTheParentsGlobWouldAdmitIt() {
        // § 12: payments-apac is not in the root's aud, though payments-* would admit it.
        childRefused(List.of("payments-eu", "payments-apac"), grant("payments-eu", "refund"), Reason.SCOPE_WIDENED);
    }

    @Test
    void aWidenDeepInALongChainIsFound() {
        MapResolver resolver = new MapResolver();
        List<Agent> agents = agents(4, resolver);
        List<String> compacts = new ArrayList<>(chainOf(2, agents));
        DelegationBlock parent = DelegationCodec.parse(compacts.get(1));
        // Block 2 widens the skill its parent narrowed to "refund".
        compacts.add(block(agents.get(2), claims("agent-2", "agent-3", List.of("payments-eu"),
                List.of(grant("payments-eu", "*")), DelegationCodec.parentDigest(parent), "blk-2")).compactString());

        refused(() -> verify(compacts, resolver), Reason.SCOPE_WIDENED);
    }

    // --- Time ------------------------------------------------------------------------------------------------------

    @Test
    void outsideTheWindow_isExpired_andTheEdgesAreInside() {
        List<String> chain = List.of(EXAMPLE_BLOCK_0, EXAMPLE_BLOCK_1);
        refused(() -> ChainVerifier.verify(chain, exampleKeys(), EXP.plusSeconds(1), policy()), Reason.EXPIRED);
        refused(() -> ChainVerifier.verify(chain, exampleKeys(), NBF.minusSeconds(1), policy()), Reason.EXPIRED);
        assertThat(ChainVerifier.verify(chain, exampleKeys(), NBF, policy()).depth()).isEqualTo(2);
        assertThat(ChainVerifier.verify(chain, exampleKeys(), EXP, policy()).depth()).isEqualTo(2);
    }

    @Test
    void aWindowLongerThanTheLifetimeCeiling_isExpired() {
        // The § 12.1 window is 15 minutes.
        refused(() -> ChainVerifier.verify(List.of(EXAMPLE_BLOCK_0), exampleKeys(), NOW,
                new VerifyPolicy(WORKSPACE, 8, Duration.ofMinutes(14))), Reason.EXPIRED);
        assertThat(ChainVerifier.verify(List.of(EXAMPLE_BLOCK_0), exampleKeys(), NOW,
                new VerifyPolicy(WORKSPACE, 8, Duration.ofMinutes(15))).depth()).isEqualTo(1);
    }

    @Test
    void anExpiredLinkFurtherInExpiresTheChain() {
        DelegationBlock b0 = DelegationCodec.parse(EXAMPLE_BLOCK_0);
        DelegationBlock b1 = block(BILLING, new com.dvarahq.a2a.core.delegation.block.DelegationClaims(1,
                "billing-agent", "refund-worker", List.of("payments-eu"), List.of(grant("payments-eu", "refund")),
                NBF, NBF.plusSeconds(30), DelegationCodec.parentDigest(b0), "blk-0002"));

        refused(() -> verify(List.of(EXAMPLE_BLOCK_0, b1.compactString()), exampleKeys()), Reason.EXPIRED);
    }

    // --- Format, checked after the signature -----------------------------------------------------------------------

    private static final String GOOD_CLAIMS = "{\"ver\":1,\"iss\":\"orchestrator\",\"sub\":\"billing-agent\","
            + "\"aud\":[\"payments-eu\"],\"authorization_details\":[{\"type\":\"dvara-a2a-skill\","
            + "\"target\":\"payments-*\",\"skill\":\"*\"}],\"nbf\":1791504000,\"exp\":1791504900,\"jti\":\"b0\"}";

    private static void rootRefused(String header, String claims, Reason reason) {
        String compact = rawBlock(header, claims, ORCHESTRATOR.privateKey());
        refused(() -> verify(List.of(compact), exampleKeys()), reason);
    }

    @Test
    void theRawSignerIsSound_soTheFormatRefusalsBelowAreTheClaims() {
        assertThat(verify(List.of(rawBlock(header(ORCHESTRATOR.kid()), GOOD_CLAIMS, ORCHESTRATOR.privateKey())),
                exampleKeys()).depth()).isEqualTo(1);
    }

    @Test
    void aSignedBlockOutsideTheV1Shape_isMalformed() {
        String h = header(ORCHESTRATOR.kid());
        rootRefused(h, GOOD_CLAIMS.replace("\"ver\":1", "\"ver\":2"), Reason.MALFORMED);
        rootRefused(h, GOOD_CLAIMS.replace("\"jti\":\"b0\"", "\"jti\":\"b0\",\"method\":\"GET\""), Reason.MALFORMED);
        rootRefused(h, GOOD_CLAIMS.replace("\"skill\":\"*\"", "\"skill\":\"\""), Reason.MALFORMED);
        rootRefused(h, GOOD_CLAIMS.replace("dvara-a2a-skill", "dvara-mcp-tool"), Reason.MALFORMED);
        rootRefused(h, GOOD_CLAIMS.replace("[\"payments-eu\"]", "\"payments-eu\""), Reason.MALFORMED);
        rootRefused(h, GOOD_CLAIMS.replace("\"sub\":\"billing-agent\"", "\"sub\":\"spiffe://acme.example\""),
                Reason.MALFORMED);
        rootRefused(h, GOOD_CLAIMS.replace("\"iss\":\"orchestrator\"", "\"iss\":\"orchestrator\",\"iss\":\"x\""),
                Reason.MALFORMED);
        rootRefused(h.replace("dvara-deleg+jwt", "dvara-a2a-deleg+jws"), GOOD_CLAIMS, Reason.MALFORMED);
        rootRefused(h.replace("}", ",\"jwk\":{}}"), GOOD_CLAIMS, Reason.MALFORMED);
        refused(() -> verify(List.of("not-a-block"), exampleKeys()), Reason.MALFORMED);
    }

    @Test
    void aSignedBlockWithCnf_isUnsupported() {
        rootRefused(header(ORCHESTRATOR.kid()),
                GOOD_CLAIMS.replace("\"jti\":\"b0\"", "\"jti\":\"b0\",\"cnf\":{\"jkt\":\"abc\"}"), Reason.UNSUPPORTED);
    }

    @Test
    void anUnsignedClaimChangeIsABadSignature_beforeItsFormatIsRead() {
        // cnf added after signing: the signature fails first, so the claims are never read (design § 5).
        String compact = rawBlock(header(ORCHESTRATOR.kid()), GOOD_CLAIMS, ORCHESTRATOR.privateKey());
        String[] parts = compact.split("\\.");
        String changed = parts[0] + "." + TestDelegations.B64.encodeToString(
                GOOD_CLAIMS.replace("\"jti\":\"b0\"", "\"jti\":\"b0\",\"cnf\":{}").getBytes(StandardCharsets.UTF_8))
                + "." + parts[2];
        refused(() -> verify(List.of(changed), exampleKeys()), Reason.BAD_SIG);
    }

    // --- Identifiers (design § 7.1) --------------------------------------------------------------------------------

    @Test
    void aSpiffeRootMayDelegateToARegistryId_andAWimseAudienceNamesTheTarget() {
        String spiffe = "spiffe://acme.example/ns/ops/sa/orchestrator";
        String wimse = "wimse://acme.example/payments-eu";
        Agent root = Agent.generate("orchestrator").as(spiffe);
        Agent billing = Agent.generate("billing-agent");
        DelegationBlock b0 = block(root, claims(spiffe, "billing-agent", List.of(wimse, "payments-us"),
                List.of(grant("payments-*", "*")), null, "b0"));
        DelegationBlock b1 = block(billing, claims("billing-agent", "refund-worker", List.of(wimse),
                List.of(grant("payments-eu", "refund")), DelegationCodec.parentDigest(b0), "b1"));

        VerifiedDelegation v = verify(List.of(b0.compactString(), b1.compactString()),
                new MapResolver().pin(root).pin(billing));

        ChainVerifier.requireAudience(v, "payments-eu", wimse);
        refused(() -> ChainVerifier.requireAudience(v, "payments-eu", null), Reason.WRONG_AUDIENCE);
        refused(() -> ChainVerifier.requireAudience(v, "payments-eu", "wimse://ACME.example/payments-eu"),
                Reason.WRONG_AUDIENCE);
    }
}

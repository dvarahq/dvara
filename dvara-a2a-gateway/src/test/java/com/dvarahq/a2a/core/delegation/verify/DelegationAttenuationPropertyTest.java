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
import com.dvarahq.a2a.core.delegation.block.DelegationGrant;
import com.dvarahq.a2a.core.delegation.verify.DelegationRefusedException.Reason;
import com.dvarahq.a2a.core.delegation.verify.TestDelegations.Agent;
import com.dvarahq.a2a.core.delegation.verify.TestDelegations.MapResolver;
import com.dvarahq.gateway.core.a2a.A2aSkillResolution;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.NOW;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.block;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.claims;
import static com.dvarahq.a2a.core.delegation.verify.TestDelegations.policy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The ⊆ rule of design § 4 over whole grants and {@code aud}, not only over one glob.
 *
 * <p>{@code DelegationGlobsTest} proves {@code globContains} exact on every glob up to length 4. What it cannot show is
 * that the verifier puts those answers together right: a grant is a {@code target} and a {@code skill}, a block has
 * several grants and an {@code aud}, and the hop is admitted by the § 4 skill table ({@code RESOLVED}, {@code ABSENT},
 * {@code AMBIGUOUS}, a task operation). A mistake there is privilege escalation even with a perfect glob check.
 *
 * <p>The truth is computed here by brute force, from what a block <em>admits</em>: every hop over a small domain is
 * asked of {@link VerifiedDelegation#admits} and {@link VerifiedDelegation#admitsTaskOperation}. A child is inside its
 * parent when every hop the child admits, the parent admits too.
 */
class DelegationAttenuationPropertyTest {

    /** Hop values: every word of length 1 to 4 over {@code a} and {@code b}. Enough to tell globs up to length 3 apart. */
    private static final List<String> VALUES = words(4, "ab");
    /** Per target value: one slot per resolved skill value, then ABSENT, AMBIGUOUS and a task operation. */
    private static final int SLOTS = VALUES.size() + 3;
    private static final int HOPS = VALUES.size() * SLOTS;

    /** Every glob of length 1 to 3 over {@code a}, {@code b} and {@code *} that the grammar accepts: 21 of them. */
    private static final List<String> GLOBS = words(3, "ab*").stream().filter(g -> g.indexOf('*') < 0
            || g.indexOf('*') == g.length() - 1).toList();

    private final Map<DelegationGrant, BitSet> admitted = new HashMap<>();

    /**
     * Every single grant against every single grant: 441 grants, 194,481 pairs. {@code grantsWithin} must be exactly
     * the brute-force answer, so it neither lets a wider grant through nor refuses a narrower one.
     */
    @Test
    void oneGrantInsideAnother_agreesWithBruteForce_onEveryPair() {
        List<DelegationGrant> grants = new ArrayList<>();
        for (String target : GLOBS) {
            for (String skill : GLOBS) {
                grants.add(DelegationGrant.a2aSkill(target, skill));
            }
        }
        int pairs = 0;
        int inside = 0;
        for (DelegationGrant parent : grants) {
            for (DelegationGrant child : grants) {
                boolean truth = subset(admits(List.of(child)), admits(List.of(parent)));
                assertThat(ChainVerifier.grantsWithin(List.of(child), List.of(parent)))
                        .as("child %s inside parent %s", child, parent).isEqualTo(truth);
                pairs++;
                if (truth) {
                    inside++;
                }
            }
        }
        assertThat(GLOBS).hasSize(21);
        assertThat(pairs).isEqualTo(441 * 441);
        assertThat(inside).isBetween(1, pairs - 1);
    }

    /**
     * Sets of one to three grants on each side, 100,000 seeded draws. The rule is sound: whenever it accepts, the
     * child admits nothing the parent does not. It is not complete, by design: a child grant that only two parent
     * grants cover together is refused (fail-closed), and the draws show that case occurs.
     */
    @Test
    void grantSetsInsideOneAnother_areSound() {
        Random random = new Random(1165);
        int accepted = 0;
        int refusedButInside = 0;
        for (int i = 0; i < 100_000; i++) {
            List<DelegationGrant> parent = randomGrants(random);
            List<DelegationGrant> child = randomGrants(random);
            boolean truth = subset(admits(child), admits(parent));
            if (ChainVerifier.grantsWithin(child, parent)) {
                assertThat(truth).as("child %s accepted inside parent %s", child, parent).isTrue();
                accepted++;
            } else if (truth) {
                refusedButInside++;
            }
        }
        assertThat(accepted).isPositive();
        assertThat(refusedButInside).as("the union case the rule refuses, fail-closed").isPositive();
    }

    /**
     * Every non-empty {@code aud} over four agents against every other: 225 pairs. {@code audienceWithin} must agree
     * with the hop check: the child's {@code aud} admits a target only if the parent's does.
     */
    @Test
    void oneAudienceInsideAnother_agreesWithTheHopCheck_onEveryPair() {
        List<String> agents = List.of("a", "b", "ab", "spiffe://acme.test/agent/b");
        List<List<String>> audiences = new ArrayList<>();
        for (int mask = 1; mask < 16; mask++) {
            List<String> aud = new ArrayList<>();
            for (int bit = 0; bit < 4; bit++) {
                if ((mask & (1 << bit)) != 0) {
                    aud.add(agents.get(bit));
                }
            }
            audiences.add(aud);
        }
        for (List<String> parent : audiences) {
            for (List<String> child : audiences) {
                boolean truth = agents.stream().allMatch(t -> !audienceAdmits(child, t) || audienceAdmits(parent, t));
                assertThat(ChainVerifier.audienceWithin(child, parent)).as("aud %s inside %s", child, parent)
                        .isEqualTo(truth);
            }
        }
    }

    /**
     * Chains of two to five blocks, each block drawn at random and kept only while it is inside its parent: whatever
     * the leaf admits (grants and {@code aud} together), the root admits too. Nesting holds across the whole chain, so
     * checking the hop against the leaf alone (design § 6 step 7) gives nothing the root did not.
     */
    @Test
    void aNestedChainsLeafAdmitsNothingItsRootDoesNot() {
        Random random = new Random(974);
        List<String> agents = List.of("a", "b", "ab", "ba");
        int chains = 0;
        while (chains < 5_000) {
            List<DelegationGrant> rootGrants = randomGrants(random);
            List<String> rootAud = randomAudience(random, agents);
            List<DelegationGrant> grants = rootGrants;
            List<String> aud = rootAud;
            int depth = 2 + random.nextInt(4);
            boolean nested = true;
            for (int i = 1; i < depth && nested; i++) {
                List<DelegationGrant> nextGrants = random.nextBoolean() ? narrowed(grants, random) : randomGrants(random);
                List<String> nextAud = randomAudience(random, aud.size() > 1 && random.nextBoolean() ? aud : agents);
                nested = ChainVerifier.grantsWithin(nextGrants, grants) && ChainVerifier.audienceWithin(nextAud, aud);
                grants = nextGrants;
                aud = nextAud;
            }
            if (!nested) {
                continue;
            }
            chains++;
            BitSet leaf = admits(grants);
            BitSet root = admits(rootGrants);
            for (String target : agents) {
                for (String skill : VALUES) {
                    if (audienceAdmits(aud, target) && leafAdmits(grants, target, skill)) {
                        assertThat(audienceAdmits(rootAud, target) && leafAdmits(rootGrants, target, skill))
                                .as("leaf %s %s admits %s/%s", aud, grants, target, skill).isTrue();
                    }
                }
            }
            assertThat(subset(leaf, root)).isTrue();
        }
    }

    /**
     * The predicates above are what the verifier runs: 300 seeded parent and child blocks, really signed, verify when
     * both are inside and are refused {@code scope-widened} otherwise.
     */
    @Test
    void theVerifierRefusesExactlyWhatThePredicatesRefuse() {
        Random random = new Random(883);
        Agent root = Agent.generate("orchestrator");
        Agent middle = Agent.generate("billing-agent");
        MapResolver keys = new MapResolver().pin(root).pin(middle);
        List<String> agents = List.of("payments-eu", "payments-us", "ledger");
        int widened = 0;
        for (int i = 0; i < 300; i++) {
            List<DelegationGrant> parentGrants = randomGrants(random);
            List<String> parentAud = randomAudience(random, agents);
            List<DelegationGrant> childGrants = random.nextBoolean() ? narrowed(parentGrants, random) : randomGrants(random);
            List<String> childAud = randomAudience(random, agents);
            DelegationBlock b0 = block(root, claims("orchestrator", "billing-agent", parentAud, parentGrants, null,
                    "p-" + i));
            DelegationBlock b1 = block(middle, claims("billing-agent", "refund-worker", childAud, childGrants,
                    DelegationCodec.parentDigest(b0), "c-" + i));
            List<String> chain = List.of(b0.compactString(), b1.compactString());
            if (ChainVerifier.grantsWithin(childGrants, parentGrants) && ChainVerifier.audienceWithin(childAud, parentAud)) {
                assertThat(ChainVerifier.verify(chain, keys, NOW, policy()).effectiveGrants()).isEqualTo(childGrants);
            } else {
                assertThatThrownBy(() -> ChainVerifier.verify(chain, keys, NOW, policy()))
                        .isInstanceOfSatisfying(DelegationRefusedException.class,
                                e -> assertThat(e.reason()).isEqualTo(Reason.SCOPE_WIDENED));
                widened++;
            }
        }
        assertThat(widened).isBetween(1, 299);
    }

    // ---------------------------------------------------------------------------------------------------------------

    /** Every hop the grants admit, by the § 4 skill table, as one bit per hop. */
    private BitSet admits(List<DelegationGrant> grants) {
        BitSet out = new BitSet(HOPS);
        for (DelegationGrant grant : grants) {
            out.or(admitted.computeIfAbsent(grant, g -> hopsOf(List.of(g))));
        }
        return out;
    }

    private static BitSet hopsOf(List<DelegationGrant> grants) {
        VerifiedDelegation v = new VerifiedDelegation("leaf", grants, List.of("a"), "digest", 1, List.of(grants), null);
        BitSet out = new BitSet(HOPS);
        for (int t = 0; t < VALUES.size(); t++) {
            String target = VALUES.get(t);
            int base = t * SLOTS;
            for (int s = 0; s < VALUES.size(); s++) {
                out.set(base + s, v.admits(target, A2aSkillResolution.RESOLVED, VALUES.get(s)));
            }
            out.set(base + VALUES.size(), v.admits(target, A2aSkillResolution.ABSENT, null));
            out.set(base + VALUES.size() + 1, v.admits(target, A2aSkillResolution.AMBIGUOUS, "a"));
            out.set(base + VALUES.size() + 2, v.admitsTaskOperation(target));
        }
        return out;
    }

    private static boolean leafAdmits(List<DelegationGrant> grants, String target, String skill) {
        return new VerifiedDelegation("leaf", grants, List.of("a"), "digest", 1, List.of(grants), null)
                .admits(target, A2aSkillResolution.RESOLVED, skill);
    }

    private static boolean audienceAdmits(List<String> aud, String target) {
        VerifiedDelegation v = new VerifiedDelegation("leaf", List.of(DelegationGrant.a2aSkill("*", "*")), aud,
                "digest", 1, List.of(), null);
        try {
            ChainVerifier.requireAudience(v, target, null);
            return true;
        } catch (DelegationRefusedException e) {
            assertThat(e.reason()).isEqualTo(Reason.WRONG_AUDIENCE);
            return false;
        }
    }

    private static boolean subset(BitSet child, BitSet parent) {
        BitSet extra = (BitSet) child.clone();
        extra.andNot(parent);
        return extra.isEmpty();
    }

    private static List<DelegationGrant> randomGrants(Random random) {
        LinkedHashSet<DelegationGrant> out = new LinkedHashSet<>();
        int n = 1 + random.nextInt(3);
        while (out.size() < n) {
            out.add(DelegationGrant.a2aSkill(GLOBS.get(random.nextInt(GLOBS.size())),
                    GLOBS.get(random.nextInt(GLOBS.size()))));
        }
        return List.copyOf(out);
    }

    /** A grant set built only by narrowing the parent's: each grant keeps or lengthens the parent's globs. */
    private static List<DelegationGrant> narrowed(List<DelegationGrant> parent, Random random) {
        LinkedHashSet<DelegationGrant> out = new LinkedHashSet<>();
        for (DelegationGrant grant : parent) {
            if (out.isEmpty() || random.nextBoolean()) {
                out.add(DelegationGrant.a2aSkill(narrow(grant.target(), random), narrow(grant.skill(), random)));
            }
        }
        return List.copyOf(out);
    }

    private static String narrow(String glob, Random random) {
        if (!glob.endsWith("*") || random.nextInt(3) == 0) {
            return glob;
        }
        String prefix = glob.substring(0, glob.length() - 1) + (random.nextBoolean() ? "a" : "b");
        return random.nextBoolean() ? prefix : prefix + "*";
    }

    private static List<String> randomAudience(Random random, List<String> from) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        int n = 1 + random.nextInt(from.size());
        while (out.size() < n) {
            out.add(from.get(random.nextInt(from.size())));
        }
        return List.copyOf(out);
    }

    private static List<String> words(int maxLength, String alphabet) {
        List<String> out = new ArrayList<>();
        List<String> level = List.of("");
        for (int len = 1; len <= maxLength; len++) {
            List<String> next = new ArrayList<>();
            for (String w : level) {
                for (char c : alphabet.toCharArray()) {
                    next.add(w + c);
                }
            }
            out.addAll(next);
            level = next;
        }
        return out;
    }
}

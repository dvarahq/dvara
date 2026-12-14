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
import com.dvarahq.a2a.core.delegation.block.DelegationClaims;
import com.dvarahq.a2a.core.delegation.block.DelegationCodec;
import com.dvarahq.a2a.core.delegation.block.DelegationFormatException;
import com.dvarahq.a2a.core.delegation.block.DelegationGrant;
import com.dvarahq.a2a.core.delegation.block.DelegationHeader;
import com.dvarahq.a2a.core.delegation.block.DelegationIdentifier;
import com.dvarahq.a2a.core.delegation.verify.DelegationRefusedException.Reason;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * The delegation chain verifier (design § 6): pure and fail-closed.
 *
 * <p>The one input from outside is the {@link DelegationKeyResolver}; nothing here does I/O, keeps state or reads the
 * clock. Every refusal is a {@link DelegationRefusedException} with a typed reason, and only a chain that passes every
 * check yields a {@link VerifiedDelegation}.
 *
 * <p><b>The walk</b> (design § 6), leaf to root. Every check is local, so the order decides only which refusal is
 * reported when a chain has several faults.
 * <ol>
 *   <li>Structure: 1 to {@code maxBlocks} blocks, before any crypto.</li>
 *   <li>Per block: split and read the header ({@code alg} {@code EdDSA}, {@code typ} {@code dvara-deleg+jwt}, a
 *       {@code kid}); resolve the issuer's key (a key from a self-signed card is never trusted); verify the Ed25519
 *       signature over the received {@code header.claims} octets; only then parse the claims strictly; the root alone
 *       has no {@code pdig}; {@code nbf <= now <= exp}; {@code exp - nbf} within the lifetime ceiling; and a
 *       {@code ver: 2} block's {@code workspace} is the hop's.</li>
 *   <li>Version: every block of the chain has the same {@code ver}.</li>
 *   <li>Linkage: each non-root {@code iss} is its parent's {@code sub}, and its {@code pdig} is the parent's digest.</li>
 *   <li>Attenuation: each non-root's grants and {@code aud} are inside its parent's.</li>
 *   <li>Root trust: the root's key came from a trusted source, as every block's did in step 2.</li>
 * </ol>
 * Then the hop: {@link #requireAudience} (step 7) and {@link VerifiedDelegation#admits} (step 8).
 *
 * <p><b>The issuer before the signature.</b> The key is chosen by the block's {@code iss} (design § 7.1), and the
 * header carries only {@code kid}, so {@code iss} is read from the claims as a lookup hint before the signature is
 * checked. Nothing else is: the strict parse runs after the signature, over the same octets, so the {@code iss} it
 * returns is the hint. A forged {@code iss} only picks a key the forger does not hold, and the signature then fails.
 */
public final class ChainVerifier {

    /** Strict like the codec's reader: a claim twice cannot give the hint one {@code iss} and the parse another. */
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private ChainVerifier() {
    }

    /** Verifies a parsed chain from its blocks' exact octets: the claims it was parsed with are read again after the signatures. */
    public static VerifiedDelegation verify(DelegationChain chain, DelegationKeyResolver resolver, Instant now,
                                            VerifyPolicy policy) {
        Objects.requireNonNull(chain, "chain");
        return verify(chain.blocks().stream().map(DelegationBlock::compactString).toList(), resolver, now, policy);
    }

    /**
     * Verifies the compact blocks of a chain, root first (as {@link DelegationCodec#decodeHeaderValue} returns them).
     *
     * @throws DelegationRefusedException with the reason of the first check that fails
     */
    public static VerifiedDelegation verify(List<String> compacts, DelegationKeyResolver resolver, Instant now,
                                            VerifyPolicy policy) {
        Objects.requireNonNull(resolver, "resolver");
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(policy, "policy");
        // 1. Structure, before any crypto.
        if (compacts == null || compacts.isEmpty()) {
            throw refused(Reason.MALFORMED, "the chain has no blocks");
        }
        if (compacts.size() > policy.maxBlocks()) {
            throw refused(Reason.MALFORMED, "the chain is over " + policy.maxBlocks() + " blocks");
        }

        // 2. Per block, leaf to root.
        int n = compacts.size();
        DelegationBlock[] blocks = new DelegationBlock[n];
        for (int i = n - 1; i >= 0; i--) {
            blocks[i] = verifyBlock(i, compacts.get(i), resolver, now, policy);
        }

        // One version per chain: a v1 block cannot ride under a v2 parent, or the other way round, so a
        // chain is either bound to its workspace from root to leaf or not bound at all.
        for (int i = 1; i < n; i++) {
            if (blocks[i].version() != blocks[0].version()) {
                throw refused(Reason.MALFORMED, "block " + i + ": ver is not the root's; a chain has one ver");
            }
        }

        // 3 and 4. Linkage and attenuation, leaf to root.
        for (int i = n - 1; i >= 1; i--) {
            requireLinked(blocks[i], blocks[i - 1], i);
            requireNarrower(blocks[i], blocks[i - 1], i);
        }

        // 5. Root trust held in step 2: every key, the root's included, came from a trusted source.
        DelegationChain chain;
        try {
            chain = DelegationChain.of(Arrays.asList(blocks));
        } catch (DelegationFormatException e) {
            throw DelegationRefusedException.of(e);
        }

        // 6. The result.
        DelegationBlock leaf = chain.leaf();
        List<List<DelegationGrant>> path = new ArrayList<>(n);
        for (DelegationBlock block : blocks) {
            path.add(block.authorizationDetails());
        }
        return new VerifiedDelegation(leaf.sub(), leaf.authorizationDetails(), leaf.audience(),
                DelegationCodec.chainDigest(chain), n, path, chain);
    }

    /**
     * Design § 6 step 7: the hop's target agent must be named in the leaf's {@code aud}, by its registry id or
     * its {@code workload_identity}, compared as exact strings (§ 7.1).
     *
     * @param targetAgentId          the target agent's registry id ({@code a2a_agents.agent_id})
     * @param targetWorkloadIdentity the target agent's {@code workload_identity}, or null when it has none
     * @throws DelegationRefusedException reason {@code wrong-audience}
     */
    public static void requireAudience(VerifiedDelegation verified, String targetAgentId, String targetWorkloadIdentity) {
        Objects.requireNonNull(verified, "verified");
        for (String entry : verified.audience()) {
            if (entry.equals(targetAgentId) || entry.equals(targetWorkloadIdentity)) {
                return;
            }
        }
        throw refused(Reason.WRONG_AUDIENCE, "the hop's target agent is not in the leaf's aud");
    }

    // ---------------------------------------------------------------------------------------------------------------

    private static DelegationBlock verifyBlock(int index, String compact, DelegationKeyResolver resolver, Instant now,
                                               VerifyPolicy policy) {
        String at = "block " + index + ": ";
        DelegationCodec.Parts parts;
        DelegationHeader header;
        try {
            parts = DelegationCodec.split(compact);
            header = DelegationCodec.parseHeader(parts);
        } catch (DelegationFormatException e) {
            throw DelegationRefusedException.of(e);
        }

        String issuer = issuerHint(parts, at);
        DelegationKey key = resolver.resolve(header.keyId(), issuer, policy.workspaceId())
                .orElseThrow(() -> refused(Reason.UNRESOLVED_KEY, at + "no key for the issuer and kid"));
        if (!key.source().trusted()) {
            throw refused(Reason.UNRESOLVED_KEY, at + "the issuer's key is from a " + key.source()
                    + " source, which is never trusted");
        }
        if (!signatureVerifies(key, parts, at)) {
            throw refused(Reason.BAD_SIG, at + "the signature does not verify");
        }

        // Only now are the claims read (design § 5).
        DelegationClaims claims;
        try {
            claims = DelegationCodec.parseClaims(parts);
        } catch (DelegationFormatException e) {
            throw DelegationRefusedException.of(e);
        }
        if (!claims.issuer().equals(issuer)) {
            // Not reachable: the hint and the parse read the same octets. Kept so a change to either cannot pass.
            throw refused(Reason.MALFORMED, at + "iss changed between the hint and the parse");
        }
        if (index == 0 && !claims.isRoot()) {
            throw refused(Reason.MALFORMED, at + "the root block has a pdig");
        }
        if (index > 0 && claims.isRoot()) {
            throw refused(Reason.MALFORMED, at + "a non-root block has no pdig");
        }
        if (now.isBefore(claims.notBefore())) {
            throw refused(Reason.EXPIRED, at + "not valid yet (nbf is after now)");
        }
        if (now.isAfter(claims.expiresAt())) {
            throw refused(Reason.EXPIRED, at + "expired (exp is before now)");
        }
        if (Duration.between(claims.notBefore(), claims.expiresAt()).compareTo(policy.maxLifetime()) > 0) {
            throw refused(Reason.EXPIRED, at + "exp - nbf is over the lifetime ceiling of " + policy.maxLifetime());
        }
        // A ver 2 block was issued for one workspace. Neither value is in the message: it goes to logs.
        if (claims.version() == DelegationClaims.VERSION_2 && !claims.workspace().equals(policy.workspaceId())) {
            throw refused(Reason.WRONG_WORKSPACE, at + "the block was issued for another workspace");
        }
        return DelegationCodec.block(parts, header, claims);
    }

    /** The {@code iss} claim, read only to choose the key; it must be in a § 7.1 form. */
    private static String issuerHint(DelegationCodec.Parts parts, String at) {
        JsonNode claims;
        try {
            claims = JSON.readTree(parts.claimsJson());
        } catch (IOException e) {
            throw refused(Reason.MALFORMED, at + "the claims are not one JSON object");
        }
        JsonNode iss = claims == null || !claims.isObject() ? null : claims.get("iss");
        if (iss == null || !iss.isTextual()) {
            throw refused(Reason.MALFORMED, at + "iss is missing or not a string");
        }
        try {
            DelegationIdentifier.of(iss.textValue(), "iss");
        } catch (DelegationFormatException e) {
            throw DelegationRefusedException.of(e);
        }
        return iss.textValue();
    }

    /** Ed25519 over the received {@code header.claims} octets, never a re-encode (design § 5). */
    private static boolean signatureVerifies(DelegationKey key, DelegationCodec.Parts parts, String at) {
        try {
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key.key());
            verifier.update(parts.signingInput());
            return verifier.verify(parts.signature());
        } catch (InvalidKeyException e) {
            throw refused(Reason.UNRESOLVED_KEY, at + "the issuer's key is not an Ed25519 key");
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    private static void requireLinked(DelegationBlock child, DelegationBlock parent, int index) {
        if (!child.iss().equals(parent.sub())) {
            throw refused(Reason.BROKEN_CHAIN, "block " + index + ": iss is not the parent's sub");
        }
        if (!DelegationCodec.parentDigest(parent).equals(child.parentDigest())) {
            throw refused(Reason.BROKEN_CHAIN, "block " + index + ": pdig is not the parent's digest");
        }
    }

    /** Design § 4: every child grant inside some parent grant of the same type, and every child aud entry in the parent's. */
    private static void requireNarrower(DelegationBlock child, DelegationBlock parent, int index) {
        if (!grantsWithin(child.authorizationDetails(), parent.authorizationDetails())) {
            throw refused(Reason.SCOPE_WIDENED, "block " + index + ": a grant is not inside any parent grant");
        }
        if (!audienceWithin(child.audience(), parent.audience())) {
            throw refused(Reason.SCOPE_WIDENED, "block " + index + ": an aud entry is not in the parent's aud");
        }
    }

    /**
     * Design § 4, the grants: every child grant is inside one parent grant of the same type, by target and by skill.
     * Sound, not complete: a child grant that only the union of two parent grants covers is refused (fail-closed).
     * Package-private for the exhaustive test ({@code DelegationAttenuationPropertyTest}).
     */
    static boolean grantsWithin(List<DelegationGrant> child, List<DelegationGrant> parent) {
        for (DelegationGrant grant : child) {
            boolean contained = parent.stream().anyMatch(p -> p.type().equals(grant.type())
                    && DelegationGlobs.contains(p.target(), grant.target())
                    && DelegationGlobs.contains(p.skill(), grant.skill()));
            if (!contained) {
                return false;
            }
        }
        return true;
    }

    /** Design § 4, {@code aud}: every child entry is a parent entry, as exact strings. Package-private for the test. */
    static boolean audienceWithin(List<String> child, List<String> parent) {
        return parent.containsAll(child);
    }

    private static DelegationRefusedException refused(Reason reason, String message) {
        return new DelegationRefusedException(reason, message);
    }
}

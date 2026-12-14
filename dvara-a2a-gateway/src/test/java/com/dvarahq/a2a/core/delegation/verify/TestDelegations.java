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
import com.dvarahq.a2a.core.delegation.block.DelegationClaims;
import com.dvarahq.a2a.core.delegation.block.DelegationCodec;
import com.dvarahq.a2a.core.delegation.block.DelegationGrant;
import com.dvarahq.a2a.core.delegation.block.DelegationHeader;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.EdECPrivateKeySpec;
import java.security.spec.NamedParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Test tooling for the verifier: agent keys, signed blocks and a map-backed key resolver. DVARA holds no agent key and
 * signs nothing; only tests sign here.
 */
final class TestDelegations {

    static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    static final String WORKSPACE = "ws-acme";
    static final Instant NBF = Instant.ofEpochSecond(1791504000L);
    static final Instant EXP = Instant.ofEpochSecond(1791504900L);
    static final Instant NOW = NBF.plusSeconds(60);

    /** An agent that signs blocks: its identifier, key id and key pair. */
    record Agent(String id, String kid, PrivateKey privateKey, PublicKey publicKey) {

        /** A fresh Ed25519 agent. */
        static Agent generate(String id) {
            try {
                KeyPair pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
                return new Agent(id, id + "-key", pair.getPrivate(), pair.getPublic());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        /** An agent with a fixed RFC 8032 seed and its published public key. */
        static Agent fixed(String id, String kid, String seedHex, String publicHex) {
            try {
                KeyFactory kf = KeyFactory.getInstance("Ed25519");
                PrivateKey priv = kf.generatePrivate(new EdECPrivateKeySpec(NamedParameterSpec.ED25519,
                        HexFormat.of().parseHex(seedHex)));
                PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(
                        HexFormat.of().parseHex("302a300506032b6570032100" + publicHex)));
                return new Agent(id, kid, priv, pub);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        /** The same agent under another identifier (a SPIFFE ID, say), same key. */
        Agent as(String otherId) {
            return new Agent(otherId, kid, privateKey, publicKey);
        }
    }

    private TestDelegations() {
    }

    static byte[] sign(byte[] input, PrivateKey key) {
        try {
            Signature signer = Signature.getInstance("Ed25519");
            signer.initSign(key);
            signer.update(input);
            return signer.sign();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** A block with the canonical bytes for {@code claims}, signed by {@code signer}. */
    static DelegationBlock block(Agent signer, DelegationClaims claims) {
        DelegationHeader header = new DelegationHeader(signer.kid());
        return DelegationCodec.assemble(header, claims,
                sign(DelegationCodec.signingInput(header, claims), signer.privateKey()));
    }

    /** A compact block of any header and claims text, signed over exactly those bytes: for shapes the codec refuses. */
    static String rawBlock(String headerJson, String claimsJson, PrivateKey key) {
        String input = B64.encodeToString(headerJson.getBytes(StandardCharsets.UTF_8)) + "."
                + B64.encodeToString(claimsJson.getBytes(StandardCharsets.UTF_8));
        return input + "." + B64.encodeToString(sign(input.getBytes(StandardCharsets.US_ASCII), key));
    }

    static String header(String kid) {
        return "{\"alg\":\"EdDSA\",\"typ\":\"dvara-deleg+jwt\",\"kid\":\"" + kid + "\"}";
    }

    static DelegationClaims claims(String iss, String sub, List<String> aud, List<DelegationGrant> grants,
                                   String pdig, String jti) {
        return new DelegationClaims(1, iss, sub, aud, grants, NBF, EXP, pdig, jti);
    }

    static DelegationGrant grant(String target, String skill) {
        return DelegationGrant.a2aSkill(target, skill);
    }

    static VerifyPolicy policy() {
        return new VerifyPolicy(WORKSPACE, DelegationCodec.DEFAULT_MAX_BLOCKS, java.time.Duration.ofMinutes(15));
    }

    /** A resolver over a fixed set of agents, each trusted as a pinned key in {@link #WORKSPACE}. */
    static final class MapResolver implements DelegationKeyResolver {
        private final Map<String, Map.Entry<String, DelegationKey>> byIssuer = new HashMap<>();

        MapResolver pin(Agent agent) {
            return with(agent, DelegationKey.Source.PINNED);
        }

        MapResolver with(Agent agent, DelegationKey.Source source) {
            byIssuer.put(agent.id(), Map.entry(agent.kid(), new DelegationKey(agent.publicKey(), source)));
            return this;
        }

        MapResolver withKey(String issuer, String kid, PublicKey key) {
            byIssuer.put(issuer, Map.entry(kid, new DelegationKey(key, DelegationKey.Source.PINNED)));
            return this;
        }

        @Override
        public Optional<DelegationKey> resolve(String kid, String issuer, String workspaceId) {
            Map.Entry<String, DelegationKey> entry = byIssuer.get(issuer);
            if (entry == null || !WORKSPACE.equals(workspaceId) || !entry.getKey().equals(kid)) {
                return Optional.empty();
            }
            return Optional.of(entry.getValue());
        }
    }
}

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
package com.dvarahq.a2a.core.delegation.block;

import com.dvarahq.a2a.core.delegation.block.DelegationFormatException.Reason;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The delegation block and chain types, their canonical bytes and the strict parse (design §§ 2, 3, 5, 7.1).
 *
 * <p>Parsing checks no signature, so the blocks here carry a fixed 64-byte signature. The signature, ⊆ and linkage
 * checks are the verifier's.
 */
class DelegationCodecTest {

    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final byte[] SIGNATURE = new byte[64];
    private static final String PDIG = "LapCxIsI85jeNaKA-Q2PtnhgkCbET1z7WKxcsEmwnZI";
    private static final String HEADER = "{\"alg\":\"EdDSA\",\"typ\":\"dvara-deleg+jwt\",\"kid\":\"k1\"}";
    private static final String GRANT = "{\"type\":\"dvara-a2a-skill\",\"target\":\"payments-*\",\"skill\":\"*\"}";
    private static final String CLAIMS = "{\"ver\":1,\"iss\":\"orchestrator\",\"sub\":\"billing-agent\","
            + "\"aud\":[\"payments-eu\"],\"authorization_details\":[" + GRANT + "],"
            + "\"nbf\":1791504000,\"exp\":1791504900,\"jti\":\"blk-1\"}";

    private static DelegationClaims claims(String pdig) {
        return new DelegationClaims(1, "orchestrator", "billing-agent", List.of("payments-eu", "payments-us"),
                List.of(DelegationGrant.a2aSkill("payments-*", "*"), DelegationGrant.a2aSkill("ledger", "read")),
                Instant.ofEpochSecond(1791504000L), Instant.ofEpochSecond(1791504900L), pdig, "blk-1");
    }

    private static String compact(String header, String claims) {
        return B64.encodeToString(header.getBytes(StandardCharsets.UTF_8)) + "."
                + B64.encodeToString(claims.getBytes(StandardCharsets.UTF_8)) + "." + B64.encodeToString(SIGNATURE);
    }

    private static String claimsWith(String from, String to) {
        String changed = CLAIMS.replace(from, to);
        assertThat(changed).as("the test edit applies").isNotEqualTo(CLAIMS);
        return changed;
    }

    private static void refused(ThrowingCallable call, Reason reason, String messagePart) {
        assertThatThrownBy(call).isInstanceOfSatisfying(DelegationFormatException.class, e -> {
            assertThat(e.reason()).isEqualTo(reason);
            assertThat(e.getMessage()).contains(messagePart);
        });
    }

    private static void claimsRefused(String claims, String messagePart) {
        refused(() -> DelegationCodec.parse(compact(HEADER, claims)), Reason.MALFORMED, messagePart);
    }

    // --- round trip and canonical bytes --------------------------------------------------------------------------

    @Test
    void aBlockRoundTripsThroughItsCanonicalBytes() {
        DelegationHeader header = new DelegationHeader("billing-agent-2026-10");
        DelegationBlock block = DelegationCodec.assemble(header, claims(PDIG), SIGNATURE);

        DelegationBlock parsed = DelegationCodec.parse(block.compactString());

        assertThat(parsed).isEqualTo(block);
        assertThat(parsed.header()).isEqualTo(header);
        assertThat(parsed.claims()).isEqualTo(claims(PDIG));
        assertThat(parsed.compact()).isEqualTo(block.compact());
        assertThat(parsed.audience()).containsExactly("payments-eu", "payments-us");
        assertThat(parsed.authorizationDetails()).extracting(DelegationGrant::target).containsExactly("payments-*", "ledger");
        assertThat(parsed.parentDigest()).isEqualTo(PDIG);
    }

    @Test
    void theCanonicalBytesAreFixedWhateverListTypeBuiltTheClaims() {
        DelegationClaims fromMutableLists = new DelegationClaims(1, "orchestrator", "billing-agent",
                new ArrayList<>(List.of("payments-eu", "payments-us")),
                new ArrayList<>(List.of(DelegationGrant.a2aSkill("payments-*", "*"), DelegationGrant.a2aSkill("ledger", "read"))),
                Instant.ofEpochSecond(1791504000L), Instant.ofEpochSecond(1791504900L), null, "blk-1");

        assertThat(DelegationCodec.claimsBytes(fromMutableLists)).isEqualTo(DelegationCodec.claimsBytes(claims(null)));
        assertThat(new String(DelegationCodec.claimsBytes(claims(null)), StandardCharsets.UTF_8)).isEqualTo(
                "{\"ver\":1,\"iss\":\"orchestrator\",\"sub\":\"billing-agent\",\"aud\":[\"payments-eu\",\"payments-us\"],"
                        + "\"authorization_details\":[{\"type\":\"dvara-a2a-skill\",\"target\":\"payments-*\",\"skill\":\"*\"},"
                        + "{\"type\":\"dvara-a2a-skill\",\"target\":\"ledger\",\"skill\":\"read\"}],"
                        + "\"nbf\":1791504000,\"exp\":1791504900,\"jti\":\"blk-1\"}");
    }

    @Test
    void onlyTheEscapingJsonRequiresIsWritten() {
        DelegationClaims claims = new DelegationClaims(1, "a\"b\\c", "dépôt", List.of("x"),
                List.of(DelegationGrant.a2aSkill("t/1", "s\t\u0001")), Instant.ofEpochSecond(0), Instant.ofEpochSecond(1),
                null, "j\n");

        String json = new String(DelegationCodec.claimsBytes(claims), StandardCharsets.UTF_8);

        assertThat(json).contains("\"iss\":\"a\\\"b\\\\c\"", "\"sub\":\"dépôt\"", "\"target\":\"t/1\"",
                "\"skill\":\"s\\t\\u0001\"", "\"jti\":\"j\\n\"");
        DelegationBlock block = DelegationCodec.assemble(new DelegationHeader("k"), claims, SIGNATURE);
        assertThat(DelegationCodec.parse(block.compactString()).claims()).isEqualTo(claims);
    }

    @Test
    void theParseReadsClaimsInAnyOrder() {
        String reordered = "{\"jti\":\"blk-1\",\"exp\":1791504900,\"nbf\":1791504000,\"authorization_details\":["
                + "{\"skill\":\"*\",\"target\":\"payments-*\",\"type\":\"dvara-a2a-skill\"}],"
                + "\"aud\":[\"payments-eu\"],\"sub\":\"billing-agent\",\"iss\":\"orchestrator\",\"ver\":1}";
        String compact = compact("{\"kid\":\"k1\",\"typ\":\"dvara-deleg+jwt\",\"alg\":\"EdDSA\"}", reordered);

        DelegationBlock block = DelegationCodec.parse(compact);

        assertThat(block.claims()).isEqualTo(DelegationCodec.parse(compact(HEADER, CLAIMS)).claims());
        // The block keeps the octets it was given, never a re-encode.
        assertThat(block.compactString()).isEqualTo(compact);
    }

    @Test
    void theHeaderValueRoundTripsAndKeepsTheOrder() {
        DelegationBlock root = DelegationCodec.assemble(new DelegationHeader("k0"), claims(null), SIGNATURE);
        DelegationBlock leaf = DelegationCodec.assemble(new DelegationHeader("k1"), claims(DelegationCodec.parentDigest(root)), SIGNATURE);
        DelegationChain chain = DelegationChain.of(root, leaf);

        List<String> compacts = DelegationCodec.decodeHeaderValue(DelegationCodec.encodeHeaderValue(chain), 8, 16384);

        assertThat(compacts).containsExactly(root.compactString(), leaf.compactString());
        assertThat(chain.root()).isEqualTo(root);
        assertThat(chain.leaf()).isEqualTo(leaf);
        assertThat(chain.size()).isEqualTo(2);
    }

    // --- the header ----------------------------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"alg\":\"EdDSA\",\"typ\":\"dvara-a2a-deleg+jws\",\"kid\":\"k1\"}",
            "{\"alg\":\"EdDSA\",\"typ\":\"JWT\",\"kid\":\"k1\"}",
            "{\"alg\":\"EdDSA\",\"kid\":\"k1\"}"})
    void anyTypOtherThanDvaraDelegJwtIsRefused(String header) {
        refused(() -> DelegationCodec.parse(compact(header, CLAIMS)), Reason.MALFORMED, "typ");
    }

    @Test
    void anyAlgOtherThanEdDsaIsRefused() {
        refused(() -> DelegationCodec.parse(compact(HEADER.replace("EdDSA", "none"), CLAIMS)), Reason.MALFORMED, "alg is not");
    }

    @ParameterizedTest
    @ValueSource(strings = {"jku", "jwk", "x5u", "crit", "cty"})
    void aHeaderMemberBeyondAlgTypKidIsRefused(String member) {
        String header = HEADER.replace("}", ",\"" + member + "\":\"x\"}");
        refused(() -> DelegationCodec.parse(compact(header, CLAIMS)), Reason.MALFORMED, member);
    }

    @Test
    void aMissingOrNonStringKidIsRefused() {
        refused(() -> DelegationCodec.parse(compact("{\"alg\":\"EdDSA\",\"typ\":\"dvara-deleg+jwt\"}", CLAIMS)),
                Reason.MALFORMED, "no kid");
        refused(() -> DelegationCodec.parse(compact(HEADER.replace("\"k1\"", "7"), CLAIMS)), Reason.MALFORMED,
                "kid is not a string");
    }

    // --- the closed claim set ------------------------------------------------------------------------------------

    @Test
    void anUnknownClaimIsRefused() {
        claimsRefused(claimsWith("\"jti\"", "\"method\":\"GET\",\"jti\""), "unknown claim: method");
    }

    @Test
    void theOldScopeClaimIsAnUnknownClaim() {
        claimsRefused(claimsWith("\"jti\"", "\"scope\":[],\"jti\""), "unknown claim: scope");
    }

    @Test
    void aClaimTwiceIsRefused() {
        claimsRefused(claimsWith("\"jti\":\"blk-1\"", "\"jti\":\"blk-1\",\"iss\":\"other\""), "no member twice");
    }

    @Test
    void cnfIsRefusedAsUnsupportedNotIgnored() {
        String withCnf = claimsWith("\"jti\"", "\"cnf\":{\"jkt\":\"abc\"},\"jti\"");
        refused(() -> DelegationCodec.parse(compact(HEADER, withCnf)), Reason.UNSUPPORTED, "cnf is reserved");
    }

    @ParameterizedTest
    @ValueSource(strings = {"2", "0", "\"1\"", "1.0", "true"})
    void anyVerOtherThanTheNumberOneIsRefused(String ver) {
        claimsRefused(claimsWith("\"ver\":1", "\"ver\":" + ver), "ver");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ver", "iss", "sub", "aud", "authorization_details", "nbf", "exp", "jti"})
    void aMissingRequiredClaimIsRefused(String claim) {
        String without = CLAIMS.replaceFirst("\"" + claim + "\":(\\[[^\\]]*\\]|\"[^\"]*\"|\\d+),?", "")
                .replace(",}", "}");
        assertThat(without).doesNotContain("\"" + claim + "\"");
        claimsRefused(without, "no " + claim);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1791504000.5", "1.7915040E9", "\"1791504000\"", "-1", "99999999999999999999"})
    void nbfThatIsNotWholeNonNegativeSecondsIsRefused(String nbf) {
        claimsRefused(claimsWith("\"nbf\":1791504000", "\"nbf\":" + nbf), "nbf");
    }

    @Test
    void expNotAfterNbfIsRefused() {
        claimsRefused(claimsWith("\"exp\":1791504900", "\"exp\":1791504000"), "exp is not after nbf");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"\"", "\"abc\"", "\"LapCxIsI85jeNaKA-Q2PtnhgkCbET1z7WKxcsEmwnZI=\"",
            "\"LapCxIsI85jeNaKA+Q2PtnhgkCbET1z7WKxcsEmwnZI\"", "7"})
    void aPdigThatIsNotTheBase64urlOfASha256IsRefused(String pdig) {
        claimsRefused(claimsWith("\"jti\"", "\"pdig\":" + pdig + ",\"jti\""), "pdig");
    }

    @Test
    void anEmptyJtiIsRefused() {
        claimsRefused(claimsWith("\"jti\":\"blk-1\"", "\"jti\":\"\""), "jti is empty");
    }

    // --- aud -----------------------------------------------------------------------------------------------------

    @Test
    void aBareStringAudIsRefused() {
        claimsRefused(claimsWith("[\"payments-eu\"]", "\"payments-eu\""), "aud is not an array");
    }

    @Test
    void anEmptyAudIsRefused() {
        claimsRefused(claimsWith("[\"payments-eu\"]", "[]"), "aud is empty");
    }

    @Test
    void anAudEntryTwiceIsRefused() {
        claimsRefused(claimsWith("[\"payments-eu\"]", "[\"payments-eu\",\"payments-eu\"]"), "twice");
    }

    @Test
    void anAudEntryThatIsNotAStringOrIsEmptyIsRefused() {
        claimsRefused(claimsWith("[\"payments-eu\"]", "[7]"), "aud entry is not a string");
        claimsRefused(claimsWith("[\"payments-eu\"]", "[\"\"]"), "aud is empty");
    }

    @Test
    void aStarInAudIsALiteralNotAWildcard() {
        DelegationBlock block = DelegationCodec.parse(compact(HEADER, claimsWith("[\"payments-eu\"]", "[\"payments-*\"]")));
        // Kept exactly; no glob is read into it. It names an agent called "payments-*" and so matches no real one.
        assertThat(block.audience()).containsExactly("payments-*");
    }

    // --- authorization_details -----------------------------------------------------------------------------------

    @Test
    void anUnknownGrantTypeIsRefused() {
        claimsRefused(claimsWith("dvara-a2a-skill", "dvara-mcp-tool"), "grant type is not dvara-a2a-skill");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"skill\":\"\"", "\"skill\":7"})
    void aBlankOrNonStringSkillIsRefused(String skill) {
        String changed = claimsWith("\"skill\":\"*\"", skill);
        assertThatThrownBy(() -> DelegationCodec.parse(compact(HEADER, changed)))
                .isInstanceOfSatisfying(DelegationFormatException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.MALFORMED));
    }

    @Test
    void aSpaceIsALiteralSkillNotAny() {
        // Values are compared exactly and never trimmed: " " is a one-character literal, not "any".
        assertThat(DelegationGrant.a2aSkill("t", " ").skill()).isEqualTo(" ");
        refused(() -> DelegationGrant.a2aSkill("t", ""), Reason.MALFORMED, "use * for any");
    }

    @Test
    void aMissingSkillIsRefusedNotReadAsAny() {
        claimsRefused(claimsWith(",\"skill\":\"*\"", ""), "no skill");
    }

    @ParameterizedTest
    @ValueSource(strings = {"pay*ment", "**", "*pay", "p*y*"})
    void aStarThatIsNotTheLastCharacterIsRefused(String glob) {
        claimsRefused(claimsWith("\"target\":\"payments-*\"", "\"target\":\"" + glob + "\""), "not the last character");
    }

    @Test
    void aGrantMemberBeyondTypeTargetSkillIsRefused() {
        claimsRefused(claimsWith("\"skill\":\"*\"", "\"skill\":\"*\",\"method\":\"GET\""), "method");
    }

    @Test
    void emptyAuthorizationDetailsAreRefused() {
        claimsRefused(claimsWith("[" + GRANT + "]", "[]"), "authorization_details is empty");
        claimsRefused(claimsWith("[" + GRANT + "]", GRANT), "authorization_details is not an array");
    }

    // --- identifiers (§ 7.1) -------------------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"billing-agent", "payments-*", "spiffe://acme.example/ns/pay/sa/billing",
            "spiffe://acme_1.example/a", "wimse://acme.example/billing-agent", "urn:acme:agent:billing",
            "https://agents.acme.example/billing"})
    void theThreeIdentifierFormsAreAccepted(String id) {
        DelegationBlock block = DelegationCodec.parse(compact(HEADER, claimsWith("\"iss\":\"orchestrator\"", "\"iss\":\"" + id + "\"")));
        assertThat(block.iss()).isEqualTo(id);
    }

    @Test
    void theFormFollowsFromTheText() {
        assertThat(DelegationIdentifier.of("billing-agent", "iss")).isEqualTo(DelegationIdentifier.REGISTRY_ID);
        assertThat(DelegationIdentifier.of("spiffe://acme.example/billing", "iss")).isEqualTo(DelegationIdentifier.SPIFFE_ID);
        assertThat(DelegationIdentifier.of("wimse://acme.example/billing", "iss")).isEqualTo(DelegationIdentifier.WIMSE_URI);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "spiffe://Acme.example/billing",        // upper-case trust domain
            "spiffe://acme.example:8443/billing",   // port
            "spiffe://user@acme.example/billing",   // user info
            "spiffe://acme.example/billing/",       // trailing slash
            "spiffe://acme.example/a/../b",         // dot-dot segment
            "spiffe://acme.example/./b",            // dot segment
            "spiffe://acme.example/a//b",           // empty segment
            "spiffe://acme.example/billing?x=1",    // query
            "spiffe://acme.example/billing#x",      // fragment
            "spiffe://acme.example/bill%20ing",     // percent-encoding
            "spiffe://acme.example",                // no path
            "spiffe:///billing",                    // no trust domain
            "SPIFFE://acme.example/billing",        // scheme not lower case
            "spiffe:acme",                          // not spiffe://
            "wimse://acme.example/billing#frag",    // WIMSE URI with a fragment
            "billing agent:x y",                    // not a URI
            ":billing"})                            // no scheme: a relative reference
    void anIdentifierInNoFormIsRefused(String id) {
        String json = id.replace("\\", "\\\\").replace("\"", "\\\"");
        claimsRefused(claimsWith("\"sub\":\"billing-agent\"", "\"sub\":\"" + json + "\""), "sub");
    }

    @Test
    void identifiersAreKeptExactlyWithNoNormalisation() {
        DelegationBlock block = DelegationCodec.parse(compact(HEADER, claimsWith("\"sub\":\"billing-agent\"",
                "\"sub\":\"wimse://ACME.example/a%2Fb/\"")));
        assertThat(block.sub()).isEqualTo("wimse://ACME.example/a%2Fb/");
    }

    // --- segments ------------------------------------------------------------------------------------------------

    @Test
    void aBlockThatIsNotThreeCanonicalSegmentsIsRefused() {
        String good = compact(HEADER, CLAIMS);
        String sig = good.substring(good.lastIndexOf('.') + 1);
        refused(() -> DelegationCodec.parse(good.substring(0, good.lastIndexOf('.'))), Reason.MALFORMED, "three");
        refused(() -> DelegationCodec.parse(good + ".x"), Reason.MALFORMED, "three");
        refused(() -> DelegationCodec.parse(good + "="), Reason.MALFORMED, "without padding");
        refused(() -> DelegationCodec.parse(good.replace(sig, B64.encodeToString(new byte[63]))), Reason.MALFORMED, "64 bytes");
        refused(() -> DelegationCodec.parse(good.substring(good.indexOf('.'))), Reason.MALFORMED, "header is empty");
        // "AB" decodes to one byte, but the canonical base64url of that byte is "AA".
        refused(() -> DelegationCodec.split("AB." + good.substring(good.indexOf('.') + 1)), Reason.MALFORMED, "canonical");
    }

    @Test
    void jsonThatIsNotOneObjectIsRefused() {
        claimsRefused(CLAIMS + "{}", "not one JSON object");
        claimsRefused("[" + CLAIMS + "]", "not a JSON object");
        refused(() -> DelegationCodec.parse(compact(HEADER.replace("{\"alg\"", "{ /*x*/ \"alg\""), CLAIMS)),
                Reason.MALFORMED, "not one JSON object");
    }

    @Test
    void invalidUtf8IsRefused() {
        String claims = B64.encodeToString(new byte[] {'{', '"', (byte) 0xC3, '"', ':', '1', '}'});
        String compact = B64.encodeToString(HEADER.getBytes(StandardCharsets.UTF_8)) + "." + claims + "."
                + B64.encodeToString(SIGNATURE);
        refused(() -> DelegationCodec.parse(compact), Reason.MALFORMED, "not UTF-8");
    }

    // --- the chain and the header value --------------------------------------------------------------------------

    @Test
    void aChainMustStartAtTheOnlyRootBlock() {
        DelegationBlock root = DelegationCodec.assemble(new DelegationHeader("k0"), claims(null), SIGNATURE);
        DelegationBlock child = DelegationCodec.assemble(new DelegationHeader("k1"), claims(PDIG), SIGNATURE);

        refused(() -> DelegationChain.of(List.of()), Reason.MALFORMED, "no blocks");
        refused(() -> DelegationChain.of(child, root), Reason.MALFORMED, "root block has a pdig");
        refused(() -> DelegationChain.of(root, root), Reason.MALFORMED, "block 1 has no pdig");
        assertThat(DelegationChain.of(root).leaf()).isEqualTo(root);
    }

    @Test
    void aHeaderValueOutsideTheBoundsIsRefusedBeforeAnyBlockIsRead() {
        String nine = "[" + String.join(",", java.util.Collections.nCopies(9, "\"x\"")) + "]";
        refused(() -> DelegationCodec.decodeHeaderValue("DvaraDeleg " + B64.encodeToString(nine.getBytes(StandardCharsets.UTF_8)),
                8, 16384), Reason.MALFORMED, "over 8 blocks");
        refused(() -> DelegationCodec.decodeHeaderValue("DvaraDeleg " + "A".repeat(20000), 8, 16384),
                Reason.MALFORMED, "over 16384 bytes");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Bearer abc", "dvaradeleg WyJ4Il0", "DvaraDeleg  WyJ4Il0", "DvaraDeleg WyJ4Il0=",
            "DvaraDeleg W10", "DvaraDeleg eyJ4IjoxfQ", "DvaraDeleg WyIiXQ", "DvaraDeleg Wzdd"})
    void aHeaderValueNotInTheV1FormIsRefused(String value) {
        // The scheme, one space, canonical base64url of a non-empty JSON array of non-empty strings: [], {"x":1},
        // [""] and [7] are each refused.
        assertThatThrownBy(() -> DelegationCodec.decodeHeaderValue(value, 8, 16384))
                .isInstanceOfSatisfying(DelegationFormatException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.MALFORMED));
    }
}

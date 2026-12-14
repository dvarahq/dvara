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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The bytes of a delegation block and chain (design §§ 2, 3, 5 and 6): the canonical bytes a signer writes, the
 * strict parse a verifier reads with, {@code pdig}, {@code chainDigest} and the header value.
 *
 * <p><b>Canonical bytes</b> (design § 5). The header members in the order {@code alg}, {@code typ}, {@code kid}; the
 * claims in the order {@code ver}, {@code workspace} ({@code ver: 2} only), {@code iss}, {@code sub},
 * {@code aud}, {@code authorization_details}, {@code nbf}, {@code exp}, {@code pdig}, {@code jti}, with {@code pdig}
 * left out on the root; {@code aud} and the grants in the
 * signer's order; each grant as {@code type}, {@code target}, {@code skill}; UTF-8, no whitespace, and no escaping
 * beyond what JSON requires. The verifier never needs these bytes: it checks the received octets (§ 5). They are for
 * a signer (test tooling, a future SDK) and for the shared test vector.
 *
 * <p><b>Strict parse.</b> Everything not exactly the v1 shape is refused with reason {@code malformed}: a segment that
 * is not canonical base64url without padding; a header that is not exactly {@code alg} {@code EdDSA}, {@code typ}
 * {@code dvara-deleg+jwt} and a {@code kid}; a claim not in the § 2 table, missing, of the wrong JSON type, or twice;
 * any {@code ver} other than 1 or 2; {@code workspace} on a {@code ver: 1} block, or missing from a {@code ver: 2}
 * one; a grant with another member or {@code type}; a blank or badly placed {@code *}; an
 * {@code aud} that is a bare string. A {@code cnf} claim is refused with reason {@code unsupported}. The claim order is
 * not checked: a verifier reads any order, because it checks the octets it received.
 *
 * <p><b>Order of work for a verifier</b>. The claims are read only after the signature checks out (§ 5),
 * so the parse is split: {@link #split} the compact form, {@link #parseHeader}, resolve the key and verify
 * {@link Parts#signingInput()} against {@link Parts#signature()}, then {@link #parseClaims} and {@link #block}.
 * {@link #parse(String)} does the same steps with no signature check, for tooling and tests.
 *
 * <p>Pure and stateless. DVARA mints nothing: nothing here signs.
 */
public final class DelegationCodec {

    /** The authorization scheme of a verifiable chain (design § 3). */
    public static final String SCHEME = "DvaraDeleg";
    /** The default largest number of blocks in a chain (design § 3, § 9). */
    public static final int DEFAULT_MAX_BLOCKS = 8;
    /** The default largest header value, in bytes (design § 3, § 9). */
    public static final int DEFAULT_MAX_HEADER_BYTES = 16 * 1024;

    private static final int ED25519_SIGNATURE_BYTES = 64;
    private static final int SHA256_BYTES = 32;

    private static final Set<String> HEADER_MEMBERS = Set.of("alg", "typ", "kid");
    private static final Set<String> CLAIMS = Set.of("ver", "iss", "sub", "aud", "authorization_details", "nbf",
            "exp", "pdig", "jti");
    /** The one claim {@code ver: 2} adds: the workspace the block may be used in. */
    private static final String WORKSPACE = "workspace";
    private static final Set<String> GRANT_MEMBERS = Set.of("type", "target", "skill");
    /** Reserved (RFC 7800): refused by a v1 verifier, never ignored (design § 2, § 16.4). */
    private static final String CNF = "cnf";

    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_DECODER = Base64.getUrlDecoder();

    /** Duplicate members and trailing content are errors, so "a claim twice" cannot pass unseen. */
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private DelegationCodec() {
    }

    /**
     * The three segments of a compact JWS, decoded. {@code signingInput} is the received {@code header.claims} text,
     * the bytes a signature is checked over.
     */
    public record Parts(String compact, byte[] headerJson, byte[] claimsJson, byte[] signature) {

        public Parts {
            headerJson = headerJson.clone();
            claimsJson = claimsJson.clone();
            signature = signature.clone();
        }

        @Override
        public byte[] headerJson() {
            return headerJson.clone();
        }

        @Override
        public byte[] claimsJson() {
            return claimsJson.clone();
        }

        @Override
        public byte[] signature() {
            return signature.clone();
        }

        /** The JWS Signing Input: the received {@code BASE64URL(header) "." BASE64URL(claims)} octets. */
        public byte[] signingInput() {
            return compact.substring(0, compact.lastIndexOf('.')).getBytes(StandardCharsets.US_ASCII);
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Canonical bytes (a signer's side)
    // ---------------------------------------------------------------------------------------------------------------

    /** The canonical header bytes: {@code {"alg":"EdDSA","typ":"dvara-deleg+jwt","kid":…}}. */
    public static byte[] headerBytes(DelegationHeader header) {
        StringBuilder out = new StringBuilder(64);
        out.append("{\"alg\":");
        string(out, DelegationHeader.ALG);
        out.append(",\"typ\":");
        string(out, DelegationHeader.TYP);
        out.append(",\"kid\":");
        string(out, header.keyId());
        out.append('}');
        return utf8(out);
    }

    /** The canonical claims bytes, in the § 2 table's order, {@code pdig} left out on the root, {@code workspace} after {@code ver}. */
    public static byte[] claimsBytes(DelegationClaims claims) {
        StringBuilder out = new StringBuilder(256);
        out.append("{\"ver\":").append(claims.version());
        if (claims.workspace() != null) {
            out.append(",\"workspace\":");
            string(out, claims.workspace());
        }
        out.append(",\"iss\":");
        string(out, claims.issuer());
        out.append(",\"sub\":");
        string(out, claims.subject());
        out.append(",\"aud\":[");
        for (int i = 0; i < claims.audience().size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            string(out, claims.audience().get(i));
        }
        out.append("],\"authorization_details\":[");
        for (int i = 0; i < claims.authorizationDetails().size(); i++) {
            DelegationGrant grant = claims.authorizationDetails().get(i);
            if (i > 0) {
                out.append(',');
            }
            out.append("{\"type\":");
            string(out, grant.type());
            out.append(",\"target\":");
            string(out, grant.target());
            out.append(",\"skill\":");
            string(out, grant.skill());
            out.append('}');
        }
        out.append("],\"nbf\":").append(claims.notBefore().getEpochSecond());
        out.append(",\"exp\":").append(claims.expiresAt().getEpochSecond());
        if (claims.parentDigest() != null) {
            out.append(",\"pdig\":");
            string(out, claims.parentDigest());
        }
        out.append(",\"jti\":");
        string(out, claims.jti());
        out.append('}');
        return utf8(out);
    }

    /** The JWS Signing Input of the canonical bytes: {@code BASE64URL(header) "." BASE64URL(claims)}, ASCII. */
    public static byte[] signingInput(DelegationHeader header, DelegationClaims claims) {
        return (B64.encodeToString(headerBytes(header)) + "." + B64.encodeToString(claimsBytes(claims)))
                .getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * The block of the canonical bytes and a signature made over {@link #signingInput(DelegationHeader,
     * DelegationClaims)}. The signature is not checked here; that needs the issuer's key.
     */
    public static DelegationBlock assemble(DelegationHeader header, DelegationClaims claims, byte[] signature) {
        if (signature == null || signature.length != ED25519_SIGNATURE_BYTES) {
            throw DelegationFormatException.malformed("an Ed25519 signature is 64 bytes");
        }
        String compact = new String(signingInput(header, claims), StandardCharsets.US_ASCII) + "."
                + B64.encodeToString(signature);
        return new DelegationBlock(header, claims, compact.getBytes(StandardCharsets.US_ASCII));
    }

    /** {@code pdig} of a child of {@code parent}: {@code BASE64URL(SHA-256(parent's full compact octets))}. */
    public static String parentDigest(DelegationBlock parent) {
        return B64.encodeToString(sha256(parent.compact()));
    }

    /**
     * {@code chainDigest} (design § 6 step 6): {@code BASE64URL(SHA-256(block[0] "\n" … "\n" block[n]))} over the
     * compact octets. For audit only, never a verification input.
     */
    public static String chainDigest(DelegationChain chain) {
        StringBuilder joined = new StringBuilder();
        for (DelegationBlock block : chain.blocks()) {
            if (!joined.isEmpty()) {
                joined.append('\n');
            }
            joined.append(block.compactString());
        }
        return B64.encodeToString(sha256(joined.toString().getBytes(StandardCharsets.US_ASCII)));
    }

    /**
     * The header value: {@code DvaraDeleg <BASE64URL(UTF-8(JSON array of the compact strings, root first))>}, no
     * whitespace in the array (design § 3, § 12.1).
     */
    public static String encodeHeaderValue(DelegationChain chain) {
        StringBuilder array = new StringBuilder("[");
        for (DelegationBlock block : chain.blocks()) {
            if (array.length() > 1) {
                array.append(',');
            }
            // A compact JWS is base64url characters and dots only: nothing in it needs escaping.
            array.append('"').append(block.compactString()).append('"');
        }
        array.append(']');
        return SCHEME + " " + B64.encodeToString(utf8(array));
    }

    /**
     * Writes {@code value} as a JSON string with only the escaping JSON requires: {@code "} and {@code \}, and the
     * control characters below U+0020 ({@code \b \t \n \f \r} in short form, the rest as {@code \}{@code u00xx}).
     * Everything else is written as itself, in UTF-8.
     */
    private static void string(StringBuilder out, String value) {
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\t' -> out.append("\\t");
                case '\n' -> out.append("\\n");
                case '\f' -> out.append("\\f");
                case '\r' -> out.append("\\r");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    /** UTF-8, refusing a lone surrogate rather than writing a replacement character a reader would not sign. */
    private static byte[] utf8(CharSequence text) {
        try {
            ByteBuffer buffer = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(text));
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            return bytes;
        } catch (CharacterCodingException e) {
            throw DelegationFormatException.malformed("a value is not valid Unicode text");
        }
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Strict parse (a verifier's side)
    // ---------------------------------------------------------------------------------------------------------------

    /**
     * Splits a compact JWS into its three segments. Each must be non-empty, canonical base64url with no padding, and
     * the signature must be 64 bytes. Reads no JSON.
     */
    public static Parts split(String compact) {
        if (compact == null) {
            throw DelegationFormatException.malformed("the block is empty");
        }
        int first = compact.indexOf('.');
        int last = compact.lastIndexOf('.');
        if (first < 0 || first == last || compact.indexOf('.', first + 1) != last) {
            throw DelegationFormatException.malformed("a block is three dot-separated segments");
        }
        byte[] header = decodeSegment(compact.substring(0, first), "header");
        byte[] claims = decodeSegment(compact.substring(first + 1, last), "claims");
        byte[] signature = decodeSegment(compact.substring(last + 1), "signature");
        if (signature.length != ED25519_SIGNATURE_BYTES) {
            throw DelegationFormatException.malformed("an Ed25519 signature is 64 bytes");
        }
        return new Parts(compact, header, claims, signature);
    }

    /** The header: exactly {@code alg} {@code EdDSA}, {@code typ} {@code dvara-deleg+jwt} and a string {@code kid}. */
    public static DelegationHeader parseHeader(Parts parts) {
        JsonNode header = readObject(parts.headerJson(), "header");
        for (Iterator<String> names = header.fieldNames(); names.hasNext(); ) {
            String name = names.next();
            if (!HEADER_MEMBERS.contains(name)) {
                throw DelegationFormatException.malformed("the header has a member it may not have: " + name);
            }
        }
        if (!DelegationHeader.ALG.equals(text(header, "alg", "header"))) {
            throw DelegationFormatException.malformed("alg is not " + DelegationHeader.ALG);
        }
        if (!DelegationHeader.TYP.equals(text(header, "typ", "header"))) {
            throw DelegationFormatException.malformed("typ is not " + DelegationHeader.TYP);
        }
        return new DelegationHeader(text(header, "kid", "header"));
    }

    /** The claims, the closed § 2 set. Call it only after the signature over {@link Parts#signingInput()} checks out. */
    public static DelegationClaims parseClaims(Parts parts) {
        JsonNode claims = readObject(parts.claimsJson(), "claims");
        if (claims.has(CNF)) {
            throw new DelegationFormatException(DelegationFormatException.Reason.UNSUPPORTED,
                    "cnf is reserved; a v1 verifier cannot check it");
        }
        for (Iterator<String> names = claims.fieldNames(); names.hasNext(); ) {
            String name = names.next();
            if (!CLAIMS.contains(name) && !WORKSPACE.equals(name)) {
                throw DelegationFormatException.malformed("an unknown claim: " + name);
            }
        }
        JsonNode ver = required(claims, "ver", "claims");
        if (!ver.isIntegralNumber() || !ver.canConvertToInt()) {
            throw DelegationFormatException.malformed("ver is not a whole number");
        }
        // Workspace is a claim of ver 2 only; DelegationClaims refuses it on ver 1 and requires it on ver 2.
        JsonNode workspace = claims.get(WORKSPACE);
        if (workspace != null && !workspace.isTextual()) {
            throw DelegationFormatException.malformed("workspace is not a string");
        }
        JsonNode pdig = claims.get("pdig");
        if (pdig != null && !pdig.isTextual()) {
            throw DelegationFormatException.malformed("pdig is not a string");
        }
        return new DelegationClaims(ver.intValue(),
                text(claims, "iss", "claims"),
                text(claims, "sub", "claims"),
                audience(required(claims, "aud", "claims")),
                grants(required(claims, "authorization_details", "claims")),
                numericDate(claims, "nbf"),
                numericDate(claims, "exp"),
                pdig == null ? null : pdig.textValue(),
                text(claims, "jti", "claims"),
                workspace == null ? null : workspace.textValue());
    }

    /** The block of verified parts: the header and claims parsed from them, and their exact octets kept. */
    public static DelegationBlock block(Parts parts, DelegationHeader header, DelegationClaims claims) {
        return new DelegationBlock(header, claims, parts.compact().getBytes(StandardCharsets.US_ASCII));
    }

    /** {@link #split}, {@link #parseHeader} and {@link #parseClaims} with no signature check: tooling and tests. */
    public static DelegationBlock parse(String compact) {
        Parts parts = split(compact);
        DelegationHeader header = parseHeader(parts);
        return block(parts, header, parseClaims(parts));
    }

    /**
     * The compact strings of a header value, root first, with the bounds checked before anything else (design § 3:
     * "reject before crypto"). The value must be {@code DvaraDeleg }, one space and canonical base64url of a JSON
     * array of 1 to {@code maxBlocks} non-empty strings. The blocks themselves are not parsed here.
     */
    public static List<String> decodeHeaderValue(String value, int maxBlocks, int maxHeaderBytes) {
        if (value == null) {
            throw DelegationFormatException.malformed("the header value is empty");
        }
        if (value.getBytes(StandardCharsets.UTF_8).length > maxHeaderBytes) {
            throw DelegationFormatException.malformed("the header value is over " + maxHeaderBytes + " bytes");
        }
        String prefix = SCHEME + " ";
        if (!value.startsWith(prefix)) {
            throw DelegationFormatException.malformed("the header value does not start with " + prefix);
        }
        byte[] json = decodeSegment(value.substring(prefix.length()), "header value");
        JsonNode array;
        try {
            array = JSON.readTree(json);
        } catch (IOException e) {
            throw DelegationFormatException.malformed("the header value is not JSON");
        }
        if (array == null || !array.isArray() || array.isEmpty()) {
            throw DelegationFormatException.malformed("the header value is not a non-empty JSON array");
        }
        if (array.size() > maxBlocks) {
            throw DelegationFormatException.malformed("the chain is over " + maxBlocks + " blocks");
        }
        List<String> compacts = new ArrayList<>(array.size());
        for (JsonNode entry : array) {
            if (!entry.isTextual() || entry.textValue().isEmpty()) {
                throw DelegationFormatException.malformed("a chain entry is not a non-empty string");
            }
            compacts.add(entry.textValue());
        }
        return List.copyOf(compacts);
    }

    /** Throws {@code malformed} unless {@code value} is the base64url, no padding, of a SHA-256 digest. */
    static void requireDigest(String value, String claim) {
        byte[] digest;
        try {
            digest = decodeSegment(value, claim);
        } catch (DelegationFormatException e) {
            throw DelegationFormatException.malformed(claim + " is not base64url");
        }
        if (digest.length != SHA256_BYTES) {
            throw DelegationFormatException.malformed(claim + " is not a SHA-256 digest");
        }
    }

    /** Canonical base64url, no padding: decoding then encoding again must give back the same text. */
    private static byte[] decodeSegment(String segment, String what) {
        if (segment.isEmpty()) {
            throw DelegationFormatException.malformed("the " + what + " is empty");
        }
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_')) {
                throw DelegationFormatException.malformed("the " + what + " is not base64url without padding");
            }
        }
        byte[] bytes;
        try {
            bytes = B64_DECODER.decode(segment);
        } catch (IllegalArgumentException e) {
            throw DelegationFormatException.malformed("the " + what + " is not base64url");
        }
        if (!B64.encodeToString(bytes).equals(segment)) {
            throw DelegationFormatException.malformed("the " + what + " is not canonical base64url");
        }
        return bytes;
    }

    private static JsonNode readObject(byte[] json, String what) {
        JsonNode node;
        try {
            // Strict UTF-8 first: Jackson would otherwise pass some invalid sequences through.
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(json));
            node = JSON.readTree(json);
        } catch (CharacterCodingException e) {
            throw DelegationFormatException.malformed("the " + what + " is not UTF-8");
        } catch (JsonProcessingException e) {
            throw DelegationFormatException.malformed("the " + what + " is not one JSON object with no member twice");
        } catch (IOException e) {
            throw DelegationFormatException.malformed("the " + what + " cannot be read");
        }
        if (node == null || !node.isObject()) {
            throw DelegationFormatException.malformed("the " + what + " is not a JSON object");
        }
        return node;
    }

    private static JsonNode required(JsonNode object, String name, String what) {
        JsonNode value = object.get(name);
        if (value == null) {
            throw DelegationFormatException.malformed("the " + what + " has no " + name);
        }
        return value;
    }

    private static String text(JsonNode object, String name, String what) {
        JsonNode value = required(object, name, what);
        if (!value.isTextual()) {
            throw DelegationFormatException.malformed(name + " is not a string");
        }
        return value.textValue();
    }

    private static Instant numericDate(JsonNode claims, String name) {
        JsonNode value = required(claims, name, "claims");
        // Whole seconds only (design § 2): 1.5, 1e3 and numbers past a long are refused.
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw DelegationFormatException.malformed(name + " is not a whole number of seconds");
        }
        return Instant.ofEpochSecond(value.longValue());
    }

    private static List<String> audience(JsonNode aud) {
        // Always an array: the bare-string form RFC 7519 also allows is refused, so there is one form to check.
        if (!aud.isArray()) {
            throw DelegationFormatException.malformed("aud is not an array");
        }
        List<String> entries = new ArrayList<>(aud.size());
        for (JsonNode entry : aud) {
            if (!entry.isTextual()) {
                throw DelegationFormatException.malformed("an aud entry is not a string");
            }
            entries.add(entry.textValue());
        }
        return entries;
    }

    private static List<DelegationGrant> grants(JsonNode details) {
        if (!details.isArray()) {
            throw DelegationFormatException.malformed("authorization_details is not an array");
        }
        List<DelegationGrant> grants = new ArrayList<>(details.size());
        for (JsonNode grant : details) {
            if (!grant.isObject()) {
                throw DelegationFormatException.malformed("a grant is not an object");
            }
            for (Map.Entry<String, JsonNode> member : grant.properties()) {
                if (!GRANT_MEMBERS.contains(member.getKey())) {
                    throw DelegationFormatException.malformed("a grant has a member it may not have: " + member.getKey());
                }
            }
            grants.add(new DelegationGrant(text(grant, "type", "grant"), text(grant, "target", "grant"),
                    text(grant, "skill", "grant")));
        }
        return grants;
    }
}

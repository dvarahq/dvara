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
package com.dvarahq.gateway.core.canonical;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Deterministic JSON and its SHA-256: the same value gives the same bytes, and so the same hash, on every run and
 * every machine.
 *
 * <p>Object properties are sorted alphabetically, map entries by key, there is no indentation, and timestamps are
 * ISO-8601 text. When reading, a floating-point number is kept as a {@code BigDecimal}, so a value read back hashes
 * as it was written. Hashes made with this class are stored and compared elsewhere: a change to the mapper changes
 * every one of them.
 */
public final class CanonicalJson {

    /** The prefix of every hash this class makes. */
    public static final String HASH_PREFIX = "sha256:";

    private final ObjectMapper mapper = newMapper();

    /** A new mapper set up as this class's: for a caller that must read or write with identical settings. */
    public static ObjectMapper newMapper() {
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                // Record and POJO property order, then map entry order: the second varies between runs.
                .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                // Timestamps as text: the numeric form's precision has changed across Jackson versions.
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(SerializationFeature.INDENT_OUTPUT)
                // A float read back as a Double loses the digits it was hashed with.
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        mapper.getFactory().disable(JsonGenerator.Feature.AUTO_CLOSE_TARGET);
        return mapper;
    }

    /** The canonical UTF-8 bytes of any value. */
    public byte[] canonicalize(Object value) {
        try {
            return mapper.writeValueAsBytes(value);
        } catch (Exception e) {
            throw new IllegalStateException("Could not write canonical JSON", e);
        }
    }

    /** {@code sha256:} and the hex SHA-256 of the value's canonical bytes. */
    public String contentHash(Object value) {
        return contentHashOfBytes(canonicalize(value));
    }

    /** {@code sha256:} and the hex SHA-256 of bytes already canonical. */
    public String contentHashOfBytes(byte[] canonicalBytes) {
        return HASH_PREFIX + sha256Hex(canonicalBytes);
    }

    /** The mapper itself. */
    public ObjectMapper mapper() {
        return mapper;
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}

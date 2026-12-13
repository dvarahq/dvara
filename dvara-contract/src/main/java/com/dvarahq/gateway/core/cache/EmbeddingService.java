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
package com.dvarahq.gateway.core.cache;

/**
 * Generates vector embeddings for text. Used by semantic cache for similarity search.
 *
 * <p>There is no default bean. An add-on registers one: a dependency-free
 * trigram-hash embedder by default, or ONNX Runtime with all-MiniLM-L6-v2 (384 dimensions) when
 * {@code cache.semantic.embedding.provider=onnx}. A build without that module has no embedder.</p>
 */
public interface EmbeddingService {

    /**
     * Generates an embedding vector for the given text.
     *
     * @param text the input text to embed
     * @return float array of embedding dimensions
     */
    float[] embed(String text);

    /**
     * Returns the dimensionality of the embedding vectors produced by this service.
     */
    int dimensions();

    /**
     * Whether this service can actually embed, as opposed to being present so consumers wire.
     *
     * <p>Defaults to {@code dimensions() > 0}, which is true of every real implementation and false
     * of a no-op — an embedder with no vector space has none. Consumers should ask before
     * registering something that depends on embeddings: the no-op <b>throws</b>, so a detector wired
     * against it does not quietly do nothing, it fails on every request and is caught by whatever
     * fail-open handler sits above it. That turns an unavailable feature into a per-request warning
     * and a control the operator believes is running.</p>
     */
    default boolean isAvailable() {
        return dimensions() > 0;
    }

    /**
     * Whether this service's vectors carry enough meaning to justify serving a cached
     * response to a <em>different</em> request purely on similarity.
     *
     * <p><b>Defaults to {@code false}, deliberately.</b> A lexical embedder — hashed
     * character n-grams, bag-of-words — measures surface form, not meaning, and its errors
     * point the wrong way for a cache: paraphrases score low while a negation, a digit
     * permutation or a word-order swap score very high. The trigram default scored
     * {@code "Is it safe…"} against {@code "Is it not safe…"} at <b>0.9755</b>, above the
     * shipped 0.92 threshold, and produced <em>byte-identical</em> vectors for
     * {@code "the cat sat on the mat"} / {@code "the mat sat on the cat"} — which no
     * threshold can separate.
     *
     * <p>When this is {@code false}, {@code SemanticResponseCache} still uses the vectors as
     * a cheap prefilter but only serves a candidate whose cache key matches exactly, so the
     * cache behaves as a safe near-duplicate/retry cache. Implementations should return
     * {@code true} only when their vector space actually encodes semantics.
     */
    default boolean supportsSemanticSimilarity() {
        return false;
    }
}
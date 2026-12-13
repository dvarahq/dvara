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
package com.dvarahq.mcp.core.toolsearch;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Ranks tools by how well their name and description match a query, with BM25.
 *
 * <p>The ranker used when no in-process semantic embedder is configured. It needs no model and no network, and the
 * same catalogue and query always give the same order, so a result can be explained and a test can rely on it. Words
 * are split on anything that is not a letter or digit and at lower-to-upper case changes ({@code createIssue} gives
 * {@code create} and {@code issue}); a trailing plural {@code s} is dropped; words of one letter and a short list of
 * common English words are ignored. A tool that shares no word with the query is not ranked at all.</p>
 */
final class KeywordToolRanker {

    private static final double K1 = 1.2;
    private static final double B = 0.75;

    private static final Set<String> STOP_WORDS = Set.of(
            "a", "an", "and", "are", "as", "at", "be", "by", "for", "from", "has", "in", "into", "is", "it", "its",
            "me", "my", "of", "on", "or", "that", "the", "this", "to", "was", "were", "will", "with", "you", "your",
            "i", "we", "our", "can", "do", "does", "use", "using", "tool", "tools", "please", "want", "need");

    private KeywordToolRanker() {
    }

    /** The indexes of {@code documents} that match {@code query}, best first, at most {@code k}; ties keep order. */
    static List<Integer> rank(List<String> documents, String query, int k) {
        List<String> queryTerms = terms(query);
        if (queryTerms.isEmpty() || documents.isEmpty()) {
            return List.of();
        }
        List<Map<String, Integer>> frequencies = new ArrayList<>(documents.size());
        Map<String, Integer> documentFrequency = new HashMap<>();
        long totalLength = 0;
        for (String document : documents) {
            List<String> terms = terms(document);
            totalLength += terms.size();
            Map<String, Integer> tf = new HashMap<>();
            for (String term : terms) {
                tf.merge(term, 1, Integer::sum);
            }
            for (String term : tf.keySet()) {
                documentFrequency.merge(term, 1, Integer::sum);
            }
            frequencies.add(tf);
        }
        double averageLength = Math.max(1.0, (double) totalLength / documents.size());
        int n = documents.size();
        List<double[]> scored = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Map<String, Integer> tf = frequencies.get(i);
            int length = tf.values().stream().mapToInt(Integer::intValue).sum();
            double score = 0;
            for (String term : Set.copyOf(queryTerms)) {
                Integer f = tf.get(term);
                if (f == null) {
                    continue;
                }
                int df = documentFrequency.get(term);
                double idf = Math.log(1 + (n - df + 0.5) / (df + 0.5));
                score += idf * (f * (K1 + 1)) / (f + K1 * (1 - B + B * length / averageLength));
            }
            if (score > 0) {
                scored.add(new double[] {score, i});
            }
        }
        scored.sort(Comparator.<double[]>comparingDouble(s -> -s[0]).thenComparingDouble(s -> s[1]));
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < scored.size() && order.size() < k; i++) {
            order.add((int) scored.get(i)[1]);
        }
        return order;
    }

    /** The words of a text as the ranker reads them. */
    static List<String> terms(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        String split = text.replaceAll("([a-z0-9])([A-Z])", "$1 $2");
        for (String raw : split.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")) {
            if (raw.length() < 2 || STOP_WORDS.contains(raw)) {
                continue;
            }
            String term = raw.length() > 3 && raw.endsWith("s") && !raw.endsWith("ss")
                    ? raw.substring(0, raw.length() - 1) : raw;
            out.add(term);
        }
        return out;
    }
}

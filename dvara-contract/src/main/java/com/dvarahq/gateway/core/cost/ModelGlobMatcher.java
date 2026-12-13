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
package com.dvarahq.gateway.core.cost;


import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Utility for glob-to-regex conversion for model pattern matching.
 *
 * <p>Supports {@code *} (matches any characters) and {@code ?} (matches single character).
 * Compiled patterns are cached for reuse.</p>
 */
public final class ModelGlobMatcher {

    private static final ConcurrentHashMap<String, Pattern> PATTERN_CACHE = new ConcurrentHashMap<>();

    private ModelGlobMatcher() {
    }

    /**
     * Returns {@code true} if the model matches the glob pattern.
     *
     * @param pattern glob pattern (e.g. {@code gpt-4o*}, {@code claude-?-sonnet})
     * @param model   actual model name to match against
     */
    public static boolean matches(String pattern, String model) {
        if (pattern == null || model == null) {
            return false;
        }
        if (pattern.equals(model)) {
            return true;
        }
        if (!containsGlobChars(pattern)) {
            return false;
        }
        Pattern compiled = PATTERN_CACHE.computeIfAbsent(pattern, ModelGlobMatcher::compileGlob);
        return compiled.matcher(model).matches();
    }

    private static boolean containsGlobChars(String pattern) {
        return pattern.indexOf('*') >= 0 || pattern.indexOf('?') >= 0;
    }

    private static Pattern compileGlob(String glob) {
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            switch (c) {
                case '*' -> regex.append(".*");
                case '?' -> regex.append('.');
                case '.' -> regex.append("\\.");
                case '(' -> regex.append("\\(");
                case ')' -> regex.append("\\)");
                case '[' -> regex.append("\\[");
                case ']' -> regex.append("\\]");
                case '{' -> regex.append("\\{");
                case '}' -> regex.append("\\}");
                case '+' -> regex.append("\\+");
                case '^' -> regex.append("\\^");
                case '$' -> regex.append("\\$");
                case '|' -> regex.append("\\|");
                case '\\' -> regex.append("\\\\");
                default -> regex.append(c);
            }
        }
        regex.append("$");
        return Pattern.compile(regex.toString());
    }
}
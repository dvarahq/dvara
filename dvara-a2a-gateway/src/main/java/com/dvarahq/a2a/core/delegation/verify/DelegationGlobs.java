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

/**
 * The grant globs of design § 4: {@code *}, a literal, or a literal with one trailing {@code *}. The grammar is
 * checked when a grant is built ({@code DelegationGrant}), so only these three forms reach here.
 *
 * <p>Matching is the policy engine's ({@code DefaultA2aPolicyEngine.glob}) on this grammar: anchored, {@code *} the
 * only wildcard, everything else literal and case-sensitive. A blank pattern is never "any" here; the grammar refuses
 * it before.
 */
public final class DelegationGlobs {

    private static final String ANY = "*";

    private DelegationGlobs() {
    }

    /** True when {@code glob} matches {@code value}. A null value matches only {@code *}. */
    public static boolean matches(String glob, String value) {
        if (ANY.equals(glob)) {
            return true;
        }
        if (value == null) {
            return false;
        }
        if (isPrefix(glob)) {
            return value.startsWith(prefix(glob));
        }
        return glob.equals(value);
    }

    /**
     * True when every string {@code child} matches is also matched by {@code parent} (design § 4, the decision
     * table). Anything the table does not prove is false: an unprovable containment is a widen.
     */
    public static boolean contains(String parent, String child) {
        if (parent == null || child == null) {
            return false;
        }
        if (ANY.equals(parent)) {
            return true;
        }
        if (!isGlob(parent) || !isGlob(child)) {
            return false;
        }
        if (!isPrefix(parent)) {
            // A literal contains only itself.
            return parent.equals(child);
        }
        // P* contains a literal Q, or Q*, when Q starts with P. "*" alone as the child is Q* with Q empty, which
        // starts with P only when P is empty, and "*" as the parent is handled above.
        String p = prefix(parent);
        String q = isPrefix(child) ? prefix(child) : child;
        return q.startsWith(p);
    }

    /** The grammar of § 4: non-empty, and at most one {@code *}, which is the last character. */
    private static boolean isGlob(String glob) {
        int star = glob.indexOf('*');
        return !glob.isEmpty() && (star < 0 || star == glob.length() - 1);
    }

    private static boolean isPrefix(String glob) {
        return glob.endsWith(ANY);
    }

    private static String prefix(String glob) {
        return glob.substring(0, glob.length() - 1);
    }
}

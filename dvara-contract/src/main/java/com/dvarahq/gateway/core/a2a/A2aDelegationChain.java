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
package com.dvarahq.gateway.core.a2a;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The delegation chain a hop carries: every hop (agent and skill) admitted so far on this branch, oldest
 * first, with the workspace and session it belongs to and when it was started and expires.
 *
 * <p>The gateway mints it, signs it and forwards it to the peer as {@code X-Dvara-Delegation}. A peer that calls
 * another agent through DVARA sends it back, the way it forwards {@code traceparent}. Because it travels with the hop,
 * parallel branches never see each other's chain, and any pod holding the signing key can verify it. The depth is
 * the chain's length.
 *
 * <p><b>Entries are structured since token format 2</b>. Format 1 joined each hop into one string,
 * {@code agentId::skill}, and split it at the first {@code ::}. An agent id or a skill that contains {@code ::} then
 * broke the cycle rules: {@code fx::v2} with skill {@code convert} read back as agent {@code fx}, so a repeat of
 * {@code fx::v2} was missed, and {@code a::b} + {@code c} and {@code a} + {@code b::c} read as the same hop. Format 2
 * keeps the agent and the skill apart; format 1 is still read, as it was, until its chains expire.
 *
 * @param version   the token format the chain was read in; a chain is always signed in {@link #VERSION}
 * @param workspace the workspace the chain was minted in
 * @param sessionId the session of the root hop
 * @param entries   one {@link Hop} per admitted hop, oldest first
 * @param issuedAt  epoch seconds of the root hop
 * @param expiresAt epoch seconds after which the chain is refused; fixed at the root, never extended
 * @param caller    the person the run was started for, as the gateway read them from their verified token at
 *                  the root hop; null when the root hop had no verified person. Fixed at the root, like the expiry
 */
public record A2aDelegationChain(int version, String workspace, String sessionId, List<Hop> entries,
                                 long issuedAt, long expiresAt, Caller caller) {

    /**
     * The caller a chain was started for: the subject and issuer of their verified identity-provider token and
     * the groups it named. Only their identity and groups, never a token (BR-003). The groups only ever narrow what a
     * later call may do; they never add a right (BR-001).
     *
     * @param subject the token's {@code sub}; never blank
     * @param issuer  the token's issuer, or null
     * @param groups  the groups the token named; never null
     */
    public record Caller(String subject, String issuer, List<String> groups) {

        public Caller {
            Objects.requireNonNull(subject, "subject");
            groups = groups == null ? List.of() : List.copyOf(groups);
        }

        /** The caller, or null when there is no verified subject. */
        public static Caller of(String subject, String issuer, List<String> groups) {
            return subject == null || subject.isBlank() ? null : new Caller(subject, issuer, groups);
        }

        /** Never the groups' names: the subject's presence and the group count, safe for a log line. */
        @Override
        public String toString() {
            return "Caller[groups=" + groups.size() + "]";
        }
    }

    /** A chain with no recorded caller: what every chain was before it. */
    public A2aDelegationChain(int version, String workspace, String sessionId, List<Hop> entries, long issuedAt,
                              long expiresAt) {
        this(version, workspace, sessionId, entries, issuedAt, expiresAt, null);
    }

    /** The token format the gateway signs: structured entries. */
    public static final int VERSION = 2;

    /** The token format {@code agentId::skill} strings; still read until its chains expire. */
    public static final int VERSION_1 = 1;

    /**
     * One admitted hop: the agent called and the skill invoked, kept apart. A hop with no skill has skill {@code ""}.
     *
     * @param agent the target agent id; never blank
     * @param skill the skill, or {@code ""}
     */
    public record Hop(String agent, String skill) {

        public Hop {
            agent = agent == null ? "" : agent;
            skill = skill == null ? "" : skill;
        }

        public static Hop of(String agent, String skill) {
            return new Hop(agent, skill);
        }

        /**
         * A format-1 entry, read as format 1 always read it: split at the first {@code ::}. Wrong for an agent id with
         * {@code ::} in it, which is why format 2 exists; kept only so chains signed before the upgrade still verify.
         */
        public static Hop fromV1(String entry) {
            int at = entry.indexOf(SEPARATOR);
            return at < 0 ? new Hop(entry, "") : new Hop(entry.substring(0, at), entry.substring(at + SEPARATOR.length()));
        }

        /** {@code agent::skill}, for messages. Never parsed back. */
        public String label() {
            return agent + SEPARATOR + skill;
        }

        @Override
        public String toString() {
            return label();
        }
    }

    /** The message-metadata key the signed chain also travels in, beside the {@code X-Dvara-Delegation} header. */
    public static final String METADATA_KEY = "dvara.delegation";

    /** What a log line shows in place of a token. */
    public static final String REDACTED = "[redacted]";

    /**
     * {@code value} with the value of every {@link #METADATA_KEY} entry replaced by {@link #REDACTED}, at any
     * depth, for a log line or a {@code toString()}. The token is a signed credential of the chain: anyone who reads
     * it can replay it for up to 15 minutes. The input is not changed; a value with no token is returned as it is.
     */
    public static Object redacted(Object value) {
        return holdsToken(value) ? redact(value) : value;
    }

    private static boolean holdsToken(Object node) {
        if (node instanceof java.util.Map<?, ?> map) {
            if (map.containsKey(METADATA_KEY)) {
                return true;
            }
            return map.values().stream().anyMatch(A2aDelegationChain::holdsToken);
        }
        if (node instanceof java.util.Collection<?> list) {
            return list.stream().anyMatch(A2aDelegationChain::holdsToken);
        }
        return false;
    }

    private static Object redact(Object node) {
        if (node instanceof java.util.Map<?, ?> map) {
            java.util.Map<Object, Object> copy = new java.util.LinkedHashMap<>();
            map.forEach((key, value) -> copy.put(key, METADATA_KEY.equals(key) ? REDACTED : redact(value)));
            return copy;
        }
        if (node instanceof java.util.Collection<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            list.forEach(value -> copy.add(redact(value)));
            return copy;
        }
        return node;
    }

    /** Joined an agent id to a skill in a format-1 entry; now only in {@link Hop#label()}. */
    public static final String SEPARATOR = "::";

    public A2aDelegationChain {
        entries = List.copyOf(Objects.requireNonNull(entries, "entries"));
    }

    /** A new chain whose first hop is {@code entry}. */
    public static A2aDelegationChain root(String workspace, String sessionId, Hop entry, long nowEpochSeconds,
                                          long ttlSeconds) {
        return root(workspace, sessionId, entry, nowEpochSeconds, ttlSeconds, null);
    }

    /** A new chain whose first hop is {@code entry}, started for {@code caller} (null for none). */
    public static A2aDelegationChain root(String workspace, String sessionId, Hop entry, long nowEpochSeconds,
                                          long ttlSeconds, Caller caller) {
        return new A2aDelegationChain(VERSION, workspace, sessionId, List.of(entry), nowEpochSeconds,
                nowEpochSeconds + ttlSeconds, caller);
    }

    /**
     * This chain with {@code entry} admitted after its last hop, in the current format. The expiry stays the root's, so
     * a format-1 chain still ends when it would have.
     */
    public A2aDelegationChain append(Hop entry) {
        List<Hop> next = new ArrayList<>(entries);
        next.add(entry);
        return new A2aDelegationChain(VERSION, workspace, sessionId, next, issuedAt, expiresAt, caller);
    }

    /** The entries as {@code agent::skill} labels, for messages. */
    public List<String> labels() {
        return entries.stream().map(Hop::label).toList();
    }

    /** How many hops the chain holds. */
    public int depth() {
        return entries.size();
    }

    /** The agent of the last entry: the only agent the gateway handed this chain to. Null for an empty chain. */
    public String lastAgent() {
        return entries.isEmpty() ? null : entries.get(entries.size() - 1).agent();
    }

    /** The agent ids in order, without skills: what logs and audit events may carry. */
    public List<String> agents() {
        return entries.stream().map(Hop::agent).toList();
    }

    /** Never the token: only the depth and the agents, safe for a log line. */
    @Override
    public String toString() {
        return "A2aDelegationChain[depth=" + depth() + ", agents=" + agents() + "]";
    }
}

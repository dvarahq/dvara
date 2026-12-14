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
package com.dvarahq.a2a.core.governance;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.gateway.core.a2a.A2aPolicy;
import com.dvarahq.gateway.core.a2a.A2aPolicyDecision;
import com.dvarahq.gateway.core.a2a.A2aPolicyEngine;
import com.dvarahq.gateway.core.a2a.A2aPolicyRepository;
import com.dvarahq.gateway.core.a2a.A2aPolicyWarning;
import com.dvarahq.gateway.core.a2a.A2aRequest;
import com.dvarahq.gateway.core.a2a.A2aSkillResolution;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * A2A-native policy engine: evaluates "may source agent A invoke skill S on target agent B?"
 * against the workspace's ACTIVE {@code a2a_policies} (+ platform-global). Reads {@link A2aRequest}
 * directly — no {@code ChatRequest} shoehorn. Default-allow: with no matching rule the hop is allowed. A message
 * hop that names no skill meets every DENY and WARN rule written for a skill, and one whose hints name different
 * skills is denied.
 *
 * <p><b>How policies combine.</b> Each policy is read on its own: inside it the first matching ALLOW or DENY
 * decides, and the WARN rules met before that add warnings. Across policies a DENY in any policy wins. Otherwise the
 * hop is allowed, with the warnings of every policy. So the order the policies arrive in no longer changes the
 * decision: an ALLOW in one policy (a newer workspace policy, say) cannot cancel a DENY in another (a platform
 * policy), and an exception that relaxes a DENY must sit in the same policy, above it. Policies are read in id order,
 * so when two policies deny, the one with the lowest id is reported, the same on every pod.</p>
 *
 * <p>Compiled rules are cached per workspace with a short TTL; {@link #reload()} clears the cache
 * (called by {@code A2aConfigRefresher} when {@code a2a_policies} changes). {@code @Primary} over the NoOp.</p>
 */
public class DefaultA2aPolicyEngine implements A2aPolicyEngine {

    private static final Logger log = LoggerFactory.getLogger(DefaultA2aPolicyEngine.class);
    private static final YAMLMapper YAML = new YAMLMapper();
    private static final long CACHE_TTL_MS = 10_000;

    private final A2aPolicyRepository policyRepository;
    private final ConcurrentHashMap<String, CachedRules> cache = new ConcurrentHashMap<>();

    /**
     * The provenance labels a rule may name. The paid build supplies the list (ContextProvenance); with none,
     * any non-blank name compiles, upper-cased, and matches only a part that carries that label.
     */
    @FunctionalInterface
    public interface ProvenanceLabels {
        java.util.Collection<String> labels();
    }

    private final ProvenanceLabels provenanceLabels;

    public DefaultA2aPolicyEngine(A2aPolicyRepository policyRepository) {
        this(policyRepository, null);
    }

    public DefaultA2aPolicyEngine(A2aPolicyRepository policyRepository, ProvenanceLabels provenanceLabels) {
        this.policyRepository = policyRepository;
        this.provenanceLabels = provenanceLabels;
    }

    @Override
    public A2aPolicyDecision evaluate(A2aRequest request) {
        String workspaceId = request.getWorkspaceId() != null ? request.getWorkspaceId() : "";
        CachedRules compiled = rulesFor(workspaceId);
        // An ACTIVE policy that will not compile refuses every hop it covers. Skipping it served the
        // hop it was written to deny, and nothing can say which hops it would have matched. It stays
        // refused until the policy is fixed or archived; the config refresher reloads on either.
        if (!compiled.broken().isEmpty()) {
            throw new GatewayException("A2A_POLICY_ERROR",
                    "A2A policy " + String.join(", ", compiled.broken())
                            + " cannot be compiled, so this hop is refused. Fix or archive the policy.");
        }
        // Hints that name different skills are refused before any rule is read: policy would judge one skill
        // while the peer may act on another. Refused even with no rules, since the audit record would name a guess.
        if (request.getSkillResolution() == A2aSkillResolution.AMBIGUOUS) {
            request.noteSkillUnresolved("policy:ambiguous");
            return A2aPolicyDecision.deny("This hop names more than one skill. Name one skill, in "
                    + "params.metadata.skill.", null, null);
        }
        List<CompiledPolicy> policies = compiled.policies();
        if (policies.isEmpty()) {
            return A2aPolicyDecision.ALLOW;
        }

        String source = firstNonBlank(request.getSourceAgentId(), request.getPrincipal());
        String target = request.getTargetAgentId();
        String skill = request.getSkill();
        // A message hop that names no skill meets every DENY and WARN rule written for a skill (on its source
        // and target), never an ALLOW rule. Leaving the skill out used to skip those rules, so a "skill: refund →
        // DENY" rule was bypassed by not naming the skill.
        boolean unresolved = request.skillUnresolved();

        // Every policy is read; the first DENY found (lowest policy id) ends evaluation. An ALLOW ends only
        // its own policy. It used to end every policy after it, so the decision hung on which reader loaded the list.
        List<A2aPolicyWarning> warnings = new ArrayList<>();
        for (CompiledPolicy policy : policies) {
            A2aPolicyDecision denied = firstMatch(policy, request, source, target, skill, unresolved, warnings);
            if (denied != null) {
                return denied;
            }
        }
        return warnings.isEmpty() ? A2aPolicyDecision.ALLOW : A2aPolicyDecision.allowWithWarnings(warnings);
    }

    /**
     * Reads one policy, first match wins. Returns the DENY decision when the policy denies, otherwise {@code null}
     * (it allowed the hop or matched nothing); WARN rules met before the deciding rule are added to {@code warnings}.
     */
    private static A2aPolicyDecision firstMatch(CompiledPolicy policy, A2aRequest request, String source,
                                                String target, String skill, boolean unresolved,
                                                List<A2aPolicyWarning> warnings) {
        for (CompiledRule rule : policy.rules()) {
            // A rule scoped to an end user or tag values applies only to hops that carry them.
            if (!rule.matchesAttribution(request)) {
                continue;
            }
            boolean byUnresolvedSkill = false;
            if (!rule.matches(source, target, skill)) {
                if (!unresolved || rule.skill() == null || rule.effect == Effect.ALLOW
                        || !rule.matchesAgents(source, target)) {
                    continue;
                }
                byUnresolvedSkill = true;
                request.noteSkillUnresolved("policy:" + rule.policyId + "/" + rule.ruleId);
            }
            switch (rule.effect) {
                case DENY -> {
                    String reason = rule.reason != null ? rule.reason : "Denied by A2A policy";
                    return A2aPolicyDecision.deny(byUnresolvedSkill
                                    ? reason + " (this hop names no skill, so the rule for skill '"
                                            + rule.skillPattern + "' applies; name the skill in params.metadata.skill)"
                                    : reason,
                            rule.policyId, rule.ruleId);
                }
                case ALLOW -> {
                    return null;
                }
                case WARN -> warnings.add(new A2aPolicyWarning("WARN",
                        rule.reason != null ? rule.reason : "A2A policy warning",
                        rule.policyId, rule.ruleId));
            }
        }
        return null;
    }

    @Override
    public void reload() {
        cache.clear();
    }

    private CachedRules rulesFor(String workspaceId) {
        CachedRules cached = cache.get(workspaceId);
        if (cached != null && (System.currentTimeMillis() - cached.builtAt) < CACHE_TTL_MS) {
            return cached;
        }
        List<String> broken = new ArrayList<>();
        List<CompiledPolicy> compiled = compile(policyRepository.findActiveForWorkspace(workspaceId), broken);
        CachedRules built = new CachedRules(compiled, List.copyOf(broken), System.currentTimeMillis());
        cache.put(workspaceId, built);
        return built;
    }

    private List<CompiledPolicy> compile(List<A2aPolicy> policies, List<String> broken) {
        // Id order, whatever order the reader returned: the bundle and the database list policies
        // differently, and the reported DENY and the warning order must not depend on which one loaded them.
        List<A2aPolicy> byId = new ArrayList<>(policies);
        byId.sort(Comparator.comparing(A2aPolicy::getId, Comparator.nullsLast(Comparator.naturalOrder())));
        List<CompiledPolicy> out = new ArrayList<>();
        for (A2aPolicy policy : byId) {
            if (policy.getDsl() == null || policy.getDsl().isBlank()) {
                continue;
            }
            try {
                DslRoot root = YAML.readValue(policy.getDsl(), DslRoot.class);
                if (root.rules == null) {
                    continue;
                }
                List<CompiledRule> rules = new ArrayList<>();
                for (int i = 0; i < root.rules.size(); i++) {
                    DslRule r = root.rules.get(i);
                    Effect effect = Effect.parse(r.effect);
                    if (effect == null) {
                        // An unknown effect used to read as ALLOW, and a matching ALLOW ends its policy
                        //, so one misspelled rule switched off every DENY rule after it.
                        log.warn("A2A policy '{}' ({}) rule {} has effect '{}', which is not ALLOW, DENY or WARN "
                                + "— treating it as DENY.", policy.getName(), policy.getId(), i, r.effect);
                        effect = Effect.DENY;
                    }
                    DslMatch m = r.match != null ? r.match : new DslMatch();
                    Map<String, Pattern> tagPatterns = new java.util.LinkedHashMap<>();
                    if (m.tags != null) {
                        m.tags.forEach((k, v) -> tagPatterns.put(k, globRequired(v)));
                    }
                    rules.add(new CompiledRule(glob(m.source), glob(m.target), glob(m.skill), m.skill,
                            glob(m.endUser), Map.copyOf(tagPatterns),
                            m.auth != null ? glob(m.auth.sub) : null, m.auth != null ? glob(m.auth.groups) : null,
                            m.provenance != null ? m.provenance.untrusted : null,
                            m.provenance != null ? label(m.provenance.label, provenanceLabels) : null,
                            effect, r.reason, policy.getId(), "rule-" + i));
                }
                out.add(new CompiledPolicy(List.copyOf(rules)));
            } catch (Exception e) {
                // Recorded, not skipped: evaluate() refuses every hop this policy covers until it
                // is fixed or archived. Skipping it used to serve the hops it was written to deny.
                broken.add("'" + policy.getName() + "' (" + policy.getId() + ")");
                log.warn("A2A policy '{}' ({}) cannot be compiled, so every hop it covers is refused with "
                        + "A2A_POLICY_ERROR until it is fixed or archived: {}",
                        policy.getName(), policy.getId(), e.getMessage());
            }
        }
        return out;
    }

    /**
     * A provenance label a rule names, upper-cased; one that is not a label refuses to compile, so a typo
     * never reads as "no condition".
     */
    private static String label(String value, ProvenanceLabels known) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String name = value.trim().toUpperCase(java.util.Locale.ROOT);
        java.util.Collection<String> labels = known == null ? null : known.labels();
        if (labels != null && !labels.contains(name)) {
            throw new IllegalArgumentException("provenance label '" + value + "' is not one of " + labels);
        }
        return name;
    }

    /** null / blank / "*" → match-any (null Pattern); else a glob compiled to a regex. */
    private static Pattern glob(String pattern) {
        if (pattern == null || pattern.isBlank() || "*".equals(pattern)) {
            return null;
        }
        StringBuilder regex = new StringBuilder("^");
        for (char c : pattern.toCharArray()) {
            if (c == '*') regex.append(".*");
            else regex.append(Pattern.quote(String.valueOf(c)));
        }
        regex.append("$");
        return Pattern.compile(regex.toString());
    }

    /** A tag's pattern: {@code *} or blank still requires the tag to be present. */
    private static Pattern globRequired(String pattern) {
        Pattern p = glob(pattern);
        return p != null ? p : Pattern.compile("^.+$");
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a;
        return b;
    }

    private enum Effect {
        ALLOW, DENY, WARN;
        /** An absent effect is ALLOW, as before; one this engine cannot read is null. */
        static Effect parse(String s) {
            if (s == null) return ALLOW;
            try {
                return valueOf(s.trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }

    private record CompiledRule(Pattern source, Pattern target, Pattern skill, String skillPattern,
                                Pattern endUser, Map<String, Pattern> tags,
                                Pattern authSub, Pattern authGroups,
                                Boolean provenanceUntrusted, String provenanceLabel,
                                Effect effect, String reason, String policyId, String ruleId) {
        /**
         * The hop's end user and tags as the caller named them (tags as recorded: its own, {@code user},
         * {@code session}). Caller-asserted: a rule may scope a skill to a customer, never prove who the caller is.
         */
        boolean matchesAttribution(A2aRequest request) {
            // The verified user token's sub and groups (context.auth.sub / context.auth.groups); a rule that
            // names either applies only to a hop whose user token verified.
            if (!match(authSub, request.getAuthSubject())) {
                return false;
            }
            if (authGroups != null && (request.getAuthGroups() == null
                    || request.getAuthGroups().stream().noneMatch(g -> authGroups.matcher(g).matches()))) {
                return false;
            }
            // The session's untrusted content (context.provenance): unread marks count as none.
            List<String> labels = request.getProvenanceLabels() != null ? request.getProvenanceLabels() : List.of();
            if (provenanceUntrusted != null && provenanceUntrusted != !labels.isEmpty()) {
                return false;
            }
            if (provenanceLabel != null && !labels.contains(provenanceLabel)) {
                return false;
            }
            if (endUser == null && tags.isEmpty()) {
                return true;
            }
            var attribution = request.getAttribution();
            if (!match(endUser, attribution != null ? attribution.endUser() : null)) {
                return false;
            }
            Map<String, String> recorded = request.recordedTags();
            for (var e : tags.entrySet()) {
                if (!match(e.getValue(), recorded != null ? recorded.get(e.getKey()) : null)) {
                    return false;
                }
            }
            return true;
        }

        boolean matches(String src, String tgt, String skl) {
            return match(source, src) && match(target, tgt) && match(skill, skl);
        }
        /** The rule's source and target match, whatever its skill. */
        boolean matchesAgents(String src, String tgt) {
            return match(source, src) && match(target, tgt);
        }
        private static boolean match(Pattern p, String value) {
            if (p == null) return true;               // wildcard
            if (value == null) return false;          // specific pattern, no value
            return p.matcher(value).matches();
        }
    }

    /** One policy's rules, in the order its author wrote them: inside a policy the first match decides. */
    private record CompiledPolicy(List<CompiledRule> rules) {
    }

    private record CachedRules(List<CompiledPolicy> policies, List<String> broken, long builtAt) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private static final class DslRoot {
        public List<DslRule> rules;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private static final class DslRule {
        public DslMatch match;
        public String effect;
        public String reason;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private static final class DslMatch {
        public String source;
        public String target;
        public String skill;
        /** The caller's end user, a glob. */
        @com.fasterxml.jackson.annotation.JsonProperty("end_user")
        public String endUser;
        /** Tag key to glob; every one must match. */
        public Map<String, String> tags;
        /** The verified user token: {@code sub} and any one of its {@code groups}, globs. */
        public DslAuth auth;
        /** The session's provenance: {@code untrusted} (true or false) and a {@code label} it holds. */
        public DslProvenance provenance;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private static final class DslProvenance {
        public Boolean untrusted;
        public String label;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private static final class DslAuth {
        public String sub;
        public String groups;
    }
}

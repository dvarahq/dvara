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
package com.dvarahq.policy;

import com.dvarahq.core.policy.Policy;
import com.dvarahq.policy.dsl.ConditionDsl;
import com.dvarahq.policy.dsl.PolicyDsl;
import com.dvarahq.policy.dsl.RuleDsl;
import com.dvarahq.policy.rule.MaxTokensRule;
import com.dvarahq.policy.rule.ModelAllowlistRule;
import com.dvarahq.policy.rule.ModelDenylistRule;
import com.dvarahq.policy.rule.PolicyRule;
import com.dvarahq.policy.rule.ToolAllowlistRule;
import com.dvarahq.policy.rule.ToolDenylistRule;
import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class PolicyCompiler {

    /** Condition kinds this class compiles itself; everything else must be claimed by a contributor. */
    private static final Set<String> BUILT_IN = Set.of("model", "max_tokens", "tools");

    private final List<ConditionCompiler> conditionCompilers;

    /**
     * Compiles only the built-in kinds. Anything else has to be contributed, and anything unclaimed
     * is refused at compile time rather than compiled into a matcher that never fires.
     */
    public PolicyCompiler() {
        this(List.of());
    }

    public PolicyCompiler(List<ConditionCompiler> conditionCompilers) {
        this.conditionCompilers = List.copyOf(conditionCompilers);
    }

    private Set<String> supportedConditionNames() {
        var all = new java.util.TreeSet<>(BUILT_IN);
        conditionCompilers.forEach(c -> all.addAll(c.supportedConditions()));
        return all;
    }

    /** The first condition present in the DSL that nothing here can compile, or null. */
    private String unclaimedConditions(ConditionDsl c) {
        Set<String> supported = supportedConditionNames();
        if (c.getDataResidency() != null && !supported.contains("data_residency")) {
            return "data_residency";
        }
        if (c.getTimeOfDay() != null && !supported.contains("time_of_day")) {
            return "time_of_day";
        }
        if (c.getBudgetUtilization() != null && !supported.contains("budget_utilization")) {
            return "budget_utilization";
        }
        if (c.getMcpServer() != null && !supported.contains("mcp_server")) {
            return "mcp_server";
        }
        if (c.getMcpTool() != null && !supported.contains("mcp_tool")) {
            return "mcp_tool";
        }
        if (c.getMcpArg() != null && !supported.contains("mcp_arg")) {
            return "mcp_arg";
        }
        return null;
    }


    /** Allowed `action:` values on a rule. Anything else is rejected at compile
     *  time so authoring typos (e.g. lowercase `warn`, made-up `shadow`) surface
     *  immediately instead of silently falling through to DENY. SHADOW is a
     *  policy-LIFECYCLE status (PolicyStatus.SHADOW), not a per-rule action. REQUIRE_APPROVAL holds the request
     *  for a person; a build with no approval gate refuses it. */
    private static final Set<String> ALLOWED_ACTIONS = Set.of("DENY", "WARN_AGENT", "REQUIRE_APPROVAL");

    private final ObjectMapper yamlMapper = new ObjectMapper(new YAMLFactory());

    public CompiledPolicy compile(Policy policy) {
        PolicyDsl dsl = parseDsl(policy.getDsl(), policy.getId());
        List<CompiledRule> rules = compileRules(dsl);
        return new CompiledPolicy(policy.getId(), policy.getWorkspaceId(), policy.getStatus(), rules);
    }

    public CompiledPolicy compileDsl(String dslString) {
        PolicyDsl dsl = parseDsl(dslString);
        List<CompiledRule> rules = compileRules(dsl);
        return new CompiledPolicy(null, null, null, rules);
    }

    /**
     * Parse a policy's YAML into the DSL model.
     *
     * <p>Public so that other modules read a policy through the same parser this compiler uses; a
     * second parser would drift on exactly the malformed input where it matters most.</p>
     */
    public PolicyDsl parseDsl(String dslString) {
        return parseDsl(dslString, null);
    }

    /** As {@link #parseDsl(String)}, naming the policy in an error when its id is known. */
    private PolicyDsl parseDsl(String dslString, String policyId) {
        try {
            PolicyDsl dsl = yamlMapper.readValue(dslString, PolicyDsl.class);
            requireSupportedVersion(dsl);
            return dsl;
        } catch (PolicyCompilationException e) {
            throw e;
        } catch (UnrecognizedPropertyException e) {
            // Name the unknown key and add a hint. Jackson's own message for an unknown
            // property is a dense stack trace, and a typo on a known field (or a key that is
            // not part of the DSL, such as `conditions: { workspace: X }`) is the most common
            // authoring mistake.
            String key = e.getPropertyName();
            if (key != null && RESERVED_KEYS.contains(key.toLowerCase())) {
                throw new PolicyCompilationException("'" + key + "' is reserved for a later version of the policy "
                        + "DSL and cannot be used in version " + SUPPORTED_VERSION + locationSuffix(e) + ".", e);
            }
            String hint = hintForUnknownKey(key);
            String inCondition = unknownKeyInConditions(e, dslString, policyId);
            if (inCondition != null) {
                throw new PolicyCompilationException(inCondition + (hint == null ? "" : " " + hint), e);
            }
            throw new PolicyCompilationException(
                    "Unknown key '" + key + "' in policy DSL"
                            + locationSuffix(e) + "."
                            + (hint == null ? "" : " " + hint),
                    e);
        } catch (JsonMappingException e) {
            throw new PolicyCompilationException(
                    "Failed to parse policy DSL" + locationSuffix(e) + ": " + e.getOriginalMessage(),
                    e);
        } catch (Exception e) {
            throw new PolicyCompilationException("Failed to parse policy DSL: " + e.getMessage(), e);
        }
    }

    /** The DSL version this compiler reads. A policy that names no version is read as this one. */
    public static final String SUPPORTED_VERSION = "1";

    /**
     * Keys a later DSL version will give a meaning to: extension and version predicates, retention floors, residency
     * modes, fail-mode declarations, evaluation gates and semantic predicates. They are refused in version 1, with a
     * message that says why, so a policy written today cannot use one in a way a later version reads differently.
     * The published grammar ({@code policy-dsl/v1.schema.json}) lists them.
     */
    public static final Set<String> RESERVED_KEYS = Set.of("extension", "extensions", "protocol_version",
            "retention", "retention_floor", "residency_mode", "fail_mode", "eval_gate", "semantic", "intent");

    private static void requireSupportedVersion(PolicyDsl dsl) {
        if (dsl == null || dsl.getVersion() == null) {
            return;
        }
        String version = dsl.getVersion().trim();
        if (!version.equals(SUPPORTED_VERSION) && !version.equals(SUPPORTED_VERSION + ".0")) {
            throw new PolicyCompilationException("Policy DSL version '" + version + "' is not supported: this "
                    + "gateway reads version " + SUPPORTED_VERSION + ".", null);
        }
    }

    /** Hand-picked hints for the most common authoring mistakes. Returning
     *  null means no hint — the unknown-key message is still emitted. */
    private static String hintForUnknownKey(String key) {
        if (key == null) return null;
        return switch (key.toLowerCase()) {
            case "workspace", "workspaces", "workspace_id", "workspaceid" ->
                    "Workspace scoping is at the policy entity level (set `workspaceId` on the policy when creating it), "
                            + "not a per-rule condition.";
            case "shadow" ->
                    "SHADOW is a policy-lifecycle status (PolicyStatus.SHADOW), not a per-rule action, "
                            + "and this build evaluates only ACTIVE policies.";
            case "warn" ->
                    "Did you mean `WARN_AGENT`? Action strings are case-insensitive but must be one of "
                            + ALLOWED_ACTIONS + ".";
            case "condition" -> "Did you mean `conditions:` (plural)?";
            case "rule" -> "Did you mean `rules:` (plural)?";
            default -> null;
        };
    }

    /**
     * The message for an unknown key inside a rule's {@code conditions:} block, or null when the key is elsewhere.
     *
     * <p>It names the policy (when known), the rule, the condition, the unknown field and the fields the condition
     * takes. The fields come from the DSL class Jackson was reading, so a new condition, or a new field on one, is
     * covered without a list kept here.
     */
    private String unknownKeyInConditions(UnrecognizedPropertyException e, String dslString, String policyId) {
        List<JsonMappingException.Reference> path = e.getPath();
        int ruleIndex = -1;
        int conditionsAt = -1;
        for (int i = 0; i + 1 < path.size(); i++) {
            if (ruleIndex < 0 && "rules".equals(path.get(i).getFieldName()) && path.get(i + 1).getIndex() >= 0) {
                ruleIndex = path.get(i + 1).getIndex();
            } else if (ruleIndex >= 0 && "conditions".equals(path.get(i).getFieldName())) {
                conditionsAt = i;
                break;
            }
        }
        if (conditionsAt < 0 || conditionsAt + 1 >= path.size()) {
            return null;
        }
        String rule = ruleLabel(dslString, ruleIndex);
        String subject = (policyId == null ? "Rule " : "Policy '" + policyId + "', rule ") + rule;
        String known = String.join(", ", e.getKnownPropertyIds() == null ? List.of()
                : e.getKnownPropertyIds().stream().map(String::valueOf).sorted().toList());
        String condition = path.get(conditionsAt + 1).getFieldName();
        if (conditionsAt + 2 == path.size()) {
            return subject + " has no condition '" + condition + "'" + locationSuffix(e)
                    + ". Conditions are: " + known + ".";
        }
        // The field, relative to the condition: `max`, or `rules[0].nam` inside mcp_arg.
        StringBuilder field = new StringBuilder();
        String at = "";
        for (int i = conditionsAt + 2; i < path.size(); i++) {
            JsonMappingException.Reference ref = path.get(i);
            if (ref.getFieldName() != null) {
                if (i == path.size() - 1) {
                    at = field.toString();
                }
                field.append(field.isEmpty() ? "" : ".").append(ref.getFieldName());
            } else if (ref.getIndex() >= 0) {
                field.append('[').append(ref.getIndex()).append(']');
            }
        }
        return subject + ": the condition '" + condition + "' has no field '" + field + "'" + locationSuffix(e)
                + ". The fields it takes" + (at.isEmpty() ? "" : " in '" + at + "'") + ": " + known + ".";
    }

    /** {@code 'id'} of the rule at this index, or its position when it has no id. */
    private String ruleLabel(String dslString, int ruleIndex) {
        try {
            String id = yamlMapper.readTree(dslString).path("rules").path(ruleIndex).path("id").asText(null);
            if (id != null && !id.isBlank()) {
                return "'" + id + "'";
            }
        } catch (Exception ignored) {
            // The YAML was read once already, up to the unknown key; fall back to the position.
        }
        return "rules[" + ruleIndex + "]";
    }

    private static String locationSuffix(JsonMappingException e) {
        JsonLocation loc = e.getLocation();
        if (loc == null) return "";
        return " (line " + loc.getLineNr() + ", column " + loc.getColumnNr() + ")";
    }

    private List<CompiledRule> compileRules(PolicyDsl dsl) {
        if (dsl.getRules() == null) {
            return List.of();
        }
        return dsl.getRules().stream()
                .map(this::compileRule)
                .toList();
    }

    private CompiledRule compileRule(RuleDsl rule) {
        PolicyRule matcher = buildMatcher(rule);
        String action = rule.getAction() != null ? rule.getAction() : "DENY";
        String normalizedAction = action.toUpperCase();
        if (!ALLOWED_ACTIONS.contains(normalizedAction)) {
            throw new PolicyCompilationException(
                    "Rule '" + rule.getId() + "' has unknown action '" + action + "'. "
                            + "Allowed actions are " + ALLOWED_ACTIONS + " (case-insensitive). "
                            + "Note: SHADOW is a policy-lifecycle status, not a per-rule action, "
                            + "and this build evaluates only ACTIVE policies.",
                    null);
        }
        String message = switch (normalizedAction) {
            case "WARN_AGENT" -> rule.getWarnMessage();
            case "REQUIRE_APPROVAL" -> rule.getApprovalMessage();
            default -> rule.getDenyMessage();
        };
        return new CompiledRule(
                rule.getId(),
                rule.getPriority(),
                normalizedAction,
                message,
                matcher,
                testsBudget(rule));
    }

    /**
     * Whether a rule tests budget use: a {@code budget_utilization} condition, or an expression that reads a
     * {@code budget.} variable. Its warning is then a budget warning; any other rule's is a policy warning.
     */
    static boolean testsBudget(RuleDsl rule) {
        if (rule.getConditions() != null && rule.getConditions().getBudgetUtilization() != null) {
            return true;
        }
        return rule.getExpression() != null && rule.getExpression().contains("budget.");
    }

    private PolicyRule buildMatcher(RuleDsl rule) {
        // `expression:` and `conditions:` are mutually exclusive at the
        // rule level. A rule must specify exactly one of them; specifying
        // both is ambiguous (which matcher wins?), specifying neither is a
        // no-op rule that's almost certainly an authoring mistake.
        boolean hasExpression = rule.getExpression() != null && !rule.getExpression().isBlank();
        boolean hasConditions = rule.getConditions() != null;
        if (hasExpression && hasConditions) {
            throw new PolicyCompilationException(
                    "Rule '" + rule.getId() + "' specifies both `expression:` (CEL) and "
                            + "`conditions:` (closed-form matchers). They are mutually exclusive — "
                            + "use one or the other, not both.",
                    null);
        }
        if (!hasExpression && !hasConditions) {
            throw new PolicyCompilationException(
                    "Rule '" + rule.getId() + "' has no `expression:` or `conditions:` block — "
                            + "a rule with no matcher would either never fire or always fire, "
                            + "which is almost certainly an authoring mistake.",
                    null);
        }
        if (hasExpression) {
            return buildCelMatcher(rule);
        }

        ConditionDsl conditions = rule.getConditions();

        List<PolicyRule> matchers = new ArrayList<>();

        if (conditions.getModel() != null) {
            var model = conditions.getModel();
            if (model.getAllowlist() != null && !model.getAllowlist().isEmpty()) {
                matchers.add(new ModelAllowlistRule(new HashSet<>(model.getAllowlist())));
            }
            if (model.getDenylist() != null && !model.getDenylist().isEmpty()) {
                matchers.add(new ModelDenylistRule(new HashSet<>(model.getDenylist())));
            }
        }

        if (conditions.getMaxTokens() != null && conditions.getMaxTokens().getLimit() > 0) {
            matchers.add(new MaxTokensRule(conditions.getMaxTokens().getLimit()));
        }

        if (conditions.getTools() != null) {
            var tools = conditions.getTools();
            if (tools.getDenylist() != null && !tools.getDenylist().isEmpty()) {
                matchers.add(new ToolDenylistRule(new HashSet<>(tools.getDenylist())));
            }
            if (tools.getAllowlist() != null && !tools.getAllowlist().isEmpty()) {
                matchers.add(new ToolAllowlistRule(new HashSet<>(tools.getAllowlist())));
            }
        }

        // Everything above is built in: model allow/deny, a token ceiling, tool allow/deny. Every
        // other condition kind belongs to a contributed compiler, and a kind nobody claims is refused
        // rather than compiled into a matcher that never fires. Refusal reaches an author on write,
        // through the Console's validateDsl; a matcher that never fires reaches nobody.
        for (ConditionCompiler contributor : conditionCompilers) {
            matchers.addAll(contributor.compile(conditions, rule));
        }

        String unclaimed = unclaimedConditions(conditions);
        if (unclaimed != null) {
            throw new PolicyCompilationException(
                    "Rule '" + rule.getId() + "' uses the condition '" + unclaimed + "', which is not "
                            + "available in this build. Conditions this build compiles: "
                            + String.join(", ", supportedConditionNames()) + ".",
                    null);
        }

        // A block whose conditions set nothing to check (an empty list, a max_tokens limit of zero or less, an
        // empty model or tools block) produces no matcher. Compiled, it would never fire, and the policy would
        // look active while checking nothing, so it is refused the same way an unclaimed condition is.
        if (matchers.isEmpty()) {
            throw new PolicyCompilationException(
                    "Rule '" + rule.getId() + "' has a `conditions:` block that sets nothing to check, so it "
                            + "could never fire. An empty allowlist or denylist, a `max_tokens` limit of zero "
                            + "or less, and an empty `model:` or `tools:` block each check nothing. Give the "
                            + "condition a value, or remove the rule.",
                    null);
        }
        if (matchers.size() == 1) {
            return matchers.getFirst();
        }
        // Composite: all conditions must match
        return (ctx, req) -> matchers.stream().allMatch(m -> m.matches(ctx, req));
    }

    /**
     * CEL is compiled by a contributor, not by this class. It is not a condition kind (it replaces
     * the whole {@code conditions:} block), so it is asked for separately, and a build with no
     * contributor that handles expressions refuses rather than compiling one that cannot evaluate.
     */
    private PolicyRule buildCelMatcher(RuleDsl rule) {
        for (ConditionCompiler contributor : conditionCompilers) {
            if (contributor.supportsExpressions()) {
                return contributor.compileExpression(rule);
            }
        }
        throw new PolicyCompilationException(
                "Rule '" + rule.getId() + "' uses `expression:` (CEL), which is not available in "
                        + "this build. Express the rule with a `conditions:` block instead — this "
                        + "build compiles: " + String.join(", ", supportedConditionNames()) + ".",
                null);
    }

    public static class PolicyCompilationException extends RuntimeException {
        public PolicyCompilationException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
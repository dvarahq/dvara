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
package com.dvarahq.gateway.core.workspace.settings;

/**
 * One entry of a workspace governance list that was a comma-separated string inside the JSONB map.
 *
 * <p><b>Why these are rows and not a column.</b> {@code approval.required-tools} and
 * {@code ip-access.denylist} were single strings that every reader split on commas and trimmed,
 * independently. Nothing validated an entry, so a malformed CIDR or a stray comma produced a rule that
 * silently matched nothing — an approval gate or an IP denylist that looks configured and is not.
 *
 * <p>As rows each entry is individually valid, individually removable, and countable. "How many
 * workspaces deny this CIDR" becomes a query.
 *
 * <p><b>Why it is not the open type it was carved out of.</b> That enum carried eight kinds; the two
 * content-filtering ones are {@code ContentRule} in the open core, read by the content filter that
 * ships there. The six here gate MCP and A2A approvals and IP access, and every engine that acts on
 * them is commercial. The table still holds all eight — same row shape, different vocabularies over it
 * — so the {@code kind} strings are deliberately identical on both sides.
 *
 * @param kind  which list this belongs to — see {@link Kind}
 * @param value the pattern, glob, id or CIDR, already trimmed and non-blank
 */
public record GovernanceRule(String workspaceId, Kind kind, String value) {

    public GovernanceRule {
        value = value == null ? null : value.trim();
    }

    /**
     * The lists that moved.
     *
     * <p>One enum across two domains rather than two, because the storage shape is identical and the
     * alternative is two tables that differ only in their name. The domain is carried by the kind, so a
     * query for "every approval rule" is still one predicate.
     */
    public enum Kind {
        /** MCP tool globs requiring human approval — {@code approval.required-tools}. */
        APPROVAL_TOOL,
        /** MCP server ids requiring approval — {@code approval.required-servers}. */
        APPROVAL_SERVER,
        /** A2A skill globs requiring approval — {@code approval.required-skills}. */
        APPROVAL_SKILL,
        /** A2A target-agent ids requiring approval — {@code approval.required-agents}. */
        APPROVAL_AGENT,
        /** CIDRs allowed to reach this workspace — {@code ip-access.allowlist}. */
        IP_ALLOW,
        /** CIDRs refused — {@code ip-access.denylist}. */
        IP_DENY;

        /** The legacy metadata key this kind was read from, for the migration bridge. */
        public String metadataKey() {
            return switch (this) {
                case APPROVAL_TOOL -> "approval.required-tools";
                case APPROVAL_SERVER -> "approval.required-servers";
                case APPROVAL_SKILL -> "approval.required-skills";
                case APPROVAL_AGENT -> "approval.required-agents";
                case IP_ALLOW -> "ip-access.allowlist";
                case IP_DENY -> "ip-access.denylist";
            };
        }
    }
}

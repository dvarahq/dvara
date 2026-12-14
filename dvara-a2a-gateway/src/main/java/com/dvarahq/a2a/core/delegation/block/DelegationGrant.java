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

/**
 * One entry of a block's {@code authorization_details} (RFC 9396; design § 2 and § 4).
 *
 * <p>v1 knows one {@code type}, {@value #TYPE_A2A_SKILL}. {@code target} and {@code skill} are globs in the restricted
 * grammar of § 4: a literal, or a literal followed by one trailing {@code *}. {@code *} alone means "any", and it is
 * the only way to say so: a blank pattern is refused, never read as "any". Any other {@code type}, an empty value or an
 * interior or repeated {@code *} is refused with reason {@code malformed}. Values are kept exactly, never trimmed.
 */
public record DelegationGrant(String type, String target, String skill) {

    /** The one grant type v1 knows: an A2A target agent and a skill on it. */
    public static final String TYPE_A2A_SKILL = "dvara-a2a-skill";

    public DelegationGrant {
        if (!TYPE_A2A_SKILL.equals(type)) {
            throw DelegationFormatException.malformed("grant type is not " + TYPE_A2A_SKILL);
        }
        requireGlob(target, "target");
        requireGlob(skill, "skill");
    }

    /** A {@value #TYPE_A2A_SKILL} grant. */
    public static DelegationGrant a2aSkill(String target, String skill) {
        return new DelegationGrant(TYPE_A2A_SKILL, target, skill);
    }

    private static void requireGlob(String glob, String member) {
        if (glob == null || glob.isEmpty()) {
            throw DelegationFormatException.malformed("grant " + member + " is empty; use * for any");
        }
        int star = glob.indexOf('*');
        if (star >= 0 && star != glob.length() - 1) {
            throw DelegationFormatException.malformed("grant " + member + " has a * that is not the last character");
        }
    }
}

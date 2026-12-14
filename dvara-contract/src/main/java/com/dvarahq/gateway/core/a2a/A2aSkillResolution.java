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

/**
 * How the skill a hop invokes was found. The A2A wire has no skill field of its own, so the gateway reads it
 * from the caller's hints ({@code params.metadata.skill}, {@code params.message.metadata.skill}, {@code params.skill}).
 * A hop whose skill is {@link #ABSENT} or {@link #AMBIGUOUS} is never treated as "allowed with no skill": a missing
 * skill meets every restrictive skill rule, and conflicting skills are refused.
 */
public enum A2aSkillResolution {
    /** One skill was named (in one place, or the same value in several). */
    RESOLVED,
    /** A message hop named no skill. */
    ABSENT,
    /** The hints named different skills, or a skill that is not a single string. */
    AMBIGUOUS,
    /** The operation invokes no skill: a task operation on an existing task. */
    NOT_APPLICABLE
}

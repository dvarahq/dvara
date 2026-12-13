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
package com.dvarahq.gateway.core.network;

/**
 * Result of an IP access control evaluation.
 *
 * @param allowed whether the request is allowed
 * @param reason  human-readable reason (especially useful for denials)
 */
public record IpAccessDecision(boolean allowed, String reason) {

    public static final IpAccessDecision ALLOW = new IpAccessDecision(true, "allowed");

    public static IpAccessDecision deny(String reason) {
        return new IpAccessDecision(false, reason);
    }
}
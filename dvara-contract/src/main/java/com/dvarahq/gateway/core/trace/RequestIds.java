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
package com.dvarahq.gateway.core.trace;

import java.util.regex.Pattern;

/**
 * The check a caller-supplied trace or session id must pass before it is used.
 *
 * <p>The same rule the open gateway's trace filter applies: 1 to 128 characters of letters, digits
 * and {@code ._:-}. The MCP and A2A planes apply it too, so an id that the open filter would refuse
 * cannot reach the log context through a plane filter instead. The open constant is not public, so
 * the pattern is stated here once for both planes.
 */
public final class RequestIds {

    /** Kept identical to the open trace filter's pattern. */
    public static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9._:-]{1,128}");

    private RequestIds() {
    }

    /** True when {@code id} may be copied into the request, the response and the log context. */
    public static boolean isSafe(String id) {
        return id != null && SAFE_ID.matcher(id).matches();
    }

    /**
     * The id when it passes the check, otherwise {@code null}: a session id that fails is treated as
     * absent, so the request joins no session, as it does on the LLM plane.
     */
    public static String checked(String id) {
        return isSafe(id) ? id : null;
    }
}

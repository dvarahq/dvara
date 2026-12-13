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
package com.dvarahq.gateway.core.mcp;

import com.dvarahq.core.pii.PiiEntity;
import com.dvarahq.core.pii.PiiTokenizationUnavailableException;

import java.util.List;

/**
 * Reversible tokens for personal data in a caller's arguments, when a workspace asks the MCP plane for
 * {@code TOKENIZE}, and how the plane names what it found.
 *
 * <p>{@link #UNAVAILABLE} is the default where nothing else is installed. There is no place to keep the original
 * values, so it makes no token: the plane refuses the call, as the LLM plane does with no token vault.
 */
public interface McpPiiTokens {

    /**
     * Replaces the span of each entity in {@code text} with a token that can be restored.
     *
     * @param text        the text the entities were found in
     * @param entities    what was found, with offsets into {@code text}
     * @param workspaceId the calling workspace
     * @return the text with each entity replaced
     * @throws PiiTokenizationUnavailableException when no token can be made now; the plane then refuses the call
     */
    String tokenize(String text, List<PiiEntity> entities, String workspaceId);

    /** The name an entity is reported under, in an audit record or an error message. Never its value. */
    default String typeName(PiiEntity entity) {
        return entity.type() == null ? "PII" : entity.type().name();
    }

    /** No token vault: every request for a token is refused, and nothing is kept. */
    McpPiiTokens UNAVAILABLE = new McpPiiTokens() {
        @Override
        public String tokenize(String text, List<PiiEntity> entities, String workspaceId) {
            throw new PiiTokenizationUnavailableException("no token vault is installed");
        }

        @Override
        public String toString() {
            return "McpPiiTokens.UNAVAILABLE";
        }
    };
}

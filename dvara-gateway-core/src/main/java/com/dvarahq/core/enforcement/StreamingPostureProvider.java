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
package com.dvarahq.core.enforcement;

import java.util.List;

/** Resolves the immutable enforcement posture before a streamed response is read. */
@FunctionalInterface
public interface StreamingPostureProvider {

    StreamingPosture resolve(String workspaceId, List<String> groundingSources);

    /**
     * Whether the workspace checks replies for long copies of its requests' retrieved context. Off unless a
     * provider reads the workspace's settings.
     */
    default RetrievedContextCheck retrievedContextCheck(String workspaceId) {
        return RetrievedContextCheck.OFF;
    }
}

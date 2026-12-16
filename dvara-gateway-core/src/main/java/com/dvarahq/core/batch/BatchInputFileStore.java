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
package com.dvarahq.core.batch;

import java.time.Instant;
import java.util.Optional;

/**
 * Keeps a batch input file for a provider that takes no file upload of its own.
 *
 * <p>Some providers take a batch's requests in the submit call and have no Files API to hold them before that.
 * The gateway still offers the two steps of the OpenAI Batch API: the caller uploads a file, then creates a batch
 * from its id. A provider of that kind puts the uploaded file here and reads it back when the batch is created.
 *
 * <p>An implementation keeps a file for a limited time and refuses one that is too large, with a
 * {@link com.dvarahq.core.exception.GatewayException} the caller can act on. The default keeps files in the
 * memory of one process, so it serves one gateway instance. A gateway that runs several instances behind a load
 * balancer registers a store they share.
 */
public interface BatchInputFileStore {

    /**
     * Keeps a file.
     *
     * @param id          the file's id, made by the caller and unique
     * @param workspaceId the workspace that uploaded it, or null when none is known
     * @param filename    the name the caller gave the file
     * @param content     the file's bytes
     * @return the file as kept, with the time it expires
     * @throws com.dvarahq.core.exception.GatewayException {@code INPUT_TOO_LARGE} when the file, or the store, is
     *                                                     over its limit
     */
    StoredFile put(String id, String workspaceId, String filename, byte[] content);

    /** The file with this id, or empty when there is none or it has expired. */
    Optional<StoredFile> get(String id);

    /** Forgets the file with this id. Nothing happens when there is none. */
    void delete(String id);

    /** A kept file. */
    record StoredFile(String id, String workspaceId, String filename, byte[] content, Instant createdAt,
                      Instant expiresAt) {
    }
}

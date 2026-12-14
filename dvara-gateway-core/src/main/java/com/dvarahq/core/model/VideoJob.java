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
package com.dvarahq.core.model;

import lombok.Builder;
import lombok.Data;

/**
 * A provider's video job as it stands: its id on the provider, its status and, once it is done, what was made.
 * Status is one of {@code queued}, {@code in_progress}, {@code completed} or {@code failed}.
 */
@Data
@Builder(toBuilder = true)
public class VideoJob {
    public static final String COMPLETED = "completed";
    public static final String FAILED = "failed";

    /** The job's id on the provider. */
    private String id;
    private String model;
    private String status;
    /** Percent done, where the provider says. */
    private Integer progress;
    /** The clip length in seconds, as the provider reports it. */
    private String seconds;
    /** The resolution, as the provider reports it. */
    private String size;
    /** Epoch seconds. */
    private Long createdAt;
    private Long completedAt;
    private Long expiresAt;
    private String errorCode;
    private String errorMessage;
    /** True on the answer to a delete. */
    private boolean deleted;

    public boolean isCompleted() {
        return COMPLETED.equals(status);
    }

    /** Whether the job will not change again. */
    public boolean isFinished() {
        return COMPLETED.equals(status) || FAILED.equals(status);
    }
}

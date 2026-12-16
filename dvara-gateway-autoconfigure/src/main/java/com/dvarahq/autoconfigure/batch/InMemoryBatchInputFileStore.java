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
package com.dvarahq.autoconfigure.batch;

import com.dvarahq.core.batch.BatchInputFileStore;
import com.dvarahq.core.exception.GatewayException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Batch input files kept in the memory of this process.
 *
 * <p>A file is kept for {@code timeToLive} and then forgotten. A file larger than {@code maxFileBytes} is refused,
 * and so is one that would take all the files kept over {@code maxTotalBytes}: the files live on the heap, so the
 * store must not grow without bound.
 *
 * <p>It serves one gateway instance. A file uploaded to one instance cannot be read on another, and a restart
 * forgets every file. A gateway with several instances registers a {@link BatchInputFileStore} they share.
 */
public class InMemoryBatchInputFileStore implements BatchInputFileStore {

    private static final Logger log = LoggerFactory.getLogger(InMemoryBatchInputFileStore.class);

    public static final long DEFAULT_MAX_FILE_BYTES = 50L * 1024 * 1024;
    public static final long DEFAULT_MAX_TOTAL_BYTES = 1024L * 1024 * 1024;
    public static final Duration DEFAULT_TIME_TO_LIVE = Duration.ofHours(24);

    private final long maxFileBytes;
    private final long maxTotalBytes;
    private final Duration timeToLive;
    private final Clock clock;
    /** In the order kept, so the oldest are looked at first when expired files are dropped. */
    private final Map<String, StoredFile> files = new LinkedHashMap<>();
    private long totalBytes;

    public InMemoryBatchInputFileStore(long maxFileBytes, long maxTotalBytes, Duration timeToLive) {
        this(maxFileBytes, maxTotalBytes, timeToLive, Clock.systemUTC());
    }

    InMemoryBatchInputFileStore(long maxFileBytes, long maxTotalBytes, Duration timeToLive, Clock clock) {
        if (maxFileBytes <= 0 || maxTotalBytes <= 0) {
            throw new IllegalArgumentException("The batch input file limits must be positive");
        }
        if (timeToLive == null || timeToLive.isNegative() || timeToLive.isZero()) {
            throw new IllegalArgumentException("The batch input file time to live must be positive");
        }
        this.maxFileBytes = maxFileBytes;
        this.maxTotalBytes = maxTotalBytes;
        this.timeToLive = timeToLive;
        this.clock = clock;
        log.info("Batch input files for providers with no file upload are kept IN MEMORY: up to {} bytes a file, "
                + "{} bytes in all, for {}. They are lost on restart and are not shared with other instances.",
                maxFileBytes, maxTotalBytes, timeToLive);
    }

    @Override
    public synchronized StoredFile put(String id, String workspaceId, String filename, byte[] content) {
        if (content.length > maxFileBytes) {
            throw new GatewayException("INPUT_TOO_LARGE", "The batch input file is " + content.length
                    + " bytes. This gateway keeps batch input files of up to " + maxFileBytes
                    + " bytes. Split the requests into smaller files.");
        }
        Instant now = clock.instant();
        dropExpired(now);
        StoredFile previous = files.remove(id);
        if (previous != null) {
            totalBytes -= previous.content().length;
        }
        if (totalBytes + content.length > maxTotalBytes) {
            throw new GatewayException("INPUT_TOO_LARGE", "This gateway holds as many batch input files as it can ("
                    + maxTotalBytes + " bytes). Create batches from the files already uploaded, or try again later.");
        }
        StoredFile file = new StoredFile(id, workspaceId, filename, content.clone(), now, now.plus(timeToLive));
        files.put(id, file);
        totalBytes += content.length;
        return file;
    }

    @Override
    public synchronized Optional<StoredFile> get(String id) {
        dropExpired(clock.instant());
        return Optional.ofNullable(files.get(id));
    }

    @Override
    public synchronized void delete(String id) {
        StoredFile removed = files.remove(id);
        if (removed != null) {
            totalBytes -= removed.content().length;
        }
    }

    private void dropExpired(Instant now) {
        for (Iterator<StoredFile> it = files.values().iterator(); it.hasNext(); ) {
            StoredFile file = it.next();
            if (!file.expiresAt().isAfter(now)) {
                it.remove();
                totalBytes -= file.content().length;
            }
        }
    }
}

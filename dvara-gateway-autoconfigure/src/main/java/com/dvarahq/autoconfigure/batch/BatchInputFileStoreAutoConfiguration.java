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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigureOrder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.util.unit.DataSize;


/**
 * Registers {@link InMemoryBatchInputFileStore} unless the application or another module registered a
 * {@link BatchInputFileStore}.
 *
 * <p>Runs last ({@link AutoConfigureOrder} at lowest precedence), so a store another auto-configuration registers,
 * one shared by several instances say, is seen and this one stands down.
 *
 * <p>Only where the Batch API is served: an application that embeds the engines without the request path has no
 * file upload, so nothing would put a file here.
 *
 * <p>The limits: {@code dvara.llm-gateway.batch.input-files.max-file-size} (50MB),
 * {@code dvara.llm-gateway.batch.input-files.max-total-size} (1GB) and
 * {@code dvara.llm-gateway.batch.input-files.time-to-live} (24h).
 */
@AutoConfiguration
@AutoConfigureOrder(Ordered.LOWEST_PRECEDENCE)
@ConditionalOnClass(name = "com.dvarahq.server.service.BatchExecutionService")
public class BatchInputFileStoreAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(BatchInputFileStore.class)
    public BatchInputFileStore inMemoryBatchInputFileStore(
            @Value("${dvara.llm-gateway.batch.input-files.max-file-size:50MB}") String maxFileSize,
            @Value("${dvara.llm-gateway.batch.input-files.max-total-size:1GB}") String maxTotalSize,
            @Value("${dvara.llm-gateway.batch.input-files.time-to-live:24h}") String timeToLive) {
        // Parsed here rather than bound, so the values read the same with or without Boot's conversion service.
        return new InMemoryBatchInputFileStore(DataSize.parse(maxFileSize.trim()).toBytes(),
                DataSize.parse(maxTotalSize.trim()).toBytes(), DurationStyle.detectAndParse(timeToLive.trim()));
    }
}

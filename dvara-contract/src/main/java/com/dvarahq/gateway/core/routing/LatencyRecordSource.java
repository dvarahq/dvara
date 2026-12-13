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
package com.dvarahq.gateway.core.routing;

import java.util.List;

/**
 * The read side of the latency tracker: every (provider, model) record it holds, for the latency
 * dashboards. Split off {@code LatencyTracker}: the dispatcher records into the tracker and the
 * routing strategies ask it for one EWMA at a time; listing all records is for the dashboards.
 */
public interface LatencyRecordSource {

    List<LatencyRecord> getAllRecords();
}

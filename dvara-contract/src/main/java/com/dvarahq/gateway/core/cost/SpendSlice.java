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
package com.dvarahq.gateway.core.cost;


import java.math.BigDecimal;

/**
 * A resolved spend total for one budget scope over one period window: the dollar cost plus the
 * request count that produced it. The count rides along so callers that want it (e.g. the budget
 * usage endpoint / dashboards) get it from the same read instead of a second query.
 */
public record SpendSlice(BigDecimal costUsd, long requestCount) {

    public static final SpendSlice ZERO = new SpendSlice(BigDecimal.ZERO, 0L);
}
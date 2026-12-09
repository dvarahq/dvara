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
package com.dvarahq.autoconfigure.config.yaml;

import java.util.Set;

/**
 * A component that reads sections of {@code gateway.yaml} which the gateway itself does not act on.
 *
 * <p>The gateway checks {@code budget_caps} and {@code model_prices} when the file loads, but nothing
 * in it enforces them. A module that does registers one of these as a bean, naming the sections it
 * reads. A section the file declares that no reader names is reported at startup, so a cap that
 * limits nothing is never silent.
 */
public interface GatewayYamlSectionReader {

    /** The top-level section names this component reads, as written in the file: {@code budget_caps}. */
    Set<String> sections();
}

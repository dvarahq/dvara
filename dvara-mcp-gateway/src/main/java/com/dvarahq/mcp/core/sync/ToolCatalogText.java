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
package com.dvarahq.mcp.core.sync;

/**
 * One piece of model-visible text from a tool catalog, with the path it was found at.
 *
 * <p>The path matters as much as the text. A finding reported as "this server is poisoned" is not
 * actionable; a finding reported as {@code run_query.inputSchema.properties.region.enum[2]} tells an
 * operator exactly which line of the upstream's manifest to read, and that is the difference between
 * a warning somebody dismisses and one somebody fixes.</p>
 *
 * @param path  where in the tool definition this text lives, in dotted/indexed form
 * @param text  the text itself — what the model sees
 */
public record ToolCatalogText(String path, String text) {}

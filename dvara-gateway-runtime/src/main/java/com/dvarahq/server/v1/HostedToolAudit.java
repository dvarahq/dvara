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
package com.dvarahq.server.v1;

import com.dvarahq.core.model.HostedToolUses;
import com.dvarahq.core.model.ResponsesEvent;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.server.web.AuditResponseFilter;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The tools a provider ran itself during one {@code /v1/responses} call, gathered for the call's audit record: from
 * the {@code output} of a whole answer, or from a stream's {@code response.output_item.done} events and its
 * {@code response.completed} event. The record carries each use ({@link HostedToolUses#describe}) and how many of each
 * type there were, under {@code hosted_tools}.
 */
final class HostedToolAudit {

    private static final Logger log = LoggerFactory.getLogger(HostedToolAudit.class);

    /** Uses by item id, in the order they were seen; an item without an id is kept under its position. */
    private final Map<String, Map<String, Object>> uses = new LinkedHashMap<>();

    /** Adds the uses in a whole answer's {@code output}. */
    void fromOutput(JsonNode output) {
        if (output == null || !output.isArray()) {
            return;
        }
        for (JsonNode item : output) {
            add(item);
        }
    }

    /** Adds the use an event of a provider's own stream finishes, or the uses its completed response lists. */
    void fromEvent(ResponsesEvent event) {
        if (event == null) {
            return;
        }
        String type = event.type();
        boolean itemDone = "response.output_item.done".equals(type);
        boolean finished = "response.completed".equals(type) || "response.incomplete".equals(type);
        if (!itemDone && !finished) {
            return;
        }
        try {
            JsonNode data = JsonMapper.instance().readTree(event.data());
            if (itemDone) {
                add(data.path("item"));
            } else {
                fromOutput(data.path("response").path("output"));
            }
        } catch (Exception e) {
            log.debug("A Responses stream event could not be read for the audit record: {}", e.getMessage());
        }
    }

    private void add(JsonNode item) {
        if (!HostedToolUses.isUse(item)) {
            return;
        }
        String id = item.path("id").asText("");
        uses.putIfAbsent(id.isEmpty() ? "#" + uses.size() : id, HostedToolUses.describe(item));
    }

    boolean isEmpty() {
        return uses.isEmpty();
    }

    /** The audit field: each use, and how many of each type; null when the provider ran none. */
    Map<String, Object> field() {
        if (uses.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> list = new ArrayList<>(uses.values());
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("uses", list);
        field.put("counts", HostedToolUses.counts(list));
        return field;
    }

    /** Puts the field on the request for the audit record. A request the container already recycled is skipped. */
    void record(HttpServletRequest request) {
        Map<String, Object> field = field();
        if (field == null) {
            return;
        }
        try {
            request.setAttribute(AuditResponseFilter.ATTR_HOSTED_TOOLS, field);
        } catch (RuntimeException recycled) {
            log.debug("Could not record the provider-run tools on the audit record: {}", recycled.getMessage());
        }
    }
}

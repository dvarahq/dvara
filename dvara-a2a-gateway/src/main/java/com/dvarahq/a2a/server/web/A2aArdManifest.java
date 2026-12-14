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
package com.dvarahq.a2a.server.web;

import com.dvarahq.gateway.core.a2a.A2aAgent;
import com.dvarahq.gateway.core.registry.RegistryListing;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A caller's A2A agents as an Agentic Resource Discovery (ARD v0.91) static manifest: {@code {"entries":
 * [...]}}, one entry per agent, each pointing at the card the gateway serves for it. See
 * {@code docs/adr/REGISTRY-ENTRY-SHAPE.md}.
 *
 * <p><b>Only what a caller may see.</b> The entry's {@code url} is the gateway's served card, never the peer's
 * endpoint or card URL. Its {@code capabilities} are the skills the caller may ask for: the card's skills narrowed to
 * the agent's allow-list. No credential, owner or reachability travels. No {@code trustManifest}: the gateway does not
 * sign what it serves, so it makes no claim a consumer could verify.
 */
final class A2aArdManifest {

    /** The ARD artifact type of an A2A Agent Card. */
    static final String CARD_TYPE = "application/a2a-agent-card+json";

    private A2aArdManifest() {
    }

    /** The publisher domain with characters the identifier pattern refuses replaced by a hyphen. */
    static String publisher(String configured) {
        String p = configured == null || configured.isBlank()
                ? com.dvarahq.a2a.core.A2aDiscoveryProperties.Ard.DEFAULT_PUBLISHER
                : configured.strip().replaceAll("[^a-zA-Z0-9.-]", "-");
        return p.isEmpty() ? com.dvarahq.a2a.core.A2aDiscoveryProperties.Ard.DEFAULT_PUBLISHER : p;
    }

    /** One identifier segment: characters the pattern refuses become hyphens. */
    static String segment(String value) {
        String s = value == null ? "" : value.replaceAll("[^a-zA-Z0-9._-]", "-");
        return s.isEmpty() ? "-" : s;
    }

    /** {@code urn:air:<publisher>:<workspace>:<agentId>}. */
    static String identifier(String publisher, String workspaceId, String agentId) {
        return "urn:air:" + publisher + ":" + segment(workspaceId) + ":" + segment(agentId);
    }

    /**
     * The entry for one ACTIVE agent.
     *
     * @param cardUrl the absolute URL of the card the gateway serves for it
     */
    static Map<String, Object> entry(A2aAgent agent, String publisher, String cardUrl) {
        RegistryListing listing = agent.getListing();
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("identifier", identifier(publisher, agent.getWorkspaceId(), agent.getAgentId()));
        entry.put("displayName", listing != null && listing.getName() != null ? listing.getName() : agent.getAgentId());
        entry.put("type", CARD_TYPE);
        entry.put("url", cardUrl);
        if (listing != null && listing.getDescription() != null) {
            entry.put("description", listing.getDescription());
        }
        if (listing != null && listing.getVersion() != null) {
            entry.put("version", listing.getVersion());
        }
        List<String> capabilities = capabilities(agent);
        if (!capabilities.isEmpty()) {
            entry.put("capabilities", capabilities);
        }
        if (agent.getTags() != null && !agent.getTags().isEmpty()) {
            entry.put("tags", List.copyOf(agent.getTags()));
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("dvara.agentId", agent.getAgentId());
        if (listing != null && listing.getTrustState() != null) {
            metadata.put("dvara.cardTrustState", listing.getTrustState());
        }
        entry.put("metadata", metadata);
        return entry;
    }

    /**
     * The skill ids the caller may ask for. An empty allow-list allows every skill on the card; a set one allows only
     * the card's skills it names, or, when the gateway has no card summary, the ids it names.
     */
    static List<String> capabilities(A2aAgent agent) {
        List<String> allow = agent.getSkillsAllowList() == null ? List.of() : agent.getSkillsAllowList();
        List<String> card = agent.getListing() == null || agent.getListing().getCapabilities() == null
                ? List.of() : agent.getListing().getCapabilities();
        if (allow.isEmpty()) {
            return card;
        }
        if (card.isEmpty()) {
            return List.copyOf(allow);
        }
        List<String> out = new ArrayList<>();
        for (String id : card) {
            if (allow.contains(id)) {
                out.add(id);
            }
        }
        return out;
    }
}

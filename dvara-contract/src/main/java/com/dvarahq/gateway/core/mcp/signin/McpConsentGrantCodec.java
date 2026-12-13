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
package com.dvarahq.gateway.core.mcp.signin;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A consent grant as a plain map with short keys, for the config bundle (section {@code mg}): {@code id},
 * {@code w} workspace, {@code is} issuer, {@code u} user, {@code cl} client, {@code s} servers (each {@code i} server
 * id, {@code a} all tools, {@code t} tools). The user's label and the times stay in the control plane: a gateway needs only
 * what decides a call. The servers' list alone is also the database's {@code servers} column.
 */
public final class McpConsentGrantCodec {

    private McpConsentGrantCodec() {
    }

    public static Map<String, Object> encode(McpConsentGrant g) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", g.id());
        m.put("w", g.workspaceId());
        m.put("is", g.issuer());
        m.put("u", g.userKey());
        m.put("cl", g.clientId());
        m.put("s", encodeServers(g.servers()));
        return m;
    }

    public static List<Map<String, Object>> encodeServers(List<McpConsentGrant.ServerGrant> servers) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (McpConsentGrant.ServerGrant s : servers) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("i", s.serverId());
            if (s.allTools()) {
                e.put("a", true);
            } else {
                e.put("t", s.tools());
            }
            out.add(e);
        }
        return out;
    }

    public static McpConsentGrant decode(Map<?, ?> m) {
        return new McpConsentGrant(str(m.get("id")), str(m.get("w")), str(m.get("is")), str(m.get("u")),
                str(m.get("cl")), decodeServers(m.get("s")), null, null, null);
    }

    public static McpConsentGrant withTimes(McpConsentGrant g, String userLabel, Instant grantedAt, Instant updatedAt) {
        return new McpConsentGrant(g.id(), g.workspaceId(), g.issuer(), g.userKey(), g.clientId(), g.servers(),
                userLabel, grantedAt, updatedAt);
    }

    public static List<McpConsentGrant.ServerGrant> decodeServers(Object raw) {
        List<McpConsentGrant.ServerGrant> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> e && str(e.get("i")) != null) {
                    List<String> tools = new ArrayList<>();
                    if (e.get("t") instanceof List<?> t) {
                        t.stream().filter(String.class::isInstance).map(String.class::cast).forEach(tools::add);
                    }
                    out.add(new McpConsentGrant.ServerGrant(str(e.get("i")), Boolean.TRUE.equals(e.get("a")), tools));
                }
            }
        }
        return out;
    }

    private static String str(Object o) {
        return o instanceof String s && !s.isBlank() ? s : null;
    }
}

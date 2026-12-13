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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The MCP sign-in settings as plain maps with short keys: the form stored in the control plane's database and carried
 * on the config bundle (section {@code mo}). A key is written only when it has a value, so an older reader skips what
 * it does not know and a missing key reads as the default.
 *
 * <p>Settings: {@code p} providers, {@code cp} consent page address. A provider: {@code i} id, {@code n} name,
 * {@code ps} preset, {@code pi} preset inputs, {@code e} enabled, {@code is} issuer, {@code j} key set address,
 * {@code md} metadata address, {@code au} extra audiences, {@code sc} scope claims, {@code sm} scope mappings,
 * {@code wc} workspace claim, {@code w} workspace, {@code uc} user claim, {@code cr} consent required, {@code cc}
 * consent client id, {@code cu} consent user claim.</p>
 */
public final class McpSignInSettingsCodec {

    private McpSignInSettingsCodec() {
    }

    public static Map<String, Object> encode(McpSignInSettings settings) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (settings == null) {
            return out;
        }
        List<Map<String, Object>> providers = new ArrayList<>();
        for (McpIdentityProvider p : settings.providers()) {
            providers.add(encode(p));
        }
        if (!providers.isEmpty()) {
            out.put("p", providers);
        }
        put(out, "cp", settings.consentPageUrl());
        return out;
    }

    public static Map<String, Object> encode(McpIdentityProvider p) {
        Map<String, Object> m = new LinkedHashMap<>();
        put(m, "i", p.id());
        put(m, "n", p.name());
        m.put("ps", p.preset().name());
        if (!p.presetInputs().isEmpty()) {
            m.put("pi", new java.util.TreeMap<>(p.presetInputs()));
        }
        m.put("e", p.enabled());
        put(m, "is", p.issuer());
        put(m, "j", p.jwkSetUri());
        put(m, "md", p.metadataUrl());
        if (!p.audiences().isEmpty()) {
            m.put("au", p.audiences());
        }
        if (!p.scopeClaims().isEmpty()) {
            m.put("sc", p.scopeClaims());
        }
        if (!p.scopeMappings().isEmpty()) {
            m.put("sm", new LinkedHashMap<>(p.scopeMappings()));
        }
        put(m, "wc", p.workspaceClaim());
        put(m, "w", p.workspace());
        put(m, "uc", p.userClaim());
        if (p.consentRequired()) {
            m.put("cr", true);
        }
        put(m, "cc", p.consentClientId());
        put(m, "cu", p.consentUserClaim());
        return m;
    }

    public static McpSignInSettings decode(Map<String, ?> raw) {
        if (raw == null || raw.isEmpty()) {
            return McpSignInSettings.NONE;
        }
        List<McpIdentityProvider> providers = new ArrayList<>();
        if (raw.get("p") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    providers.add(decodeProvider(m));
                }
            }
        }
        return new McpSignInSettings(providers, str(raw.get("cp")));
    }

    static McpIdentityProvider decodeProvider(Map<?, ?> m) {
        Map<String, String> inputs = new LinkedHashMap<>();
        if (m.get("pi") instanceof Map<?, ?> pi) {
            pi.forEach((k, v) -> inputs.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
        }
        Map<String, String> mappings = new LinkedHashMap<>();
        if (m.get("sm") instanceof Map<?, ?> sm) {
            sm.forEach((k, v) -> mappings.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
        }
        return new McpIdentityProvider(str(m.get("i")), str(m.get("n")), McpIdpPreset.of(str(m.get("ps"))), inputs,
                !(m.get("e") instanceof Boolean b) || b, str(m.get("is")), str(m.get("j")), str(m.get("md")),
                strings(m.get("au")), strings(m.get("sc")), mappings, str(m.get("wc")), str(m.get("w")),
                str(m.get("uc")), Boolean.TRUE.equals(m.get("cr")), str(m.get("cc")), str(m.get("cu")));
    }

    private static void put(Map<String, Object> m, String key, String value) {
        if (value != null && !value.isBlank()) {
            m.put(key, value);
        }
    }

    private static String str(Object o) {
        return o instanceof String s && !s.isBlank() ? s : null;
    }

    private static List<String> strings(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> list) {
            list.stream().filter(String.class::isInstance).map(String.class::cast).forEach(out::add);
        }
        return out;
    }
}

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

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.gemini.GeminiCacheRegistry;
import com.dvarahq.core.gemini.GeminiCacheRegistry.CacheEntry;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.model.GeminiGenerateContentBody;
import com.dvarahq.core.provider.LlmProvider;
import com.dvarahq.providers.support.WorkspaceScope;
import com.dvarahq.server.service.ChatExecutionService;
import com.dvarahq.server.service.ProviderDispatcher;
import com.dvarahq.server.web.AccessLogFilter;
import com.dvarahq.server.web.ApiKeyAuthFilter;
import com.dvarahq.server.web.TraceIdFilter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Gemini's explicit context caches ({@code cachedContents}) through the gateway.
 *
 * <p>A cache holds content at Google that later {@code generateContent} requests name instead of sending it again.
 * The gateway can check that content only when it passes through, so:</p>
 *
 * <ul>
 *   <li>a cache is created here only after its content (system instruction, contents and tools) passes the same
 *       checks as a {@code generateContent} request's: policy, PII and guardrails. Content a check refuses gets
 *       the error a {@code generateContent} request would get, and no cache is made. Content a check changes,
 *       such as redacted PII, is cached as changed;</li>
 *   <li>the gateway remembers which API key created each cache ({@link GeminiCacheRegistry});</li>
 *   <li>a request may name a cache only when the same key created it here and it has not expired, and only with
 *       the model the cache was made for. Any other cache is refused, as before.</li>
 * </ul>
 *
 * <p>A key sees, changes and deletes only its own caches. A cache another key made, one made elsewhere and one
 * that has expired are all answered as not found, so a key cannot learn that another key's cache exists.</p>
 *
 * <p>Caches are served on Gemini's API (Google AI) only. A model that routes to Vertex AI or another provider is
 * refused.</p>
 */
final class GeminiCachedContents {

    private static final Logger log = LoggerFactory.getLogger(GeminiCachedContents.class);

    static final String PREFIX = "cachedContents/";
    /** A cache's id: what follows {@code cachedContents/} in its name. */
    private static final Pattern CACHE_ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    /** What of a create request is content, checked as a {@code generateContent} request's is. */
    private static final List<String> CONTENT_FIELDS = List.of("contents", "systemInstruction", "tools", "toolConfig");
    /** What of a create request is about the cache itself, and goes to Google as it came. */
    private static final List<String> CACHE_FIELDS = List.of("ttl", "expireTime", "displayName");
    /** What an update may change. */
    private static final List<String> EXPIRY_FIELDS = List.of("ttl", "expireTime");
    /** Google's default lifetime for a cache, used when its answer carries no expiry. */
    private static final Duration DEFAULT_TTL = Duration.ofHours(1);

    private final ChatExecutionService executionService;
    private final ProviderDispatcher dispatcher;
    private final Supplier<GeminiCacheRegistry> registry;
    private final Clock clock;

    GeminiCachedContents(ChatExecutionService executionService, ProviderDispatcher dispatcher,
                         Supplier<GeminiCacheRegistry> registry, Clock clock) {
        this.executionService = executionService;
        this.dispatcher = dispatcher;
        this.registry = registry;
        this.clock = clock;
    }

    // -------------------------------------------------------------------------
    // A request that names a cache
    // -------------------------------------------------------------------------

    /**
     * Refuses a {@code generateContent}, {@code streamGenerateContent} or {@code countTokens} request that names a
     * cache this key did not create here, one that has expired, or one made for another model. A request that
     * names none passes.
     */
    void checkNamedCache(GeminiGenerateContentBody body, String model, HttpServletRequest httpRequest) {
        String named = body.cachedContent();
        if (named == null) {
            return;
        }
        CacheEntry entry = owned(named, httpRequest);
        if (entry == null) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY", "cachedContent names a context cache this API key "
                    + "did not create through this gateway, or one that has expired. The gateway checks what a cache "
                    + "holds only when the cache is created through it: create it with POST " + GeminiGenerateContent.BASE
                    + "/v1beta/cachedContents, with the same API key.");
        }
        if (!entry.model().equals(bareModel(model))) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY", "cachedContent names a context cache made for model "
                    + entry.model() + ", and this request is for " + bareModel(model)
                    + ". Name the cache's model in the path.");
        }
    }

    // -------------------------------------------------------------------------
    // The cachedContents methods
    // -------------------------------------------------------------------------

    /** Creates a cache, after its content passes the request checks. Returns Google's {@code CachedContent}. */
    String create(byte[] rawBody, HttpServletRequest httpRequest) {
        GeminiCacheRegistry store = requireRegistry();
        String apiKeyId = requireApiKey(httpRequest);
        ObjectNode raw = GeminiGenerateContentBody.parse(rawBody).raw();
        String model = bareModel(raw.path("model").asText(""));
        if (model.isEmpty()) {
            throw new GatewayException("INVALID_REQUEST", "model is required, such as \"models/gemini-2.5-flash\"");
        }
        httpRequest.setAttribute(AccessLogFilter.ATTR_MODEL, model);
        ObjectNode content = raw.deepCopy();
        content.retain(CONTENT_FIELDS);
        if (!content.has("contents") && !content.has("systemInstruction")) {
            throw new GatewayException("INVALID_REQUEST", "contents or systemInstruction is required");
        }
        GeminiGenerateContentBody asRequest = GeminiGenerateContentBody.parse(
                GeminiGenerateContentBody.write(content).getBytes(StandardCharsets.UTF_8));
        // The same reading as a generateContent request's, which refuses what the gateway cannot check (tools
        // Google runs itself).
        ChatRequest internal = GeminiGenerateContent.toInternal(model, asRequest, false);
        String traceId = (String) httpRequest.getAttribute(TraceIdFilter.ATTR);
        ChatRequest governed = executionService.governInput(internal, httpRequest, traceId);

        ProviderDispatcher.GeminiCacheTarget target = dispatcher.geminiCacheTarget(governed);
        ObjectNode out = asRequest.governedBody(governed, CONTENT_FIELDS);
        out.put("model", "models/" + target.model());
        for (String field : CACHE_FIELDS) {
            if (raw.hasNonNull(field)) {
                out.set(field, raw.get(field));
            }
        }

        String workspaceId = (String) httpRequest.getAttribute("workspaceId");
        String created;
        try (WorkspaceScope.Scope ignored = WorkspaceScope.open(workspaceId)) {
            created = target.provider().createCachedContent(GeminiGenerateContentBody.write(out));
        }
        ObjectNode cache = GeminiGenerateContentBody.parseResponse(created);
        String name = cache.path("name").asText("");
        if (!name.startsWith(PREFIX)) {
            throw new GatewayException("PROVIDER_ERROR", "Gemini created a context cache but did not name it");
        }
        try {
            store.put(new CacheEntry(name, workspaceId, apiKeyId, model, target.provider().name(), expiry(cache)));
        } catch (RuntimeException notKept) {
            // A cache the gateway does not remember could never be named, and would be billed until it expires.
            deleteQuietly(target.provider(), name, workspaceId);
            throw notKept;
        }
        int tokens = cache.path("usageMetadata").path("totalTokenCount").asInt(0);
        try {
            executionService.persistCacheCreationUsage(httpRequest, governed, tokens);
        } catch (RuntimeException e) {
            log.warn("Failed to record the usage of context cache {}: {}", name, e.getMessage());
        }
        return created;
    }

    /** Google's {@code CachedContent} for one of this key's caches. */
    String get(String id, HttpServletRequest httpRequest) {
        CacheEntry entry = requireOwned(id, httpRequest);
        LlmProvider provider = dispatcher.geminiCacheProvider(entry.provider());
        String found;
        try (WorkspaceScope.Scope ignored = WorkspaceScope.open(entry.workspaceId())) {
            found = provider.getCachedContent(entry.name());
        } catch (GatewayException e) {
            if (Integer.valueOf(404).equals(e.getUpstreamStatus())) {
                // Gone at Google: forgotten here too.
                registry.get().delete(entry.name());
                throw new GatewayException("NOT_FOUND", "Context cache " + entry.name() + " no longer exists.");
            }
            throw e;
        }
        remember(entry, found);
        return found;
    }

    /**
     * This key's caches that have not expired, as Google's {@code ListCachedContentsResponse}, all in one page. A
     * cache Google no longer has is left out and forgotten.
     */
    String list(HttpServletRequest httpRequest) {
        GeminiCacheRegistry store = requireRegistry();
        String apiKeyId = requireApiKey(httpRequest);
        ArrayNode caches = com.dvarahq.core.util.JsonMapper.instance().createArrayNode();
        for (CacheEntry entry : store.list(apiKeyId)) {
            try {
                LlmProvider provider = dispatcher.geminiCacheProvider(entry.provider());
                String found;
                try (WorkspaceScope.Scope ignored = WorkspaceScope.open(entry.workspaceId())) {
                    found = provider.getCachedContent(entry.name());
                }
                caches.add(remember(entry, found));
            } catch (GatewayException e) {
                if (Integer.valueOf(404).equals(e.getUpstreamStatus())) {
                    store.delete(entry.name());
                }
                log.debug("Context cache {} left out of the list: {}", entry.name(), e.getMessage());
            }
        }
        ObjectNode out = com.dvarahq.core.util.JsonMapper.instance().createObjectNode();
        out.set("cachedContents", caches);
        return GeminiGenerateContentBody.write(out);
    }

    /** Changes the expiry of one of this key's caches. Only {@code ttl} and {@code expireTime} can change. */
    String update(String id, byte[] rawBody, String updateMask, HttpServletRequest httpRequest) {
        CacheEntry entry = requireOwned(id, httpRequest);
        ObjectNode raw = GeminiGenerateContentBody.parse(rawBody).raw();
        ObjectNode body = raw.deepCopy();
        body.retain(EXPIRY_FIELDS);
        if (body.isEmpty()) {
            throw new GatewayException("INVALID_REQUEST", "Only a context cache's expiry can be changed: send ttl or "
                    + "expireTime");
        }
        String mask = updateMask == null || updateMask.isBlank() ? String.join(",", fieldNames(body)) : updateMask;
        for (String field : mask.split(",")) {
            if (!EXPIRY_FIELDS.contains(field.trim())) {
                throw new GatewayException("INVALID_REQUEST", "Only a context cache's expiry can be changed: "
                        + "updateMask may name ttl or expireTime, not " + field.trim());
            }
        }
        LlmProvider provider = dispatcher.geminiCacheProvider(entry.provider());
        String updated;
        try (WorkspaceScope.Scope ignored = WorkspaceScope.open(entry.workspaceId())) {
            updated = provider.updateCachedContent(entry.name(), GeminiGenerateContentBody.write(body), mask);
        }
        remember(entry, updated);
        return updated;
    }

    /** Deletes one of this key's caches, at Google and here. */
    void delete(String id, HttpServletRequest httpRequest) {
        CacheEntry entry = requireOwned(id, httpRequest);
        LlmProvider provider = dispatcher.geminiCacheProvider(entry.provider());
        try (WorkspaceScope.Scope ignored = WorkspaceScope.open(entry.workspaceId())) {
            provider.deleteCachedContent(entry.name());
        } catch (GatewayException e) {
            if (!Integer.valueOf(404).equals(e.getUpstreamStatus())) {
                throw e;
            }
            // Gone at Google already: forgotten here too.
        }
        registry.get().delete(entry.name());
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /** The entry for {@code id} when this key owns it and it has not expired; else not found. */
    private CacheEntry requireOwned(String id, HttpServletRequest httpRequest) {
        if (id == null || !CACHE_ID.matcher(id).matches()) {
            throw new GatewayException("INVALID_REQUEST", "Not a context cache id");
        }
        CacheEntry entry = owned(PREFIX + id, httpRequest);
        if (entry == null) {
            throw new GatewayException("NOT_FOUND", "No context cache " + PREFIX + id + " was created through "
                    + "this gateway with this API key, or it has expired.");
        }
        return entry;
    }

    /** The entry for {@code name} when this key owns it and it has not expired; null otherwise. */
    private CacheEntry owned(String name, HttpServletRequest httpRequest) {
        GeminiCacheRegistry store = registry.get();
        String apiKeyId = (String) httpRequest.getAttribute(ApiKeyAuthFilter.API_KEY_ID_ATTR);
        if (store == null || apiKeyId == null || name == null) {
            return null;
        }
        CacheEntry entry = store.get(name.startsWith(PREFIX) ? name : PREFIX + name).orElse(null);
        if (entry == null || !apiKeyId.equals(entry.apiKeyId()) || !entry.expiresAt().isAfter(clock.instant())) {
            return null;
        }
        return entry;
    }

    /** Keeps the expiry Google gives in {@code cacheJson}; returns the object read. */
    private ObjectNode remember(CacheEntry entry, String cacheJson) {
        ObjectNode cache = GeminiGenerateContentBody.parseResponse(cacheJson);
        if (cache.hasNonNull("expireTime")) {
            Instant expiresAt = expiry(cache);
            if (!expiresAt.equals(entry.expiresAt())) {
                registry.get().put(entry.withExpiresAt(expiresAt));
            }
        }
        return cache;
    }

    private Instant expiry(JsonNode cache) {
        String expireTime = cache.path("expireTime").asText(null);
        if (expireTime != null) {
            try {
                return Instant.parse(expireTime);
            } catch (DateTimeParseException e) {
                log.warn("Gemini gave a context cache an expiry the gateway cannot read: {}", expireTime);
            }
        }
        return clock.instant().plus(DEFAULT_TTL);
    }

    private GeminiCacheRegistry requireRegistry() {
        GeminiCacheRegistry store = registry.get();
        if (store == null) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY", "Context caches are not served on this gateway");
        }
        return store;
    }

    private static String requireApiKey(HttpServletRequest httpRequest) {
        String apiKeyId = (String) httpRequest.getAttribute(ApiKeyAuthFilter.API_KEY_ID_ATTR);
        if (apiKeyId == null) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY", "Context caches need a gateway API key: a cache "
                    + "belongs to the key that created it.");
        }
        return apiKeyId;
    }

    private void deleteQuietly(LlmProvider provider, String name, String workspaceId) {
        try (WorkspaceScope.Scope ignored = WorkspaceScope.open(workspaceId)) {
            provider.deleteCachedContent(name);
        } catch (RuntimeException e) {
            log.warn("Could not delete context cache {} after the gateway failed to remember it: {}", name,
                    e.getMessage());
        }
    }

    /** {@code gemini-2.5-flash} from {@code models/gemini-2.5-flash} or {@code gemini-2.5-flash}. */
    static String bareModel(String model) {
        String m = model == null ? "" : model.trim();
        return m.startsWith("models/") ? m.substring("models/".length()) : m;
    }

    private static List<String> fieldNames(ObjectNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}

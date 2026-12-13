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
package com.dvarahq.mcp.core;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("dvara.mcp-gateway")
public class McpGatewayProperties {

    private int timeoutDefault = 30;
    private int timeoutMax = 120;
    private int registryCacheTtlSeconds = 30;
    /**
     * The first day (UTC) the gateway refuses to reach an upstream MCP server over the legacy HTTP+SSE transport
     * ({@code transport=SSE}). Until then each use is warned about and audited. The default is the earliest
     * date MCP may remove the transport, 12 months after 2026-07-28 deprecated it.
     */
    private java.time.LocalDate legacySseSunset = com.dvarahq.mcp.core.upstream.LegacyTransportSunset.DEFAULT_SUNSET;
    /**
     * {@code dvara.mcp-gateway.response-limits}: how many bytes of an upstream MCP server's answer the gateway reads
     * before refusing it with {@code MCP_RESPONSE_TOO_LARGE}. A tool result is written by a server the
     * gateway does not control, and the model then reads it. Zero or less turns a limit off.
     */
    private ResponseLimits responseLimits = new ResponseLimits();
    /**
     * {@code dvara.mcp-gateway.limits}: how large a request to the MCP plane may be.
     */
    private Limits limits = new Limits();

    public static class Limits {
        /**
         * The largest {@code tools/call} arguments, as JSON in UTF-8 bytes, the gateway accepts. A larger call is
         * refused with {@code MCP_ARGUMENTS_TOO_LARGE} before it is scanned or forwarded. Zero or less turns the
         * limit off. A workspace replaces it with {@code mcp.limits.max-arguments-bytes}.
         */
        private long maxArgumentsBytes = com.dvarahq.mcp.core.filter.McpArgumentsSizeFilter.DEFAULT_MAX_ARGUMENTS_BYTES;

        public long getMaxArgumentsBytes() {
            return maxArgumentsBytes;
        }

        public void setMaxArgumentsBytes(long maxArgumentsBytes) {
            this.maxArgumentsBytes = maxArgumentsBytes;
        }

        /**
         * The largest request body, in bytes, the native {@code /mcp} endpoint reads. A request over it is
         * refused with {@code 413} before it is read whole: a stated {@code Content-Length} over it is refused
         * unread, and a body without one is read only up to the limit. It is the outer bound, for the whole
         * process, so a workspace's {@code mcp.limits.max-arguments-bytes} above it has no effect. Zero or less
         * turns the limit off. Before, the body was read whole, however large (GHSA-4x8c-5vv7-973f).
         */
        private long maxRequestBytes = DEFAULT_MAX_REQUEST_BYTES;

        public long getMaxRequestBytes() {
            return maxRequestBytes;
        }

        public void setMaxRequestBytes(long maxRequestBytes) {
            this.maxRequestBytes = maxRequestBytes;
        }

        /**
         * The limit as the SDK's transport takes it: a positive {@code int}. Off, or over {@code Integer.MAX_VALUE},
         * is {@code Integer.MAX_VALUE}.
         */
        public int maxRequestBytesAsInt() {
            return maxRequestBytes <= 0 || maxRequestBytes > Integer.MAX_VALUE
                    ? Integer.MAX_VALUE : (int) maxRequestBytes;
        }
    }

    /**
     * {@code dvara.mcp-gateway.caching}: the caching hints {@code /mcp} puts on MCP 2026-07-28 results.
     */
    private Caching caching = new Caching();

    public Caching getCaching() {
        return caching;
    }

    public void setCaching(Caching caching) {
        this.caching = caching;
    }

    public static class Caching {
        /**
         * The longest {@code ttlMs} {@code /mcp} gives. An upstream's longer value is cut to it; {@code 0} tells every
         * client to ask again each time. While subscriptions are on, {@code tools/list} and {@code server/discover}
         * also get no more than the subscription poll interval.
         */
        private java.time.Duration maxTtl = java.time.Duration.ofSeconds(15);

        public java.time.Duration getMaxTtl() {
            return maxTtl;
        }

        public void setMaxTtl(java.time.Duration maxTtl) {
            this.maxTtl = maxTtl;
        }
    }

    /**
     * {@code dvara.mcp-gateway.tool-search}: how tool search ranks tools. Whether a workspace uses it is the
     * workspace's own setting ({@code mcp.tool-search.mode}), off by default.
     */
    private ToolSearch toolSearch = new ToolSearch();

    public ToolSearch getToolSearch() {
        return toolSearch;
    }

    public void setToolSearch(ToolSearch toolSearch) {
        this.toolSearch = toolSearch;
    }

    public static class ToolSearch {
        /**
         * {@code auto}: by meaning with the gateway's in-process embedder when it has a semantic one (the ONNX model,
         * {@code cache.semantic.embedding.provider=onnx}), else by keyword (BM25). {@code keyword}: always by keyword.
         * Nothing is sent to a provider either way.
         */
        private String ranker = "auto";

        public String getRanker() {
            return ranker;
        }

        public void setRanker(String ranker) {
            this.ranker = ranker;
        }
    }

    /**
     * {@code dvara.mcp-gateway.subscriptions}: the change-notification streams MCP 2026-07-28 opens with
     * {@code subscriptions/listen} on {@code /mcp}. Each stream holds one connection on one pod, so they are
     * bounded per pod, per workspace and in time.
     */
    private Subscriptions subscriptions = new Subscriptions();

    public Subscriptions getSubscriptions() {
        return subscriptions;
    }

    public void setSubscriptions(Subscriptions subscriptions) {
        this.subscriptions = subscriptions;
    }

    public static class Subscriptions {
        /** Off: {@code subscriptions/listen} is not found, and {@code server/discover} offers no list changes. */
        private boolean enabled = true;
        /**
         * How often a stream checks the caller's tool list, its key and its workspace. A change is sent at most this
         * long after the pod sees it, and a keep-alive comment is written when nothing changed.
         */
        private java.time.Duration pollInterval = java.time.Duration.ofSeconds(15);
        /** How long one stream stays open. It then ends with a completion result, and the client opens a new one. */
        private java.time.Duration maxLifetime = java.time.Duration.ofMinutes(30);
        /** Open streams on one pod. Over it, a new stream is refused with HTTP 429. */
        private int maxStreams = 256;
        /** Open streams of one workspace on one pod. Over it, a new stream is refused with HTTP 429. */
        private int maxStreamsPerWorkspace = 16;
        /**
         * How often a stream re-reads, as its caller, the prompt list, the resource list and each subscribed
         * resource from the upstream servers. Streams of one key on one pod share each read. Each read is the caller's
         * own governed read, so it is audited and counted as one; hence longer than {@link #pollInterval}.
         */
        private java.time.Duration upstreamPollInterval = java.time.Duration.ofSeconds(60);
        /** The most resource URIs one stream watches; the rest are left out of the acknowledgment. */
        private int maxResourceSubscriptions = 16;

        public java.time.Duration getUpstreamPollInterval() {
            return upstreamPollInterval;
        }

        public void setUpstreamPollInterval(java.time.Duration upstreamPollInterval) {
            this.upstreamPollInterval = upstreamPollInterval;
        }

        public int getMaxResourceSubscriptions() {
            return maxResourceSubscriptions;
        }

        public void setMaxResourceSubscriptions(int maxResourceSubscriptions) {
            this.maxResourceSubscriptions = maxResourceSubscriptions;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public java.time.Duration getPollInterval() {
            return pollInterval;
        }

        public void setPollInterval(java.time.Duration pollInterval) {
            this.pollInterval = pollInterval;
        }

        public java.time.Duration getMaxLifetime() {
            return maxLifetime;
        }

        public void setMaxLifetime(java.time.Duration maxLifetime) {
            this.maxLifetime = maxLifetime;
        }

        public int getMaxStreams() {
            return maxStreams;
        }

        public void setMaxStreams(int maxStreams) {
            this.maxStreams = maxStreams;
        }

        public int getMaxStreamsPerWorkspace() {
            return maxStreamsPerWorkspace;
        }

        public void setMaxStreamsPerWorkspace(int maxStreamsPerWorkspace) {
            this.maxStreamsPerWorkspace = maxStreamsPerWorkspace;
        }
    }

    /** 4 MiB: four times the default {@code tools/call} arguments limit, and the MCP plane's answer limit. */
    public static final long DEFAULT_MAX_REQUEST_BYTES = 4L * 1024 * 1024;

    public Limits getLimits() {
        return limits;
    }

    public void setLimits(Limits limits) {
        this.limits = limits;
    }

    public static class ResponseLimits {
        /** One whole answer, or one event of a streamed one. */
        private long maxBodyBytes = com.dvarahq.gateway.core.net.ResponseLimits.MCP_DEFAULT_MAX_BODY_BYTES;
        /** All the events of one streamed answer, counted as they are read. */
        private long maxStreamBytes = com.dvarahq.gateway.core.net.ResponseLimits.MCP_DEFAULT_MAX_STREAM_BYTES;

        public long getMaxBodyBytes() {
            return maxBodyBytes;
        }

        public void setMaxBodyBytes(long maxBodyBytes) {
            this.maxBodyBytes = maxBodyBytes;
        }

        public long getMaxStreamBytes() {
            return maxStreamBytes;
        }

        public void setMaxStreamBytes(long maxStreamBytes) {
            this.maxStreamBytes = maxStreamBytes;
        }

        public com.dvarahq.gateway.core.net.ResponseLimits toLimits() {
            return new com.dvarahq.gateway.core.net.ResponseLimits(maxBodyBytes, maxStreamBytes);
        }
    }

    public ResponseLimits getResponseLimits() {
        return responseLimits;
    }

    public void setResponseLimits(ResponseLimits responseLimits) {
        this.responseLimits = responseLimits;
    }

    public int getTimeoutDefault() {
        return timeoutDefault;
    }

    public void setTimeoutDefault(int timeoutDefault) {
        this.timeoutDefault = timeoutDefault;
    }

    public int getTimeoutMax() {
        return timeoutMax;
    }

    public void setTimeoutMax(int timeoutMax) {
        this.timeoutMax = timeoutMax;
    }

    public int getRegistryCacheTtlSeconds() {
        return registryCacheTtlSeconds;
    }

    public void setRegistryCacheTtlSeconds(int registryCacheTtlSeconds) {
        this.registryCacheTtlSeconds = registryCacheTtlSeconds;
    }

    public java.time.LocalDate getLegacySseSunset() {
        return legacySseSunset;
    }

    public void setLegacySseSunset(java.time.LocalDate legacySseSunset) {
        this.legacySseSunset = legacySseSunset;
    }
}

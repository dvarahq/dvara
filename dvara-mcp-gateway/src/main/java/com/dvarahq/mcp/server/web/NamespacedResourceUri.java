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
package com.dvarahq.mcp.server.web;

/**
 * A resource URI as {@code /mcp} gives it: {@code dvara-mcp://<serverId>/<the server's own URI>}.
 *
 * <p>One {@code /mcp} endpoint serves the resources of every server in a workspace, and two servers can use the same
 * URI. So a listed URI names its server, as a listed tool does ({@code serverId__name}), and {@code resources/read}
 * knows which server to ask without keeping any state. The server's URI follows the server id unchanged, so a
 * resource template stays a template: a client expands {@code dvara-mcp://github/repo://{owner}/{name}} and the
 * gateway reads {@code repo://octo/hello} from {@code github}.
 *
 * @param serverId the server's id in the workspace
 * @param uri      the server's own URI
 */
record NamespacedResourceUri(String serverId, String uri) {

    /** The scheme of a URI the gateway gives. */
    static final String SCHEME = "dvara-mcp";

    private static final String PREFIX = SCHEME + "://";

    /** The URI the gateway gives for a server's URI. */
    static String wrap(String serverId, String uri) {
        return PREFIX + serverId + "/" + uri;
    }

    /** The server and its URI, or {@code null} when the URI is not one the gateway gave. */
    static NamespacedResourceUri parse(String given) {
        if (given == null || !given.startsWith(PREFIX)) {
            return null;
        }
        int slash = given.indexOf('/', PREFIX.length());
        if (slash <= PREFIX.length() || slash == given.length() - 1) {
            return null;
        }
        return new NamespacedResourceUri(given.substring(PREFIX.length(), slash), given.substring(slash + 1));
    }
}

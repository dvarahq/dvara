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
package com.dvarahq.gateway.core.apikey;

import java.util.List;
import java.util.Optional;

/**
 * What an API key's {@code scopes} may contain for the MCP and A2A planes, and which operation each
 * one covers.
 *
 * <h2>Why this is a second enum rather than four more constants in the open one</h2>
 *
 * <p>Not module hygiene — the open enum could not have enforced these. Its rule is applied by the
 * LLM plane's servlet filter, and that filter is selected on the {@code /v1} prefix, so it never
 * runs on {@code /mcp/} or {@code /a2a/} at all. Adding {@code MCP_CALL} there would have changed
 * nothing: the planes were ungoverned because <em>nothing asked the question</em>, not because the
 * answer came back empty.
 *
 * <p>Each plane's own auth filter already resolves the caller's {@link com.dvarahq.core.apikey.ApiKey}
 * to find its workspace, so the scopes are in hand where the question has to be asked. No seam was
 * needed to carry them there.
 *
 * <h2>One rule, two vocabularies, and they compose without knowing each other</h2>
 *
 * <p><b>A key with scopes may do only what its scopes name, wherever it is presented.</b> A key
 * scoped to {@code completions:write} carries no value from this enum, so every plane operation
 * refuses it; a key scoped to {@code mcp:call} carries no value from the open enum, so every LLM
 * family refuses it. Neither enum has to know the other's strings for that to hold.
 *
 * <p><b>A key with no scopes at all is unrestricted</b>, here as there. That is what keeps
 * portal-minted keys and every key nobody deliberately narrowed working untouched.
 *
 * <h2>The compatibility change, which is not a new one</h2>
 *
 * <p>A key carrying LLM scopes is refused on the planes from this release. That is the same change
 * an earlier release made, for the same reason: a stored non-empty {@code scopes} list is what an operator
 * asked for, and honouring it on some surfaces and not others was the defect. An operator who wants
 * a key to reach a plane names the plane's scope, or clears the list.
 *
 * <h2>Read and write, not one value per operation</h2>
 *
 * <p>Per-plane would not answer the question people actually ask, which is for a key that can watch
 * without acting. Per-operation would be a dozen strings for distinctions nobody has asked to draw.
 * The split is the one the LLM plane already draws between {@code models:read} and
 * {@code completions:write}.
 *
 * <p>The write values are named {@code call} and {@code send} rather than {@code write} because that
 * is what the operation is — invoking somebody else's tool, dispatching a hop to another agent. A
 * tool call may be read-only on the far side and is still the act being governed.
 */
public enum PlaneApiKeyScope {

    /** MCP: listing a server's tools, and reading its resources and prompts. */
    MCP_READ("mcp:read"),
    /** MCP: invoking a tool — the operation with effects on a third-party system. */
    MCP_CALL("mcp:call"),
    /** A2A: reading task state and push configuration. */
    A2A_READ("a2a:read"),
    /** A2A: dispatching a hop, cancelling a task, and writing or deleting push configuration. */
    A2A_SEND("a2a:send");

    private final String value;

    PlaneApiKeyScope(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }

    public static boolean isKnown(String value) {
        for (PlaneApiKeyScope s : values()) {
            if (s.value.equals(value)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The scope governing an MCP operation, or empty when this vocabulary says nothing about it.
     *
     * <p>An operation nobody has classified is <b>ungoverned</b>, deliberately: a plane operation
     * added later must not start refusing every key issued before it existed. The cost is that a new
     * operation needs a line here, which is the direction that fails safely for callers.
     */
    public static Optional<PlaneApiKeyScope> forMcpOperation(String operation) {
        if (operation == null) {
            return Optional.empty();
        }
        // A task continues a tool call. Polling it reads that call's result, and an update or a cancel changes
        // it, so each needs what the call needed.
        if (operation.equals("tools/call") || operation.equals("tasks/get") || operation.equals("tasks/update")
                || operation.equals("tasks/cancel")) {
            return Optional.of(MCP_CALL);
        }
        // server/discover says what a server offers without naming a tool: a read, like tools/list. A
        // completion suggests values for a prompt's or a resource template's argument: a read too. So is a
        // subscriptions/listen stream, which says when the tool list a read would give has changed.
        if (operation.equals("tools/list") || operation.equals("server/discover")
                || operation.startsWith("resources/") || operation.startsWith("prompts/")
                || operation.equals("completion/complete") || operation.equals("subscriptions/listen")) {
            return Optional.of(MCP_READ);
        }
        return Optional.empty();
    }

    /**
     * The scope governing an A2A operation, or empty when this vocabulary says nothing about it.
     *
     * <p><b>Agent Card discovery is not covered, and that is a stated gap rather than an oversight.</b>
     * {@code GET /a2a/&#123;agentId&#125;/.well-known/agent-card.json} does not run the A2A filter
     * chain at all — the controller calls the discovery service directly, which resolves the key
     * itself. So there is no operation string for it to classify, and a value here for one would be
     * a constant nothing produces. A key still has to be valid to fetch a card; it is simply not
     * narrowed by scope. Closing that means giving discovery the check on its own path.
     */
    public static Optional<PlaneApiKeyScope> forA2aOperation(String operation) {
        if (operation == null) {
            return Optional.empty();
        }
        switch (operation) {
            // Dispatching work to another agent, and the two that change state on the peer.
            case "message/send", "message/stream", "tasks/cancel" -> {
                return Optional.of(A2A_SEND);
            }
            case "tasks/get", "tasks/list", "tasks/resubscribe" -> {
                return Optional.of(A2A_READ);
            }
            default -> {
                // Push configuration splits by verb rather than by family: registering a webhook
                // URL the gateway will later call, or removing one, is not a read.
                if (operation.startsWith("tasks/pushNotificationConfig/")) {
                    String verb = operation.substring("tasks/pushNotificationConfig/".length());
                    return Optional.of(verb.equals("get") || verb.equals("list") ? A2A_READ : A2A_SEND);
                }
                return Optional.empty();
            }
        }
    }

    /**
     * Whether a key carrying {@code scopes} may perform an operation the given scope governs.
     * Empty scopes: yes. An operation no scope governs: yes. Otherwise only on an exact match.
     */
    public static boolean permits(List<String> scopes, Optional<PlaneApiKeyScope> required) {
        if (scopes == null || scopes.isEmpty()) {
            return true;
        }
        return required.isEmpty() || scopes.contains(required.get().value);
    }
}

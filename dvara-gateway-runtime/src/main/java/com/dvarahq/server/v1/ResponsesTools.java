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
import com.dvarahq.core.model.ContentBlock;
import com.dvarahq.core.model.MultimodalMessage;
import com.dvarahq.core.model.ToolCall;
import com.dvarahq.core.model.ToolDefinition;
import com.dvarahq.core.workspace.ResponsesHostedToolsSettings;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The caller's own tools on the Responses API, read into the gateway's own request.
 *
 * <ul>
 *   <li>A {@code function} tool ({@code {type, name, description, parameters, strict}}) becomes a tool
 *       definition, which every provider sends in its own shape, as it does for chat.</li>
 *   <li>A {@code custom} tool takes free text instead of JSON arguments, for example a patch. OpenAI takes it
 *       as it is; another provider is given a function with one string argument, {@code input}. Its calls
 *       travel as {@code {"input": "..."}} and come back as {@code custom_tool_call} items.</li>
 *   <li>A {@code namespace} groups tools, for example one MCP server's. Each inner tool becomes a tool of its
 *       own under a name joining the two ({@link Names}), and a call to it comes back under its own name with
 *       its {@code namespace}.</li>
 *   <li>A {@code function_call} or {@code custom_tool_call} input item becomes a tool call on an assistant
 *       message. Calls that follow each other, and a call that follows the assistant's text, join one
 *       assistant message, because providers expect all the calls of one turn on one message.</li>
 *   <li>A {@code function_call_output} or {@code custom_tool_call_output} input item becomes a {@code tool}
 *       message answering that call, with its text and images.</li>
 *   <li>{@code tool_choice} is put in the form chat carries: {@code auto}, {@code none} and
 *       {@code required} as they are, {@code {type: function, name}} as a choice of that function.</li>
 * </ul>
 *
 * <p>A built-in tool type (web search, file search, code interpreter, computer use, image generation,
 * a remote MCP server) runs at the provider, where nothing it reads or returns passes the
 * gateway's checks, so it is refused with {@code UNSUPPORTED_CAPABILITY}, unless the workspace allows it
 * ({@link HostedTools}). An allowed type goes on as it came, only on a direct route to OpenAI's or Azure OpenAI's
 * Responses API, and is refused on any other route. A remote MCP server is allowed only when it is this gateway's
 * own MCP endpoint, so each call OpenAI makes to it passes the gateway's MCP checks; an OpenAI connector
 * ({@code connector_id}) never is. A computer-use tool is refused whatever the workspace says.</p>
 *
 * <p>A tool with {@code defer_loading: true}, and a {@code tool_search} the provider runs, go on as they came on a
 * route to OpenAI's Responses API, and are refused on any other route, naming the field and the provider. A
 * translated request would send a deferred tool up front, so it is never served that way.</p>
 */
final class ResponsesTools {

    private ResponsesTools() {
    }

    /**
     * The names the request's tools travel under, and what each one is: which are custom, and which came from
     * a namespace. A namespace's tool travels as {@code namespace__name}, cut to the 64 characters providers
     * allow with a hash of the whole to keep it unique, so its calls can be given back under their own name.
     */
    static final class Names {
        static final Names NONE = new Names();
        private final Map<String, String[]> namespaced = new java.util.HashMap<>();
        private final java.util.Set<String> custom = new java.util.HashSet<>();
        private final java.util.Set<String> toolSearch = new java.util.HashSet<>();

        /** The name a namespace's tool travels under. The same for the tool and for every call to it. */
        static String joined(String namespace, String name) {
            return ToolDefinition.namespaced(namespace, name);
        }

        private void add(String travelling, String namespace, String name, boolean isCustom) {
            if (namespace != null) {
                namespaced.put(travelling, new String[] {namespace, name});
            }
            if (isCustom) {
                custom.add(travelling);
            }
        }

        /** Whether calls under this name are a client-run tool search, returned as {@code tool_search_call}. */
        boolean isToolSearch(String travelling) {
            return travelling != null && toolSearch.contains(travelling);
        }

        boolean isCustom(String travelling) {
            return travelling != null && custom.contains(travelling);
        }

        /** The namespace a travelling name came from, or null. */
        String namespace(String travelling) {
            String[] n = travelling == null ? null : namespaced.get(travelling);
            return n == null ? null : n[0];
        }

        /** The tool's own name for a travelling name. */
        String name(String travelling) {
            String[] n = travelling == null ? null : namespaced.get(travelling);
            return n == null ? travelling : n[1];
        }
    }

    /**
     * The request's tools, the names they travel under, and what in them only a provider with OpenAI's Responses
     * API can be sent (a tool type the gateway cannot translate). Tools is null when there are none.
     */
    record Read(List<ToolDefinition> tools, Names names, List<String> responsesApiOnly) {
    }

    /** How a provider-run tool is named in {@link Read#responsesApiOnly()}, and in the refusal on another route. */
    static final String HOSTED_PREFIX = "the provider-run tool ";

    /** The property naming this gateway's own MCP endpoint, as a provider reaches it. */
    static final String GATEWAY_MCP_URL_PROPERTY = "dvara.llm-gateway.responses.gateway-mcp-url";

    /**
     * The provider-run tools a workspace allows ({@link ResponsesHostedToolsSettings}), and this gateway's own MCP
     * endpoint, the only remote MCP server a provider may be sent to; null or blank when it is not configured.
     */
    record HostedTools(java.util.Set<String> allowed, String gatewayMcpUrl) {
        static final HostedTools NONE = new HostedTools(java.util.Set.of(), null);

        HostedTools {
            allowed = allowed == null ? java.util.Set.of() : java.util.Set.copyOf(allowed);
        }
    }

    /** Built-in tools: run by the provider, outside the gateway's checks. Refused unless the workspace allows them. */
    static boolean builtIn(String type) {
        return type.startsWith("web_search") || type.startsWith("computer_use")
                || java.util.Set.of("file_search", "code_interpreter", "image_generation", "mcp").contains(type);
    }

    /** Whether any of these tools, or of a namespace among them, is a built-in tool type. */
    static boolean anyBuiltIn(List<?> tools) {
        if (tools == null) {
            return false;
        }
        for (Object t : tools) {
            if (t instanceof Map<?, ?> tool) {
                String type = string(tool.get("type"));
                if (builtIn(type) || ("namespace".equals(type) && tool.get("tools") instanceof List<?> inner
                        && anyBuiltIn(inner))) {
                    return true;
                }
            }
        }
        return false;
    }

    static Read read(List<Object> tools) {
        return read(tools, List.of());
    }

    static Read read(List<Object> tools, List<Object> added) {
        return read(tools, added, HostedTools.NONE);
    }

    /**
     * Reads the request's {@code tools}, then the tools input items add ({@code additional_tools}, and the tools a
     * {@code tool_search_output} found), skipping a name already read.
     */
    static Read read(List<Object> tools, List<Object> added, HostedTools hosted) {
        List<Object> all = new ArrayList<>(tools == null ? List.of() : tools);
        int declared = all.size();
        all.addAll(added);
        if (all.isEmpty()) {
            return new Read(null, Names.NONE, List.of());
        }
        Names names = new Names();
        List<ToolDefinition> out = new ArrayList<>();
        List<String> responsesOnly = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < all.size(); i++) {
            boolean fromInput = i >= declared;
            if (!(all.get(i) instanceof Map<?, ?> tool)) {
                throw invalid("each entry of tools must be an object");
            }
            String type = string(tool.get("type"));
            List<ToolDefinition> read = new ArrayList<>();
            if ("namespace".equals(type)) {
                String namespace = string(tool.get("name"));
                if (namespace.isBlank() || !(tool.get("tools") instanceof List<?> inner)) {
                    throw invalid("a namespace tool needs a name and a tools list");
                }
                for (int j = 0; j < inner.size(); j++) {
                    if (!(inner.get(j) instanceof Map<?, ?> innerTool)) {
                        throw invalid("each tool of namespace " + namespace + " must be an object");
                    }
                    if (!fromInput) {
                        deferred(innerTool, "tools." + i + ".tools." + j, responsesOnly);
                    }
                    ToolDefinition d = one(innerTool, namespace, names, responsesOnly, hosted);
                    if (d != null) read.add(d);
                }
            } else {
                if (!fromInput) {
                    deferred(tool, "tools." + i, responsesOnly);
                }
                ToolDefinition d = one(tool, null, names, responsesOnly, hosted);
                if (d != null) read.add(d);
            }
            for (ToolDefinition d : read) {
                if (seen.add(d.getName())) {
                    out.add(d);
                } else if (!fromInput) {
                    throw invalid("two tools would both be named " + d.getName());
                }
            }
        }
        return new Read(out.isEmpty() ? null : out, names, List.copyOf(new java.util.LinkedHashSet<>(responsesOnly)));
    }

    /**
     * A tool the request declares with {@code defer_loading: true} is loaded only when a tool search finds it.
     * OpenAI's Responses API does that search; a translation would send the tool up front, which is a different
     * request, so it is named in {@code responsesOnly}: served as it came on a route to that API, refused elsewhere.
     * A tool a {@code tool_search_output} or {@code additional_tools} item brings is loaded already, so only the
     * request's own {@code tools} are read here.
     */
    private static void deferred(Map<?, ?> tool, String field, List<String> responsesOnly) {
        if (Boolean.TRUE.equals(tool.get("defer_loading"))) {
            responsesOnly.add(field + ".defer_loading on tool " + string(tool.get("name")));
        }
    }

    /**
     * One tool under the name it travels by: a function, a custom tool, or a client-run tool search (a function
     * named {@code tool_search}). Null for a tool type the gateway cannot translate, which is named in
     * {@code responsesOnly}: a provider with OpenAI's Responses API is sent it as it came, any other refuses it. A
     * provider-run tool the workspace allows is named there too.
     */
    private static ToolDefinition one(Map<?, ?> tool, String namespace, Names names, List<String> responsesOnly,
                                      HostedTools hosted) {
        String type = string(tool.get("type"));
        if (type.isBlank()) {
            throw unsupported(builtInToolMessage(type));
        }
        if (builtIn(type)) {
            String setting = ResponsesHostedToolsSettings.settingFor(type);
            if (ResponsesHostedToolsSettings.neverAllowed(type) || setting == null) {
                throw unsupported(builtInToolMessage(type));
            }
            if (!hosted.allowed().contains(setting)) {
                throw unsupported(builtInToolMessage(type) + " A workspace can allow it on a direct route to OpenAI "
                        + "or Azure OpenAI by listing " + setting + " in its setting "
                        + ResponsesHostedToolsSettings.KEY + ".");
            }
            if (ResponsesHostedToolsSettings.MCP.equals(setting)) {
                checkGatewayMcp(tool, hosted.gatewayMcpUrl());
            }
            responsesOnly.add(HOSTED_PREFIX + type + ", which runs only on a direct route to OpenAI or Azure OpenAI");
            return null;
        }
        if ("tool_search".equals(type)) {
            if (!"client".equals(string(tool.get("execution")))) {
                responsesOnly.add("a tool_search the provider runs");
                return null;
            }
            String travelling = namespace == null ? "tool_search" : Names.joined(namespace, "tool_search");
            names.add(travelling, namespace, "tool_search", false);
            names.toolSearch.add(travelling);
            @SuppressWarnings("unchecked")
            Map<String, Object> schema = tool.get("parameters") instanceof Map<?, ?> p ? (Map<String, Object>) p : null;
            return ToolDefinition.builder().name(travelling)
                    .description(tool.get("description") == null ? null : string(tool.get("description")))
                    .parameters(schema).build();
        }
        if (!"function".equals(type) && !"custom".equals(type)) {
            responsesOnly.add("the tool type " + type);
            return null;
        }
        String name = string(tool.get("name"));
        if (name.isBlank()) {
            throw invalid("a " + type + " tool needs a name");
        }
        String travelling = namespace == null ? name : Names.joined(namespace, name);
        names.add(travelling, namespace, name, "custom".equals(type));
        String description = tool.get("description") == null ? null : string(tool.get("description"));
        if ("custom".equals(type)) {
            Object format = tool.get("format");
            if (format != null && !(format instanceof Map<?, ?>)) {
                throw invalid("the format of custom tool " + name + " must be an object");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> f = (Map<String, Object>) format;
            if (f != null) {
                String formatType = string(f.get("type"));
                if ("grammar".equals(formatType)) {
                    if (string(f.get("definition")).isBlank() || string(f.get("syntax")).isBlank()) {
                        throw invalid("the grammar of custom tool " + name + " needs syntax and definition");
                    }
                } else if (!"text".equals(formatType)) {
                    throw invalid("the format of custom tool " + name + " must be text or grammar");
                }
            }
            return ToolDefinition.builder().name(travelling).description(description).custom(true).format(f).build();
        }
        Object parameters = tool.get("parameters");
        if (parameters != null && !(parameters instanceof Map<?, ?>)) {
            throw invalid("the parameters of tool " + name + " must be a JSON Schema object");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> schema = (Map<String, Object>) parameters;
        Object strict = tool.get("strict");
        return ToolDefinition.builder()
                .name(travelling)
                .description(description)
                .parameters(schema)
                .strict(strict instanceof Boolean b ? b : null)
                .build();
    }

    /**
     * A remote MCP tool goes on only when its {@code server_url} is this gateway's own MCP endpoint: same scheme,
     * host and port, and a path at or under the endpoint's. OpenAI then calls the gateway, and each call passes the
     * gateway's MCP checks. An OpenAI connector runs at OpenAI, so it is refused.
     */
    private static void checkGatewayMcp(Map<?, ?> tool, String gatewayMcpUrl) {
        if (tool.get("connector_id") != null) {
            throw unsupported("an mcp tool with connector_id is not supported on /v1/responses: the connector runs at "
                    + "OpenAI, outside the gateway's checks. Use server_url with this gateway's own MCP endpoint.");
        }
        if (gatewayMcpUrl == null || gatewayMcpUrl.isBlank()) {
            throw unsupported("an mcp tool on /v1/responses is sent on only when its server_url is this gateway's own "
                    + "MCP endpoint, and this gateway does not know that address. Set " + GATEWAY_MCP_URL_PROPERTY
                    + " to the URL a provider reaches this gateway's MCP endpoint at, for example "
                    + "https://gateway.example.com/mcp.");
        }
        String serverUrl = string(tool.get("server_url"));
        if (serverUrl.isBlank()) {
            throw invalid("an mcp tool needs a server_url");
        }
        if (!underGatewayMcp(serverUrl, gatewayMcpUrl)) {
            throw unsupported("the server_url of an mcp tool on /v1/responses must be this gateway's own MCP endpoint, "
                    + gatewayMcpUrl + ", so that every tool call passes the gateway's MCP checks; "
                    + abbreviate(serverUrl) + " is not.");
        }
    }

    /** Whether {@code url} names this gateway's MCP endpoint: same scheme, host and port, path at or under its path. */
    static boolean underGatewayMcp(String url, String gatewayMcpUrl) {
        java.net.URI target;
        java.net.URI own;
        try {
            target = new java.net.URI(url.trim());
            own = new java.net.URI(gatewayMcpUrl.trim());
        } catch (java.net.URISyntaxException e) {
            return false;
        }
        if (target.getScheme() == null || own.getScheme() == null || target.getHost() == null || own.getHost() == null
                || target.getRawUserInfo() != null || target.getRawFragment() != null) {
            return false;
        }
        String scheme = target.getScheme().toLowerCase(java.util.Locale.ROOT);
        if (!scheme.equals(own.getScheme().toLowerCase(java.util.Locale.ROOT))
                || !("https".equals(scheme) || "http".equals(scheme))
                || !target.getHost().equalsIgnoreCase(own.getHost())
                || port(target) != port(own)) {
            return false;
        }
        String path = target.getPath() == null ? "" : target.getPath();
        if (path.contains("/./") || path.contains("/../") || path.endsWith("/..") || path.endsWith("/.")) {
            return false;
        }
        String base = own.getPath() == null ? "" : own.getPath();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (base.isEmpty()) {
            base = "/mcp";
        }
        return path.equals(base) || path.startsWith(base + "/");
    }

    private static int port(java.net.URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static String abbreviate(String value) {
        return value.length() > 200 ? value.substring(0, 200) + "…" : value;
    }

    private static String builtInToolMessage(String type) {
        if (type.isBlank()) {
            return "a tool on /v1/responses needs a type: function, custom or namespace.";
        }
        if (ResponsesHostedToolsSettings.neverAllowed(type)) {
            return "the tool type " + type + " is not supported on /v1/responses: it runs at the provider, "
                    + "outside the gateway's checks, and no setting allows it. Declare a function tool and run it "
                    + "in your own code.";
        }
        if (type.startsWith("web_search")) {
            return "the tool type " + type + " is not supported on /v1/responses: it runs at the provider, "
                    + "outside the gateway's checks. In Codex CLI, set web_search = \"disabled\" in config.toml.";
        }
        return "the tool type " + type + " is not supported on /v1/responses: it runs at the provider, "
                + "outside the gateway's checks. Declare a function tool and run it in your own code.";
    }

    /**
     * The request's {@code tool_choice} in the form chat carries, or null. With no tools there is nothing to
     * choose, and providers refuse a choice without tools, so it is not sent.
     */
    static Object toolChoice(Object choice, boolean hasTools) {
        if (choice == null) {
            return null;
        }
        if (choice instanceof String s) {
            return switch (s) {
                case "auto", "none", "required" -> hasTools ? s : null;
                default -> throw invalid("tool_choice must be auto, none, required or a function choice");
            };
        }
        if (choice instanceof Map<?, ?> m) {
            String type = string(m.get("type"));
            if ("function".equals(type)) {
                String name = string(m.get("name"));
                if (name.isBlank()) {
                    throw invalid("tool_choice of type function needs a name");
                }
                if (!hasTools) {
                    throw invalid("tool_choice names the function " + name + ", but the request declares no tools");
                }
                return Map.of("type", "function", "function", Map.of("name", name));
            }
            throw unsupported("tool_choice of type " + (type.isBlank() ? "(none)" : type)
                    + " is not supported on /v1/responses; use auto, none, required or a function choice.");
        }
        throw invalid("tool_choice must be a string or an object");
    }

    /**
     * Adds a {@code function_call} or {@code custom_tool_call} input item to the conversation: to the
     * assistant message just before it when there is one, so the calls of one turn stay together; otherwise as
     * a new assistant message. A call made in a namespace travels under the joined name its tool has.
     */
    static void addFunctionCall(List<MultimodalMessage> messages, Map<String, Object> item) {
        boolean custom = "custom_tool_call".equals(string(item.get("type")));
        boolean search = "tool_search_call".equals(string(item.get("type")));
        String callId = string(item.get("call_id"));
        String name = search ? "tool_search" : string(item.get("name"));
        if (callId.isBlank() || name.isBlank()) {
            throw invalid("a " + (custom ? "custom_tool_call" : "function_call") + " input item needs call_id and name");
        }
        String namespace = string(item.get("namespace"));
        if (!namespace.isBlank()) {
            name = Names.joined(namespace, name);
        }
        String arguments;
        if (search) {
            arguments = json(item.get("arguments") == null ? Map.of() : item.get("arguments"));
        } else if (custom) {
            Object input = item.get("input");
            if (input != null && !(input instanceof String)) {
                throw invalid("the input of custom_tool_call " + callId + " must be a string");
            }
            arguments = ToolDefinition.customArguments((String) input);
        } else {
            Object args = item.get("arguments");
            if (args != null && !(args instanceof String)) {
                throw invalid("the arguments of function_call " + callId + " must be a JSON string");
            }
            arguments = args == null ? "" : (String) args;
        }
        ToolCall call = ToolCall.builder().id(callId).name(name).arguments(arguments).build();

        MultimodalMessage last = messages.isEmpty() ? null : messages.get(messages.size() - 1);
        if (last != null && "assistant".equals(last.getRole())) {
            List<ToolCall> calls = last.getToolCalls() == null ? new ArrayList<>() : new ArrayList<>(last.getToolCalls());
            calls.add(call);
            last.setToolCalls(calls);
            return;
        }
        List<ToolCall> calls = new ArrayList<>();
        calls.add(call);
        messages.add(MultimodalMessage.builder().role("assistant").content(new ArrayList<>()).toolCalls(calls).build());
    }

    /**
     * A {@code function_call_output} or {@code custom_tool_call_output} input item as the {@code tool} message
     * answering its call. The output is a string, or a list of text and image parts. A provider that cannot take
     * an image in a tool result is given it in a user message after the results. A file part is refused: the
     * gateway carries no files.
     */
    static MultimodalMessage functionCallOutput(Map<String, Object> item) {
        String callId = string(item.get("call_id"));
        String type = string(item.get("type"));
        if (callId.isBlank()) {
            throw invalid("a " + type + " input item needs call_id");
        }
        Object output = "tool_search_output".equals(type) ? json(item.get("tools") == null ? List.of() : item.get("tools"))
                : item.get("output");
        List<ContentBlock> blocks = new ArrayList<>();
        if (output instanceof String s) {
            blocks.add(new ContentBlock.TextBlock(s));
        } else if (output instanceof List<?> parts) {
            for (Object p : parts) {
                if (!(p instanceof Map<?, ?> part)) {
                    throw invalid("the output parts of " + type + " " + callId + " must be objects");
                }
                String partType = string(part.get("type"));
                switch (partType) {
                    case "input_text", "output_text" -> blocks.add(new ContentBlock.TextBlock(string(part.get("text"))));
                    case "input_image" -> blocks.add(ChatInputs.image(part, "input_image"));
                    default -> throw unsupported(type + " parts of type " + partType
                            + " are not supported on /v1/responses; send text and images.");
                }
            }
        } else {
            throw invalid(type + " " + callId + " needs an output string or a list of parts");
        }
        return MultimodalMessage.builder().role("tool").toolCallId(callId).content(blocks).build();
    }

    private static String json(Object value) {
        try {
            return com.dvarahq.core.util.JsonMapper.instance().writeValueAsString(value);
        } catch (Exception e) {
            throw invalid("an input item could not be read");
        }
    }

    private static String string(Object o) {
        return o == null ? "" : o.toString();
    }

    private static GatewayException unsupported(String message) {
        return new GatewayException("UNSUPPORTED_CAPABILITY", message);
    }

    private static GatewayException invalid(String message) {
        return new GatewayException("INVALID_REQUEST", message);
    }
}

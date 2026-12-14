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
package com.dvarahq.providers.vertexai;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatRequest;
import com.dvarahq.core.provider.ModelInfo;
import com.dvarahq.core.secret.SecretProvider;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.providers.anthropic.AnthropicProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpHeaders;
import org.springframework.web.client.RestClient;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.regex.Pattern;

import static com.dvarahq.providers.support.CredentialInterceptor.recordFingerprint;
import static com.dvarahq.providers.support.CredentialInterceptor.resolveWorkspaceId;

/**
 * Anthropic's Claude models on Google Cloud's Vertex AI. The API is Anthropic's Messages API, so the request and
 * response translation, streaming, tools and the Messages pass-through are {@link AnthropicProvider}'s; what differs
 * is where a call goes, how it is authorised and two fields of the body.
 *
 * <ul>
 *   <li><b>Where.</b> A project and a location, as for {@link VertexAiProvider}: the model's {@code rawPredict}, or
 *       {@code streamRawPredict} for a stream, under {@code publishers/anthropic}.</li>
 *   <li><b>How.</b> An OAuth2 access token from a Google credential, found as for Vertex AI (see
 *       {@link VertexAiCredentials}), from the secret {@value #SECRET} first.</li>
 *   <li><b>Body.</b> The model is in the path, not the body, and the API version is the body's
 *       {@code anthropic_version}, {@value #VERTEX_VERSION}, not a header. A caller's own body is changed in those two
 *       fields only.</li>
 *   <li><b>Models.</b> Asked for as {@code vertex-anthropic/<model>}, for example
 *       {@code vertex-anthropic/claude-sonnet-4-5@20250929}, so they never collide with Anthropic's own
 *       {@code claude-*} names. A route that names this provider may send the bare name too.</li>
 * </ul>
 */
public class VertexAnthropicProvider extends AnthropicProvider {

    public static final String NAME = "vertex-anthropic";
    public static final String MODEL_PREFIX = "vertex-anthropic/";
    /** The secret that holds a Google credential's JSON for this provider. */
    public static final String SECRET = "provider.vertex-anthropic.credentials";
    /** The API version Vertex AI takes for Anthropic's models, in the body. */
    static final String VERTEX_VERSION = "vertex-2023-10-16";
    /** A model name as Vertex AI writes one: letters, digits, dots, dashes and an {@code @} before a version. */
    private static final Pattern MODEL_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*(@[A-Za-z0-9._-]+)?");

    private final String project;
    private final String location;
    private final GoogleAccessTokens tokens;
    private final VertexAiCredentials credentials;

    /**
     * @param settings where and as whom to call Vertex AI, as for {@link VertexAiProvider}
     * @param builder  the upstream client's builder; it is cloned, once for Vertex AI and once for the token endpoint
     */
    public VertexAnthropicProvider(SecretProvider secretProvider, VertexAiProvider.Settings settings,
                                   RestClient.Builder builder) {
        this(settings, builder.clone().baseUrl(VertexAiProvider.baseUrl(settings)).build(),
                new GoogleAccessTokens(builder.clone().build(), settings.tokenUrl()),
                new VertexAiCredentials(secretProvider, settings.credentialsFile(), SECRET));
    }

    VertexAnthropicProvider(VertexAiProvider.Settings settings, RestClient restClient, GoogleAccessTokens tokens,
                            VertexAiCredentials credentials) {
        // Vertex AI takes the sampling parameters, as Anthropic's API did under 2023-06-01, so a translation keeps them.
        super(NAME, restClient, "2023-06-01");
        if (settings.project() == null || settings.project().isBlank()) {
            throw new IllegalArgumentException("Anthropic on Vertex AI needs a Google Cloud project");
        }
        this.project = settings.project().trim();
        this.location = VertexAiProvider.location(settings.location());
        this.tokens = tokens;
        this.credentials = credentials;
    }

    public String project() {
        return project;
    }

    public String location() {
        return location;
    }

    // -------------------------------------------------------------------------
    // Where and how a call goes
    // -------------------------------------------------------------------------

    /**
     * The model's own predict path. The model is written into the path, not passed as a variable, because a variable
     * would encode the {@code @} of a versioned name such as {@code claude-sonnet-4-5@20250929}; it is checked first,
     * so it cannot name another path.
     */
    @Override
    protected String messagesPath(ChatRequest request, boolean stream) {
        String model = upstreamModel(request.getModel());
        if (model == null || !MODEL_NAME.matcher(model).matches()) {
            throw new GatewayException("INVALID_REQUEST", "'" + model + "' is not a model name Vertex AI serves");
        }
        return "/v1/projects/{project}/locations/{location}/publishers/anthropic/models/" + model + ":"
                + (stream ? "streamRawPredict" : "rawPredict");
    }

    @Override
    protected Object[] messagesPathVariables(ChatRequest request) {
        return new Object[] {project, location};
    }

    /** Vertex AI takes the version in the body, so no {@code anthropic-version} header is sent. */
    @Override
    protected void versionHeader(HttpHeaders headers, String version) {
    }

    @Override
    protected void authorize(HttpHeaders headers) {
        VertexAiCredentials.Resolved credential = credentials.resolve(resolveWorkspaceId());
        GoogleAccessTokens.AccessToken token = tokens.token(credential.cacheKey(), credential.credential());
        // The fingerprint names the credential, not the short-lived token, so calls made with one key group together.
        recordFingerprint(credential.cacheKey());
        headers.setBearerAuth(token.value());
    }

    @Override
    protected Map<String, Object> upstreamBody(Map<String, Object> body) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("anthropic_version", VERTEX_VERSION);
        body.forEach((key, value) -> {
            if (!"model".equals(key) && !"anthropic_version".equals(key)) {
                out.put(key, value);
            }
        });
        return out;
    }

    @Override
    protected String upstreamJson(String json) {
        JsonNode node;
        try {
            node = JsonMapper.instance().readTree(json);
        } catch (java.io.IOException e) {
            throw new GatewayException("INVALID_REQUEST", "The request body is not valid JSON");
        }
        if (!(node instanceof ObjectNode body)) {
            throw new GatewayException("INVALID_REQUEST", "The request body is not a JSON object");
        }
        ObjectNode out = JsonMapper.instance().createObjectNode();
        out.put("anthropic_version", VERTEX_VERSION);
        body.fields().forEachRemaining(field -> {
            if (!"model".equals(field.getKey()) && !"anthropic_version".equals(field.getKey())) {
                out.set(field.getKey(), field.getValue());
            }
        });
        return out.toString();
    }

    @Override
    protected String label() {
        return "Anthropic on Vertex AI";
    }

    @Override
    protected List<String> modelPrefixes() {
        return List.of(MODEL_PREFIX);
    }

    /** Vertex AI lists no Anthropic models per project; the catalogue and the routes name them. */
    @Override
    public List<ModelInfo> listModels() {
        return List.of();
    }

    /**
     * No count from Vertex AI: its token count for Anthropic's models is a separate model with its own quota, so the
     * gateway's own estimate is used, as for a provider with no count.
     */
    @Override
    public OptionalInt countInputTokens(ChatRequest request) {
        return OptionalInt.empty();
    }

    /** The model's name at Vertex AI: the caller's name without {@code vertex-anthropic/}. */
    static String upstreamModel(String model) {
        return model != null && model.startsWith(MODEL_PREFIX) ? model.substring(MODEL_PREFIX.length()) : model;
    }
}

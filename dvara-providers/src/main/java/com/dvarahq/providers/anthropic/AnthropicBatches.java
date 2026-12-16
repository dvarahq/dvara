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
package com.dvarahq.providers.anthropic;

import com.dvarahq.core.batch.BatchInputFileStore;
import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.providers.support.CredentialInterceptor;
import com.dvarahq.providers.support.OpenAiBatch;
import com.dvarahq.providers.support.ProviderErrors;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The OpenAI Batch API on Anthropic's Message Batches API.
 *
 * <p>Anthropic takes a batch's requests in the submit call and has no file upload for them. So an uploaded file is
 * checked, line by line, and kept in a {@link BatchInputFileStore} under an id the gateway makes; creating a batch
 * reads it back, translates each line into a Message Batch request ({@code custom_id} and {@code params}) and
 * submits them all. The file is forgotten once the batch is created.
 *
 * <p>Anthropic's results come as one file in which each request succeeded, errored, was cancelled or expired.
 * They are given back as OpenAI gives them: the batch's output file holds the requests that succeeded, each a chat
 * completion with its usage, and its error file holds the rest. Only a request that succeeded carries usage, so
 * only those are billed. The two files are read from Anthropic each time, under ids made from the batch's id.
 */
final class AnthropicBatches {

    static final String INPUT_PREFIX = "file-batch-";
    static final String OUTPUT_PREFIX = "batch-output-";
    static final String ERRORS_PREFIX = "batch-errors-";
    /** What Anthropic takes as a {@code custom_id}. */
    private static final Pattern CUSTOM_ID = Pattern.compile("[a-zA-Z0-9_-]{1,64}");
    /** The most requests one Message Batch takes. */
    static final int MAX_REQUESTS = 100_000;

    private static final ObjectMapper JSON = JsonMapper.instance();

    private final AnthropicProvider provider;
    private final RestClient restClient;
    private final BatchInputFileStore files;

    AnthropicBatches(AnthropicProvider provider, RestClient restClient, BatchInputFileStore files) {
        this.provider = provider;
        this.restClient = restClient;
        this.files = files;
    }

    // ---- upload -----------------------------------------------------------

    String uploadFile(byte[] content, String filename, String purpose) {
        if (purpose != null && !"batch".equals(purpose)) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY", "Anthropic takes files for batches only; "
                    + "upload with purpose batch.");
        }
        translate(content);
        String id = INPUT_PREFIX + UUID.randomUUID().toString().replace("-", "");
        BatchInputFileStore.StoredFile file = files.put(id, CredentialInterceptor.resolveWorkspaceId(),
                filename == null ? "batch.jsonl" : filename, content);
        return OpenAiBatch.fileObject(file.id(), file.filename(), file.content().length, file.createdAt(),
                file.expiresAt()).toString();
    }

    /** Each line as a Message Batch request, or the refusal naming the first line Anthropic cannot take. */
    private ArrayNode translate(byte[] content) {
        List<OpenAiBatch.Line> lines = OpenAiBatch.read(content, provider.label());
        if (lines.size() > MAX_REQUESTS) {
            throw new GatewayException("INVALID_REQUEST", "The batch holds " + lines.size()
                    + " requests; Anthropic takes up to " + MAX_REQUESTS + " in one batch.");
        }
        ArrayNode requests = JSON.createArrayNode();
        for (OpenAiBatch.Line line : lines) {
            if (!CUSTOM_ID.matcher(line.customId()).matches()) {
                throw new GatewayException("INVALID_REQUEST", "Batch line " + line.number() + " (custom_id "
                        + line.customId() + "): Anthropic takes a custom_id of 1 to 64 letters, digits, "
                        + "underscores and dashes.");
            }
            Map<String, Object> params;
            try {
                params = provider.batchParams(line.request());
            } catch (GatewayException e) {
                throw new GatewayException(e.getCode(), "Batch line " + line.number() + " (custom_id "
                        + line.customId() + "): " + e.getMessage());
            }
            ObjectNode request = requests.addObject();
            request.put("custom_id", line.customId());
            request.set("params", JSON.valueToTree(params));
        }
        return requests;
    }

    // ---- create -----------------------------------------------------------

    String createBatch(String requestJson) {
        JsonNode submit = OpenAiBatch.parse(requestJson);
        String inputFileId = OpenAiBatch.inputFileId(submit, provider.label());
        BatchInputFileStore.StoredFile file = storedFile(inputFileId);
        ObjectNode body = JSON.createObjectNode();
        body.set("requests", translate(file.content()));

        String raw = restClient.post()
                .uri("/v1/messages/batches")
                .contentType(MediaType.APPLICATION_JSON)
                .headers(provider::batchHeaders)
                .body(body.toString())
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(provider.label(), res, provider.label() + " batch submit error");
                })
                .body(String.class);
        ObjectNode batch = batchObject(read(raw), inputFileId);
        if (submit.hasNonNull("metadata")) {
            batch.set("metadata", submit.get("metadata"));
        }
        files.delete(inputFileId);
        return batch.toString();
    }

    /** The kept file, if this workspace uploaded it. Another workspace's file is reported as not found. */
    private BatchInputFileStore.StoredFile storedFile(String id) {
        String workspace = CredentialInterceptor.resolveWorkspaceId();
        return files.get(id)
                .filter(f -> f.workspaceId() == null || workspace == null || f.workspaceId().equals(workspace))
                .orElseThrow(() -> new GatewayException("FILE_NOT_FOUND", "No batch input file " + id
                        + ". Anthropic batch input files are kept until a batch is created from them, or until they"
                        + " expire; upload it again."));
    }

    // ---- poll and cancel --------------------------------------------------

    String getBatch(String batchId) {
        String raw = restClient.get()
                .uri("/v1/messages/batches/{id}", batchId)
                .headers(provider::batchHeaders)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(provider.label(), res, provider.label() + " batch fetch error");
                })
                .body(String.class);
        return batchObject(read(raw), null).toString();
    }

    String cancelBatch(String batchId) {
        String raw = restClient.post()
                .uri("/v1/messages/batches/{id}/cancel", batchId)
                .headers(provider::batchHeaders)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(provider.label(), res, provider.label() + " batch cancel error");
                })
                .body(String.class);
        return batchObject(read(raw), null).toString();
    }

    /**
     * Anthropic's Message Batch as OpenAI's batch object. An ended batch is {@code cancelled} when a cancel was
     * asked for, {@code expired} when requests expired, and {@code completed} otherwise. Its output file is named
     * when a request succeeded, its error file when one did not.
     */
    static ObjectNode batchObject(JsonNode mb, String inputFileId) {
        String id = mb.path("id").asText(null);
        JsonNode counts = mb.path("request_counts");
        long processing = counts.path("processing").asLong(0);
        long succeeded = counts.path("succeeded").asLong(0);
        long errored = counts.path("errored").asLong(0);
        long canceled = counts.path("canceled").asLong(0);
        long expired = counts.path("expired").asLong(0);
        Instant created = OpenAiBatch.instant(mb.get("created_at"));
        Instant ended = OpenAiBatch.instant(mb.get("ended_at"));
        Instant cancelAsked = OpenAiBatch.instant(mb.get("cancel_initiated_at"));
        String processingStatus = mb.path("processing_status").asText("");

        String status = switch (processingStatus) {
            case "canceling" -> "cancelling";
            case "ended" -> cancelAsked != null ? "cancelled" : (expired > 0 ? "expired" : "completed");
            default -> "in_progress";
        };
        ObjectNode batch = OpenAiBatch.batchObject(id, status, inputFileId);
        if ("ended".equals(processingStatus)) {
            if (succeeded > 0) {
                batch.put("output_file_id", OUTPUT_PREFIX + id);
            }
            if (errored + canceled + expired > 0) {
                batch.put("error_file_id", ERRORS_PREFIX + id);
            }
        }
        OpenAiBatch.time(batch, "created_at", created);
        OpenAiBatch.time(batch, "in_progress_at", created);
        OpenAiBatch.time(batch, "expires_at", OpenAiBatch.instant(mb.get("expires_at")));
        OpenAiBatch.time(batch, "cancelling_at", cancelAsked);
        switch (status) {
            case "completed" -> OpenAiBatch.time(batch, "completed_at", ended);
            case "cancelled" -> OpenAiBatch.time(batch, "cancelled_at", ended);
            case "expired" -> OpenAiBatch.time(batch, "expired_at", ended);
            default -> { }
        }
        OpenAiBatch.requestCounts(batch, processing + succeeded + errored + canceled + expired, succeeded,
                errored + canceled + expired);
        batch.putNull("metadata");
        return batch;
    }

    // ---- files ------------------------------------------------------------

    byte[] getFileContent(String fileId) {
        if (fileId.startsWith(OUTPUT_PREFIX)) {
            return results(fileId.substring(OUTPUT_PREFIX.length()), true);
        }
        if (fileId.startsWith(ERRORS_PREFIX)) {
            return results(fileId.substring(ERRORS_PREFIX.length()), false);
        }
        return storedFile(fileId).content();
    }

    /**
     * The batch's results, translated: the requests that succeeded, or the others. Read from the results path of
     * the API this provider calls, so the credential never goes to a host named in a response.
     */
    private byte[] results(String batchId, boolean succeeded) {
        List<String> out = restClient.get()
                .uri("/v1/messages/batches/{id}/results", batchId)
                .headers(provider::batchHeaders)
                .exchange((req, res) -> {
                    if (res.getStatusCode().isError()) {
                        throw ProviderErrors.refusal(provider.label(), res, provider.label() + " batch results error");
                    }
                    List<String> lines = new ArrayList<>();
                    try (BufferedReader reader = new BufferedReader(
                            new InputStreamReader(res.getBody(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            if (!line.isBlank()) {
                                String translated = resultLine(read(line), succeeded);
                                if (translated != null) {
                                    lines.add(translated);
                                }
                            }
                        }
                    }
                    return lines;
                });
        return OpenAiBatch.jsonl(Objects.requireNonNull(out));
    }

    /** One result as an OpenAI output or error line, or null when it belongs in the other file. */
    private String resultLine(JsonNode line, boolean succeeded) {
        String customId = line.path("custom_id").asText(null);
        JsonNode result = line.path("result");
        String type = result.path("type").asText("");
        if ("succeeded".equals(type)) {
            if (!succeeded) {
                return null;
            }
            ChatResponse response = provider.batchCompletion(result.path("message"));
            return OpenAiBatch.successLine(customId, OpenAiBatch.chatCompletion(response));
        }
        if (succeeded) {
            return null;
        }
        return switch (type) {
            case "canceled" -> OpenAiBatch.notRunLine(customId, "batch_cancelled",
                    "This request was not run: the batch was cancelled.");
            case "expired" -> OpenAiBatch.notRunLine(customId, "batch_expired",
                    "This request could not be run before the batch expired.");
            default -> {
                JsonNode error = result.path("error").path("error");
                if (error.isMissingNode()) {
                    error = result.path("error");
                }
                String errorType = error.path("type").asText("api_error");
                yield OpenAiBatch.refusedLine(customId, status(errorType), errorType,
                        error.path("message").asText("Anthropic could not run this request."));
            }
        };
    }

    /** The HTTP status Anthropic gives an error of this type. */
    static int status(String errorType) {
        return switch (errorType) {
            case "invalid_request_error" -> 400;
            case "authentication_error" -> 401;
            case "billing_error" -> 402;
            case "permission_error" -> 403;
            case "not_found_error" -> 404;
            case "request_too_large" -> 413;
            case "rate_limit_error" -> 429;
            case "overloaded_error" -> 529;
            default -> 500;
        };
    }

    private static JsonNode read(String json) {
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            throw new GatewayException("PROVIDER_ERROR", "Unreadable Anthropic batch response: " + e.getMessage());
        }
    }
}

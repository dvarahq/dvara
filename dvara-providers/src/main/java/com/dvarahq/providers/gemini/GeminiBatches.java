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
package com.dvarahq.providers.gemini;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.model.ChatResponse;
import com.dvarahq.core.util.JsonMapper;
import com.dvarahq.providers.support.OpenAiBatch;
import com.dvarahq.providers.support.ProviderErrors;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * The OpenAI Batch API on Gemini's batch mode.
 *
 * <p>An uploaded file is read as OpenAI batch requests, each line translated into a {@code GenerateContentRequest}
 * under its {@code custom_id} as the key, and the result uploaded to Gemini's File API. Gemini runs a batch on one
 * model, so every line of a file must name the same one. The model is kept in the uploaded file's display name, and
 * creating a batch reads it from there.
 *
 * <p>Ids are Gemini's without their {@code files/} and {@code batches/} prefixes, so they fit in a URL path. Gemini
 * writes one results file in which each line is a response or an error. It is given back as OpenAI gives it: the
 * batch's output file holds the responses, each a chat completion with its usage under the batch's model, and its
 * error file holds the errors. Both are read from Gemini each time, under ids made from the batch's id.
 */
final class GeminiBatches {

    static final String OUTPUT_PREFIX = "batch-output-";
    static final String ERRORS_PREFIX = "batch-errors-";
    /** Where the model is kept in an uploaded file's display name. */
    private static final String MODEL_TAG = "model=";

    private static final ObjectMapper JSON = JsonMapper.instance();

    private final GeminiProvider provider;
    private final RestClient restClient;

    GeminiBatches(GeminiProvider provider, RestClient restClient) {
        this.provider = provider;
        this.restClient = restClient;
    }

    // ---- upload -----------------------------------------------------------

    String uploadFile(byte[] content, String filename, String purpose) {
        if (purpose != null && !"batch".equals(purpose)) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY", "Gemini takes files for batches only here; "
                    + "upload with purpose batch.");
        }
        List<OpenAiBatch.Line> lines = OpenAiBatch.read(content, provider.label());
        String model = null;
        StringBuilder translated = new StringBuilder();
        for (OpenAiBatch.Line line : lines) {
            String lineModel = bareModel(line.request().getModel());
            if (model == null) {
                model = lineModel;
            } else if (!model.equals(lineModel)) {
                throw new GatewayException("INVALID_REQUEST", "Batch line " + line.number() + " (custom_id "
                        + line.customId() + ") names " + lineModel + ", and an earlier line names " + model
                        + ". Gemini runs a batch on one model; put each model's requests in a file of its own.");
            }
            ObjectNode out = JSON.createObjectNode();
            out.put("key", line.customId());
            try {
                out.set("request", JSON.valueToTree(provider.batchRequest(line.request())));
            } catch (GatewayException e) {
                throw new GatewayException(e.getCode(), "Batch line " + line.number() + " (custom_id "
                        + line.customId() + "): " + e.getMessage());
            }
            translated.append(out).append('\n');
        }
        byte[] bytes = translated.toString().getBytes(StandardCharsets.UTF_8);
        String name = filename == null || filename.isBlank() ? "batch.jsonl" : filename;
        String displayName = MODEL_TAG + model + ";" + name;
        if (displayName.length() > 512) {
            displayName = displayName.substring(0, 512);
        }

        ObjectNode start = JSON.createObjectNode();
        start.putObject("file").put("display_name", displayName);
        ResponseEntity<String> started = restClient.post()
                .uri("/upload/v1beta/files")
                .headers(provider::authorize)
                .header("X-Goog-Upload-Protocol", "resumable")
                .header("X-Goog-Upload-Command", "start")
                .header("X-Goog-Upload-Header-Content-Length", String.valueOf(bytes.length))
                .header("X-Goog-Upload-Header-Content-Type", "application/jsonl")
                .contentType(MediaType.APPLICATION_JSON)
                .body(start.toString())
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(provider.label(), res, provider.label() + " file upload error");
                })
                .toEntity(String.class);
        String uploadUrl = started.getHeaders().getFirst("X-Goog-Upload-URL");
        if (uploadUrl == null || uploadUrl.isBlank()) {
            throw new GatewayException("PROVIDER_ERROR", "Gemini gave no upload URL for the batch input file.");
        }
        // The upload URL carries its own authorisation, so the API key is not sent to it.
        String raw = restClient.post()
                .uri(URI.create(uploadUrl))
                .header("X-Goog-Upload-Offset", "0")
                .header("X-Goog-Upload-Command", "upload, finalize")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(bytes)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(provider.label(), res, provider.label() + " file upload error");
                })
                .body(String.class);
        JsonNode file = read(raw);
        if (file.has("file")) {
            file = file.get("file");
        }
        String id = bare(file.path("name").asText(null), "files/");
        if (id == null) {
            throw new GatewayException("PROVIDER_ERROR", "Gemini named no file for the batch input file.");
        }
        java.time.Instant created = OpenAiBatch.instant(file.get("createTime"));
        return OpenAiBatch.fileObject(id, name, file.path("sizeBytes").asLong(bytes.length),
                created != null ? created : java.time.Instant.now(),
                OpenAiBatch.instant(file.get("expirationTime"))).toString();
    }

    // ---- create -----------------------------------------------------------

    String createBatch(String requestJson) {
        JsonNode submit = OpenAiBatch.parse(requestJson);
        String inputFileId = OpenAiBatch.inputFileId(submit, provider.label());
        String raw = restClient.get()
                .uri("/v1beta/files/{id}", inputFileId)
                .headers(provider::authorize)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(provider.label(), res, provider.label() + " file fetch error");
                })
                .body(String.class);
        String displayName = read(raw).path("displayName").asText("");
        if (!displayName.startsWith(MODEL_TAG) || displayName.indexOf(';') < 0) {
            throw new GatewayException("INVALID_REQUEST", "File " + inputFileId + " was not uploaded for a batch "
                    + "through this gateway; upload it through /v1/files first.");
        }
        String model = displayName.substring(MODEL_TAG.length(), displayName.indexOf(';'));

        ObjectNode body = JSON.createObjectNode();
        ObjectNode batch = body.putObject("batch");
        batch.put("display_name", "batch-" + inputFileId);
        batch.putObject("input_config").put("file_name", "files/" + inputFileId);
        String created = restClient.post()
                .uri("/v1beta/models/{model}:batchGenerateContent", model)
                .headers(provider::authorize)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body.toString())
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(provider.label(), res, provider.label() + " batch submit error");
                })
                .body(String.class);
        ObjectNode out = batchObject(read(created), inputFileId);
        if (submit.hasNonNull("metadata")) {
            out.set("metadata", submit.get("metadata"));
        }
        return out.toString();
    }

    // ---- poll and cancel --------------------------------------------------

    String getBatch(String batchId) {
        return batchObject(fetch(batchId), null).toString();
    }

    String cancelBatch(String batchId) {
        restClient.post()
                .uri("/v1beta/batches/{id}:cancel", batchId)
                .headers(provider::authorize)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(provider.label(), res, provider.label() + " batch cancel error");
                })
                .toBodilessEntity();
        return getBatch(batchId);
    }

    private JsonNode fetch(String batchId) {
        String raw = restClient.get()
                .uri("/v1beta/batches/{id}", batchId)
                .headers(provider::authorize)
                .retrieve()
                .onStatus(status -> status.isError(), (req, res) -> {
                    throw ProviderErrors.refusal(provider.label(), res, provider.label() + " batch fetch error");
                })
                .body(String.class);
        return read(raw);
    }

    /** What Gemini says of a batch, read from its operation or from the batch itself. */
    private record Batch(String id, String state, String model, String inputFileId, String responsesFile,
                         JsonNode stats, JsonNode meta, JsonNode error) {

        static Batch of(JsonNode node) {
            JsonNode meta = node.path("metadata").isObject() ? node.get("metadata") : node;
            String name = node.path("name").asText(meta.path("name").asText(null));
            String state = meta.path("state").asText(node.path("state").asText(""));
            state = state.replace("BATCH_STATE_", "").replace("JOB_STATE_", "");
            String responsesFile = firstText(node.path("response").path("responsesFile"),
                    meta.path("output").path("responsesFile"), node.path("output").path("responsesFile"),
                    meta.path("dest").path("fileName"), node.path("dest").path("fileName"));
            String inputFile = firstText(meta.path("inputConfig").path("fileName"),
                    meta.path("input_config").path("file_name"));
            return new Batch(bare(name, "batches/"), state, bare(meta.path("model").asText(null), "models/"),
                    bare(inputFile, "files/"), responsesFile, meta.path("batchStats"), meta, node.path("error"));
        }
    }

    private static String firstText(JsonNode... nodes) {
        for (JsonNode n : nodes) {
            if (n.isTextual() && !n.asText().isBlank()) {
                return n.asText();
            }
        }
        return null;
    }

    /**
     * Gemini's batch as OpenAI's batch object. Its output file is named when the batch has ended with responses,
     * its error file when some requests failed.
     */
    static ObjectNode batchObject(JsonNode node, String inputFileId) {
        Batch b = Batch.of(node);
        String status = switch (b.state()) {
            case "PENDING" -> "validating";
            case "SUCCEEDED" -> "completed";
            case "FAILED" -> "failed";
            case "CANCELLED" -> "cancelled";
            case "EXPIRED" -> "expired";
            default -> "in_progress";
        };
        boolean ended = !"validating".equals(status) && !"in_progress".equals(status);
        ObjectNode batch = OpenAiBatch.batchObject(b.id(), status, inputFileId != null ? inputFileId : b.inputFileId());
        long total = b.stats().path("requestCount").asLong(0);
        long succeeded = b.stats().path("successfulRequestCount").asLong(0);
        long failed = b.stats().path("failedRequestCount").asLong(0);
        boolean counted = b.stats().isObject();
        if (ended && b.responsesFile() != null) {
            if (succeeded > 0 || !counted) {
                batch.put("output_file_id", OUTPUT_PREFIX + b.id());
            }
            if (failed > 0) {
                batch.put("error_file_id", ERRORS_PREFIX + b.id());
            }
        }
        if (b.error().isObject()) {
            ObjectNode errors = batch.putObject("errors");
            errors.put("object", "list");
            ObjectNode e = errors.putArray("data").addObject();
            e.put("code", b.error().path("status").asText(String.valueOf(b.error().path("code").asInt(500))));
            e.put("message", b.error().path("message").asText("The batch failed."));
        }
        java.time.Instant created = OpenAiBatch.instant(b.meta().get("createTime"));
        java.time.Instant endedAt = OpenAiBatch.instant(b.meta().get("endTime"));
        OpenAiBatch.time(batch, "created_at", created != null ? created : java.time.Instant.now());
        switch (status) {
            case "completed" -> OpenAiBatch.time(batch, "completed_at", endedAt);
            case "failed" -> OpenAiBatch.time(batch, "failed_at", endedAt);
            case "cancelled" -> OpenAiBatch.time(batch, "cancelled_at", endedAt);
            case "expired" -> OpenAiBatch.time(batch, "expired_at", endedAt);
            default -> { }
        }
        OpenAiBatch.requestCounts(batch, total, succeeded, failed);
        batch.putNull("metadata");
        return batch;
    }

    // ---- files ------------------------------------------------------------

    byte[] getFileContent(String fileId) {
        boolean output = fileId.startsWith(OUTPUT_PREFIX);
        if (!output && !fileId.startsWith(ERRORS_PREFIX)) {
            throw new GatewayException("UNSUPPORTED_CAPABILITY", "Gemini does not give back a batch input file; "
                    + "only a batch's output and error files can be read.");
        }
        String batchId = fileId.substring(output ? OUTPUT_PREFIX.length() : ERRORS_PREFIX.length());
        Batch b = Batch.of(fetch(batchId));
        if (b.responsesFile() == null) {
            throw new GatewayException("FILE_NOT_FOUND", "Batch " + batchId + " has no results yet.");
        }
        String model = b.model();
        List<String> out = restClient.get()
                .uri("/download/v1beta/files/{id}:download?alt=media", bare(b.responsesFile(), "files/"))
                .headers(provider::authorize)
                .exchange((req, res) -> {
                    if (res.getStatusCode().isError()) {
                        throw ProviderErrors.refusal(provider.label(), res, provider.label() + " batch results error");
                    }
                    List<String> lines = new ArrayList<>();
                    try (BufferedReader reader = new BufferedReader(
                            new InputStreamReader(res.getBody(), StandardCharsets.UTF_8))) {
                        String line;
                        int number = 0;
                        while ((line = reader.readLine()) != null) {
                            if (line.isBlank()) {
                                continue;
                            }
                            number++;
                            String translated = resultLine(read(line), number, model, output);
                            if (translated != null) {
                                lines.add(translated);
                            }
                        }
                    }
                    return lines;
                });
        return OpenAiBatch.jsonl(Objects.requireNonNull(out));
    }

    /** One result as an OpenAI output or error line, or null when it belongs in the other file. */
    private String resultLine(JsonNode line, int number, String model, boolean output) {
        String customId = line.path("key").asText("request-" + number);
        JsonNode response = line.path("response");
        if (response.isObject() && !line.path("error").isObject()) {
            if (!output) {
                return null;
            }
            ChatResponse chat = provider.batchCompletion(response, model);
            return OpenAiBatch.successLine(customId, OpenAiBatch.chatCompletion(chat));
        }
        if (output) {
            return null;
        }
        JsonNode error = line.path("error");
        int code = error.path("code").asInt(500);
        String type = error.path("status").asText("INTERNAL").toLowerCase(Locale.ROOT);
        return OpenAiBatch.refusedLine(customId, code >= 400 && code < 600 ? code : 500, type,
                error.path("message").asText("Gemini could not run this request."));
    }

    /** A name without its collection prefix, or null. */
    static String bare(String name, String prefix) {
        if (name == null || name.isBlank()) {
            return null;
        }
        return name.startsWith(prefix) ? name.substring(prefix.length()) : name;
    }

    /** A model as Gemini's batch URL takes it: without {@code models/}. */
    private static String bareModel(String model) {
        return bare(model, "models/");
    }

    private static JsonNode read(String json) {
        try {
            return JSON.readTree(json == null ? "{}" : json);
        } catch (Exception e) {
            throw new GatewayException("PROVIDER_ERROR", "Unreadable Gemini batch response: " + e.getMessage());
        }
    }
}

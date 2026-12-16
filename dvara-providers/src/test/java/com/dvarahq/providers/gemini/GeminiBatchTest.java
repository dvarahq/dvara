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
import com.dvarahq.core.util.JsonMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class GeminiBatchTest {

    private static final String BASE = "https://generativelanguage.googleapis.com";
    private static final String UPLOAD_URL = BASE + "/upload/v1beta/files?upload_id=abc123&upload_protocol=resumable";

    private MockRestServiceServer server;
    private GeminiProvider provider;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl(BASE);
        server = MockRestServiceServer.bindTo(builder).build();
        provider = new GeminiProvider(builder.build());
    }

    private static final String LINES = """
            {"custom_id":"req-1","method":"POST","url":"/v1/chat/completions","body":{"model":"gemini-2.5-flash","max_tokens":50,"messages":[{"role":"system","content":"Be brief."},{"role":"user","content":"Hi"}]}}
            {"custom_id":"req-2","method":"POST","url":"/v1/chat/completions","body":{"model":"gemini-2.5-flash","messages":[{"role":"user","content":"Hello"}]}}
            """;

    private static JsonNode json(String s) throws Exception {
        return JsonMapper.instance().readTree(s);
    }

    @Test
    void servesBatches() {
        assertThat(provider.capabilities().supportsBatch()).isTrue();
    }

    @Test
    void anUploadIsTranslatedAndSentToTheFileApi_andReturnsAnOpenAiFileObject() throws Exception {
        HttpHeaders started = new HttpHeaders();
        started.add("X-Goog-Upload-URL", UPLOAD_URL);
        server.expect(requestTo(BASE + "/upload/v1beta/files"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-goog-api-key", "test-key"))
                .andExpect(header("X-Goog-Upload-Protocol", "resumable"))
                .andExpect(header("X-Goog-Upload-Command", "start"))
                .andExpect(header("X-Goog-Upload-Header-Content-Type", "application/jsonl"))
                .andExpect(jsonPath("$.file.display_name").value("model=gemini-2.5-flash;in.jsonl"))
                .andRespond(withSuccess().headers(started));
        server.expect(requestTo(UPLOAD_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Goog-Upload-Command", "upload, finalize"))
                .andExpect(header("X-Goog-Upload-Offset", "0"))
                .andExpect(headerDoesNotExist("x-goog-api-key"))
                .andExpect(content().string(containsString("{\"key\":\"req-1\",\"request\":{\"contents\":")))
                .andExpect(content().string(containsString("\"key\":\"req-2\"")))
                .andExpect(content().string(containsString("\"maxOutputTokens\":50")))
                .andExpect(content().string(containsString("Be brief.")))
                .andRespond(withSuccess("""
                        {"file":{"name":"files/abc123","displayName":"model=gemini-2.5-flash;in.jsonl",
                         "sizeBytes":"420","createTime":"2026-12-16T10:00:00Z","expirationTime":"2026-12-18T10:00:00Z"}}
                        """, MediaType.APPLICATION_JSON));

        JsonNode file = json(provider.uploadFile(LINES.getBytes(StandardCharsets.UTF_8), "in.jsonl", "batch"));

        server.verify();
        assertThat(file.path("id").asText()).isEqualTo("abc123");
        assertThat(file.path("object").asText()).isEqualTo("file");
        assertThat(file.path("bytes").asLong()).isEqualTo(420);
        assertThat(file.path("purpose").asText()).isEqualTo("batch");
        assertThat(file.path("expires_at").asLong()).isPositive();
    }

    @Test
    void anUploadNamingTwoModelsIsRefused_beforeGeminiIsCalled() {
        String mixed = LINES.replace("\"model\":\"gemini-2.5-flash\",\"messages\":[{\"role\":\"user\",\"content\":\"Hello\"}]",
                "\"model\":\"gemini-2.5-pro\",\"messages\":[{\"role\":\"user\",\"content\":\"Hello\"}]");

        assertThatThrownBy(() -> provider.uploadFile(mixed.getBytes(StandardCharsets.UTF_8), "in.jsonl", "batch"))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("Batch line 2 (custom_id req-2)")
                .hasMessageContaining("one model");
        server.verify();
    }

    @Test
    void createReadsTheModelFromTheFile_andSubmitsABatchOnIt() throws Exception {
        server.expect(requestTo(BASE + "/v1beta/files/abc123"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"name\":\"files/abc123\",\"displayName\":\"model=gemini-2.5-flash;in.jsonl\"}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/v1beta/models/gemini-2.5-flash:batchGenerateContent"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-goog-api-key", "test-key"))
                .andExpect(jsonPath("$.batch.input_config.file_name").value("files/abc123"))
                .andRespond(withSuccess("""
                        {"name":"batches/b42","metadata":{"@type":"type.googleapis.com/google.ai.generativelanguage.v1main.GenerateContentBatch",
                         "model":"models/gemini-2.5-flash","state":"BATCH_STATE_PENDING","createTime":"2026-12-16T10:00:00Z",
                         "batchStats":{"requestCount":"2","pendingRequestCount":"2"}}}
                        """, MediaType.APPLICATION_JSON));

        JsonNode batch = json(provider.createBatch("{\"input_file_id\":\"abc123\",\"endpoint\":\"/v1/chat/completions\",\"completion_window\":\"24h\"}"));

        server.verify();
        assertThat(batch.path("id").asText()).isEqualTo("b42");
        assertThat(batch.path("object").asText()).isEqualTo("batch");
        assertThat(batch.path("status").asText()).isEqualTo("validating");
        assertThat(batch.path("input_file_id").asText()).isEqualTo("abc123");
        assertThat(batch.path("request_counts").path("total").asInt()).isEqualTo(2);
    }

    @Test
    void geminisRefusalComesBackAsAGatewayError() {
        server.expect(requestTo(BASE + "/v1beta/files/abc123"))
                .andRespond(withSuccess("{\"displayName\":\"model=gemini-9;in.jsonl\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/v1beta/models/gemini-9:batchGenerateContent"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":{\"code\":404,\"message\":\"models/gemini-9 is not found\",\"status\":\"NOT_FOUND\"}}"));

        assertThatThrownBy(() -> provider.createBatch("{\"input_file_id\":\"abc123\"}"))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("is not found");
    }

    @Test
    void aFileNotUploadedThroughTheGatewayIsRefusedAtCreate() {
        server.expect(requestTo(BASE + "/v1beta/files/other"))
                .andRespond(withSuccess("{\"displayName\":\"mine.jsonl\"}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> provider.createBatch("{\"input_file_id\":\"other\"}"))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("upload it through /v1/files");
    }

    private static final String SUCCEEDED = """
            {"name":"batches/b42","done":true,
             "metadata":{"model":"models/gemini-2.5-flash","state":"BATCH_STATE_SUCCEEDED",
               "createTime":"2026-12-16T10:00:00Z","endTime":"2026-12-16T11:00:00Z",
               "inputConfig":{"fileName":"files/abc123"},
               "batchStats":{"requestCount":"2","successfulRequestCount":"1","failedRequestCount":"1"}},
             "response":{"responsesFile":"files/out789"}}
            """;

    @Test
    void aSucceededBatchNamesItsOutputAndErrorFiles() throws Exception {
        server.expect(requestTo(BASE + "/v1beta/batches/b42"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(SUCCEEDED, MediaType.APPLICATION_JSON));

        JsonNode batch = json(provider.getBatch("b42"));

        assertThat(batch.path("status").asText()).isEqualTo("completed");
        assertThat(batch.path("input_file_id").asText()).isEqualTo("abc123");
        assertThat(batch.path("output_file_id").asText()).isEqualTo("batch-output-b42");
        assertThat(batch.path("error_file_id").asText()).isEqualTo("batch-errors-b42");
        assertThat(batch.path("request_counts").path("completed").asInt()).isEqualTo(1);
        assertThat(batch.path("request_counts").path("failed").asInt()).isEqualTo(1);
    }

    @Test
    void cancelAsksGemini_andReturnsTheBatch() throws Exception {
        server.expect(requestTo(BASE + "/v1beta/batches/b42:cancel"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/v1beta/batches/b42"))
                .andRespond(withSuccess("{\"name\":\"batches/b42\",\"metadata\":{\"state\":\"BATCH_STATE_CANCELLED\"}}",
                        MediaType.APPLICATION_JSON));

        assertThat(json(provider.cancelBatch("b42")).path("status").asText()).isEqualTo("cancelled");
        server.verify();
    }

    private static final String RESULTS = """
            {"key":"req-1","response":{"candidates":[{"content":{"role":"model","parts":[{"text":"Hello there"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":8,"candidatesTokenCount":4,"totalTokenCount":12},"responseId":"r1"}}
            {"key":"req-2","error":{"code":400,"message":"Invalid argument","status":"INVALID_ARGUMENT"}}
            """;

    private void expectResults() {
        server.expect(requestTo(BASE + "/v1beta/batches/b42"))
                .andRespond(withSuccess(SUCCEEDED, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/download/v1beta/files/out789:download?alt=media"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("x-goog-api-key", "test-key"))
                .andRespond(withSuccess(RESULTS, MediaType.APPLICATION_OCTET_STREAM));
    }

    private static List<JsonNode> lines(byte[] content) throws Exception {
        List<JsonNode> out = new ArrayList<>();
        for (String l : new String(content, StandardCharsets.UTF_8).split("\n")) {
            if (!l.isBlank()) out.add(json(l));
        }
        return out;
    }

    @Test
    void theOutputFileHoldsTheResponses_asChatCompletionsWithUsageUnderTheBatchModel() throws Exception {
        expectResults();

        List<JsonNode> out = lines(provider.getFileContent("batch-output-b42"));

        server.verify();
        assertThat(out).hasSize(1);
        JsonNode body = out.get(0).path("response").path("body");
        assertThat(out.get(0).path("custom_id").asText()).isEqualTo("req-1");
        assertThat(out.get(0).path("response").path("status_code").asInt()).isEqualTo(200);
        assertThat(body.path("id").asText()).isEqualTo("r1");
        assertThat(body.path("model").asText()).isEqualTo("gemini-2.5-flash");
        assertThat(body.path("choices").path(0).path("message").path("content").asText()).isEqualTo("Hello there");
        assertThat(body.path("usage").path("prompt_tokens").asInt()).isEqualTo(8);
        assertThat(body.path("usage").path("completion_tokens").asInt()).isEqualTo(4);
    }

    @Test
    void theErrorFileHoldsTheFailedRequests() throws Exception {
        expectResults();

        List<JsonNode> errors = lines(provider.getFileContent("batch-errors-b42"));

        assertThat(errors).hasSize(1);
        assertThat(errors.get(0).path("custom_id").asText()).isEqualTo("req-2");
        assertThat(errors.get(0).path("response").path("status_code").asInt()).isEqualTo(400);
        assertThat(errors.get(0).path("response").path("body").path("error").path("message").asText())
                .isEqualTo("Invalid argument");
    }

    @Test
    void anInputFileIsNotGivenBack() {
        assertThatThrownBy(() -> provider.getFileContent("abc123"))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("does not give back a batch input file");
    }
}

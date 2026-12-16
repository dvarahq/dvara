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
import com.dvarahq.core.util.JsonMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AnthropicBatchTest {

    private static final String BASE = "https://api.anthropic.com";

    /** A store that keeps files in a map, as the gateway's default does. */
    static final class MapStore implements BatchInputFileStore {
        final Map<String, StoredFile> files = new HashMap<>();

        @Override
        public StoredFile put(String id, String workspaceId, String filename, byte[] content) {
            StoredFile f = new StoredFile(id, workspaceId, filename, content, Instant.now(),
                    Instant.now().plusSeconds(86_400));
            files.put(id, f);
            return f;
        }

        @Override public Optional<StoredFile> get(String id) { return Optional.ofNullable(files.get(id)); }
        @Override public void delete(String id) { files.remove(id); }
    }

    private MockRestServiceServer server;
    private AnthropicProvider provider;
    private MapStore store;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl(BASE);
        server = MockRestServiceServer.bindTo(builder).build();
        provider = new AnthropicProvider(builder.build());
        store = new MapStore();
        provider.setBatchInputFileStore(store);
    }

    private static final String LINES = """
            {"custom_id":"req-1","method":"POST","url":"/v1/chat/completions","body":{"model":"claude-sonnet-4-5","max_tokens":50,"messages":[{"role":"system","content":"Be brief."},{"role":"user","content":"Hi"}]}}
            {"custom_id":"req-2","method":"POST","url":"/v1/chat/completions","body":{"model":"claude-sonnet-4-5","messages":[{"role":"user","content":[{"type":"text","text":"Hello"}]}]}}
            """;

    private static JsonNode json(String s) throws Exception {
        return JsonMapper.instance().readTree(s);
    }

    private String upload() throws Exception {
        return json(provider.uploadFile(LINES.getBytes(StandardCharsets.UTF_8), "in.jsonl", "batch")).path("id").asText();
    }

    @Test
    void servesBatchesOnlyWithAStore() {
        assertThat(provider.capabilities().supportsBatch()).isTrue();
        AnthropicProvider without = new AnthropicProvider(RestClient.builder().baseUrl(BASE).build());
        assertThat(without.capabilities().supportsBatch()).isFalse();
        assertThatThrownBy(() -> without.getBatch("x")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void anUploadIsKeptByTheGateway_andReturnsAnOpenAiFileObject() throws Exception {
        JsonNode file = json(provider.uploadFile(LINES.getBytes(StandardCharsets.UTF_8), "in.jsonl", "batch"));

        assertThat(file.path("object").asText()).isEqualTo("file");
        assertThat(file.path("purpose").asText()).isEqualTo("batch");
        assertThat(file.path("filename").asText()).isEqualTo("in.jsonl");
        assertThat(file.path("id").asText()).startsWith("file-batch-");
        assertThat(file.path("expires_at").asLong()).isGreaterThan(file.path("created_at").asLong());
        assertThat(store.files).containsKey(file.path("id").asText());
        // Read back as it was uploaded, so the gateway's model check at submit sees the OpenAI lines.
        assertThat(new String(provider.getFileContent(file.path("id").asText()), StandardCharsets.UTF_8))
                .isEqualTo(LINES);
        server.verify();
    }

    @Test
    void anUploadWithALineAnthropicCannotTakeIsRefused_namingTheLine() {
        String bad = "{\"custom_id\":\"has space\",\"body\":{\"model\":\"claude-sonnet-4-5\",\"messages\":[{\"role\":\"user\",\"content\":\"x\"}]}}";
        assertThatThrownBy(() -> provider.uploadFile(bad.getBytes(StandardCharsets.UTF_8), "in.jsonl", "batch"))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("Batch line 1 (custom_id has space)");

        String embeddings = "{\"custom_id\":\"a\",\"url\":\"/v1/embeddings\",\"body\":{\"model\":\"claude-sonnet-4-5\",\"input\":\"x\"}}";
        assertThatThrownBy(() -> provider.uploadFile(embeddings.getBytes(StandardCharsets.UTF_8), "in.jsonl", "batch"))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("/v1/chat/completions only");

        String seeded = "{\"custom_id\":\"a\",\"body\":{\"model\":\"claude-sonnet-4-5\",\"seed\":1,\"messages\":[{\"role\":\"user\",\"content\":\"x\"}]}}";
        assertThatThrownBy(() -> provider.uploadFile(seeded.getBytes(StandardCharsets.UTF_8), "in.jsonl", "batch"))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("Batch line 1 (custom_id a)")
                .hasMessageContaining("seed");
        assertThat(store.files).isEmpty();
    }

    @Test
    void createSubmitsEachLineAsAMessageBatchRequest_andReturnsAnOpenAiBatch() throws Exception {
        String fileId = upload();
        server.expect(requestTo(BASE + "/v1/messages/batches"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("anthropic-version", AnthropicProvider.DEFAULT_API_VERSION))
                .andExpect(jsonPath("$.requests.length()").value(2))
                .andExpect(jsonPath("$.requests[0].custom_id").value("req-1"))
                .andExpect(jsonPath("$.requests[0].params.model").value("claude-sonnet-4-5"))
                .andExpect(jsonPath("$.requests[0].params.max_tokens").value(50))
                .andExpect(jsonPath("$.requests[0].params.system").value("Be brief."))
                .andExpect(jsonPath("$.requests[0].params.messages[0].role").value("user"))
                .andExpect(jsonPath("$.requests[1].custom_id").value("req-2"))
                .andRespond(withSuccess("""
                        {"id":"msgbatch_01","type":"message_batch","processing_status":"in_progress",
                         "request_counts":{"processing":2,"succeeded":0,"errored":0,"canceled":0,"expired":0},
                         "created_at":"2026-12-16T10:00:00Z","expires_at":"2026-12-17T10:00:00Z",
                         "ended_at":null,"cancel_initiated_at":null,"results_url":null}
                        """, MediaType.APPLICATION_JSON));

        JsonNode batch = json(provider.createBatch("{\"input_file_id\":\"" + fileId
                + "\",\"endpoint\":\"/v1/chat/completions\",\"completion_window\":\"24h\",\"metadata\":{\"job\":\"n\"}}"));

        server.verify();
        assertThat(batch.path("id").asText()).isEqualTo("msgbatch_01");
        assertThat(batch.path("object").asText()).isEqualTo("batch");
        assertThat(batch.path("status").asText()).isEqualTo("in_progress");
        assertThat(batch.path("input_file_id").asText()).isEqualTo(fileId);
        assertThat(batch.path("output_file_id").isNull()).isTrue();
        assertThat(batch.path("request_counts").path("total").asInt()).isEqualTo(2);
        assertThat(batch.path("created_at").asLong()).isEqualTo(Instant.parse("2026-12-16T10:00:00Z").getEpochSecond());
        assertThat(batch.path("metadata").path("job").asText()).isEqualTo("n");
        // The file was only kept until its batch was created.
        assertThat(store.files).doesNotContainKey(fileId);
    }

    @Test
    void createFromAFileTheGatewayDoesNotHoldIsNotFound() {
        assertThatThrownBy(() -> provider.createBatch("{\"input_file_id\":\"file-batch-gone\"}"))
                .isInstanceOf(GatewayException.class)
                .satisfies(e -> assertThat(((GatewayException) e).getCode()).isEqualTo("FILE_NOT_FOUND"));
        server.verify();
    }

    @Test
    void anthropicsRefusalComesBackAsAGatewayError_andTheFileIsKept() throws Exception {
        String fileId = upload();
        server.expect(requestTo(BASE + "/v1/messages/batches"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",\"message\":\"model: not found\"}}"));

        assertThatThrownBy(() -> provider.createBatch("{\"input_file_id\":\"" + fileId + "\"}"))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("model: not found");
        assertThat(store.files).containsKey(fileId);
    }

    @Test
    void anEndedBatchNamesItsOutputAndErrorFiles() throws Exception {
        server.expect(requestTo(BASE + "/v1/messages/batches/msgbatch_01"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"id":"msgbatch_01","processing_status":"ended",
                         "request_counts":{"processing":0,"succeeded":2,"errored":1,"canceled":0,"expired":0},
                         "created_at":"2026-12-16T10:00:00Z","ended_at":"2026-12-16T11:00:00Z",
                         "cancel_initiated_at":null}
                        """, MediaType.APPLICATION_JSON));

        JsonNode batch = json(provider.getBatch("msgbatch_01"));

        assertThat(batch.path("status").asText()).isEqualTo("completed");
        assertThat(batch.path("output_file_id").asText()).isEqualTo("batch-output-msgbatch_01");
        assertThat(batch.path("error_file_id").asText()).isEqualTo("batch-errors-msgbatch_01");
        assertThat(batch.path("request_counts").path("total").asInt()).isEqualTo(3);
        assertThat(batch.path("request_counts").path("completed").asInt()).isEqualTo(2);
        assertThat(batch.path("request_counts").path("failed").asInt()).isEqualTo(1);
        assertThat(batch.path("completed_at").asLong()).isEqualTo(Instant.parse("2026-12-16T11:00:00Z").getEpochSecond());
    }

    @Test
    void aCancelledBatchIsCancelled_whileItWindsDownItIsCancelling() throws Exception {
        server.expect(requestTo(BASE + "/v1/messages/batches/msgbatch_01/cancel"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {"id":"msgbatch_01","processing_status":"canceling",
                         "request_counts":{"processing":3,"succeeded":1,"errored":0,"canceled":0,"expired":0},
                         "cancel_initiated_at":"2026-12-16T10:30:00Z"}
                        """, MediaType.APPLICATION_JSON));
        assertThat(json(provider.cancelBatch("msgbatch_01")).path("status").asText()).isEqualTo("cancelling");

        JsonNode ended = AnthropicBatches.batchObject(json("""
                {"id":"msgbatch_01","processing_status":"ended",
                 "request_counts":{"processing":0,"succeeded":1,"errored":0,"canceled":3,"expired":0},
                 "cancel_initiated_at":"2026-12-16T10:30:00Z","ended_at":"2026-12-16T10:31:00Z"}
                """), null);
        assertThat(ended.path("status").asText()).isEqualTo("cancelled");
        assertThat(ended.path("output_file_id").asText()).isEqualTo("batch-output-msgbatch_01");
        assertThat(ended.path("error_file_id").asText()).isEqualTo("batch-errors-msgbatch_01");
    }

    private static final String RESULTS = """
            {"custom_id":"req-1","result":{"type":"succeeded","message":{"id":"msg_1","type":"message","role":"assistant","model":"claude-sonnet-4-5","content":[{"type":"text","text":"Hello there"}],"stop_reason":"end_turn","usage":{"input_tokens":10,"output_tokens":5,"cache_read_input_tokens":2,"cache_creation_input_tokens":0}}}}
            {"custom_id":"req-2","result":{"type":"errored","error":{"type":"error","error":{"type":"invalid_request_error","message":"max_tokens: too large"}}}}
            {"custom_id":"req-3","result":{"type":"expired"}}
            {"custom_id":"req-4","result":{"type":"canceled"}}
            {"custom_id":"req-5","result":{"type":"succeeded","message":{"id":"msg_5","type":"message","role":"assistant","model":"claude-sonnet-4-5","content":[{"type":"tool_use","id":"tu_1","name":"structured_output","input":{"a":1}}],"stop_reason":"tool_use","usage":{"input_tokens":7,"output_tokens":3}}}}
            """;

    private void expectResults() {
        server.expect(requestTo(BASE + "/v1/messages/batches/msgbatch_01/results"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("anthropic-version", AnthropicProvider.DEFAULT_API_VERSION))
                .andRespond(withSuccess(RESULTS, MediaType.APPLICATION_OCTET_STREAM));
    }

    private static List<JsonNode> lines(byte[] content) throws Exception {
        List<JsonNode> out = new java.util.ArrayList<>();
        for (String l : new String(content, StandardCharsets.UTF_8).split("\n")) {
            if (!l.isBlank()) out.add(json(l));
        }
        return out;
    }

    @Test
    void theOutputFileHoldsTheRequestsThatSucceeded_asChatCompletionsWithUsage() throws Exception {
        expectResults();

        List<JsonNode> out = lines(provider.getFileContent("batch-output-msgbatch_01"));

        server.verify();
        assertThat(out).hasSize(2);
        JsonNode first = out.get(0);
        assertThat(first.path("custom_id").asText()).isEqualTo("req-1");
        assertThat(first.path("response").path("status_code").asInt()).isEqualTo(200);
        JsonNode body = first.path("response").path("body");
        // What the cost booker reads: the body's model and its usage.
        assertThat(body.path("model").asText()).isEqualTo("claude-sonnet-4-5");
        assertThat(body.path("object").asText()).isEqualTo("chat.completion");
        assertThat(body.path("choices").path(0).path("message").path("content").asText()).isEqualTo("Hello there");
        assertThat(body.path("choices").path(0).path("finish_reason").asText()).isEqualTo("stop");
        assertThat(body.path("usage").path("prompt_tokens").asInt()).isEqualTo(12);
        assertThat(body.path("usage").path("completion_tokens").asInt()).isEqualTo(5);
        assertThat(body.path("usage").path("prompt_tokens_details").path("cached_tokens").asInt()).isEqualTo(2);
        // A structured-output answer comes back as its JSON, not as a tool call.
        JsonNode structured = out.get(1).path("response").path("body").path("choices").path(0).path("message");
        assertThat(json(structured.path("content").asText()).path("a").asInt()).isEqualTo(1);
        assertThat(structured.has("tool_calls")).isFalse();
    }

    @Test
    void theErrorFileHoldsTheRequestsThatDidNotSucceed_withNoUsage() throws Exception {
        expectResults();

        List<JsonNode> errors = lines(provider.getFileContent("batch-errors-msgbatch_01"));

        assertThat(errors).extracting(n -> n.path("custom_id").asText()).containsExactly("req-2", "req-3", "req-4");
        JsonNode refused = errors.get(0);
        assertThat(refused.path("response").path("status_code").asInt()).isEqualTo(400);
        assertThat(refused.path("response").path("body").path("error").path("message").asText())
                .isEqualTo("max_tokens: too large");
        assertThat(refused.path("response").path("body").has("usage")).isFalse();
        assertThat(errors.get(1).path("error").path("code").asText()).isEqualTo("batch_expired");
        assertThat(errors.get(2).path("error").path("code").asText()).isEqualTo("batch_cancelled");
    }
}

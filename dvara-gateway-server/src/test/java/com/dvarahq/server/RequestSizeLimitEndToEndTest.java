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
package com.dvarahq.server;

import com.dvarahq.core.apikey.ApiKeyGenerator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The two request size limits, on a real server and socket: a JSON call over
 * {@code dvara.llm-gateway.max-request-size} is refused with {@code 413}, whether it states its length or is
 * chunked; one inside it, with inline images, is served; and uploads keep their own limit,
 * {@code DVARA_BATCH_MAX_FILE_SIZE}, including a file part with no file name larger than Tomcat's 2 MB form limit.
 *
 * <p>A real container, deliberately: the stated length, chunked transfer and the multipart and form limits are
 * all handled below the application, where MockMvc does not go.</p>
 */
@SpringBootTest(classes = GatewayServerApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RequestSizeLimitEndToEndTest {

    @TempDir
    static Path configDir;

    static final String KEY = "dvara-request-size-key";

    static final int MB = 1024 * 1024;

    @BeforeAll
    static void writeGatewayYaml() throws IOException {
        Path file = configDir.resolve("gateway.yaml");
        Files.writeString(file, """
                providers:
                  - type: mock
                api_keys:
                  - key_hash: sha256:%s
                    workspace: default
                    name: size-key
                routes:
                  - id: mock-route
                    model: "mock*"
                    provider: mock
                """.formatted(ApiKeyGenerator.hash(KEY)));
        System.setProperty("DVARA_CONFIG_FILE", file.toString());
    }

    @AfterAll
    static void clearConfigPath() {
        System.clearProperty("DVARA_CONFIG_FILE");
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("dvara.audit.file.path", () -> configDir.resolve("audit.log").toString());
        registry.add("dvara.audit.hmac-secret", () -> "request-size-test-audit-secret-for-the-file-chain");
        registry.add("dvara.llm-gateway.providers.mock.latency-ms", () -> "0");
        registry.add("DVARA_MAX_REQUEST_SIZE", () -> "2MB");
        registry.add("DVARA_BATCH_MAX_FILE_SIZE", () -> "4MB");
    }

    @LocalServerPort
    int port;

    private final HttpClient client = HttpClient.newHttpClient();

    private HttpRequest.Builder post(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + KEY);
    }

    /**
     * A chat call with text and two inline images, about {@code inlineBytes} of them together. Chat completions
     * takes text and image parts only; a {@code file} part is refused there whatever its size.
     */
    private static String chatWithInlineParts(int inlineBytes) {
        String b64 = Base64.getEncoder().encodeToString(new byte[inlineBytes * 3 / 8]);
        return """
                {"model":"mock/vision","messages":[{"role":"user","content":[
                  {"type":"text","text":"Compare the two pictures."},
                  {"type":"image_url","image_url":{"url":"data:image/png;base64,%s"}},
                  {"type":"image_url","image_url":{"url":"data:image/jpeg;base64,%s"}}
                ]}]}
                """.formatted(b64, b64);
    }

    @Test
    void aChatCallWithInlineImagesInsideTheLimitIsServed() throws Exception {
        String body = chatWithInlineParts(MB);
        assertThat(body.length()).isBetween(MB, 2 * MB);

        HttpResponse<String> r = client.send(post("/v1/chat/completions")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());

        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"choices\"");
    }

    @Test
    void aJsonBodyThatStatesALengthOverTheLimitIsRefused() throws Exception {
        HttpResponse<String> r = client.send(post("/v1/chat/completions")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(chatWithInlineParts(3 * MB))).build(),
                HttpResponse.BodyHandlers.ofString());

        assertTooLarge(r);
    }

    @Test
    void aChunkedJsonBodyOverTheLimitIsRefused() throws Exception {
        byte[] body = chatWithInlineParts(3 * MB).getBytes(StandardCharsets.UTF_8);
        // a body from a stream has no stated length, so the client sends it chunked
        HttpResponse<String> r = client.send(post("/v1/chat/completions")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body))).build(),
                HttpResponse.BodyHandlers.ofString());

        assertTooLarge(r);
    }

    private static void assertTooLarge(HttpResponse<String> r) {
        assertThat(r.statusCode()).as(r.body()).isEqualTo(413);
        assertThat(r.body()).contains("\"code\":\"request_too_large\"").contains("\"type\":\"input_size_error\"");
    }

    /** A multipart upload of {@code size} bytes of JSONL; with no file name when {@code filename} is null. */
    private HttpResponse<String> upload(int size, String filename) throws Exception {
        String line = "{\"custom_id\":\"r\",\"method\":\"POST\",\"url\":\"/v1/chat/completions\","
                + "\"body\":{\"model\":\"mock/batch\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}}\n";
        String jsonl = line.repeat(size / line.length() + 1);
        String boundary = "dvara-size-boundary";
        String disposition = filename == null
                ? "form-data; name=\"file\""
                : "form-data; name=\"file\"; filename=\"" + filename + "\"";
        byte[] body = ("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"purpose\"\r\n\r\nbatch\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: " + disposition + "\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n"
                + jsonl + "\r\n"
                + "--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        return client.send(post("/v1/files")
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void anUploadWithNoFileNameLargerThanTwoMegabytesIsAcceptedUnderTheUploadLimit() throws Exception {
        // over the JSON limit and over Tomcat's 2 MB form limit, under the 4 MB upload limit
        HttpResponse<String> r = upload(3 * MB, null);

        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).contains("\"id\"");
    }

    @Test
    void anUploadOverTheUploadLimitIsRefusedWithTheSameShape() throws Exception {
        HttpResponse<String> r = upload(5 * MB, "big.jsonl");

        assertThat(r.statusCode()).as(r.body()).isEqualTo(413);
        assertThat(r.body()).contains("\"code\":\"file_too_large\"").contains("\"type\":\"input_size_error\"");
    }
}

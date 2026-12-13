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
package com.dvarahq.mcp.core.upstream;

import com.dvarahq.mcp.core.upstream.OpenApiToolSynthesizer.Result;
import com.dvarahq.mcp.core.upstream.OpenApiToolSynthesizer.SynthesizedOperation;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tier-1: OpenAPI → MCP tool synthesis. */
class OpenApiToolSynthesizerTest {

    private final OpenApiToolSynthesizer synthesizer = new OpenApiToolSynthesizer();

    private static final String SPEC = """
        openapi: 3.0.0
        info: { title: Pet API, version: 1.0.0 }
        components:
          schemas:
            NewPet:
              type: object
              required: [name]
              properties:
                name: { type: string }
                tag: { type: string }
        paths:
          /pets/{petId}:
            get:
              operationId: getPetById
              summary: Fetch one pet
              parameters:
                - { name: petId, in: path, required: true, schema: { type: integer } }
                - { name: verbose, in: query, required: false, schema: { type: boolean } }
          /pets:
            post:
              operationId: createPet
              summary: Create a pet
              requestBody:
                required: true
                content:
                  application/json:
                    schema: { $ref: '#/components/schemas/NewPet' }
          /health:
            get:
              summary: Health check
          /upload:
            post:
              operationId: uploadImage
              requestBody:
                content:
                  multipart/form-data:
                    schema: { type: object, properties: { file: { type: string, format: binary } } }
        """;

    @Test
    void synthesizesOneToolPerSupportedOperation_andSkipsUploads() {
        Result result = synthesizer.synthesize(SPEC);

        assertThat(result.operations()).extracting(SynthesizedOperation::toolName)
                .containsExactlyInAnyOrder("getPetById", "createPet", "get_health");
        // The multipart upload is skipped with a reason (surfaced, not silently dropped).
        assertThat(result.skipped()).hasSize(1);
        assertThat(result.skipped().get(0)).contains("POST /upload").contains("multipart");
    }

    @Test
    void pathAndQueryParamsBecomeInputSchema_pathParamRequired() {
        SynthesizedOperation get = synthesizer.synthesize(SPEC).byToolName("getPetById");

        assertThat(get.method()).isEqualTo("get");
        assertThat(get.pathTemplate()).isEqualTo("/pets/{petId}");
        assertThat(get.pathParams()).containsExactly("petId");
        assertThat(get.queryParams()).containsExactly("verbose");

        @SuppressWarnings("unchecked")
        Map<String, Object> props = (Map<String, Object>) get.inputSchema().get("properties");
        assertThat(props).containsKeys("petId", "verbose");
        assertThat((java.util.List<String>) get.inputSchema().get("required")).contains("petId");
        assertThat(get.hasBody()).isFalse();
    }

    @Test
    void requestBodyPropertiesAreFlattenedIntoInputSchema() {
        SynthesizedOperation post = synthesizer.synthesize(SPEC).byToolName("createPet");

        assertThat(post.method()).isEqualTo("post");
        assertThat(post.hasBody()).isTrue();
        @SuppressWarnings("unchecked")
        Map<String, Object> props = (Map<String, Object>) post.inputSchema().get("properties");
        assertThat(props).containsKeys("name", "tag");
        assertThat((java.util.List<String>) post.inputSchema().get("required")).contains("name");
    }

    @Test
    void missingOperationId_derivesToolNameFromMethodAndPath() {
        assertThat(synthesizer.synthesize(SPEC).byToolName("get_health")).isNotNull();
    }

    @Test
    void invalidSpec_throws() {
        assertThatThrownBy(() -> synthesizer.synthesize("not: [valid: openapi"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> synthesizer.synthesize("{\"openapi\":\"3.0.0\"}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("paths");
    }
}

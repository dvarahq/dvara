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
package com.dvarahq.mcp.core.schema;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Validates MCP tool arguments and structured results against the tool's {@code inputSchema} and
 * {@code outputSchema}, as MCP 2026-07-28 specifies JSON Schema use (<i>JSON Schema Usage</i>):
 *
 * <ul>
 *   <li><b>A schema without {@code $schema} is JSON Schema 2020-12.</b> One that names a dialect is
 *       validated in that dialect: draft-04, draft-06, draft-07, 2019-09 and 2020-12 are supported.</li>
 *   <li><b>An unsupported dialect is an error that says so</b>, not a schema treated as permissive.</li>
 *   <li><b>{@code $ref} is never dereferenced over the network</b>, nor from a local file. A schema whose
 *       {@code $ref} cannot be resolved inside itself is unusable, and reported as such.</li>
 *   <li><b>Schemas are bounded</b> in depth and size before they are compiled, so a hostile schema cannot
 *       turn the validator into a denial of service.</li>
 * </ul>
 *
 * <p>Uses networknt {@code json-schema-validator}, the reactor's one version (3.0.0), which implements
 * 2020-12 including {@code $defs}, {@code prefixItems}, {@code unevaluatedProperties},
 * {@code dependentRequired} and {@code $dynamicRef}. Compiled schemas are cached by content.</p>
 */
public class McpToolSchemaValidator {

    private static final Logger log = LoggerFactory.getLogger(McpToolSchemaValidator.class);

    /** How many violations are reported for one instance; the rest are counted. */
    static final int MAX_VIOLATIONS = 20;
    private static final int CACHE_SIZE = 2048;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    public enum Status {
        /** The instance conforms. */
        VALID,
        /** The instance does not conform; {@link Outcome#violations()} says where. */
        INVALID,
        /** There is no schema to validate against. */
        NO_SCHEMA,
        /** The schema cannot be used: unsupported dialect, unresolvable {@code $ref}, too large, or malformed. */
        SCHEMA_UNUSABLE
    }

    /**
     * One place the instance fails the schema.
     *
     * @param path    where in the instance, as a JSON Pointer-like path ({@code $.a.b[0]})
     * @param keyword the schema keyword that failed ({@code required}, {@code type}, …)
     * @param message the validator's sentence; may quote the instance, so it goes to the caller who sent
     *                the instance, never to audit
     */
    public record Violation(String path, String keyword, String message) {
    }

    public record Outcome(Status status, String dialect, List<Violation> violations, int violationCount,
                          String problem) {

        public boolean isValid() {
            return status == Status.VALID;
        }

        static Outcome noSchema() {
            return new Outcome(Status.NO_SCHEMA, null, List.of(), 0, null);
        }

        static Outcome unusable(String dialect, String problem) {
            return new Outcome(Status.SCHEMA_UNUSABLE, dialect, List.of(), 0, problem);
        }
    }

    private record Compiled(Schema schema, String dialect, String problem) {
    }

    private final int maxDepth;
    private final int maxNodes;
    private final SchemaRegistry registry;
    private final Map<String, Compiled> cache = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Compiled> eldest) {
            return size() > CACHE_SIZE;
        }
    };

    public McpToolSchemaValidator() {
        this(64, 10_000);
    }

    public McpToolSchemaValidator(int maxDepth, int maxNodes) {
        this.maxDepth = maxDepth;
        this.maxNodes = maxNodes;
        this.registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12, builder -> builder
                .schemaCacheEnabled(false)
                // MCP 2026-07-28: implementations MUST NOT automatically dereference a network $ref. Nor a file:
                // one — a tool schema is supplied by the upstream server, and must not read the gateway's disk.
                .schemaLoader(loader -> loader
                        .fetchRemoteResources(false)
                        .block(iri -> {
                            String value = iri.toString().toLowerCase(Locale.ROOT);
                            return value.startsWith("file:") || value.startsWith("jar:")
                                    || value.startsWith("ftp:");
                        })));
    }

    /** The dialects accepted in {@code $schema}, for documentation and error messages. */
    public static List<String> supportedDialects() {
        return Arrays.stream(SpecificationVersion.values()).map(SpecificationVersion::getDialectId).toList();
    }

    /** Validates {@code instance} (a Map, List, String, Number, Boolean or null) against {@code schema}. */
    public Outcome validate(Map<String, Object> schema, Object instance) {
        if (schema == null || schema.isEmpty()) {
            return Outcome.noSchema();
        }
        Compiled compiled = compile(schema);
        if (compiled.schema() == null) {
            return Outcome.unusable(compiled.dialect(), compiled.problem());
        }
        List<Error> errors;
        try {
            JsonNode node = JSON.valueToTree(instance);
            errors = compiled.schema().validate(node);
        } catch (RuntimeException e) {
            // A $ref resolved lazily, or a keyword the dialect cannot evaluate.
            return Outcome.unusable(compiled.dialect(), "the schema could not be evaluated: " + describe(e));
        }
        if (errors.isEmpty()) {
            return new Outcome(Status.VALID, compiled.dialect(), List.of(), 0, null);
        }
        List<Violation> violations = new ArrayList<>();
        for (Error error : errors) {
            if (violations.size() >= MAX_VIOLATIONS) {
                break;
            }
            violations.add(new Violation(String.valueOf(error.getInstanceLocation()), error.getKeyword(),
                    error.getMessage()));
        }
        return new Outcome(Status.INVALID, compiled.dialect(), List.copyOf(violations), errors.size(), null);
    }

    /** Whether {@code schema} can be used at all, without validating anything against it. */
    public Optional<String> problemWith(Map<String, Object> schema) {
        if (schema == null || schema.isEmpty()) {
            return Optional.empty();
        }
        Compiled compiled = compile(schema);
        return compiled.schema() == null ? Optional.of(compiled.problem()) : Optional.empty();
    }

    private Compiled compile(Map<String, Object> schema) {
        String key;
        try {
            key = JSON.writeValueAsString(schema);
        } catch (RuntimeException e) {
            return new Compiled(null, null, "the schema is not JSON");
        }
        synchronized (cache) {
            Compiled cached = cache.get(key);
            if (cached != null) {
                return cached;
            }
        }
        Compiled compiled = doCompile(schema);
        synchronized (cache) {
            cache.put(key, compiled);
        }
        return compiled;
    }

    private Compiled doCompile(Map<String, Object> schema) {
        String bound = checkBounds(schema);
        if (bound != null) {
            return new Compiled(null, null, bound);
        }
        Object declared = schema.get("$schema");
        String dialect;
        if (declared == null) {
            dialect = SpecificationVersion.DRAFT_2020_12.getDialectId();
        } else if (!(declared instanceof String id)) {
            return new Compiled(null, null, "$schema must be a string naming a dialect");
        } else {
            Optional<SpecificationVersion> version = dialectOf(id);
            if (version.isEmpty()) {
                return new Compiled(null, id, "JSON Schema dialect " + id + " is not supported; supported: "
                        + supportedDialects());
            }
            dialect = version.get().getDialectId();
        }
        try {
            Schema compiled = registry.getSchema(JSON.valueToTree(schema));
            compiled.initializeValidators();
            return new Compiled(compiled, dialect, null);
        } catch (RuntimeException e) {
            log.debug("MCP tool schema could not be compiled: {}", e.toString());
            return new Compiled(null, dialect, "the schema is not valid " + dialect + ": " + describe(e));
        }
    }

    static Optional<SpecificationVersion> dialectOf(String id) {
        String trimmed = id.trim();
        for (String candidate : List.of(trimmed, trimmed.endsWith("#") ? trimmed.substring(0, trimmed.length() - 1)
                : trimmed + "#")) {
            Optional<SpecificationVersion> found = SpecificationVersion.fromDialectId(candidate);
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    /** Null when within bounds, else the reason. */
    private String checkBounds(Object schema) {
        int[] nodes = {0};
        String problem = walk(schema, 0, nodes);
        return problem;
    }

    private String walk(Object value, int depth, int[] nodes) {
        if (++nodes[0] > maxNodes) {
            return "the schema has more than " + maxNodes + " nodes";
        }
        if (depth > maxDepth) {
            return "the schema is nested deeper than " + maxDepth + " levels";
        }
        Collection<?> children;
        if (value instanceof Map<?, ?> map) {
            children = map.values();
        } else if (value instanceof Collection<?> list) {
            children = list;
        } else {
            return null;
        }
        for (Object child : children) {
            String problem = walk(child, depth + 1, nodes);
            if (problem != null) {
                return problem;
            }
        }
        return null;
    }

    private static String describe(RuntimeException e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }
        return message.length() > 300 ? message.substring(0, 300) + "…" : message;
    }
}

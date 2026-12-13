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
package com.dvarahq.mcpbase.shape;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * This module is open: its classes may name only each other, the open dvara-gateway-core, the open dvara-contract,
 * and the JDK and libraries.
 * A class that names a type of a paid module fails here, before a build that has the paid module on the class path
 * hides it. The pom's enforcer rule covers the dependencies; this covers the source.
 */
class OpenModuleShapeTest {

    private static final Path MAIN = Path.of("src", "main", "java");
    /** Packages of the open jars this module may use besides its own. */
    private static final List<String> OPEN_PREFIXES = List.of("com.dvarahq.core.");
    /**
     * Dvara-contract, the open module this one depends on, read from its sources next to this module. Every class
     * there is open (its own shape test checks), so this module may name any of them.
     */
    private static final Path CONTRACT_MAIN = Path.of("..", "dvara-contract", "src", "main", "java");
    private static final Pattern IMPORT = Pattern.compile("^import\\s+(?:static\\s+)?(com\\.dvarahq\\.[\\w.]+)\\s*;",
            Pattern.MULTILINE);
    private static final Pattern QUALIFIED = Pattern.compile("\\b(com\\.dvarahq\\.[a-z][\\w.]*\\.[A-Z]\\w*)");

    @Test
    void everyDvaraTypeAClassNamesIsInThisModuleOrAnOpenJar() throws IOException {
        Set<String> own = ownClasses(MAIN);
        own.addAll(ownClasses(CONTRACT_MAIN));
        assertThat(own).as("dvara-contract's classes, read from its sources").contains(
                "com.dvarahq.gateway.core.mcp.McpServer");
        List<String> problems = new ArrayList<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String body = stripComments(Files.readString(file));
                Set<String> named = new HashSet<>();
                Matcher m = IMPORT.matcher(body);
                while (m.find()) {
                    named.add(m.group(1));
                }
                Matcher q = QUALIFIED.matcher(body.replaceAll("(?m)^(package|import)\\s.*$", ""));
                while (q.find()) {
                    named.add(q.group(1));
                }
                for (String type : named) {
                    if (!allowed(type, own)) {
                        problems.add(MAIN.relativize(file) + " names " + type);
                    }
                }
            }
        }
        assertThat(problems).as("types outside this module and the open jars").isEmpty();
    }

    @Test
    void theModuleRegistersNoAutoConfiguration() {
        assertThat(Path.of("src", "main", "resources", "META-INF", "spring",
                "org.springframework.boot.autoconfigure.AutoConfiguration.imports")).doesNotExist();
    }

    private static boolean allowed(String type, Set<String> own) {
        if (OPEN_PREFIXES.stream().anyMatch(type::startsWith)) {
            return true;
        }
        // A static import or a nested type names something below a class of this module.
        String candidate = type;
        while (candidate.contains(".")) {
            if (own.contains(candidate)) {
                return true;
            }
            candidate = candidate.substring(0, candidate.lastIndexOf('.'));
        }
        return false;
    }

    private static Set<String> ownClasses(Path root) throws IOException {
        Set<String> own = new HashSet<>();
        try (Stream<Path> files = Files.walk(root)) {
            files.filter(f -> f.toString().endsWith(".java")).forEach(f -> {
                String rel = root.relativize(f).toString();
                own.add(rel.substring(0, rel.length() - ".java".length()).replace('/', '.').replace('\\', '.'));
            });
        }
        return own;
    }

    private static String stripComments(String source) {
        return source.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\\n]*", "");
    }
}

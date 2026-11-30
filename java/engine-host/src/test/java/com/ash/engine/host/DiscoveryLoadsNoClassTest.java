/*
 * Drishti Engine · engines by contract, proven with a JDK only.
 *
 * Copyright (c) 2026 Ashutosh Sinha <ajsinha@gmail.com>.
 * All rights reserved.
 *
 * PROPRIETARY AND CONFIDENTIAL.
 *
 * This file is the confidential and proprietary property of Ashutosh Sinha.
 * Unauthorised copying, use, modification, distribution or disclosure of this
 * file, via any medium, is strictly prohibited except with the express prior
 * written permission of the copyright holder.
 *
 * See the LICENSE file in the root of this repository for the full terms.
 */
package com.ash.engine.host;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ash.engine.Descriptor;
import com.ash.engine.Engine;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * M-T2 (microkernel hardening step 1, specification 17.4 rule 2): discovery reads the registrations and the descriptors as files and runs
 * no code of the JAR; the check that {@code descriptor()} equals the file ({@code ENG-1003}) is made where the engine is first created.
 */
class DiscoveryLoadsNoClassTest {

    static final String CALC = "i9b.discovery.calc";
    static final String LIAR = "i9b.discovery.liar";

    static final String MARKED = """
            package org.example.marked;

            import com.ash.engine.*;
            import java.util.List;

            public final class MarkedEngine implements Engine {
                static { System.setProperty("i9b.discovery.calc", "loaded"); }
                public Descriptor descriptor() { return Descriptors.of(MarkedEngine.class, "calc"); }
                public void init(EngineContext c) { }
                public void start() { }
                public void suspend() { }
                public void resume() { }
                public Session session(Snapshot s, Inputs i, Control c) { throw new UnsupportedOperationException(); }
                public Health health() { return Health.up(java.time.Instant.EPOCH); }
                public EngineStats stats() { return EngineStats.empty(java.time.Instant.EPOCH); }
                public void shutdown() { }
            }
            """;

    /** Registered for the descriptor {@code liar}, whose {@code descriptor()} gives another version than its file. */
    static final String LYING = """
            package org.example.marked;

            import com.ash.engine.*;
            import java.util.List;

            public final class LyingEngine implements Engine {
                static { System.setProperty("i9b.discovery.liar", "loaded"); }
                public Descriptor descriptor() {
                    String text = new String(read(), java.nio.charset.StandardCharsets.UTF_8);
                    return Descriptors.parse(text.replace("version: 1.0.0", "version: 9.9.9"));
                }
                private static byte[] read() {
                    try (var in = LyingEngine.class.getResourceAsStream("/META-INF/drishti-engine/liar.engine.yaml")) {
                        return in.readAllBytes();
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }
                public List<String> notes() { return List.of("liar"); }
                public void init(EngineContext c) { }
                public void start() { }
                public void suspend() { }
                public void resume() { }
                public Session session(Snapshot s, Inputs i, Control c) { throw new UnsupportedOperationException(); }
                public Health health() { return Health.up(java.time.Instant.EPOCH); }
                public EngineStats stats() { return EngineStats.empty(java.time.Instant.EPOCH); }
                public void shutdown() { }
            }
            """;

    @Test
    void discoveryListsTheEnginesWithTheirDescriptorsAndRunsNoneOfTheirCode(@TempDir Path dir) throws Exception {
        System.clearProperty(CALC);
        System.clearProperty(LIAR);
        Path lib = Files.createDirectories(dir.resolve("lib"));
        Path jar = jar(dir, lib.resolve("marked-1.0.0.jar"));

        try (EngineJar j = EngineJar.open(jar, getClass().getClassLoader(), Provided.of("1.1", null, null))) {
            assertThat(j.problems()).isEmpty();
            assertThat(j.engines()).extracting(EngineJar.Registered::id).containsExactlyInAnyOrder("calc", "liar");
            assertThat(j.engines()).allSatisfy(r -> {
                assertThat(r.ok()).as(r.id() + " " + r.problems()).isTrue();
                assertThat(r.descriptor()).isNotNull();
                assertThat(r.descriptor().id()).isEqualTo(r.id());
                assertThat(r.version()).isEqualTo("1.0.0");
            });
            assertThat(j.engines()).extracting(EngineJar.Registered::className)
                    .containsExactlyInAnyOrder("org.example.marked.MarkedEngine", "org.example.marked.LyingEngine");
            assertThat(System.getProperty(CALC)).as("a static initialiser ran at discovery").isNull();
            assertThat(System.getProperty(LIAR)).as("a static initialiser ran at discovery").isNull();
        }
        try (EngineLib l = EngineLib.scan(lib, getClass().getClassLoader(), Provided.of("1.1", null, null), Map.of("calc", true, "liar", true))) {
            assertThat(l.entries()).extracting(EngineLib.Entry::state).containsOnly(EngineLib.State.RUNNING);
            assertThat(l.jars()).singleElement().satisfies(x -> assertThat(x.engines()).containsExactlyInAnyOrder("calc 1.0.0", "liar 1.0.0"));
            assertThat(System.getProperty(CALC)).isNull();
            assertThat(System.getProperty(LIAR)).isNull();
        }
    }

    @Test
    void theDescriptorCheckIsMadeAtFirstCreation(@TempDir Path dir) throws Exception {
        System.clearProperty(CALC);
        System.clearProperty(LIAR);
        Path jar = jar(dir, dir.resolve("marked-1.0.0.jar"));
        try (EngineJar j = EngineJar.open(jar, getClass().getClassLoader(), Provided.of("1.1", null, null))) {
            EngineJar.Registered calc = registered(j, "calc");
            Engine e = j.create(calc);
            assertThat(System.getProperty(CALC)).isEqualTo("loaded");
            Descriptor d = e.descriptor();
            assertThat(d).isEqualTo(calc.descriptor());
            assertThat(calc.type()).isSameAs(e.getClass());
            assertThat(calc.type().getClassLoader()).isSameAs(j.loader());

            EngineJar.Registered liar = registered(j, "liar");
            assertThatThrownBy(() -> j.create(liar)).isInstanceOfSatisfying(EngineJar.Refused.class, r -> {
                assertThat(r.code()).isEqualTo("ENG-1003");
                assertThat(r.getMessage()).startsWith("ENG-1003 ").contains("liar").contains("differs from META-INF/drishti-engine/liar.engine.yaml");
            });
        }
    }

    @Test
    void aRegisteredClassTheJarDoesNotHoldIsAFindingWithoutLoadingAnything(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("ghost.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(f))) {
            entry(out, "META-INF/drishti-engine/calc.engine.yaml", EngineJarTest.DESCRIPTOR.getBytes(StandardCharsets.UTF_8));
            entry(out, EngineJar.SERVICES, "org.example.Ghost\n".getBytes(StandardCharsets.UTF_8));
        }
        try (EngineJar j = EngineJar.open(f, getClass().getClassLoader(), Provided.of("1.1", null, null))) {
            assertThat(j.engines()).singleElement().satisfies(r -> {
                assertThat(r.ok()).isFalse();
                assertThat(r.problems()).singleElement().satisfies(p -> {
                    assertThat(p.code()).isEqualTo("ENG-1003");
                    assertThat(p.words()).contains("org.example.Ghost");
                });
            });
        }
    }

    static EngineJar.Registered registered(EngineJar j, String id) {
        return j.engines().stream().filter(r -> r.id().equals(id)).findFirst().orElseThrow();
    }

    /** Compiles the two engines against engine-api and packs them as an engine JAR: two descriptors, one services file. */
    static Path jar(Path dir, Path jar) throws IOException {
        Path src = Files.createDirectories(dir.resolve("src/org/example/marked"));
        Path classes = Files.createDirectories(dir.resolve("classes"));
        Files.writeString(src.resolve("MarkedEngine.java"), MARKED);
        Files.writeString(src.resolve("LyingEngine.java"), LYING);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        String api = Path.of(location(Engine.class)).toString();
        int rc = javac.run(null, null, null, "-proc:none", "-classpath", api, "-d", classes.toString(), src.resolve("MarkedEngine.java").toString(),
                src.resolve("LyingEngine.java").toString());
        assertThat(rc).as("the test engines compile").isZero();
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar)); Stream<Path> s = Files.walk(classes)) {
            for (Path p : s.filter(Files::isRegularFile).sorted().toList()) {
                entry(out, classes.relativize(p).toString().replace('\\', '/'), Files.readAllBytes(p));
            }
            entry(out, "META-INF/drishti-engine/calc.engine.yaml", EngineJarTest.DESCRIPTOR.getBytes(StandardCharsets.UTF_8));
            entry(out, "META-INF/drishti-engine/liar.engine.yaml",
                    EngineJarTest.DESCRIPTOR.replace("id: calc", "id: liar").getBytes(StandardCharsets.UTF_8));
            entry(out, EngineJar.SERVICES, String.join("\n", List.of("org.example.marked.MarkedEngine", "org.example.marked.LyingEngine"))
                    .getBytes(StandardCharsets.UTF_8));
        }
        return jar;
    }

    static java.net.URI location(Class<?> c) {
        try {
            return c.getProtectionDomain().getCodeSource().getLocation().toURI();
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    static void entry(JarOutputStream out, String name, byte[] bytes) throws IOException {
        out.putNextEntry(new JarEntry(name));
        OutputStream o = out;
        o.write(bytes);
        out.closeEntry();
    }
}

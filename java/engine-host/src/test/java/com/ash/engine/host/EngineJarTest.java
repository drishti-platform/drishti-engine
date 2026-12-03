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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A JAR is never a start failure: what is wrong with it is a finding in words. */
class EngineJarTest {

    @Test
    void aFileThatIsNotAJarIsAFinding(@TempDir Path dir) throws Exception {
        Path f = Files.writeString(dir.resolve("broken.jar"), "not a zip");
        try (EngineJar j = EngineJar.open(f, getClass().getClassLoader(), Provided.of("1.1", null, null))) {
            assertThat(j.engines()).isEmpty();
            assertThat(j.problems()).singleElement().satisfies(p -> assertThat(p.code()).isEqualTo("ENG-1007"));
        }
    }

    @Test
    void aClassThatCanEndTheProcessIsRefusedAtDiscoveryInWords(@TempDir Path dir) throws Exception {
        Path src = Files.writeString(dir.resolve("Quitter.java"), "public class Quitter { void a() { System.exit(1); } void b() { Runtime.getRuntime().halt(2); } }");
        Path classes = Files.createDirectories(dir.resolve("classes"));
        assertThat(javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", classes.toString(), src.toString())).isZero();
        Path f = dir.resolve("quitter.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(f))) {
            out.putNextEntry(new JarEntry("Quitter.class"));
            out.write(Files.readAllBytes(classes.resolve("Quitter.class")));
            out.closeEntry();
        }
        try (EngineJar j = EngineJar.open(f, getClass().getClassLoader(), Provided.of("1.1", null, null))) {
            assertThat(j.problems()).anySatisfy(p -> {
                assertThat(p.code()).isEqualTo("ENG-1018");
                assertThat(p.words()).contains("Quitter").contains("System.exit");
            });
        }
    }

    @Test
    void aDescriptorWithoutARegisteredClassAndABundledPlatformClassAreFindings(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("half.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(f))) {
            out.putNextEntry(new JarEntry("META-INF/drishti-engine/calc.engine.yaml"));
            out.write(DESCRIPTOR.getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
            out.putNextEntry(new JarEntry("com/ash/engine/Engine.class"));
            out.write(new byte[] {(byte) 0xCA, (byte) 0xFE});
            out.closeEntry();
        }
        try (EngineJar j = EngineJar.open(f, getClass().getClassLoader(), Provided.of("1.1", null, null))) {
            assertThat(j.bundledPlatformClasses()).containsExactly("com.ash.engine.Engine");
            assertThat(j.problems()).anySatisfy(p -> assertThat(p.words()).contains("has no registered class"));
        }
        try (EngineLib lib = EngineLib.scan(dir, getClass().getClassLoader(), Provided.of("1.1", null, null), Map.of())) {
            assertThat(lib.jars()).singleElement().satisfies(l -> assertThat(l.notes()).anyMatch(n -> n.contains("platform class")));
        }
    }

    @Test
    void theLoaderSharesOnlyThePlatformPackages(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("empty.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(f))) {
            out.putNextEntry(new JarEntry("x.txt"));
            out.closeEntry();
        }
        try (EngineJarLoader l = new EngineJarLoader(f, getClass().getClassLoader())) {
            assertThat(l.loadClass("com.ash.engine.Engine")).isSameAs(com.ash.engine.Engine.class);
            assertThat(l.loadClass("java.util.List")).isSameAs(java.util.List.class);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> l.loadClass("org.junit.jupiter.api.Test"))
                    .isInstanceOf(ClassNotFoundException.class);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> l.loadClass("com.ash.engine.host.EngineLib"))
                    .isInstanceOf(ClassNotFoundException.class);
        }
    }

    @Test
    void javacppAndOpenBlasAreTheHostsProvidedNativeLibrary(@TempDir Path dir) throws Exception {
        assertThat(Platform.isPlatform("org.bytedeco.javacpp.Loader")).isTrue();
        assertThat(Platform.isShared("org.bytedeco.openblas.global.openblas")).isTrue();
        assertThat(Platform.isPlatform("org.bytedeco2.Other")).isFalse();
        assertThat(Platform.library("org.bytedeco.javacpp.Loader")).isNull();
        Path f = dir.resolve("empty2.jar");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(f))) {
            out.putNextEntry(new JarEntry("x.txt"));
            out.closeEntry();
        }
        // the loader never reads the JAR for it: the host's loader is asked, so one JNI library is loaded by one loader
        ClassLoader asked = new ClassLoader(getClass().getClassLoader()) {
            @Override
            public Class<?> loadClass(String name) throws ClassNotFoundException {
                if (name.startsWith("org.bytedeco.")) {
                    throw new ClassNotFoundException("host: " + name);
                }
                return super.loadClass(name);
            }
        };
        try (EngineJarLoader l = new EngineJarLoader(f, asked)) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> l.loadClass("org.bytedeco.javacpp.Loader"))
                    .isInstanceOf(ClassNotFoundException.class).hasMessageContaining("host: org.bytedeco.javacpp.Loader");
        }
    }

    @Test
    void anEngineNeedingApiZeroPointOnePointOneIsRefusedByAnOlderHostInWords() {
        com.ash.engine.Descriptor newer = com.ash.engine.Descriptors.parse(DESCRIPTOR.replace("api: \"0.1\"", "api: \"0.1.1\""));
        java.util.List<Problem> old = EngineJar.compatibility("calc-1.0.0.jar", newer, new Provided("0.1", null, null, null));
        assertThat(old).hasSize(1);
        assertThat(old.get(0).code()).isEqualTo("ENG-1002");
        assertThat(old.get(0).words()).isEqualTo("calc 1.0.0 (calc-1.0.0.jar) was built for engine API 0.1.1; this host provides 0.1. Install a host "
                + "release that provides 0.1.1 or later, or the engine build for 0.1. Nothing else is affected.");
        assertThat(EngineJar.compatibility("calc-1.0.0.jar", newer, Provided.of(null, null, null))).isEmpty();
        com.ash.engine.Descriptor older = com.ash.engine.Descriptors.parse(DESCRIPTOR);
        assertThat(EngineJar.compatibility("calc-1.0.0.jar", older, Provided.of(null, null, null))).isEmpty();      // "0.1" keeps loading
        com.ash.engine.Descriptor later = com.ash.engine.Descriptors.parse(DESCRIPTOR.replace("api: \"0.1\"", "api: \"0.2\""));
        assertThat(EngineJar.compatibility("calc-1.0.0.jar", later, Provided.of(null, null, null)).get(0).words())
                .contains("built for engine API 0.2; this host provides 0.1.3.");
    }

    static final String DESCRIPTOR = """
            engine: 1
            id: calc
            version: 1.0.0
            title: A calculator
            about: Adds two numbers.
            publisher: { id: org.example, name: Example }
            product: example-lab
            api: "0.1"
            inputs: {}
            outputs:
              sum:
                title: Sum
                about: a plus b
                shape: row
                columns:
                  - { name: SUM, type: number, nullable: false, label: Sum }
            """;
}

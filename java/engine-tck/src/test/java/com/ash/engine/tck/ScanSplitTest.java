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
package com.ash.engine.tck;

import com.ash.engine.host.ClassFiles;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The static scan answers three results and an exemption file that may only shrink; the API floor reads api-since.txt. */
class ScanSplitTest {

    @TempDir
    Path dir;

    private Path compile(String name, String source) throws Exception {
        Path src = dir.resolve(name + ".java");
        Files.writeString(src, source);
        Path out = Files.createDirectories(dir.resolve("classes"));
        int rc = ToolProvider.getSystemJavaCompiler().run(null, null, null, "-cp", Path.of(com.ash.engine.EngineApi.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(), "-d", out.toString(), src.toString());
        assertThat(rc).isZero();
        return out;
    }

    private static Result of(List<Result> r, String check) {
        return r.stream().filter(x -> x.check().equals(check)).findFirst().orElseThrow();
    }

    @Test
    void heapSizingAndSystemTempFilesAreFindings() throws Exception {
        Path out = compile("Greedy", "public class Greedy { long a() { return Runtime.getRuntime().maxMemory(); } long b() { return Runtime.getRuntime().freeMemory(); }"
                + " void c() throws Exception { java.nio.file.Files.createTempFile(\"x\", \"y\"); java.nio.file.Files.createTempDirectory(\"z\"); java.io.File.createTempFile(\"p\", \"q\"); } }");
        Result det = of(Delivery.scanFolder(out), "deterministic");
        assertThat(det.ok()).isFalse();
        assertThat(det.words()).contains("java.lang.Runtime.maxMemory", "java.lang.Runtime.freeMemory", "sizes itself from the host's heap",
                "java.nio.file.Files.createTempFile", "java.nio.file.Files.createTempDirectory", "java.io.File.createTempFile", "outside the host's work folder");
    }

    @Test
    void containedDeterministicAndStaticStateAreThreeResults() throws Exception {
        Path out = compile("Bad", "public class Bad { static int n; Object a() { return System.getProperty(\"x\"); } void b() { new Thread(() -> { }); } }");
        List<Result> r = Delivery.scanFolder(out);
        assertThat(of(r, "contained").ok()).isFalse();
        assertThat(of(r, "deterministic").ok()).isFalse();
        assertThat(of(r, "static state").ok()).isFalse();
        assertThat(of(r, "contained").words()).contains("creates a thread");

        Path ex = Files.createDirectories(out.resolve("META-INF/drishti-engine")).resolve("scan-exemptions.txt");
        Files.writeString(ex, "Bad java.lang.System.getProperty : reads a build constant\nBad n : counted once at start\nBad java.lang.Thread.<init> : nope\n");
        r = Delivery.scanFolder(out);
        assertThat(of(r, "deterministic").ok()).isTrue();
        assertThat(of(r, "static state").ok()).isTrue();
        assertThat(of(r, "contained").ok()).isFalse();
        assertThat(of(r, "exemptions").ok()).isFalse();
        assertThat(of(r, "exemptions").words()).contains("Bad java.lang.Thread.<init>").doesNotContain("getProperty' matches");

        Files.writeString(ex, "Bad java.lang.System.getProperty : reads a build constant\nBad n : counted once at start\nBad gone : stale\n");
        assertThat(of(Delivery.scanFolder(out), "exemptions").words()).contains("Bad gone").contains("remove it");
        Files.writeString(ex, "Bad n :\n");
        assertThat(of(Delivery.scanFolder(out), "exemptions").words()).contains("no reason");
    }

    @Test
    void theDescriptorsApiMayNotBeBelowWhatTheClassesUse() throws Exception {
        Path out = compile("Uses", "public abstract class Uses extends com.ash.engine.EngineBase { Uses() { super(\"x\"); } }");
        Map<String, ClassFiles.Info> infos = new TreeMap<>();
        try (var s = Files.walk(out)) {
            for (Path p : s.filter(x -> x.toString().endsWith(".class")).toList()) {
                ClassFiles.Info i = ClassFiles.read(Files.readAllBytes(p));
                infos.put(i.name(), i);
            }
        }
        assertThat(Delivery.apiFloor(infos)[0]).isEqualTo("0.1.1");
        Path plain = compile("Plain", "public class Plain { }");
        infos.clear();
        ClassFiles.Info i = ClassFiles.read(Files.readAllBytes(plain.resolve("Plain.class")));
        infos.put(i.name(), i);
        assertThat(Delivery.apiFloor(infos)).isNull();
    }
}

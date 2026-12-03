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

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Engine API 0.1.3 in the delivery group: an engine that links an Arrow class is told where table files are. */
class ArrowLinkSentenceTest {

    @TempDir
    Path dir;

    @Test
    void anEngineThatLinksArrowFailsLinksClosedWithTheSentenceThatPointsAtTableFiles() throws Exception {
        Path src = dir.resolve("Greedy.java");
        Files.writeString(src, "public class Greedy { Object v() { return new org.apache.arrow.vector.BigIntVector(\"x\", (org.apache.arrow.memory.BufferAllocator) null); } }");
        Path out = Files.createDirectories(dir.resolve("classes"));
        String cp = List.of(org.apache.arrow.vector.BigIntVector.class, org.apache.arrow.memory.BufferAllocator.class).stream()
                .map(c -> {
                    try {
                        return Path.of(c.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
                    } catch (java.net.URISyntaxException e) {
                        throw new IllegalStateException(e);
                    }
                }).collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator));
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-cp", cp, "-d", out.toString(), src.toString())).isZero();
        String words = Delivery.linksOfFolder(out, KitHost.class.getClassLoader());
        assertThat(words).contains("org.apache.arrow.").contains("Arrow is the host's", "EngineContext.tableFiles()");
    }

    @Test
    void anEngineThatLinksOnlyThePlatformAndTheJdkIsClosed() throws Exception {
        Path src = dir.resolve("Calm.java");
        Files.writeString(src, "public class Calm { Object v() { return java.util.List.of(); } }");
        Path out = Files.createDirectories(dir.resolve("classes"));
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", out.toString(), src.toString())).isZero();
        assertThat(Delivery.linksOfFolder(out, KitHost.class.getClassLoader())).isNull();
    }
}

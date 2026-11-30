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
package com.ash.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Test;

/**
 * T-D7-3: the worker seam in engine API 0.1.1 (owner Q2). A host without it gives {@link Workers#NONE}, which refuses in words
 * ({@code ENG-7005}); a {@link WorkerSpec} is a plain value that names no path outside the engine's work folder.
 */
class WorkersNoneTest {

    private static WorkerSpec spec(List<String> codePath) {
        return new WorkerSpec("default", WorkerSpec.Kind.PYTHON, "engine_python.worker", List.of(), codePath, 0, 2, "auto", "standard",
                256L << 20, 30, 100, Duration.ofMinutes(5), Duration.ofSeconds(20), 0.5);
    }

    @Test
    void aHostWithoutTheSeamRefusesInWords() {
        assertThatThrownBy(() -> Workers.NONE.start(spec(List.of()))).isInstanceOfSatisfying(EngineException.class, e -> {
            assertThat(e.code()).isEqualTo("ENG-7005");
            assertThat(e.kind()).isEqualTo(EngineException.Kind.UNAVAILABLE);
            assertThat(e.getMessage()).contains("starts no worker processes");
        });
        assertThat(Workers.NONE.offers()).isEmpty();
    }

    @Test
    void aContextThatSaysNothingOfWorkersGivesNone() {
        EngineContext ctx = new EngineContext() {
            @Override public Options options() { return null; }
            @Override public Path workDir() { return null; }
            @Override public Clock clock() { return null; }
            @Override public ExecutorService executor() { return null; }
            @Override public MemoryBudget memory() { return null; }
            @Override public Audit audit() { return null; }
            @Override public Log log() { return null; }
            @Override public Optional<Supplier> supplier(String port) { return Optional.empty(); }
            @Override public Optional<Supplier> peer(Snapshot other) { return Optional.empty(); }
            @Override public Stamp stamp(Snapshot snapshot, Request request) { return null; }
        };
        assertThat(ctx.workers()).isSameAs(Workers.NONE);
    }

    @Test
    void aSpecIsAPlainValueInsideTheWorkFolder() {
        assertThat(spec(List.of("lib", "lib/site")).codePath()).containsExactly("lib", "lib/site");
        for (String bad : List.of("/usr/lib", "../x", "lib/../../x", "C:\\x", "C:x")) {
            assertThatThrownBy(() -> spec(List.of(bad))).as(bad).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("work folder");
        }
        assertThatThrownBy(() -> new WorkerSpec("default", WorkerSpec.Kind.PYTHON, "engine_python.worker", List.of(), List.of(), 3, 2, "auto",
                "standard", 0, 0, 0, Duration.ofMinutes(5), Duration.ofSeconds(20), 0.5)).hasMessageContaining("min");
        assertThatThrownBy(() -> new WorkerSpec("default", WorkerSpec.Kind.PYTHON, "engine_python.worker", List.of(), List.of(), 0, 1, "spawn",
                "standard", 0, 0, 0, Duration.ofMinutes(5), Duration.ofSeconds(20), 0.5)).hasMessageContaining("auto, fork or warm");
        assertThatThrownBy(() -> new WorkerSpec("default", WorkerSpec.Kind.PYTHON, "rm -rf", List.of(), List.of(), 0, 1, "auto",
                "standard", 0, 0, 0, Duration.ofMinutes(5), Duration.ofSeconds(20), 0.5)).hasMessageContaining("entry");
        WorkerSpec d = WorkerSpec.of("pivot-fn", WorkerSpec.Kind.PYTHON, "engine_python.worker");
        assertThat(d.max()).isEqualTo(1);
        assertThat(d.mode()).isEqualTo("auto");
        assertThat(d.isolation()).isEqualTo("standard");
        assertThat(d.batchShare()).isEqualTo(0.5);
    }
}

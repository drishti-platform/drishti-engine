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
package com.ash.engine.host.process;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ash.engine.EngineException;
import com.ash.engine.WorkerSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code Supervisor.job} (design section 3, launchers 3, 4 and 6): the one way the kernel runs a one-shot process: a log file, an exit
 * watch, a time bound, a run lock. The fold moves {@code DataFeeds}, {@code Environments} and lake maintenance onto it.
 */
class SupervisorJobTest {

    @TempDir
    Path dir;

    private static JobSpec spec(Path work, List<String> args, Path log, Duration timeout) {
        return new JobSpec("echo-job", WorkerSpec.Kind.JAVA, EchoWorker.class.getName(), args, work, List.of(work.resolve("code")), log, timeout,
                "echo-job");
    }

    @Test
    void aJobRunsWritesItsLogAndAnswersItsExit() throws Exception {
        Path work = Files.createDirectories(dir.resolve("work"));
        EchoWorker.install(work);
        try (Supervisor s = new Supervisor(dir.resolve("engines"), Supervisor.Os.current(), null)) {
            Path log = dir.resolve("logs/echo-job.log");
            JobResult r = s.job(spec(work, List.of("--job", "hello"), log, Duration.ofSeconds(60)));
            assertThat(r.exitCode()).isZero();
            assertThat(r.timedOut()).isFalse();
            assertThat(Files.readString(log)).contains("job ran: hello");
        }
    }

    @Test
    void theRunLockRefusesASecondRunAtOnceAndATimeBoundKills() throws Exception {
        Path work = Files.createDirectories(dir.resolve("work"));
        EchoWorker.install(work);
        try (Supervisor s = new Supervisor(dir.resolve("engines"), Supervisor.Os.current(), null)) {
            Path log = dir.resolve("logs/echo-job.log");
            CompletableFuture<JobResult> slow = CompletableFuture.supplyAsync(() -> {
                try {
                    return s.job(spec(work, List.of("--job-sleep", "60000"), log, Duration.ofSeconds(3)));
                } catch (EngineException e) {
                    throw new IllegalStateException(e);
                }
            });
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!s.running("echo-job")) {
                assertThat(System.nanoTime()).isLessThan(end);
                Thread.sleep(20);
            }
            assertThatThrownBy(() -> s.job(spec(work, List.of("--job", "again"), log, Duration.ofSeconds(60))))
                    .isInstanceOfSatisfying(EngineException.class, e -> {
                        assertThat(e.code()).isEqualTo("ENG-5020");
                        assertThat(e.getMessage()).contains("echo-job").contains("running");
                    });
            JobResult r = slow.get(60, TimeUnit.SECONDS);
            assertThat(r.timedOut()).isTrue();
            assertThat(r.exitCode()).isNotZero();
            assertThat(s.running("echo-job")).isFalse();
        }
    }
}

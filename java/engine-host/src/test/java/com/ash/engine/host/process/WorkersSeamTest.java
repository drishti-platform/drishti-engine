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
import com.ash.engine.RequestClass;
import com.ash.engine.Worker;
import com.ash.engine.WorkerSpec;
import com.ash.engine.Workers;
import com.ash.engine.host.HostControl;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The worker seam (review D7, owner Q2; design T-D7-1 and T-D7-2): one supervisor starts, watches and ends an engine's worker processes;
 * the engine holds no process. The worker here is {@link EchoWorker}, a child {@code java} started from the engine's work folder.
 */
class WorkersSeamTest {

    @TempDir
    Path dir;

    private Path work;
    private Supervisor supervisor;
    private ExecutorService callers;

    @BeforeEach
    void up() throws Exception {
        work = Files.createDirectories(dir.resolve("work"));
        EchoWorker.install(work);
        supervisor = new Supervisor(dir.resolve("engines"), Supervisor.Os.current(), null);
        callers = Executors.newFixedThreadPool(64);
    }

    @AfterEach
    void down() {
        callers.shutdownNow();
        supervisor.close();
    }

    static WorkerSpec echo(String name, int max, List<String> args, Duration startTimeout) {
        return new WorkerSpec(name, WorkerSpec.Kind.JAVA, EchoWorker.class.getName(), args, List.of("code"), 0, max, "auto", "standard",
                64L << 20, 0, 0, Duration.ofMinutes(5), startTimeout, 0.5);
    }

    private Worker start(WorkerSpec spec) throws EngineException {
        return supervisor.workersFor("echo-engine", work).start(spec);
    }

    private static String text(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static long pid(Worker w) throws EngineException {
        return Long.parseLong(text(w.call("pid", new byte[0], RequestClass.INTERACTIVE, HostControl.open())));
    }

    private static boolean alive(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    private static void await(BooleanSupplier what, Duration bound) throws InterruptedException {
        long end = System.nanoTime() + bound.toNanos();
        while (!what.getAsBoolean()) {
            assertThat(System.nanoTime()).as("waited %s", bound).isLessThan(end);
            Thread.sleep(20);
        }
    }

    /** API 0.1.3: the worker's PROGRESS frames reach the engine thread (latest wins); the shorter call form and a host-less caller see none. */
    @Test
    void progressFramesAreRelayedToTheCallingThread() throws Exception {
        Worker w = start(echo("echo", 1, List.of(), Duration.ofSeconds(30)));
        List<String> seen = new ArrayList<>();
        Thread caller = Thread.currentThread();
        byte[] r = w.call("p1", "progress", bytes("5"), RequestClass.INTERACTIVE, HostControl.open(), (words, body) -> {
            assertThat(Thread.currentThread()).isSameAs(caller);
            seen.add(words + "/" + text(body));
        });
        assertThat(text(r)).isEqualTo("5");
        assertThat(seen).isNotEmpty().last().isEqualTo("step 5 of 5/5");
        assertThat(seen).as("a frame is never delivered twice").doesNotHaveDuplicates();
        assertThat(seen.size()).isLessThanOrEqualTo(5);
        assertThat(text(w.call("p2", "progress", bytes("3"), RequestClass.INTERACTIVE, HostControl.open()))).isEqualTo("3");
        assertThat(text(w.call("p3", "progress", bytes("3"), RequestClass.INTERACTIVE, HostControl.open(), (a, b) -> {
            throw new IllegalStateException("a callback that throws never harms the call");
        }))).isEqualTo("3");
    }

    /** T-D7-1: a thousand calls at once, of every class, each answered with its own body (matched by call id), on at most max processes. */
    @Test
    void aThousandConcurrentCallsAnswerByCallId() throws Exception {
        Worker w = start(echo("echo", 4, List.of(), Duration.ofSeconds(30)));
        List<Future<String>> answers = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            int n = i;
            RequestClass c = RequestClass.values()[n % 3];
            answers.add(callers.submit(() -> text(w.call("r" + n, "echo", bytes("n" + n), c, HostControl.open()))));
        }
        for (int i = 0; i < 1000; i++) {
            assertThat(answers.get(i).get(120, TimeUnit.SECONDS)).isEqualTo("n" + i);
        }
        Worker.Status s = w.status();
        assertThat(s.processes()).isBetween(1, 4);
        assertThat(s.calls()).isEqualTo(1000);
        assertThat(s.exits()).isZero();
        assertThat(s.state()).isEqualTo(Worker.Status.RUNNING);
        assertThat(((WorkerSet) w).readyWords()).as("the wire version is in ready").contains("wire=" + Channel.WIRE);
    }

    /** T-D7-1: a call past its deadline is cancelled, then (the worker ignoring the cancel) its process is killed: not an exit. */
    @Test
    void aCallPastItsDeadlineIsCancelledThenKilled() throws Exception {
        Worker w = start(echo("slow", 1, List.of(), Duration.ofSeconds(30)));
        long pid = pid(w);
        HostControl late = new HostControl(Instant.now().plusMillis(300), Clock.systemUTC(), false);
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> w.call("late-1", "hang", new byte[0], RequestClass.INTERACTIVE, late))
                .isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.code()).isEqualTo("ENG-5011"));
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(10));
        await(() -> !alive(pid), Duration.ofSeconds(10));
        assertThat(w.status().exits()).as("a kill by the supervisor is not an exit").isZero();
        assertThat(pid(w)).as("the next call has a new process").isNotEqualTo(pid);
    }

    /** A cancel the worker honours ends the call ({@code ENG-5010}) and the process stays. */
    @Test
    void aCancelTheWorkerHonoursKeepsTheProcess() throws Exception {
        Worker w = start(echo("cancel", 1, List.of(), Duration.ofSeconds(30)));
        long pid = pid(w);
        HostControl c = HostControl.open();
        Future<byte[]> call = callers.submit(() -> w.call("req-7", "sleep", bytes("60000"), RequestClass.INTERACTIVE, c));
        await(() -> w.status().busy() == 1, Duration.ofSeconds(10));
        Thread.sleep(200);
        w.cancel("req-7");
        assertThatThrownBy(() -> call.get(20, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                .cause().isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.code()).isEqualTo("ENG-5010"));
        assertThat(pid(w)).isEqualTo(pid);
        assertThat(alive(pid)).isTrue();
    }

    /**
     * T-D7-2 (fault): the worker killed by its exact PID mid-call three times: each call is ENG-7001 with a retry time, the worker is started
     * again with back-off, and the third exit within the breaker window leaves it failed in words; later calls are refused in words.
     */
    @Test
    void aWorkerKilledMidCallThreeTimesIsFailedInWords() throws Exception {
        Worker w = start(echo("crash", 1, List.of(), Duration.ofSeconds(30)));
        for (int k = 0; k < 3; k++) {
            long pid = pid(w);
            int n = k;
            Future<byte[]> call = callers.submit(() -> w.call("c" + n, "sleep", bytes("60000"), RequestClass.INTERACTIVE, HostControl.open()));
            await(() -> w.status().busy() == 1, Duration.ofSeconds(10));
            Thread.sleep(200);
            ProcessHandle.of(pid).orElseThrow().destroyForcibly();
            assertThatThrownBy(() -> call.get(30, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class).cause()
                    .isInstanceOfSatisfying(EngineException.class, e -> {
                        assertThat(e.code()).isEqualTo("ENG-7001");
                        assertThat(e.kind()).isEqualTo(EngineException.Kind.UNAVAILABLE);
                        assertThat(e.getMessage()).contains("crash").contains("exited");
                        assertThat(e.detail()).containsKey("retry-after-seconds");
                    });
        }
        Worker.Status s = w.status();
        assertThat(s.state()).isEqualTo(Worker.Status.FAILED);
        assertThat(s.words()).contains("3 times");
        assertThat(s.exits()).isEqualTo(3);
        assertThatThrownBy(() -> pid(w)).isInstanceOfSatisfying(EngineException.class, e -> {
            assertThat(e.code()).isEqualTo("ENG-7001");
            assertThat(e.getMessage()).contains("failed");
        });
    }

    /** T-D7-2: a start time-out (an antivirus-slow start on Windows) is not a breaker exit: three of them leave the worker not failed. */
    @Test
    void aStartTimeOutIsNotAnExit() throws Exception {
        Worker w = start(echo("mute", 1, List.of("--no-ready"), Duration.ofSeconds(1)));
        for (int k = 0; k < 3; k++) {
            assertThatThrownBy(() -> pid(w)).isInstanceOfSatisfying(EngineException.class, e -> {
                assertThat(e.code()).isEqualTo("ENG-7001");
                assertThat(e.getMessage()).contains("did not start within 1 s");
            });
        }
        assertThat(w.status().exits()).isZero();
        assertThat(w.status().state()).isNotEqualTo(Worker.Status.FAILED);
    }

    /** P2: the wire version is checked at ready; another version is ENG-7002 in words, both versions named. */
    @Test
    void anotherWireVersionIsRefusedInWords() throws Exception {
        Worker w = start(echo("wire", 1, List.of("--wire=" + (Channel.WIRE + 1)), Duration.ofSeconds(30)));
        assertThatThrownBy(() -> pid(w)).isInstanceOfSatisfying(EngineException.class, e -> {
            assertThat(e.code()).isEqualTo("ENG-7002");
            assertThat(e.getMessage()).contains("wire version " + (Channel.WIRE + 1)).contains(Integer.toString(Channel.WIRE));
        });
    }

    /** T-D7-2 (K D9): standard input closed (the host gone) ends the worker by itself. */
    @Test
    void closedStandardInputEndsTheWorker() throws Exception {
        WorkerSet w = (WorkerSet) start(echo("orphan", 1, List.of(), Duration.ofSeconds(30)));
        long pid = pid(w);
        w.closeInputs();
        await(() -> !alive(pid), Duration.ofSeconds(10));
    }

    /**
     * T-D7-2 (K D9): the start sweep kills only a recorded PID whose start instant matches the record: a record of a live process with
     * another start instant (a PID reused after a reboot) leaves that process alone; the true record kills it.
     */
    @Test
    void theStartSweepKillsOnlyARecordedPidWhoseStartInstantMatches() throws Exception {
        Worker w = start(echo("swept", 1, List.of(), Duration.ofSeconds(30)));
        long pid = pid(w);
        Path records = dir.resolve("engines/echo-engine/workers");
        try (Stream<Path> s = Files.list(records)) {
            assertThat(s.filter(p -> p.getFileName().toString().endsWith(".pid")).count()).as("a record per process").isEqualTo(1);
        }
        Path other = Files.createDirectories(dir.resolve("other/echo-engine/workers"));
        Files.writeString(other.resolve("swept-" + pid + ".pid"), "pid=" + pid + "\nstart=2000-01-01T00:00:00Z\n");
        try (Supervisor reused = new Supervisor(dir.resolve("other"), Supervisor.Os.current(), null)) {
            assertThat(reused.sweep()).isZero();
        }
        assertThat(alive(pid)).as("a PID whose start instant differs is never killed").isTrue();
        assertThat(Files.list(other).count()).as("the stale record is removed").isZero();
        try (Supervisor restarted = new Supervisor(dir.resolve("engines"), Supervisor.Os.current(), null)) {
            assertThat(restarted.sweep()).isEqualTo(1);
        }
        await(() -> !alive(pid), Duration.ofSeconds(10));
    }

    /** The host offers what its operating system has (given by the host, not read from a property): strict and fork only where they exist. */
    @Test
    void theOffersFollowTheOperatingSystemTheHostNames() throws Exception {
        try (Supervisor windows = new Supervisor(dir.resolve("win"), Supervisor.Os.WINDOWS, "python");
                Supervisor linux = new Supervisor(dir.resolve("lin"), Supervisor.Os.LINUX, "python3");
                Supervisor mac = new Supervisor(dir.resolve("mac"), Supervisor.Os.MAC, null)) {
            Workers win = windows.workersFor("p", work);
            assertThat(win.offers()).contains(Workers.JAVA, Workers.PYTHON, Workers.WARM, Workers.STANDARD)
                    .doesNotContain(Workers.FORK, Workers.STRICT);
            assertThat(linux.workersFor("p", work).offers()).contains(Workers.FORK, Workers.STRICT, Workers.PYTHON);
            assertThat(mac.workersFor("p", work).offers()).contains(Workers.FORK, Workers.STANDARD)
                    .doesNotContain(Workers.STRICT, Workers.PYTHON);
            WorkerSpec strict = new WorkerSpec("people", WorkerSpec.Kind.PYTHON, "engine_python.worker", List.of(), List.of(), 0, 1, "auto",
                    "strict", 0, 0, 0, Duration.ofMinutes(5), Duration.ofSeconds(20), 0.5);
            assertThatThrownBy(() -> win.start(strict)).isInstanceOfSatisfying(EngineException.class, e -> {
                assertThat(e.code()).isEqualTo("ENG-7004");
                assertThat(e.getMessage()).contains("Linux only");
            });
            WorkerSpec python = new WorkerSpec("default", WorkerSpec.Kind.PYTHON, "engine_python.worker", List.of(), List.of(), 0, 1, "auto",
                    "standard", 0, 0, 0, Duration.ofMinutes(5), Duration.ofSeconds(20), 0.5);
            assertThatThrownBy(() -> mac.workersFor("p", work).start(python)).isInstanceOfSatisfying(EngineException.class,
                    e -> assertThat(e.code()).isEqualTo("ENG-7001"));
            assertThatThrownBy(() -> new WorkerSpec("out", WorkerSpec.Kind.JAVA, EchoWorker.class.getName(), List.of(), List.of("code/../../x"),
                    0, 1, "auto", "standard", 0, 0, 0, Duration.ofMinutes(5), Duration.ofSeconds(20), 0.5))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("work folder");
        }
    }

    /** The supervisor's RAM column: every set's max processes times its memory, outside the heap; a stopped engine's sets end. */
    @Test
    void theWorkersRamIsCountedAndAStoppedEnginesWorkersEnd() throws Exception {
        Worker w = start(echo("ram", 3, List.of(), Duration.ofSeconds(30)));
        assertThat(supervisor.ramBytes("echo-engine")).isEqualTo(3 * (64L << 20));
        long pid = pid(w);
        supervisor.stop("echo-engine");
        await(() -> !alive(pid), Duration.ofSeconds(10));
        assertThat(supervisor.ramBytes("echo-engine")).isZero();
        assertThatThrownBy(() -> pid(w)).isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.code()).isEqualTo("ENG-7001"));
    }
}

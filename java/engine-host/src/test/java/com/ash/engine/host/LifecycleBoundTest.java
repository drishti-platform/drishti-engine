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

import com.ash.engine.Control;
import com.ash.engine.Descriptor;
import com.ash.engine.Engine;
import com.ash.engine.EngineContext;
import com.ash.engine.EngineException;
import com.ash.engine.EngineStats;
import com.ash.engine.Health;
import com.ash.engine.Inputs;
import com.ash.engine.LifecycleState;
import com.ash.engine.Session;
import com.ash.engine.Snapshot;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * T-D2-1 (review D2; design section 1): an engine's create, init and start each run on the engine's own lifecycle thread
 * ({@code drishti-engine-<id>-life}), outside every lock of the host, bounded by {@code limits.start-timeout}. A late one is FAILED in
 * words ({@code ENG-1017}, naming the step); its late return is discarded and closed; a second transition meanwhile is {@code ENG-5020}
 * at once; shutdown of a stuck one returns at once; a new generation starts beside it.
 */
class LifecycleBoundTest {

    /** An engine whose init, start and shutdown can be held, and which says on which thread each ran. */
    static final class Held implements Engine {
        volatile CountDownLatch initHold = new CountDownLatch(0);
        volatile CountDownLatch startHold = new CountDownLatch(0);
        volatile CountDownLatch shutdownHold = new CountDownLatch(0);
        volatile boolean ignoreInterrupt;
        final AtomicReference<String> initThread = new AtomicReference<>();
        final AtomicInteger shutdowns = new AtomicInteger();
        final AtomicInteger starts = new AtomicInteger();

        private void hold(CountDownLatch l) {
            while (true) {
                try {
                    l.await();
                    return;
                } catch (InterruptedException e) {
                    if (!ignoreInterrupt) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }

        @Override public Descriptor descriptor() { return null; }
        @Override public void init(EngineContext context) {
            initThread.set(Thread.currentThread().getName());
            hold(initHold);
        }
        @Override public void start() {
            hold(startHold);
            starts.incrementAndGet();
        }
        @Override public void suspend() { }
        @Override public void resume() { }
        @Override public Session session(Snapshot snapshot, Inputs inputs, Control control) { return null; }
        @Override public Health health() { return Health.up(Instant.EPOCH); }
        @Override public EngineStats stats() { return EngineStats.empty(Instant.EPOCH); }
        @Override public void shutdown() {
            hold(shutdownHold);
            shutdowns.incrementAndGet();
        }
    }

    private static void await(BooleanSupplier what) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!what.getAsBoolean()) {
            assertThat(System.nanoTime()).as("waited 10 s").isLessThan(end);
            Thread.sleep(10);
        }
    }

    private static long ms(long t0) {
        return (System.nanoTime() - t0) / 1_000_000;
    }

    @Test
    void aLateInitIsFailedInWordsAndItsLateReturnIsDiscarded() throws Exception {
        Held e = new Held();
        e.initHold = new CountDownLatch(1);
        e.ignoreInterrupt = true;
        try (Lifecycles gate = new Lifecycles("slow")) {
            EngineInstance i = new EngineInstance("slow", e, getClass().getClassLoader(), gate, Duration.ofMillis(300));
            long t0 = System.nanoTime();
            assertThatThrownBy(() -> i.init(null)).isInstanceOfSatisfying(EngineException.class, x -> {
                assertThat(x.code()).isEqualTo("ENG-1017");
                assertThat(x.kind()).isEqualTo(EngineException.Kind.UNAVAILABLE);
                assertThat(x.getMessage()).contains("slow did not start within").contains("(in init)").contains("still runs");
            });
            assertThat(ms(t0)).isLessThan(3000);
            assertThat(e.initThread.get()).isEqualTo("drishti-engine-slow-life");
            assertThat(i.state()).isEqualTo(LifecycleState.FAILED);
            assertThat(i.failure()).contains("(in init)");
            assertThat(i.health().state()).isEqualTo(Health.State.DOWN);
            assertThat(String.join(" ", i.health().reasons())).contains("did not start");
            assertThat(i.stuck()).isTrue();
            assertThat(gate.lates()).isEqualTo(1);
            long t1 = System.nanoTime();
            i.shutdown();                                               // the stuck call is not waited for: pinned, the D1 path
            assertThat(ms(t1)).isLessThan(1000);
            assertThat(i.state()).isEqualTo(LifecycleState.SHUTDOWN);
            assertThat(e.shutdowns.get()).isZero();
            e.initHold.countDown();                                     // the late return: discarded, its engine shut down on its own thread
            await(() -> e.shutdowns.get() == 1);
            await(() -> !i.stuck());
        }
    }

    @Test
    void aLateStartIsFailedInWordsAndWhatItAcquiredIsReleasedWhenItReturns() throws Exception {
        Held e = new Held();
        e.startHold = new CountDownLatch(1);
        e.ignoreInterrupt = true;
        try (Lifecycles gate = new Lifecycles("late-start")) {
            EngineInstance i = new EngineInstance("late-start", e, getClass().getClassLoader(), gate, Duration.ofMillis(300));
            i.init(null);
            assertThatThrownBy(i::start).isInstanceOfSatisfying(EngineException.class, x -> {
                assertThat(x.code()).isEqualTo("ENG-1017");
                assertThat(x.getMessage()).contains("(in start)");
            });
            assertThat(i.state()).isEqualTo(LifecycleState.FAILED);
            assertThatThrownBy(() -> i.admit()).isInstanceOf(EngineException.class);
            e.startHold.countDown();
            await(() -> e.starts.get() == 1 && e.shutdowns.get() == 1);  // the late start returned, then was released at once
            assertThat(i.state()).as("a late return never revives a failed generation").isEqualTo(LifecycleState.FAILED);
        }
    }

    @Test
    void aLateCreateIsFailedInWordsAndTheEngineItMadeIsShutDown() throws Exception {
        Held made = new Held();
        CountDownLatch create = new CountDownLatch(1);
        try (Lifecycles gate = new Lifecycles("slow-create")) {
            assertThatThrownBy(() -> gate.call("create", Duration.ofMillis(300), () -> {
                while (true) {
                    try {
                        create.await();
                        return made;
                    } catch (InterruptedException ignored) {
                        // a static initialiser that ignores interrupt
                    }
                }
            }, Engine::shutdown)).isInstanceOfSatisfying(EngineException.class, x -> {
                assertThat(x.code()).isEqualTo("ENG-1017");
                assertThat(x.getMessage()).contains("slow-create did not start within").contains("(in create)");
            });
            assertThat(gate.stuck()).isTrue();
            create.countDown();
            await(() -> made.shutdowns.get() == 1);
            await(() -> !gate.stuck());
        }
    }

    @Test
    void aSecondTransitionWhileOneRunsIsRefusedAtOnce() throws Exception {
        Held e = new Held();
        e.initHold = new CountDownLatch(1);
        try (Lifecycles gate = new Lifecycles("busy")) {
            EngineInstance i = new EngineInstance("busy", e, getClass().getClassLoader(), gate, Duration.ofSeconds(30));
            CompletableFuture<Void> init = CompletableFuture.runAsync(() -> {
                try {
                    i.init(null);
                } catch (EngineException x) {
                    throw new IllegalStateException(x);
                }
            });
            await(() -> e.initThread.get() != null);
            assertThat(i.starting()).isTrue();
            assertThat(i.health().state()).isEqualTo(Health.State.DOWN);
            assertThat(String.join(" ", i.health().reasons())).contains("starting");
            long t0 = System.nanoTime();
            assertThatThrownBy(i::start).isInstanceOfSatisfying(EngineException.class, x -> {
                assertThat(x.code()).isEqualTo("ENG-5020");
                assertThat(x.getMessage()).contains("busy is starting").contains("ask again");
            });
            assertThatThrownBy(() -> i.init(null)).isInstanceOfSatisfying(EngineException.class, x -> assertThat(x.code()).isEqualTo("ENG-5020"));
            assertThat(ms(t0)).as("at once, never waiting for the running call").isLessThan(500);
            e.initHold.countDown();
            init.get(10, TimeUnit.SECONDS);
            i.start();
            assertThat(i.state()).isEqualTo(LifecycleState.RUNNING);
            i.shutdown();
            assertThat(e.shutdowns.get()).isEqualTo(1);
        }
    }

    @Test
    void aLateShutdownReturnsWithinItsBoundAndSaysSo() throws Exception {
        Held e = new Held();
        try (Lifecycles gate = new Lifecycles("slow-stop")) {
            EngineInstance i = new EngineInstance("slow-stop", e, getClass().getClassLoader(), gate, Duration.ofMillis(300));
            i.boot(null);
            e.shutdownHold = new CountDownLatch(1);
            e.ignoreInterrupt = true;
            long t0 = System.nanoTime();
            i.shutdown();
            assertThat(ms(t0)).isLessThan(3000);
            assertThat(i.state()).isEqualTo(LifecycleState.SHUTDOWN);
            assertThat(i.failure()).contains("did not shut down within");
            e.shutdownHold.countDown();
            await(() -> e.shutdowns.get() == 1);
        }
    }

    @Test
    void aNewGenerationStartsBesideAStuckOne() throws Exception {
        Held stuck = new Held();
        stuck.initHold = new CountDownLatch(1);
        stuck.ignoreInterrupt = true;
        try (Lifecycles first = new Lifecycles("gen"); Lifecycles second = new Lifecycles("gen")) {
            EngineInstance old = new EngineInstance("gen", stuck, getClass().getClassLoader(), first, Duration.ofMillis(200));
            assertThatThrownBy(() -> old.init(null)).isInstanceOf(EngineException.class);
            old.shutdown();
            Held fresh = new Held();
            EngineInstance next = new EngineInstance("gen", fresh, getClass().getClassLoader(), second, Duration.ofSeconds(5));
            next.boot(null);
            assertThat(next.state()).isEqualTo(LifecycleState.RUNNING);
            assertThat(old.stuck()).isTrue();
            stuck.initHold.countDown();
        }
    }

    @Test
    void withoutAGateTheCallsRunOnTheCallersThreadAsBefore() throws Exception {
        Held e = new Held();
        EngineInstance i = new EngineInstance("plain", e, getClass().getClassLoader());
        i.boot(null);
        assertThat(e.initThread.get()).isEqualTo(Thread.currentThread().getName());
        assertThat(i.state()).isEqualTo(LifecycleState.RUNNING);
        assertThat(i.phase()).isEqualTo(EngineInstance.Phase.RUNNING);
        i.shutdown();
        i.shutdown();
        assertThat(e.shutdowns.get()).isEqualTo(1);
    }

    @Test
    void theEngineFileNamesTheStartTimeOut() throws Exception {
        assertThat(EngineFile.read("x", "enabled: true\naccess: { visibility: all }\n").limits().startTimeout()).isEqualTo(Duration.ofSeconds(60));
        assertThat(EngineFile.read("x", "enabled: true\naccess: { visibility: all }\nlimits: { start-timeout: 90 }\n").limits().startTimeout())
                .isEqualTo(Duration.ofSeconds(90));
        assertThat(EngineFile.read("x", "enabled: true\naccess: { visibility: all }\nlimits: { start-timeout: 2m }\n").limits().startTimeout())
                .isEqualTo(Duration.ofMinutes(2));
        assertThatThrownBy(() -> EngineFile.read("x", "enabled: true\naccess: { visibility: all }\nlimits: { start-timeout: 0 }\n"))
                .isInstanceOfSatisfying(EngineException.class, x -> {
                    assertThat(x.code()).isEqualTo("ENG-1010");
                    assertThat(x.getMessage()).contains("limits.start-timeout");
                });
    }
}

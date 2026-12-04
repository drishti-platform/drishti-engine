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
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** MK-2: the watchdog's table, a pure step over a clock and a thread handle the test gives. */
class WatchdogTest {

    private static final class Quiet implements Engine {
        @Override public Descriptor descriptor() { return null; }
        @Override public void init(EngineContext context) { }
        @Override public void start() { }
        @Override public void suspend() { }
        @Override public void resume() { }
        @Override public Session session(Snapshot snapshot, Inputs inputs, Control control) { return null; }
        @Override public Health health() { return Health.up(Instant.EPOCH); }
        @Override public EngineStats stats() { return EngineStats.empty(Instant.EPOCH); }
        @Override public void shutdown() { }
    }

    private static final class Fake implements Watchdog.Handle {
        final AtomicInteger interrupts = new AtomicInteger();
        final AtomicInteger stacks = new AtomicInteger();

        @Override public void interrupt() { interrupts.incrementAndGet(); }
        @Override public String stack() { stacks.incrementAndGet(); return "fake stack"; }
    }

    private static EngineInstance running(String id) throws EngineException {
        EngineInstance i = new EngineInstance(id, new Quiet(), WatchdogTest.class.getClassLoader());
        i.boot(null);
        return i;
    }

    private static final long LATENCY = 1_000;
    private static final long D = 100_000;                                   // the deadline instant

    @Test
    void theThreeRowsFireAtTheirInstantsEachOnce() throws Exception {
        Watchdog w = new Watchdog();
        EngineInstance i = running("rows");
        Fake t = new Fake();
        w.watch(i, t, D, LATENCY, 2);
        w.tick(D + LATENCY - 1);
        assertThat(t.interrupts.get()).isZero();
        w.tick(D + LATENCY);                                                  // overdue
        w.tick(D + LATENCY + 500);
        assertThat(t.interrupts.get()).isEqualTo(1);
        assertThat(w.overdueCount()).isEqualTo(1);
        assertThat(w.stuck()).isZero();
        assertThat(i.health().state()).isEqualTo(Health.State.UP);
        w.tick(D + 4_999);                                                    // stuck at max(3 x latency, 5 s) = 5 s
        assertThat(w.stuck()).isZero();
        w.tick(D + 5_000);
        w.tick(D + 6_000);
        assertThat(w.stuck()).isEqualTo(1);
        assertThat(w.stuckCount()).isEqualTo(1);
        assertThat(t.stacks.get()).isEqualTo(1);
        assertThat(w.stuckWords()).hasSize(1);
        assertThat(w.stuckWords().get(0)).contains("rows").contains("fake stack");
        Health h = i.health();
        assertThat(h.state()).isEqualTo(Health.State.DEGRADED);
        assertThat(h.reasons()).contains("a request did not stop");
        assertThat(i.state()).isEqualTo(LifecycleState.RUNNING);              // one stuck of two: not yet quarantined
        assertThat(t.interrupts.get()).isEqualTo(1);
    }

    @Test
    void aLongCancelLatencyMovesTheStuckInstantToThreeTimesIt() throws Exception {
        Watchdog w = new Watchdog();
        EngineInstance i = running("slow");
        w.watch(i, new Fake(), D, 4_000, 2);
        w.tick(D + 11_999);
        assertThat(w.stuck()).isZero();
        w.tick(D + 12_000);
        assertThat(w.stuck()).isEqualTo(1);
    }

    @Test
    void twoStuckAtOnceQuarantineWithEng5026() throws Exception {
        Watchdog w = new Watchdog();
        EngineInstance i = running("two");
        AtomicInteger hook = new AtomicInteger();
        i.onQuarantine(hook::incrementAndGet);
        w.watch(i, new Fake(), D, LATENCY, 2);
        w.watch(i, new Fake(), D + 10, LATENCY, 2);
        w.tick(D + 5_020);
        w.tick(D + 5_030);
        assertThat(i.state()).isEqualTo(LifecycleState.FAILED);
        assertThat(i.quarantined()).isTrue();
        assertThat(hook.get()).isEqualTo(1);
        assertThatThrownBy(i::admit).isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.code()).isEqualTo("ENG-5026"));
        assertThat(i.health().state()).isEqualTo(Health.State.DOWN);
    }

    @Test
    void oneStuckForSixtySecondsQuarantines() throws Exception {
        Watchdog w = new Watchdog();
        EngineInstance i = running("one");
        w.watch(i, new Fake(), D, LATENCY, 2);
        w.tick(D + 5_000);                                                    // stuck now
        w.tick(D + 5_000 + 59_999);
        assertThat(i.quarantined()).isFalse();
        w.tick(D + 5_000 + 60_000);
        assertThat(i.quarantined()).isTrue();
        assertThatThrownBy(i::admit).isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.code()).isEqualTo("ENG-5026"));
    }

    @Test
    void aTaskThatEndsIsForgottenAndTheInstanceRecovers() throws Exception {
        Watchdog w = new Watchdog();
        EngineInstance i = running("ends");
        Fake a = new Fake();
        Fake b = new Fake();
        Watchdog.Ticket ta = w.watch(i, a, D, LATENCY, 2);
        Watchdog.Ticket tb = w.watch(i, b, D, LATENCY, 2);
        w.tick(D + 1_500);
        assertThat(a.interrupts.get()).isEqualTo(1);
        w.forget(ta);
        assertThat(w.watched()).isEqualTo(1);
        w.tick(D + 5_000);
        assertThat(a.interrupts.get()).isEqualTo(1);                          // never touched again
        assertThat(a.stacks.get()).isZero();
        assertThat(b.stacks.get()).isEqualTo(1);
        assertThat(i.quarantined()).isFalse();                                // one stuck of two
        assertThat(i.health().state()).isEqualTo(Health.State.DEGRADED);
        w.forget(tb);                                                         // the last stuck one ends: DEGRADED goes
        assertThat(w.stuck()).isZero();
        assertThat(i.health().state()).isEqualTo(Health.State.UP);
    }

    @Test
    void aDeadlineThatIsNeverIsNeverWatched() throws Exception {
        Watchdog w = new Watchdog();
        EngineInstance i = running("never");
        Fake t = new Fake();
        assertThat(w.watch(i, t, Long.MAX_VALUE, LATENCY, 2)).isNull();
        w.tick(Long.MAX_VALUE - 1);
        assertThat(w.watched()).isZero();
        assertThat(t.interrupts.get()).isZero();
        assertThat(i.health().state()).isEqualTo(Health.State.UP);
    }

    @Test
    void theQuarantineHookRunsOutsideTheWatchdogsMonitor() throws Exception {
        Watchdog w = new Watchdog();
        EngineInstance i = running("hook");
        java.util.concurrent.atomic.AtomicBoolean other = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean reachedWhileHookRan = new java.util.concurrent.atomic.AtomicBoolean();
        Watchdog.Ticket t = w.watch(i, new Fake(), D, LATENCY, 1);
        i.onQuarantine(() -> {
            Thread x = Thread.ofPlatform().daemon(true).start(() -> {      // an ask thread ending: forget takes the monitor
                w.forget(t);
                other.set(true);
            });
            try {
                x.join(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            reachedWhileHookRan.set(other.get());
        });
        w.tick(D + 5_000);
        assertThat(i.quarantined()).isTrue();
        assertThat(reachedWhileHookRan.get()).as("another thread reached the watchdog while the hook ran").isTrue();
    }

    @Test
    void aTicketWhoseTaskEndedIsDroppedAndNeverInterrupted() throws Exception {
        Watchdog w = new Watchdog();
        EngineInstance i = running("ended");
        Fake f = new Fake();
        w.watch(i, f, D, 0, 2, () -> true);                                   // zero latency: due at the deadline, but the task ended
        w.tick(D);
        assertThat(f.interrupts.get()).isZero();
        assertThat(w.watched()).isZero();
        Fake g = new Fake();
        w.watch(i, g, D, 0, 2, () -> false);
        w.tick(D);
        assertThat(g.interrupts.get()).isEqualTo(1);
    }

    /** E-L3: a task that ended passes through the watchdog's monitor, so a tick caught in its interrupt is finished first. */
    @Test
    void settleWaitsForATickThatIsInsideItsInterrupt() throws Exception {
        Watchdog w = new Watchdog();
        EngineInstance i = running("settle");
        java.util.concurrent.CountDownLatch inside = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Watchdog.Handle slow = new Watchdog.Handle() {
            @Override public void interrupt() {
                inside.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            @Override public String stack() { return "slow"; }
        };
        w.watch(i, slow, D, 0, 2, () -> false);
        Thread ticker = new Thread(() -> w.tick(D));
        ticker.start();
        assertThat(inside.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        java.util.concurrent.atomic.AtomicBoolean settled = new java.util.concurrent.atomic.AtomicBoolean();
        Thread task = new Thread(() -> {
            w.settle();
            settled.set(true);
        });
        task.start();
        Thread.sleep(200);
        assertThat(settled.get()).as("settle returned while a tick was still inside its interrupt").isFalse();
        release.countDown();
        task.join(5_000);
        ticker.join(5_000);
        assertThat(settled.get()).isTrue();
    }
}

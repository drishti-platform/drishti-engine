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
import com.ash.engine.Session;
import com.ash.engine.Snapshot;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** MK-2: an ask runs on the instance's own thread; the caller leaves at its deadline; the count falls when the call ends, not the caller. */
class AskPoolTest {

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

    private final List<AskPool> pools = new ArrayList<>();

    @AfterEach
    void close() {
        pools.forEach(AskPool::close);
    }

    private EngineInstance running(String id, AskPool pool) throws EngineException {
        EngineInstance i = new EngineInstance(id, new Quiet(), getClass().getClassLoader(), null, null, pool);
        i.boot(null);
        return i;
    }

    private AskPool pool(String id, int asks) {
        AskPool p = new AskPool(id, asks, 2);
        pools.add(p);
        return p;
    }

    private static HostControl in(long millis) {
        return new HostControl(Instant.now().plusMillis(millis), Clock.systemUTC(), true);
    }

    @Test
    void aCallPastItsDeadlineLeavesTheCallerAtOnceAndTheCountFallsWhenTheCallEnds() throws Exception {
        EngineInstance i = running("spin", pool("spin", 2));
        CountDownLatch end = new CountDownLatch(1);
        AtomicInteger ended = new AtomicInteger();
        AtomicReference<String> endedOn = new AtomicReference<>();
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> i.request(() -> {
            long until = System.nanoTime() + 2_000_000_000L;
            while (System.nanoTime() < until && end.getCount() > 0) {
                Thread.onSpinWait();                                  // ignores cancel and interrupt
            }
            return "late";
        }, in(100), () -> {
            endedOn.set(Thread.currentThread().getName());
            ended.incrementAndGet();
        }, late -> { })).isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.code()).isEqualTo("ENG-5011"));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(ms).isBetween(90L, 400L);
        assertThat(i.inFlight()).isEqualTo(1);
        assertThat(ended.get()).isZero();
        end.countDown();
        await(() -> ended.get() == 1);
        assertThat(endedOn.get()).startsWith("drishti-engine-spin-ask-");
        await(() -> i.inFlight() == 0);
        assertThat(ended.get()).isEqualTo(1);
    }

    @Test
    void aFullPoolRefusesAtOnceAndTheRefusedCallsEndRunsOnTheCaller() throws Exception {
        EngineInstance i = running("full", pool("full", 2));
        CountDownLatch hold = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(2);
        List<Thread> callers = new ArrayList<>();
        for (int k = 0; k < 2; k++) {
            Thread t = Thread.ofPlatform().start(() -> {
                try {
                    i.request(() -> {
                        started.countDown();
                        hold.await();
                        return 1;
                    }, HostControl.open(), () -> { }, late -> { });
                } catch (EngineException | RuntimeException e) {
                    // not under test
                }
            });
            callers.add(t);
        }
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        AtomicReference<Thread> endedOn = new AtomicReference<>();
        long t0 = System.nanoTime();
        assertThatThrownBy(() -> i.request(() -> 3, HostControl.open(), () -> endedOn.set(Thread.currentThread()), late -> { }))
                .isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.code()).isEqualTo("ENG-5001"));
        assertThat((System.nanoTime() - t0) / 1_000_000).isLessThan(500);
        assertThat(endedOn.get()).isSameAs(Thread.currentThread());
        assertThat(i.inFlight()).isEqualTo(2);
        hold.countDown();
        for (Thread t : callers) {
            t.join(5_000);
        }
        await(() -> i.inFlight() == 0);
    }

    @Test
    void aRequestFromInsideACallRunsOnTheSameThread() throws Exception {
        EngineInstance i = running("nest", pool("nest", 1));          // one thread: a nested ask on another thread would be refused
        AtomicInteger ends = new AtomicInteger();
        String names = i.request(() -> {
            String outer = Thread.currentThread().getName();
            String inner = i.request(() -> Thread.currentThread().getName(), HostControl.open(), ends::incrementAndGet, late -> { });
            return outer + "|" + inner;
        }, HostControl.open(), ends::incrementAndGet, late -> { });
        String[] two = names.split("\\|");
        assertThat(two[0]).startsWith("drishti-engine-nest-ask-").isEqualTo(two[1]);
        assertThat(ends.get()).isEqualTo(2);
        assertThat(i.inFlight()).isZero();
    }

    @Test
    void aCallerInterruptedGetsCancelledAndTheControlSaysSo() throws Exception {
        EngineInstance i = running("intr", pool("intr", 2));
        HostControl control = HostControl.open();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch end = new CountDownLatch(1);
        AtomicReference<String> code = new AtomicReference<>();
        Thread caller = Thread.ofPlatform().start(() -> {
            try {
                i.request(() -> {
                    started.countDown();
                    end.await();
                    return 1;
                }, control, () -> { }, late -> { });
            } catch (EngineException e) {
                code.set(e.code());
            }
        });
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        caller.interrupt();
        caller.join(5_000);
        assertThat(code.get()).isEqualTo("ENG-5010");
        assertThat(control.cancelled()).isTrue();
        end.countDown();
        await(() -> i.inFlight() == 0);
    }

    @Test
    void aLateResultReachesOnLateOnce() throws Exception {
        EngineInstance i = running("late", pool("late", 2));
        CountDownLatch end = new CountDownLatch(1);
        List<String> lates = new CopyOnWriteArrayList<>();
        assertThatThrownBy(() -> i.request(() -> {
            end.await();
            return "answer";
        }, in(50), () -> { }, lates::add)).isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.code()).isEqualTo("ENG-5011"));
        assertThat(lates).isEmpty();
        end.countDown();
        await(() -> lates.size() == 1);
        Thread.sleep(100);
        assertThat(lates).containsExactly("answer");
        assertThat(i.inFlight()).isZero();
    }

    @Test
    void withoutAPoolEverythingRunsOnTheCallerAndOnEndRunsOnce() throws Exception {
        EngineInstance i = running("none", null);
        AtomicInteger ends = new AtomicInteger();
        AtomicReference<Thread> ranOn = new AtomicReference<>();
        String r = i.request(() -> {
            ranOn.set(Thread.currentThread());
            return "ok";
        }, HostControl.open(), ends::incrementAndGet, late -> { });
        assertThat(r).isEqualTo("ok");
        assertThat(ranOn.get()).isSameAs(Thread.currentThread());
        assertThat(ends.get()).isEqualTo(1);
        assertThat(i.request(() -> "old")).isEqualTo("old");
        assertThat(i.inFlight()).isZero();
    }

    @Test
    void onEndHasRunBeforeRequestReturns() throws Exception {
        EngineInstance i = running("order", pool("order", 4));
        for (int k = 0; k < 300; k++) {
            AtomicBoolean ended = new AtomicBoolean();
            AtomicInteger count = new AtomicInteger();
            final int round = k;
            i.request(() -> round, HostControl.open(), () -> {
                count.incrementAndGet();
                ended.set(true);
            }, late -> { });
            assertThat(ended.get()).as("onEnd before return, round " + k).isTrue();
            assertThat(i.inFlight()).as("inFlight before return, round " + k).isZero();
            assertThat(count.get()).isEqualTo(1);
        }
    }

    @Test
    void aTaskThatWinsTheTieAtTheDeadlineGivesItsAnswerOrItsEngineExceptionNeverNull() throws Exception {
        EngineInstance i = running("tie", pool("tie", 2));
        i.beforeComplete = () -> {
            try {
                Thread.sleep(300);                                    // the caller's wait ends while the future is not yet complete
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        assertThatThrownBy(() -> i.request(() -> {
            throw new EngineException("ENG-5011", com.ash.engine.EngineException.Kind.TIMED_OUT, "engine's own deadline");
        }, in(100), () -> { }, late -> { })).isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.code()).isEqualTo("ENG-5011"));
        assertThat(i.request(() -> "value", in(100), () -> { }, late -> { })).isEqualTo("value");
        await(() -> i.inFlight() == 0);
    }

    private static void await(java.util.function.BooleanSupplier ok) throws InterruptedException {
        long until = System.nanoTime() + 5_000_000_000L;
        while (!ok.getAsBoolean() && System.nanoTime() < until) {
            Thread.sleep(5);
        }
        assertThat(ok.getAsBoolean()).isTrue();
    }

    @Test
    void aCallerThatLeftBeforeTheAskThreadStartedLeavesNothingRunningUnwatched() throws Exception {
        EngineInstance i = running("early", pool("early", 2));
        CountDownLatch hold = new CountDownLatch(1);
        AtomicInteger started = new AtomicInteger();
        AtomicInteger ended = new AtomicInteger();
        i.beforeStart = () -> {
            try {
                hold.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        assertThatThrownBy(() -> i.request(() -> {
            started.incrementAndGet();
            return "late";
        }, in(-1000), ended::incrementAndGet, late -> { })).isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.code()).isEqualTo("ENG-5011"));
        hold.countDown();                                           // the thread starts only now, after the caller left
        await(() -> ended.get() == 1);
        await(() -> i.inFlight() == 0);
        assertThat(started.get()).as("nothing is owed to a caller that left before the start").isZero();
    }
}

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
import com.ash.engine.EngineBase;
import com.ash.engine.EngineContext;
import com.ash.engine.EngineException;
import com.ash.engine.EngineException.Kind;
import com.ash.engine.Health;
import com.ash.engine.Inputs;
import com.ash.engine.LifecycleState;
import com.ash.engine.Session;
import com.ash.engine.Snapshot;
import java.io.File;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * M-T3, the faults of microkernel hardening step 5 (the boundary for errors, the bounded health poll): deep recursion, allocation
 * without end (in a child JVM with a small heap) and a hang in {@code health()}. Each ends in the state the hardening plan's section 2
 * names, and a second engine on the same host answers throughout. Spin, uninterruptible wait and deadlock need the ask pool and the
 * watchdog (steps 3 and 4) and are not here.
 */
class FaultEnginesTest {

    /** A running engine of no behaviour of its own; {@code healthReasons} waits on {@link #hold} when one is given. */
    public static final class Plain extends EngineBase {
        final String name;
        volatile CountDownLatch hold;

        public Plain(String id) {
            super(id);
            this.name = id;
        }

        @Override
        protected List<String> healthReasons() {
            CountDownLatch h = hold;
            if (h != null) {
                try {
                    h.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return List.of();
        }

        @Override
        public Session session(Snapshot snapshot, Inputs inputs, Control control) throws EngineException {
            throw new EngineException("ENG-5020", Kind.REFUSED, "no sessions here");
        }

        /** Engine arithmetic that never ends its recursion. */
        int deep(int n) {
            return deep(n + 1) + 1;
        }

        /** Engine work that allocates until the heap is gone, reserving nothing. */
        int hog() {
            List<byte[]> kept = new ArrayList<>();
            while (kept.size() >= 0) {
                kept.add(new byte[1 << 20]);
            }
            return kept.size();
        }
    }

    static EngineContext context() {
        Clock clock = Clock.fixed(Instant.parse("2026-11-30T09:00:00Z"), ZoneOffset.UTC);
        return (EngineContext) Proxy.newProxyInstance(FaultEnginesTest.class.getClassLoader(), new Class<?>[] {EngineContext.class},
                (p, m, a) -> "clock".equals(m.getName()) ? clock : null);
    }

    static EngineInstance running(Plain e) throws EngineException {
        EngineInstance i = new EngineInstance(e.name, e, FaultEnginesTest.class.getClassLoader());
        i.boot(context());
        return i;
    }

    @Test
    void deepRecursionFailsThatRequestOnlyAndTheInstanceAnswersOn() throws Exception {
        Plain e = new Plain("recurse");
        Plain other = new Plain("other");
        try (EngineInstance i = running(e); EngineInstance o = running(other)) {
            assertThatThrownBy(() -> i.request(() -> e.deep(0))).isInstanceOfSatisfying(EngineException.class, x -> {
                assertThat(x.code()).isEqualTo("ENG-9000");
                assertThat(x.kind()).isEqualTo(Kind.FAILED);
                assertThat(x.getMessage()).contains("StackOverflowError");
            });
            assertThat(i.state()).isEqualTo(LifecycleState.RUNNING);
            assertThat(i.inFlight()).isZero();
            assertThat(i.request(() -> 7)).isEqualTo(7);
            assertThat(o.request(() -> 42)).isEqualTo(42);
            assertThat(i.health().state()).isEqualTo(Health.State.UP);
        }
    }

    @Test
    void allocationWithoutEndQuarantinesTheEngineAndTheHostAnswersOn() throws Exception {
        String cp = String.join(File.pathSeparator, Stream.of(FaultEnginesTest.class, EngineInstance.class, EngineBase.class)
                .map(c -> Path.of(DiscoveryLoadsNoClassTest.location(c)).toString()).distinct().toList());
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx48m", "-XX:+UseSerialGC",
                "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"), "-cp", cp, AllocMain.class.getName()).redirectErrorStream(true).start();
        boolean ended = p.waitFor(120, TimeUnit.SECONDS);
        if (!ended) {
            p.destroyForcibly();
        }
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(ended).as(out).isTrue();
        assertThat(p.exitValue()).as(out).isZero();
        assertThat(out).contains("hog: ENG-5027 UNAVAILABLE", "hog after: ENG-5027", "hog state: FAILED", "hog health: DOWN out of memory",
                "other: 42");
    }

    /** The child JVM of {@link #allocationWithoutEndQuarantinesTheEngineAndTheHostAnswersOn}: prints one line per fact, exit 0 when all hold. */
    public static final class AllocMain {
        public static void main(String[] args) throws Exception {
            Plain hog = new Plain("hog");
            Plain other = new Plain("other");
            try (EngineInstance h = running(hog); EngineInstance o = running(other)) {
                try {
                    h.request(hog::hog);
                    System.out.println("hog: answered");
                    System.exit(1);
                } catch (EngineException e) {
                    System.out.println("hog: " + e.code() + " " + e.kind() + " " + e.getMessage());
                }
                try {
                    h.request(() -> 1);
                    System.out.println("hog after: answered");
                } catch (EngineException e) {
                    System.out.println("hog after: " + e.code() + " " + e.getMessage());
                }
                System.out.println("hog state: " + h.state());
                Health hh = h.health();
                System.out.println("hog health: " + hh.state() + " " + String.join("; ", hh.reasons()));
                System.out.println("other: " + o.request(() -> 42));
            }
        }
    }

    @Test
    void aHangingHealthLeavesTheOtherEnginesPollsOnTime() throws Exception {
        Plain stuck = new Plain("stuck");
        Plain other = new Plain("other");
        CountDownLatch hold = new CountDownLatch(1);
        Duration bound = Duration.ofMillis(300);
        HealthBoard board = new HealthBoard(bound);
        try (EngineInstance s = running(stuck); EngineInstance o = running(other)) {
            stuck.hold = hold;
            board.register("stuck", s);
            board.register("other", o);
            Instant before = board.report().engines().stream().filter(x -> x.engineId().equals("other")).findFirst().orElseThrow().polledAt();

            long t0 = System.nanoTime();
            board.pollAll();
            long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            assertThat(took).as("one poll round waits at most the bound, whatever an engine does").isLessThan(bound.toMillis() + 2_000);

            HealthBoard.Report r = board.report();
            HealthBoard.Entry ok = r.engines().stream().filter(x -> x.engineId().equals("other")).findFirst().orElseThrow();
            assertThat(ok.health().state()).isEqualTo(Health.State.UP);
            assertThat(ok.polledAt()).isAfterOrEqualTo(before);
            HealthBoard.Entry late = r.engines().stream().filter(x -> x.engineId().equals("stuck")).findFirst().orElseThrow();
            assertThat(late.health().state()).isEqualTo(Health.State.DEGRADED);
            assertThat(late.health().reasons()).anySatisfy(w -> assertThat(w).startsWith("health check late"));
            assertThat(r.overall()).isEqualTo(Health.State.DEGRADED);

            hold.countDown();                                              // the check answers again: the next rounds see it
            Health.State after = Health.State.DEGRADED;
            for (int round = 0; round < 20 && after != Health.State.UP; round++) {
                board.pollAll();
                after = board.report().engines().stream().filter(x -> x.engineId().equals("stuck")).findFirst().orElseThrow().health().state();
            }
            assertThat(after).isEqualTo(Health.State.UP);
        } finally {
            hold.countDown();
        }
    }

    @Test
    void aSuspendedEngineIsAnAdministratorsActSoTheBoardReadsDegradedNeverSuspendedOrDown() throws Exception {
        HealthBoard board = new HealthBoard();
        try (EngineInstance b = running(new Plain("suspended")); EngineInstance o = running(new Plain("other"))) {
            b.suspend("maintenance", Duration.ZERO, null);
            board.register("suspended", b);
            board.register("other", o);
            HealthBoard.Report r = board.report();
            assertThat(r.engines()).anySatisfy(x -> {
                assertThat(x.engineId()).isEqualTo("suspended");
                assertThat(x.health().state()).isEqualTo(Health.State.SUSPENDED);
                assertThat(x.health().reasons()).containsExactly("maintenance");
            });
            assertThat(r.overall()).isEqualTo(Health.State.DEGRADED);
        }
    }
}

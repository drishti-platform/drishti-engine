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

import com.ash.engine.EngineException.Kind;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** M-T1: the common engine behaviour lives once, in {@link EngineBase} (specification 7.1 and 7.4). */
class EngineBaseTest {

    /** An engine whose descriptor is given at construction. */
    static final class Supplied extends EngineBase {
        Supplied(Descriptor d) {
            super(d);
        }

        @Override
        public Session session(Snapshot snapshot, Inputs inputs, Control control) throws EngineException {
            requireServing();
            throw new UnsupportedOperationException("none");
        }
    }

    static final Instant AT = Instant.parse("2026-11-30T09:00:00Z");

    /** An engine with nothing of its own but the hooks it is told to fail in and the reasons it is told to give. */
    static final class Probe extends EngineBase {
        final List<String> calls = new ArrayList<>();
        volatile RuntimeException initThrows;
        volatile EngineException startRefuses;
        volatile List<String> reasons = List.of();

        Probe() {
            super("probe");
        }

        @Override
        protected void onInit(EngineContext context) throws EngineException {
            calls.add("init");
            if (initThrows != null) {
                throw initThrows;
            }
        }

        @Override
        protected void onStart() throws EngineException {
            calls.add("start");
            if (startRefuses != null) {
                throw startRefuses;
            }
        }

        @Override
        protected void onSuspend() {
            calls.add("suspend");
        }

        @Override
        protected void onResume() {
            calls.add("resume");
        }

        @Override
        protected void onShutdown() {
            calls.add("shutdown");
        }

        @Override
        protected List<String> healthReasons() {
            return reasons;
        }

        @Override
        public Session session(Snapshot snapshot, Inputs inputs, Control control) throws EngineException {
            requireServing();
            throw new UnsupportedOperationException("no sessions in this probe");
        }
    }

    static EngineContext context() {
        Clock clock = Clock.fixed(AT, ZoneOffset.UTC);
        return (EngineContext) Proxy.newProxyInstance(EngineBaseTest.class.getClassLoader(), new Class<?>[] {EngineContext.class},
                (p, m, a) -> "clock".equals(m.getName()) ? clock : null);
    }

    /** A probe brought to {@code state} by legal calls only. */
    static Probe in(LifecycleState state) throws EngineException {
        Probe p = new Probe();
        switch (state) {
            case NEW -> { }
            case INITIALISED -> p.init(context());
            case RUNNING -> {
                p.init(context());
                p.start();
            }
            case SUSPENDED -> {
                p.init(context());
                p.start();
                p.suspend();
            }
            case SHUTDOWN -> p.shutdown();
            case FAILED -> {
                p.initThrows = new IllegalArgumentException("option threads: -1 is below 1");
                assertThatThrownBy(() -> p.init(context())).isInstanceOf(IllegalArgumentException.class);
            }
        }
        assertThat(p.lifecycle()).isEqualTo(state);
        return p;
    }

    interface Call {
        void on(Probe p) throws EngineException;
    }

    static final Map<String, Call> CALLS = Map.of("init", p -> p.init(context()), "start", Probe::start, "suspend", Probe::suspend,
            "resume", Probe::resume);

    static final Map<LifecycleState, Set<String>> ALLOWED = Map.of(LifecycleState.NEW, Set.of("init"), LifecycleState.INITIALISED,
            Set.of("start"), LifecycleState.RUNNING, Set.of("suspend"), LifecycleState.SUSPENDED, Set.of("resume"), LifecycleState.SHUTDOWN,
            Set.of(), LifecycleState.FAILED, Set.of());

    @Test
    void everyWrongTransitionIsEng5020AndChangesNothing() throws Exception {
        int refused = 0;
        for (LifecycleState s : LifecycleState.values()) {
            for (Map.Entry<String, Call> c : CALLS.entrySet()) {
                if (ALLOWED.get(s).contains(c.getKey())) {
                    continue;
                }
                Probe p = in(s);
                int hooks = p.calls.size();
                assertThatThrownBy(() -> c.getValue().on(p)).as(c.getKey() + " on " + s).isInstanceOfSatisfying(EngineException.class, e -> {
                    assertThat(e.code()).isEqualTo("ENG-5020");
                    assertThat(e.kind()).isEqualTo(Kind.REFUSED);
                    assertThat(e.getMessage()).contains("probe").contains(s.name());
                });
                assertThat(p.lifecycle()).as(c.getKey() + " on " + s).isEqualTo(s);
                assertThat(p.calls).as("no hook runs for a refused " + c.getKey()).hasSize(hooks);
                refused++;
            }
        }
        assertThat(refused).isEqualTo(6 * 4 - 4);
    }

    @Test
    void anEngineWhoseDescriptorIsSuppliedAtConstructionReturnsItAndReadsNoFile() throws Exception {
        Descriptor d = new Descriptor(1, "supplied", "1.0", null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null);
        EngineBase e = new Supplied(d);
        assertThat(e.descriptor()).isSameAs(d);
        assertThat(e.health().state()).isNotNull();
        assertThatThrownBy(() -> new Supplied(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void theLegalPathCallsEachHookOnceAndShutdownIsHarmlessTwice() throws Exception {
        Probe p = in(LifecycleState.SUSPENDED);
        p.resume();
        p.shutdown();
        p.shutdown();
        assertThat(p.calls).containsExactly("init", "start", "suspend", "resume", "shutdown");
        assertThat(p.lifecycle()).isEqualTo(LifecycleState.SHUTDOWN);
    }

    @Test
    void healthAgreesWithTheLifecycleInAllSixStates() throws Exception {
        Set<LifecycleState> seen = EnumSet.noneOf(LifecycleState.class);
        for (LifecycleState s : LifecycleState.values()) {
            Probe p = in(s);
            p.reasons = List.of("cache: thrashing");                       // the engine's words count only while it runs
            Health h = p.health();
            assertThat(Health.consistent(h.state(), s)).as(s + " gave " + h).isTrue();
            if (h.state() != Health.State.UP) {
                assertThat(h.reasons()).as(s + ": a verdict other than UP has words").isNotEmpty();
            }
            seen.add(s);
        }
        assertThat(seen).containsExactlyInAnyOrder(LifecycleState.values());
        Probe running = in(LifecycleState.RUNNING);
        assertThat(running.health()).isEqualTo(Health.up(AT));
        running.reasons = List.of("cache: thrashing", "supplier: slow");
        assertThat(running.health()).isEqualTo(Health.degraded(AT, List.of("cache: thrashing", "supplier: slow")));
        assertThat(in(LifecycleState.SUSPENDED).health().state()).isEqualTo(Health.State.SUSPENDED);
    }

    @Test
    void aFailedOnInitIsFailedWithItsWordsAndOnlyShutdownFollows() throws Exception {
        Probe p = in(LifecycleState.FAILED);
        assertThat(p.health().state()).isEqualTo(Health.State.DOWN);
        assertThat(p.health().reasons()).containsExactly("option threads: -1 is below 1");
        p.shutdown();
        assertThat(p.lifecycle()).isEqualTo(LifecycleState.SHUTDOWN);
        assertThat(p.calls).containsExactly("init", "shutdown");
    }

    @Test
    void aRefusedOnStartIsFailedWithItsWordsAndTheRefusalPasses() throws Exception {
        Probe p = in(LifecycleState.INITIALISED);
        p.startRefuses = new EngineException("ENG-1013", Kind.REFUSED, "no OpenBLAS and java-only is off");
        assertThatThrownBy(p::start).isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.code()).isEqualTo("ENG-1013"));
        assertThat(p.lifecycle()).isEqualTo(LifecycleState.FAILED);
        assertThat(p.health()).isEqualTo(Health.down(AT, "no OpenBLAS and java-only is off"));
    }

    @Test
    void requireServingSaysSuspendedInItsOwnWordsAndAnyOtherStateIsOutOfOrder() throws Exception {
        assertThatThrownBy(() -> in(LifecycleState.SUSPENDED).session(null, null, null))
                .isInstanceOfSatisfying(EngineException.class, e -> {
                    assertThat(e.code()).isEqualTo("ENG-5023");
                    assertThat(e.getMessage()).contains("suspended");
                });
        for (LifecycleState s : List.of(LifecycleState.NEW, LifecycleState.INITIALISED, LifecycleState.SHUTDOWN, LifecycleState.FAILED)) {
            assertThatThrownBy(() -> in(s).session(null, null, null)).as(s.name())
                    .isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.code()).isEqualTo("ENG-5020"));
        }
        assertThatThrownBy(() -> in(LifecycleState.RUNNING).session(null, null, null)).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void statsAreTheMetersSnapshotOnTheContextsClock() throws Exception {
        Probe p = in(LifecycleState.RUNNING);
        p.meter().asked();
        assertThat(p.stats().sinceStart().asked()).isEqualTo(1);
        assertThat(p.stats().takenAt()).isEqualTo(AT);
    }
}

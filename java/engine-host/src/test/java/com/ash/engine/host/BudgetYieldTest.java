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

import static com.ash.engine.host.Weighed.day;
import static com.ash.engine.host.Weighed.key;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ash.engine.EngineException;
import com.ash.engine.MemoryBudget;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * T-S2-1 and T-S2-2 (design section 4; owner O1, O2): state by bytes. A reservation that does not fit asks for room before it refuses,
 * outside every lock: this engine's warm sessions no call holds (least recently used first), then {@code Session.trim} on the rest,
 * then the bytes other engines borrowed over their floor, then pinned sessions no call holds (previous before newest); only then
 * {@code ENG-5002}, whose words say what was closed and what running calls hold. A session a call holds is never closed.
 */
class BudgetYieldTest {

    private static Sessions sessions(Weighed e, int hot) throws EngineException {
        EngineInstance inst = new EngineInstance("weighed", e, BudgetYieldTest.class.getClassLoader());
        inst.boot(null);
        Sessions s = new Sessions(inst, hot, Sessions.DEFAULT_VIEWERS, k -> null, k -> { });
        e.budget.yielding(s.asYield());
        return s;
    }

    private static void ask(Sessions s, String date) throws EngineException {
        s.lease(key(date), HostControl.open()).close();
    }

    /** T-S2-1: a full budget of warm sessions: the next date's session fits once the least recently used closed. */
    @Test
    void aFullBudgetOfWarmSessionsMakesRoomByClosingTheLeastRecentlyUsed() throws Exception {
        Weighed e = new Weighed(new Budget(300), 100, 0);
        try (Sessions s = sessions(e, 10)) {
            ask(s, "2026-01-13");
            ask(s, "2026-01-14");
            ask(s, "2026-01-15");
            ask(s, "2026-01-16");
            assertThat(s.keys()).containsExactly(key("2026-01-14"), key("2026-01-15"), key("2026-01-16"));
            assertThat(e.events).containsExactly("close 2026-01-13");
            assertThat(e.budget.used()).isEqualTo(300);
            assertThat(e.budget.refusals()).isZero();
            assertThat(e.budget.yields()).isEqualTo(1);
            assertThat(e.budget.lastYield()).contains("closed warm sessions worth");
        }
    }

    /** T-S2-1: pinned sessions (newest and previous) stay while any warm session exists. */
    @Test
    void pinnedSessionsStayWhileAnyWarmSessionExists() throws Exception {
        Weighed e = new Weighed(new Budget(300), 100, 0);
        try (Sessions s = sessions(e, 10)) {
            s.pin(List.of(day("2026-01-16"), day("2026-01-15")));
            ask(s, "2026-01-15");
            ask(s, "2026-01-16");
            ask(s, "2026-01-13");
            ask(s, "2026-01-14");                                       // 13 is the only warm one: it goes
            ask(s, "2026-01-12");                                       // then 14
            assertThat(s.keys()).containsExactlyInAnyOrder(key("2026-01-15"), key("2026-01-16"), key("2026-01-12"));
            assertThat(e.events).containsExactly("close 2026-01-13", "close 2026-01-14");
        }
    }

    /** T-S2-1 (O2, floor and loan): bytes an engine borrowed over its floor yield to another engine's reservation within its floor. */
    @Test
    void borrowedBytesYieldToAnotherEnginesFloor() throws Exception {
        BudgetPool pool = new BudgetPool(300);
        Budget a = new Budget(100, 300, pool);
        Budget b = new Budget(100, 300, pool);
        Weighed ea = new Weighed(a, 100, 0);
        try (Sessions sa = sessions(ea, 10)) {
            ask(sa, "2026-01-13");
            ask(sa, "2026-01-14");
            ask(sa, "2026-01-15");                                      // a holds 300: its floor 100 and a loan of 200
            assertThat(a.borrowed()).isEqualTo(200);
            assertThat(pool.used()).isEqualTo(300);
            try (MemoryBudget.Reservation r = b.reserve(100, "b's book")) { // within b's floor: given, and a gives back what it borrowed
                assertThat(b.used()).isEqualTo(100);
                assertThat(ea.events).containsExactly("close 2026-01-13");
                assertThat(a.used()).isEqualTo(200);
                assertThat(pool.used()).isEqualTo(300);
            }
            assertThatThrownBy(() -> a.reserve(301, "more than the ceiling")).isInstanceOfSatisfying(EngineException.class,
                    x -> assertThat(x.code()).isEqualTo("ENG-5002"));
            assertThat(ea.events).as("what can never fit is refused at once: nothing yields for it").containsExactly("close 2026-01-13");
        }
    }

    /** T-S2-1 (O1): trim is asked of the sessions left before a pinned session closes; a pinned session closes only last. */
    @Test
    void trimIsAskedBeforeAPinnedSessionCloses() throws Exception {
        Weighed e = new Weighed(new Budget(300), 100, 60);
        try (Sessions s = sessions(e, 10)) {
            s.pin(List.of(day("2026-01-13")));
            ask(s, "2026-01-13");
            MemoryBudget.Reservation big = e.budget.reserve(250, "a request's transient");   // 100 + 250 > 300: the warm books go
            assertThat(e.events).containsExactly("trim 2026-01-13");
            assertThat(s.keys()).containsExactly(key("2026-01-13"));
            assertThat(e.budget.used()).isEqualTo(290);
            MemoryBudget.Reservation more = e.budget.reserve(50, "more of it");          // nothing warm, nothing to trim: the pinned one goes
            assertThat(e.events).containsExactly("trim 2026-01-13", "close 2026-01-13");
            assertThat(s.keys()).isEmpty();
            assertThat(e.budget.lastYield()).contains("pinned");
            more.close();
            big.close();
        }
    }

    /**
     * T-S2-2 (fault): every session held by a running call: nothing is closed under a call; the refusal is ENG-5002 in words naming what
     * the calls hold; when a call ends, the next ask fits.
     */
    @Test
    void sessionsHeldByRunningCallsAreNeverClosedAndTheRefusalSaysWhatIsHeld() throws Exception {
        Weighed e = new Weighed(new Budget(300), 100, 0);
        try (Sessions s = sessions(e, 10)) {
            List<Sessions.Lease> calls = new ArrayList<>();
            calls.add(s.lease(key("2026-01-13"), HostControl.open()));
            calls.add(s.lease(key("2026-01-14"), HostControl.open()));
            calls.add(s.lease(key("2026-01-15"), HostControl.open()));
            assertThatThrownBy(() -> s.lease(key("2026-01-16"), HostControl.open())).isInstanceOfSatisfying(EngineException.class, x -> {
                assertThat(x.code()).isEqualTo("ENG-5002");
                assertThat(x.kind()).isEqualTo(EngineException.Kind.LIMIT);
                assertThat(x.getMessage()).contains("held by running calls").contains("2026-01-13").contains("2026-01-15");
            });
            assertThat(e.closes()).as("nothing closed under a call").isZero();
            assertThat(e.budget.used()).isEqualTo(300);
            calls.get(0).close();                                       // the 13th's call ends: its session is warm again
            ask(s, "2026-01-16");
            assertThat(e.events).containsExactly("close 2026-01-13");
            calls.get(1).close();
            calls.get(2).close();
        }
    }
}

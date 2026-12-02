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
import com.ash.engine.Session;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * T-S2-3 (design section 4; owner O5): the bytes decide below {@code hot} and {@code viewers}. The newest and previous dates' shared
 * sessions are pinned (set by the host, moved when the newest date moves); warm sessions leave least recently used first when the open
 * sessions weigh more than the target; {@code hot} and {@code viewers} still bound from above. The engine file's {@code memory-share} and
 * {@code snapshot.pinned} are read.
 */
class SessionsBytesTest {

    private static Sessions sessions(Weighed e, int hot, int viewers) throws EngineException {
        EngineInstance inst = new EngineInstance("weighed", e, SessionsBytesTest.class.getClassLoader());
        inst.boot(null);
        Sessions s = new Sessions(inst, hot, viewers, k -> null, k -> { });
        s.grace(java.time.Duration.ZERO);
        return s;
    }

    private static void ask(Sessions s, Sessions.Key k) throws EngineException {
        s.lease(k, HostControl.open()).close();
    }

    @Test
    void newestAndPreviousSurviveAsksOfFourFurtherDatesAndThePinFollowsTheNewestDate() throws Exception {
        Weighed e = new Weighed(new Budget(1L << 30), 100, 0);
        try (Sessions s = sessions(e, 10, 8)) {
            s.target(300);
            s.pin(List.of(day("2026-01-10"), day("2026-01-09")));
            ask(s, key("2026-01-10"));
            ask(s, key("2026-01-09"));
            for (String d : List.of("2026-01-01", "2026-01-02", "2026-01-03", "2026-01-04")) {
                ask(s, key(d));
            }
            assertThat(s.keys()).containsExactlyInAnyOrder(key("2026-01-10"), key("2026-01-09"), key("2026-01-04"));
            assertThat(s.memoryBytes()).isLessThanOrEqualTo(300);
            assertThat(s.pinned()).containsExactly(day("2026-01-10"), day("2026-01-09"));
            s.pin(List.of(day("2026-01-11"), day("2026-01-10")));       // a new newest date: the 9th is warm now
            ask(s, key("2026-01-11"));
            assertThat(s.keys()).as("the least recently used warm session left: the 9th, before the 4th")
                    .containsExactlyInAnyOrder(key("2026-01-10"), key("2026-01-04"), key("2026-01-11"));
        }
    }

    @Test
    void hotStillBoundsFromAboveWarmFirstThenPinned() throws Exception {
        Weighed e = new Weighed(new Budget(1L << 30), 100, 0);
        try (Sessions s = sessions(e, 3, 8)) {
            s.pin(List.of(day("2026-01-02"), day("2026-01-01")));
            ask(s, key("2026-01-01"));
            ask(s, key("2026-01-02"));
            ask(s, key("2026-01-03"));
            ask(s, key("2026-01-04"));
            assertThat(s.keys()).containsExactlyInAnyOrder(key("2026-01-01"), key("2026-01-02"), key("2026-01-04"));
        }
        Weighed one = new Weighed(new Budget(1L << 30), 100, 0);
        try (Sessions s = sessions(one, 1, 8)) {
            s.pin(List.of(day("2026-01-02"), day("2026-01-01")));
            ask(s, key("2026-01-01"));
            ask(s, key("2026-01-02"));
            assertThat(s.keys()).as("hot 1: an upper limit even for pinned dates").containsExactly(key("2026-01-02"));
        }
    }

    @Test
    void viewersStillBoundFromAboveAndAPinnedDatesSharedSessionStays() throws Exception {
        Weighed e = new Weighed(new Budget(1L << 30), 100, 0);
        try (Sessions s = sessions(e, 5, 2)) {
            s.pin(List.of(day("2026-01-13")));
            ask(s, key("2026-01-13"));
            ask(s, Weighed.key("2026-01-13", "admin"));
            ask(s, Weighed.key("2026-01-13", "desk"));
            assertThat(s.keys()).containsExactlyInAnyOrder(key("2026-01-13"), Weighed.key("2026-01-13", "desk"));
        }
    }

    @Test
    void trimByDefaultGivesNothingBack() {
        Session plain = new Session() {
            @Override public com.ash.engine.Snapshot snapshot() { return day("2026-01-13"); }
            @Override public long memoryBytes() { return 7; }
            @Override public com.ash.engine.Answer ask(com.ash.engine.Request r, com.ash.engine.Control c) { return null; }
            @Override public void close() { }
        };
        assertThat(plain.trim(1 << 20)).isZero();
        assertThat(plain.memoryBytes()).isEqualTo(7);
    }

    @Test
    void theEngineFileNamesTheMemoryShareAndThePinnedDates() throws Exception {
        EngineFile f = EngineFile.read("market-risk", "enabled: true\naccess: { visibility: all }\nsnapshot: { hot: 10, pinned: { date: [latest, previous] } }\n"
                + "limits: { memory-share: 0.10, memory-mb: 768 }\n");
        assertThat(f.limits().memoryShare()).isEqualTo(0.10);
        assertThat(f.limits().memoryMb()).isEqualTo(768);
        assertThat(f.snapshot().pinnedOf("date")).containsExactly("latest", "previous");
        assertThat(f.snapshot().hot()).isEqualTo(10);
        assertThat(EngineFile.read("x", "enabled: true\naccess: { visibility: all }\n").limits().memoryShare()).isZero();
        assertThatThrownBy(() -> EngineFile.read("x", "enabled: true\naccess: { visibility: all }\nlimits: { memory-share: 1.5 }\n"))
                .isInstanceOfSatisfying(EngineException.class, x -> assertThat(x.getMessage()).contains("limits.memory-share"));
        assertThatThrownBy(() -> EngineFile.read("x", "enabled: true\naccess: { visibility: all }\nsnapshot: { pinned: { date: [oldest] } }\n"))
                .isInstanceOfSatisfying(EngineException.class, x -> assertThat(x.getMessage()).contains("snapshot.pinned.date"));
    }
}

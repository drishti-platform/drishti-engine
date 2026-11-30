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

import com.ash.engine.Health.State;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** H-T1: the one health shape (specification 7.4): an explicit severity, the worse of two, the roll-up of a part into its parent. */
class HealthTest {

    static final Instant AT = Instant.parse("2026-11-30T09:00:00Z");

    @Test
    void severityIsAnExplicitOrderNotTheEnumsOrdinal() {
        assertThat(State.UP.severity()).isZero();
        assertThat(State.DEGRADED.severity()).isEqualTo(1);
        assertThat(State.SUSPENDED.severity()).isEqualTo(2);
        assertThat(State.DOWN.severity()).isEqualTo(3);
    }

    @Test
    void worstIsTheMoreSeriousOfTwoWhicheverSideAsks() {
        for (State a : State.values()) {
            for (State b : State.values()) {
                State w = a.worst(b);
                assertThat(w).isEqualTo(b.worst(a));
                assertThat(w.severity()).isEqualTo(Math.max(a.severity(), b.severity()));
            }
        }
        assertThat(State.DEGRADED.worst(State.SUSPENDED)).isEqualTo(State.SUSPENDED);
        assertThat(State.SUSPENDED.worst(State.DOWN)).isEqualTo(State.DOWN);
    }

    @Test
    void withFoldsAPartIntoItsParentWithThePrefixBeforeEachOfItsReasons() {
        Health pack = Health.up(AT);
        Health engine = Health.down(AT, "failed", "no licence");
        Health folded = pack.with(engine, "engine market-risk");
        assertThat(folded.state()).isEqualTo(State.DOWN);
        assertThat(folded.reasons()).containsExactly("engine market-risk: failed", "engine market-risk: no licence");
        assertThat(folded.checkedAt()).isEqualTo(AT);
        assertThat(Health.degraded(AT, "slow").with(Health.down(AT, "gone"), null).reasons()).containsExactly("slow", "gone");
    }

    @Test
    void anUpPartChangesNothing() {
        Health parent = Health.degraded(AT, "slow");
        assertThat(parent.with(Health.up(AT), "x")).isEqualTo(parent);
    }

    @Test
    void aSuspendedPartIsAnAdministratorsActSoItsParentIsDegradedNeverSuspendedOrDown() {
        assertThat(Health.up(AT).with(Health.suspended(AT, "suspended"), "engine ccr").state()).isEqualTo(State.DEGRADED);
        assertThat(Health.degraded(AT, "slow").with(Health.suspended(AT, "suspended"), "engine ccr").state()).isEqualTo(State.DEGRADED);
        assertThat(Health.down(AT, "failed").with(Health.suspended(AT, "suspended"), "engine ccr").state()).isEqualTo(State.DOWN);
        assertThat(Health.up(AT).with(Health.suspended(AT, "suspended"), "engine ccr").reasons()).containsExactly("engine ccr: suspended");
    }

    @Test
    void degradedTakesAListOfReasonsOneLinePerFailedCheck() {
        Health h = Health.degraded(AT, List.of("cache: thrashing", "supplier: slow"));
        assertThat(h.state()).isEqualTo(State.DEGRADED);
        assertThat(h.reasons()).containsExactly("cache: thrashing", "supplier: slow");
    }

    @Test
    void liveUpdatesPausedIsItsOwnReasonTheRowShowsDegradedAndTheRollUpSkips() {
        Health paused = Health.livePaused(AT, "no broker at kafka:9092");
        assertThat(paused.state()).isEqualTo(State.DEGRADED);
        assertThat(paused.reasons()).singleElement().satisfies(r -> assertThat(r).startsWith(Health.LIVE_PAUSED).contains("kafka:9092"));
        assertThat(paused.livePausedOnly()).isTrue();

        // owner ruling B4 (2026-11-30): the overall status, a pack's roll-up and alerts skip a part whose only reason is livePaused
        assertThat(Health.up(AT).with(paused, "connector prices")).isEqualTo(Health.up(AT));

        // a second reason is a real fault: the part counts as any other
        Health pausedAndSlow = new Health(State.DEGRADED, List.of(paused.reasons().get(0), "reads: slow"), AT);
        assertThat(pausedAndSlow.livePausedOnly()).isFalse();
        assertThat(Health.up(AT).with(pausedAndSlow, "connector prices").state()).isEqualTo(State.DEGRADED);
        assertThat(Health.degraded(AT, "a reason that only mentions " + Health.LIVE_PAUSED).livePausedOnly()).isFalse();
        assertThat(Health.up(AT).livePausedOnly()).isFalse();
    }
}

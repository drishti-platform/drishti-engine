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

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A part's answer to "are you well?" (specification 7.4): the one health shape of the family, for an engine, a connector, a module and a
 * pack alike. A value, built from what the part already knows: it is never computed by probing a source, a file or a peer. Per-check
 * detail is the reasons: one line per failed check, each starting with the check's name.
 *
 * @param state     the verdict; consistent with the lifecycle state (see {@link State})
 * @param reasons   why, in words a person may read (empty for a plain UP); never row values
 * @param checkedAt the engine's clock (the context's) when it formed the verdict
 */
public record Health(State state, List<String> reasons, Instant checkedAt) {

    /** The verdicts, and the lifecycle states each may accompany. */
    public enum State {
        /** Serving normally. Only while {@link LifecycleState#RUNNING}. */
        UP,
        /** Serving, but impaired: a native library fell back to Java, a cache is thrashing, a supplier is slow. Only while RUNNING. */
        DEGRADED,
        /** Not serving: not started, failed, or shut down ({@code NEW}, {@code INITIALISED}, {@code FAILED}, {@code SHUTDOWN}). */
        DOWN,
        /** Deliberately not taking work: {@link LifecycleState#SUSPENDED}. */
        SUSPENDED;

        /** True when the instance answers requests (UP or DEGRADED). */
        public boolean serving() {
            return this == UP || this == DEGRADED;
        }

        /** How serious, as an explicit number (never the declaration order): UP 0, DEGRADED 1, SUSPENDED 2, DOWN 3. Gauges show it. */
        public int severity() {
            return switch (this) {
                case UP -> 0;
                case DEGRADED -> 1;
                case SUSPENDED -> 2;
                case DOWN -> 3;
            };
        }

        /** The more serious of two by {@link #severity}: DOWN over SUSPENDED over DEGRADED over UP. */
        public State worst(State other) {
            return other.severity() > severity() ? other : this;
        }
    }

    /**
     * The first words of the one reason that says a part's live updates are paused (a broker is absent or unreachable; the data already
     * loaded is served). Such a part shows {@code DEGRADED} on its own row; a roll-up ({@link #with}) skips it while that is its only reason,
     * so a site without a broker is not degraded overall (owner ruling 2026-11-30). Build it with {@link #livePaused}.
     */
    public static final String LIVE_PAUSED = "live updates paused";

    public Health {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(checkedAt, "checkedAt");
        reasons = reasons == null ? List.of() : List.copyOf(reasons);
    }

    public static Health up(Instant at) {
        return new Health(State.UP, List.of(), at);
    }

    public static Health degraded(Instant at, String... why) {
        return new Health(State.DEGRADED, List.of(why), at);
    }

    /** DEGRADED with one reason per failed check, each starting with the check's name. */
    public static Health degraded(Instant at, List<String> why) {
        return new Health(State.DEGRADED, why, at);
    }

    /** DEGRADED for one reason only: live updates are paused, and why ({@link #LIVE_PAUSED}). */
    public static Health livePaused(Instant at, String why) {
        return degraded(at, why == null || why.isBlank() ? LIVE_PAUSED : LIVE_PAUSED + ": " + why);
    }

    public static Health down(Instant at, String... why) {
        return new Health(State.DOWN, List.of(why), at);
    }

    public static Health suspended(Instant at, String... why) {
        return new Health(State.SUSPENDED, List.of(why), at);
    }

    /** The verdict that matches a lifecycle state when the engine has nothing to add: RUNNING is UP, SUSPENDED is SUSPENDED, the rest DOWN. */
    public static Health of(LifecycleState lifecycle, Instant at) {
        return switch (lifecycle) {
            case RUNNING -> up(at);
            case SUSPENDED -> suspended(at, "suspended");
            case NEW -> down(at, "not initialised");
            case INITIALISED -> down(at, "not started");
            case FAILED -> down(at, "failed");
            case SHUTDOWN -> down(at, "shut down");
        };
    }

    /** True when this is DEGRADED and its only reason is {@link #livePaused}: a roll-up skips such a part. */
    public boolean livePausedOnly() {
        return state == State.DEGRADED && reasons.size() == 1
                && (reasons.get(0).equals(LIVE_PAUSED) || reasons.get(0).startsWith(LIVE_PAUSED + ": "));
    }

    /**
     * This health with a part it depends on folded in (a pack and its connectors and engines, the host and its parts): the worse state,
     * and the part's reasons after this one's, {@code prefix} and a colon before each. A part that is UP, or whose only reason is
     * {@link #livePaused}, changes nothing. A SUSPENDED part counts as DEGRADED: a suspension is an administrator's act on that part, so
     * whatever depends on it is impaired, never suspended itself. The time stays this one's.
     */
    public Health with(Health part, String prefix) {
        if (part.state == State.UP || part.livePausedOnly()) {
            return this;
        }
        List<String> r = new ArrayList<>(reasons);
        part.reasons.forEach(x -> r.add(prefix == null || prefix.isBlank() ? x : prefix + ": " + x));
        State counted = part.state == State.SUSPENDED ? State.DEGRADED : part.state;
        return new Health(state.worst(counted), r, checkedAt);
    }

    /** True when {@code state} is a verdict that may accompany {@code lifecycle} (the table of {@link State}). */
    public static boolean consistent(State state, LifecycleState lifecycle) {
        return switch (lifecycle) {
            case RUNNING -> state.serving();
            case SUSPENDED -> state == State.SUSPENDED;
            default -> state == State.DOWN;
        };
    }
}

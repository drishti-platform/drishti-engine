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

import java.time.Duration;
import java.util.ArrayDeque;

/**
 * The breaker of one worker set: the exits of its processes that the supervisor did not cause (a crash, a kill from outside, the memory
 * watchdog), counted in a window. Each exit makes the next start wait a back-off (0.5 s, doubled, at most 30 s); {@link #LIMIT} exits
 * within {@link #WINDOW} open the breaker: the set is failed in words. A start time-out and a kill by the supervisor (a deadline, a
 * recycle, an idle stop) are not exits (review D9). Not thread-safe: the set holds its lock around every call.
 */
final class Breaker {

    static final int LIMIT = 3;
    static final Duration WINDOW = Duration.ofSeconds(60);
    static final Duration FIRST_BACKOFF = Duration.ofMillis(500);
    static final Duration MAX_BACKOFF = Duration.ofSeconds(30);

    private final ArrayDeque<Long> exits = new ArrayDeque<>();
    private long total;
    private Integer lastExit;
    private long notBefore;
    private int streak;
    private String failed;

    /** An exit the supervisor did not cause; answers true when it opened the breaker. */
    boolean exit(int code, long nowNanos) {
        total++;
        lastExit = code;
        exits.addLast(nowNanos);
        while (!exits.isEmpty() && nowNanos - exits.peekFirst() > WINDOW.toNanos()) {
            exits.removeFirst();
        }
        long backoff = Math.min(MAX_BACKOFF.toNanos(), FIRST_BACKOFF.toNanos() << Math.min(streak, 10));
        streak++;
        notBefore = nowNanos + backoff;
        if (exits.size() >= LIMIT && failed == null) {
            failed = "it exited " + exits.size() + " times within " + WINDOW.toSeconds() + " s (last exit code " + code + ")";
            return true;
        }
        return false;
    }

    /** A call was answered: the back-off starts again from its first step. */
    void answered() {
        streak = 0;
    }

    /** Nanoseconds the next start must still wait (0: none). */
    long waitNanos(long nowNanos) {
        return Math.max(0, notBefore - nowNanos);
    }

    /** The words of an open breaker, null while closed. */
    String failed() {
        return failed;
    }

    /** Opens the breaker with words of the supervisor's own (a wire version no host can speak). */
    void fail(String words) {
        if (failed == null) {
            failed = words;
        }
    }

    long total() {
        return total;
    }

    Integer lastExit() {
        return lastExit;
    }

    /** Seconds a caller should wait before asking again (at least 1). */
    long retryAfterSeconds(long nowNanos) {
        return Math.max(1, (waitNanos(nowNanos) + 999_999_999L) / 1_000_000_000L);
    }
}

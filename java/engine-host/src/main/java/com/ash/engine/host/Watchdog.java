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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The host's one watchdog (MK-2): the requests whose caller left at its deadline, still running on their ask threads. It has no thread of
 * its own: the host calls {@link #tick} (every 250 ms). A pure step over a clock the caller gives:
 *
 * <pre>
 *   deadline + cancel latency                    overdue      the thread is interrupted once, counted
 *   deadline + max(3 x cancel latency, 5 s)      stuck        the stack is logged (WARN, once) and kept in {@link #stuckWords()};
 *                                                             the instance reads DEGRADED "a request did not stop"
 *   stuck-requests stuck at once, or one stuck   quarantined  {@link EngineInstance#quarantine}("ENG-5026", words)
 *   for 60 s (since it became stuck)
 * </pre>
 *
 * A task that ends is forgotten ({@link #forget}). A task with no deadline is never watched. Leaving a quarantine is an administrator's
 * start (a new instance); a stuck thread stays listed until it ends.
 */
public final class Watchdog {

    private static final System.Logger LOG = System.getLogger(Watchdog.class.getName());

    /** The stuck threshold: at least this long after the deadline. */
    static final long STUCK_FLOOR_MILLIS = 5_000;
    /** One request stuck for this long quarantines its instance. */
    static final long STUCK_QUARANTINE_MILLIS = 60_000;

    /** What the watchdog can do to a running task's thread (the test's own handle, or a {@link Thread}). */
    public interface Handle {
        void interrupt();

        /** The thread's stack as text. */
        String stack();

        static Handle of(Thread thread) {
            return new Handle() {
                @Override public void interrupt() { thread.interrupt(); }
                @Override public String stack() {
                    StringBuilder b = new StringBuilder(thread.getName()).append(':');
                    for (StackTraceElement e : thread.getStackTrace()) {
                        b.append("\n    at ").append(e);
                    }
                    return b.toString();
                }
            };
        }
    }

    /** One watched task. */
    public static final class Ticket {
        private final EngineInstance instance;
        private final Handle thread;
        private final long deadline;
        private final long latency;
        private final int stuckLimit;
        private final java.util.function.BooleanSupplier ended;
        private boolean interrupted;
        private long stuckSince = -1;
        private String stack;

        private Ticket(EngineInstance instance, Handle thread, long deadline, long latency, int stuckLimit,
                       java.util.function.BooleanSupplier ended) {
            this.instance = instance;
            this.ended = ended;
            this.thread = thread;
            this.deadline = deadline;
            this.latency = Math.max(0, latency);
            this.stuckLimit = Math.max(1, stuckLimit);
        }

        long stuckAfter() {
            return Math.max(3 * latency, STUCK_FLOOR_MILLIS);
        }
    }

    private final Map<Ticket, Boolean> tickets = new ConcurrentHashMap<>();
    private long overdue;
    private long stuckTotal;

    /**
     * Watches a task of {@code instance} that ran past {@code deadlineMillis} (epoch millis), on {@code thread}; {@code latency} is the
     * engine's cancel latency, {@code stuckLimit} the instance's {@code limits.stuck-requests}. Null for a deadline that is never.
     */
    public Ticket watch(EngineInstance instance, Handle thread, long deadlineMillis, long latencyMillis, int stuckLimit) {
        return watch(instance, thread, deadlineMillis, latencyMillis, stuckLimit, () -> false);
    }

    /**
     * As above; {@code ended} says whether the task has ended: {@link #tick} drops (and never interrupts) a ticket whose task ended, so a
     * thread that went on to another request is not interrupted in the window before {@link #forget}.
     */
    public synchronized Ticket watch(EngineInstance instance, Handle thread, long deadlineMillis, long latencyMillis, int stuckLimit,
                                     java.util.function.BooleanSupplier ended) {
        if (deadlineMillis == Long.MAX_VALUE) {
            return null;
        }
        Ticket t = new Ticket(instance, thread, deadlineMillis, latencyMillis, stuckLimit, ended == null ? () -> false : ended);
        tickets.put(t, Boolean.TRUE);
        return t;
    }

    /** The task ended (or never will matter): forgotten. Once this returns the watchdog never touches the task's thread again. */
    public synchronized void forget(Ticket ticket) {
        if (ticket != null && tickets.remove(ticket) != null) {
            refresh(ticket.instance);
        }
    }

    /**
     * Passes once through this watchdog's monitor. A task that ended calls it before it clears its interrupt flag: a {@link #tick} that
     * read "not ended" a moment before is then finished (its interrupt, if any, was sent) and the clear removes it, whether or not the
     * task's ticket was published to the task yet.
     */
    public synchronized void settle() {
        // empty on purpose: the monitor is the point
    }

    /** One step at {@code nowMillis}: each row of the table once per task, then the instance's verdicts. */
    public void tick(long nowMillis) {
        List<Runnable> after = tickLocked(nowMillis);
        for (Runnable r : after) {
            r.run();                                                   // the instance's hook (the host abandons sessions, purges): no monitor of ours held
        }
    }

    private synchronized List<Runnable> tickLocked(long nowMillis) {
        List<Runnable> after = new ArrayList<>();
        List<EngineInstance> touched = new ArrayList<>();
        for (Ticket t : tickets.keySet()) {
            if (t.ended.getAsBoolean()) {
                if (tickets.remove(t) != null) {
                    refresh(t.instance);                               // its task ended: never touch its thread (it may run another request)
                }
                continue;
            }
            long late = nowMillis - t.deadline;
            if (!t.interrupted && late >= t.latency) {
                t.interrupted = true;
                overdue++;
                try {
                    t.thread.interrupt();
                } catch (RuntimeException e) {
                    // a thread that is gone needs no interrupt
                }
            }
            if (t.stuckSince < 0 && late >= t.stuckAfter()) {
                t.stuckSince = nowMillis;
                stuckTotal++;
                try {
                    t.stack = t.thread.stack();
                } catch (RuntimeException e) {
                    t.stack = "(no stack)";
                }
                LOG.log(System.Logger.Level.WARNING, "a request of {0} did not stop {1} ms after its deadline; its thread:\n{2}",
                        t.instance.id(), late, t.stack);
            }
            if (!touched.contains(t.instance)) {
                touched.add(t.instance);
            }
        }
        for (EngineInstance i : touched) {
            int stuck = 0;
            int limit = Integer.MAX_VALUE;
            boolean long60 = false;
            for (Ticket t : tickets.keySet()) {
                if (t.instance == i && t.stuckSince >= 0) {
                    stuck++;
                    limit = Math.min(limit, t.stuckLimit);
                    long60 |= nowMillis - t.stuckSince >= STUCK_QUARANTINE_MILLIS;
                }
            }
            if (stuck > 0) {
                i.stuckWords("a request did not stop");
                if (stuck >= limit || long60) {
                    String text = stuck + " request" + (stuck == 1 ? "" : "s") + " did not stop after cancel and interrupt: quarantined; start it again\n"
                            + words(i);
                    after.add(() -> i.quarantine("ENG-5026", text));
                }
            } else {
                i.stuckWords(null);
            }
        }
        return after;
    }

    private void refresh(EngineInstance i) {
        for (Ticket t : tickets.keySet()) {
            if (t.instance == i && t.stuckSince >= 0) {
                return;
            }
        }
        i.stuckWords(null);
    }

    private String words(EngineInstance i) {
        StringBuilder b = new StringBuilder();
        for (Ticket t : tickets.keySet()) {
            if (t.instance == i && t.stuckSince >= 0) {
                b.append(t.stack).append('\n');
            }
        }
        return b.toString().stripTrailing();
    }

    /** The stack of every request stuck now, each headed with its engine. */
    public synchronized List<String> stuckWords() {
        List<String> out = new ArrayList<>();
        for (Ticket t : tickets.keySet()) {
            if (t.stuckSince >= 0) {
                out.add(t.instance.id() + ": " + t.stack);
            }
        }
        return out;
    }

    /** Requests stuck now, over all instances. */
    public synchronized int stuck() {
        int n = 0;
        for (Ticket t : tickets.keySet()) {
            n += t.stuckSince >= 0 ? 1 : 0;
        }
        return n;
    }

    /** Requests watched now (past their deadline, still running). */
    public int watched() {
        return tickets.size();
    }

    /** Threads interrupted since the start (each task once). */
    public synchronized long overdueCount() {
        return overdue;
    }

    /** Requests that became stuck since the start. */
    public synchronized long stuckCount() {
        return stuckTotal;
    }
}

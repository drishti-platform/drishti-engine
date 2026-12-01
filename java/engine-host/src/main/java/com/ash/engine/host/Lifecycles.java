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

import com.ash.engine.EngineException;
import com.ash.engine.EngineException.Kind;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * The lifecycle gate of one engine generation (review D2, design section 1): one daemon thread, {@code drishti-engine-<id>-life}, made
 * before any class of the engine is touched, on which every lifecycle call of the engine runs (create, init, start, suspend, resume,
 * shutdown), one at a time, outside every lock of the host. The caller waits a bound ({@code limits.start-timeout}); a call still
 * running then is late: the caller gets {@code ENG-1017} in words naming the step, the thread is interrupted once, and the late result
 * is handed to the caller's {@code late} hook on that thread when it comes (a created engine is shut down, never used). A thread that
 * never returns is left (daemon), counted ({@link #lates}); the host makes a new generation, a new gate, beside it. A second call while
 * one runs is refused at once ({@code ENG-5020}). JDK only.
 */
public final class Lifecycles implements AutoCloseable {

    /** The bound when an engine file names none ({@code limits.start-timeout}, the same for create, init and start). */
    public static final Duration START_TIMEOUT = Duration.ofSeconds(60);

    private final String id;
    private final Thread thread;
    private final LinkedBlockingQueue<Task<?>> queue = new LinkedBlockingQueue<>();
    private final AtomicInteger lates = new AtomicInteger();
    private volatile Task<?> running;
    private volatile boolean closed;

    /** One lifecycle call: its work, its result for the waiter, its late hook. */
    private static final class Task<T> {
        final String step;
        final Callable<T> work;
        final Consumer<? super T> late;
        final CompletableFuture<T> result = new CompletableFuture<>();
        final long since = System.nanoTime();
        private boolean done;
        private boolean gaveUp;

        Task(String step, Callable<T> work, Consumer<? super T> late) {
            this.step = step;
            this.work = work;
            this.late = late;
        }

        void run(Runnable release) {
            T value = null;
            Throwable failure = null;
            try {
                value = work.call();
            } catch (Throwable x) {
                failure = x;
            }
            boolean wasLate;
            synchronized (this) {
                done = true;
                wasLate = gaveUp;
            }
            release.run();                                              // the gate is free before the waiter wakes: a call right after this one is taken
            if (!wasLate) {
                if (failure == null) {
                    result.complete(value);
                } else {
                    result.completeExceptionally(failure);
                }
            } else if (failure == null && late != null) {
                try {
                    late.accept(value);                                 // the late result is closed, never used
                } catch (RuntimeException | Error x) {
                    // nothing more can be done for a generation that is already failed
                }
            }
        }

        /** The waiter gives up: true when the work had not ended (it is late now), false when it just ended (use its result). */
        synchronized boolean giveUp() {
            if (done) {
                return false;
            }
            gaveUp = true;
            return true;
        }
    }

    /** The gate of {@code engineId}; its thread starts now, before the engine's classes are touched. */
    public Lifecycles(String engineId) {
        this.id = engineId;
        this.thread = Thread.ofPlatform().daemon().name("drishti-engine-" + engineId + "-life").unstarted(this::loop);
        this.thread.start();
    }

    private void loop() {
        while (true) {
            Task<?> t;
            try {
                t = queue.take();
            } catch (InterruptedException e) {
                if (closed && queue.isEmpty()) {
                    return;
                }
                continue;                                               // an interrupt meant for a call that has ended meanwhile
            }
            if (t.step == null) {
                return;                                                 // the gate was closed
            }
            try {
                t.run(() -> release(t));
            } finally {
                release(t);
                Thread.interrupted();                                   // an interrupt for this call must not reach the next
            }
        }
    }

    private void release(Task<?> t) {
        synchronized (this) {
            if (running == t) {
                running = null;
            }
        }
    }

    /**
     * Runs {@code work} on the gate's thread and waits at most {@code bound}. Throws {@code ENG-5020} at once while another call runs,
     * {@code ENG-1017} when the bound passes (the thread interrupted once; {@code late} gets the result if it ever comes), and what the
     * work threw otherwise (an {@link EngineException} as it is, anything else as {@code ENG-9000}).
     */
    public <T> T call(String step, Duration bound, Callable<T> work, Consumer<? super T> late) throws EngineException {
        Task<T> t = new Task<>(step, work, late);
        synchronized (this) {
            if (closed) {
                throw new EngineException("ENG-5020", Kind.REFUSED, id + "'s lifecycle is closed: a newer generation runs it");
            }
            Task<?> r = running;
            if (r != null) {
                throw busy(r);
            }
            running = t;
        }
        queue.add(t);
        Duration b = bound == null || bound.isNegative() || bound.isZero() ? START_TIMEOUT : bound;
        try {
            return t.result.get(b.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            if (t.giveUp()) {
                lates.incrementAndGet();
                if (running == t) {
                    thread.interrupt();                                 // once; an engine that ignores it keeps the thread (left, counted)
                }
                throw late(step, b);
            }
            return finished(t);
        } catch (ExecutionException e) {
            throw unwrap(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (t.giveUp()) {
                lates.incrementAndGet();
                throw new EngineException("ENG-5010", Kind.CANCELLED, id + ": the wait for " + step + " was interrupted; the call goes on and its "
                        + "result is discarded");
            }
            return finished(t);
        }
    }

    private <T> T finished(Task<T> t) throws EngineException {
        try {
            return t.result.join();
        } catch (java.util.concurrent.CompletionException x) {
            throw unwrap(x.getCause());
        }
    }

    private EngineException unwrap(Throwable c) {
        if (c instanceof EngineException ee) {
            return ee;
        }
        if (c instanceof Error err) {
            throw err;
        }
        return new EngineException("ENG-9000", Kind.FAILED, id + " failed: " + c, Map.of(), c);
    }

    private EngineException busy(Task<?> r) {
        long s = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - r.since);
        String doing = switch (r.step) {
            case "create", "init", "start" -> "starting";
            case "suspend" -> "suspending";
            case "resume" -> "resuming";
            case "shutdown" -> "shutting down";
            default -> "in " + r.step;
        };
        return new EngineException("ENG-5020", Kind.REFUSED, id + " is " + doing + " (" + s + " s); ask again", Map.of("step", r.step,
                "seconds", Long.toString(s)), null);
    }

    /** The words of a late call: "market-risk did not start within 60 s (in init); its start thread still runs". */
    EngineException late(String step, Duration bound) {
        String within = bound.toMillis() % 1000 == 0 ? bound.toSeconds() + " s" : bound.toMillis() + " ms";
        String words = switch (step) {
            case "create", "init", "start" -> id + " did not start within " + within + " (in " + step + "); its start thread still runs";
            case "shutdown" -> id + " did not shut down within " + within + "; its lifecycle thread still runs and what it holds stays mapped";
            default -> id + " did not " + step + " within " + within + "; its lifecycle thread still runs";
        };
        return new EngineException("ENG-1017", Kind.UNAVAILABLE, words, Map.of("step", step), null);
    }

    /** True while a call runs on the gate. */
    public boolean busy() {
        return running != null;
    }

    /** The step running now, or null. */
    public String step() {
        Task<?> r = running;
        return r == null ? null : r.step;
    }

    /** How long the running step has run (zero when none). */
    public Duration busyFor() {
        Task<?> r = running;
        return r == null ? Duration.ZERO : Duration.ofNanos(System.nanoTime() - r.since);
    }

    /** True while a call its waiter gave up on still runs (the generation is stuck; the host counts it as {@code stuckStarts}). */
    public boolean stuck() {
        Task<?> r = running;
        if (r == null) {
            return false;
        }
        synchronized (r) {
            return r.gaveUp && !r.done;
        }
    }

    /** Calls given up on since the gate was made. */
    public int lates() {
        return lates.get();
    }

    /** The name of the gate's thread. */
    public String threadName() {
        return thread.getName();
    }

    /** No call is taken any more; the thread ends when idle (a stuck one is left: daemon). */
    @Override
    public void close() {
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
        }
        queue.add(new Task<Void>(null, () -> null, null));
    }
}

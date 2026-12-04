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

import com.ash.engine.Control;
import com.ash.engine.Engine;
import com.ash.engine.EngineContext;
import com.ash.engine.EngineException;
import com.ash.engine.EngineException.Kind;
import com.ash.engine.EngineStats;
import com.ash.engine.Health;
import com.ash.engine.Inputs;
import com.ash.engine.LifecycleState;
import com.ash.engine.Session;
import com.ash.engine.Snapshot;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One engine instance and its lifecycle (specification 7.1): init, start, suspend, resume, shutdown. Every call into the engine runs
 * with the engine's loader as the thread's context loader. A call in a state that does not allow it is {@code ENG-5020}; a request or
 * a session on a suspended instance is {@code ENG-5023} ("suspended").
 *
 * <p>It is also the boundary for errors (specification 7.4 rule 3, 8.5 rule 7): an exception of the engine is {@code ENG-9000} and the
 * instance runs on; a stack overflow fails that call only; an out-of-memory error, or any other error of the virtual machine, quarantines
 * the instance ({@code ENG-5027}): it is FAILED, says why in its health, and refuses every later request until it is started again.
 *
 * <p>No lifecycle method holds a lock across the engine's call (review D2): the state moves by compare-and-set (NEW, INITIALISING,
 * INITIALISED, STARTING, RUNNING; SUSPENDED, RESUMING; any to FAILED or SHUTDOWN), the engine's call runs outside every monitor, and a
 * return that comes after the instance left the state it was called in (failed late, shut down meanwhile) is discarded: the engine is
 * shut down at once, on the thread that returned. Given a {@link Lifecycles} gate, every lifecycle call runs on the engine's own thread,
 * bounded ({@code limits.start-timeout}): a late one is {@code ENG-1017} and the instance FAILED in words; a second transition while one
 * runs is {@code ENG-5020} at once.
 */
public final class EngineInstance implements AutoCloseable {

    private final Engine engine;
    private final ClassLoader loader;
    private final String id;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final Lifecycles gate;
    private final Duration bound;
    private final AtomicReference<Phase> phase = new AtomicReference<>(Phase.NEW);
    private final AtomicReference<String> calling = new AtomicReference<>();
    private final AtomicBoolean engineShut = new AtomicBoolean();
    private volatile long stepSince = System.nanoTime();
    private volatile String failure;
    private volatile String reason;
    private volatile boolean quarantined;
    private volatile String quarantineCode = "ENG-5027";
    private volatile String stuckWords;
    private final AskPool pool;
    private volatile Watchdog watchdog;
    private volatile long cancelLatencyMillis = 1_000;
    private volatile int stuckLimit = 2;
    private volatile Runnable onQuarantine = () -> { };

    /**
     * The host's own states of an instance (review D2). {@link LifecycleState} keeps its values: INITIALISING and STARTING are shown as
     * {@code starting} (the state NEW and INITIALISED), RESUMING as SUSPENDED (requests are refused until it returns).
     */
    public enum Phase { NEW, INITIALISING, INITIALISED, STARTING, RUNNING, SUSPENDED, RESUMING, FAILED, SHUTDOWN }

    /** An instance whose lifecycle calls run on the caller's thread, unbounded (the kit, the command line). */
    public EngineInstance(String id, Engine engine, ClassLoader loader) {
        this(id, engine, loader, null, null);
    }

    /**
     * An instance whose lifecycle calls run on {@code gate}'s thread, each bounded by {@code bound} ({@code limits.start-timeout};
     * null: {@link Lifecycles#START_TIMEOUT}). A null gate runs them on the caller's thread, unbounded.
     */
    public EngineInstance(String id, Engine engine, ClassLoader loader, Lifecycles gate, Duration bound) {
        this(id, engine, loader, gate, bound, null);
    }

    /**
     * An instance whose requests run on {@code pool}'s ask threads and whose sessions open on its open threads (MK-2); the pool belongs to
     * the caller (it ends with the generation: {@link AskPool#close()}). A null pool runs requests on the caller's thread, as before.
     */
    public EngineInstance(String id, Engine engine, ClassLoader loader, Lifecycles gate, Duration bound, AskPool pool) {
        this.pool = pool;
        this.id = id;
        this.engine = engine;
        this.loader = loader;
        this.gate = gate;
        this.bound = bound == null ? Lifecycles.START_TIMEOUT : bound;
    }

    public String id() {
        return id;
    }

    /** The executor sessions open on (the pool's open threads), or null: the host's own thread. */
    ExecutorService openExecutor() {
        return pool == null ? null : pool.opens();
    }

    /**
     * Gives the instance its watchdog: a request whose caller left at its deadline is watched with {@code cancelLatency} (the descriptor's)
     * and {@code stuckRequests} ({@code limits.stuck-requests}). No watchdog: the caller still leaves at its deadline, nobody interrupts.
     */
    public void watchdog(Watchdog watchdog, Duration cancelLatency, int stuckRequests) {
        this.cancelLatencyMillis = cancelLatency == null ? 1_000 : Math.max(0, cancelLatency.toMillis());
        this.stuckLimit = Math.max(1, stuckRequests);
        this.watchdog = watchdog;
    }

    /** The watchdog's word that a request did not stop (null: none); the instance reads DEGRADED while it is set and it runs. */
    void stuckWords(String words) {
        this.stuckWords = words;
    }

    public LifecycleState state() {
        return state(phase.get());
    }

    /** The host's state of the instance, finer than {@link #state()}. */
    public Phase phase() {
        return phase.get();
    }

    /** True while init or start runs (Health and Admin say "starting"). */
    public boolean starting() {
        Phase p = phase.get();
        return p == Phase.INITIALISING || p == Phase.STARTING;
    }

    /** True while a lifecycle call of the engine runs past its bound (the generation is stuck; nothing it holds is unmapped). */
    public boolean stuck() {
        return gate != null && gate.stuck();
    }

    /**
     * FAILED with {@code words} (a late start, a host's verdict), from any thread, taking no lock (the shape of a quarantine). Nothing
     * when the instance is shut down or failed already.
     */
    public void failStart(String words) {
        while (true) {
            Phase p = phase.get();
            if (p == Phase.SHUTDOWN || p == Phase.FAILED) {
                return;
            }
            failure = words;
            if (phase.compareAndSet(p, Phase.FAILED)) {
                return;
            }
        }
    }

    /** Why init failed, in the engine's words (null when it did not). */
    public String failure() {
        return failure;
    }

    /** The code every later request is refused with ({@code ENG-5027} an error of the virtual machine, {@code ENG-5026} a request that did not stop), null while the instance is not quarantined. */
    public String quarantineCode() {
        return quarantined ? quarantineCode : null;
    }

    /** True when an error of the virtual machine in a call quarantined the instance ({@code ENG-5027}); a new instance is the way back. */
    public boolean quarantined() {
        return quarantined;
    }

    /**
     * The host's one hook at a quarantine (review D1, D4): run once, on the thread that met the error, after the instance is FAILED. The
     * host abandons the instance's sessions there ({@link Sessions#abandon}: a session a call holds closes when that call ends, so nothing
     * it maps is unmapped under the call) and releases what it reserved for the engine. A hook that throws is ignored.
     */
    public void onQuarantine(Runnable hook) {
        onQuarantine = hook == null ? () -> { } : hook;
    }

    /** Why the instance is suspended (the administrator's or the licence's words), null when it is not. */
    public String suspendedBecause() {
        return state() == LifecycleState.SUSPENDED ? reason : null;
    }

    public Engine engine() {
        return engine;
    }

    /** Requests running now (calls made through {@link #request}). */
    public int inFlight() {
        return inFlight.get();
    }

    /** A lifecycle call of the engine: what it does, run through {@link #within}. */
    @FunctionalInterface
    private interface Step {
        void run() throws Exception;
    }

    /** NEW to INITIALISED; a refusal leaves it FAILED with the engine's words; late: FAILED in words ({@code ENG-1017}). */
    public void init(EngineContext context) throws EngineException {
        move(Phase.NEW, Phase.INITIALISING, "init");
        step("init", Phase.INITIALISING, Phase.INITIALISED, () -> engine.init(context));
    }

    /** INITIALISED to RUNNING; a refusal leaves it FAILED (only shutdown follows); late: FAILED in words ({@code ENG-1017}). */
    public void start() throws EngineException {
        move(Phase.INITIALISED, Phase.STARTING, "start");
        step("start", Phase.STARTING, Phase.RUNNING, engine::start);
    }

    /** init then start, for a host that has nothing to do between them. */
    public void boot(EngineContext context) throws EngineException {
        init(context);
        start();
    }

    /**
     * RUNNING to SUSPENDED. New requests and sessions are refused from the first moment; requests in flight get {@code grace} (the
     * descriptor's cancel-latency) to finish, then {@code cancelInFlight} runs (the host cancels them through their Control) and they
     * get {@code grace} again; then the engine's {@code suspend} is called. State and resources stay.
     */
    public void suspend(String why, Duration grace, Runnable cancelInFlight) throws EngineException {
        refuseWhileCalling("suspend");
        String words = why == null || why.isBlank() ? "suspended by the administrator" : why;
        if (!phase.compareAndSet(Phase.RUNNING, Phase.SUSPENDED)) {     // the gate: request() and session() refuse from here
            throw refused(Phase.RUNNING, "suspend");
        }
        reason = words;
        drain(grace);
        if (inFlight.get() > 0 && cancelInFlight != null) {
            cancelInFlight.run();
            drain(grace);
        }
        if (phase.get() != Phase.SUSPENDED) {
            return;                                                    // shut down meanwhile
        }
        step("suspend", Phase.SUSPENDED, Phase.SUSPENDED, engine::suspend);
    }

    /** SUSPENDED to RUNNING; cheap. */
    public void resume() throws EngineException {
        move(Phase.SUSPENDED, Phase.RESUMING, "resume");
        step("resume", Phase.RESUMING, Phase.RUNNING, engine::resume);
        reason = null;
    }

    /** Moves {@code from} to {@code to} for {@code call}, or refuses: {@code ENG-5020}, at once while another lifecycle call runs. */
    private void move(Phase from, Phase to, String call) throws EngineException {
        refuseWhileCalling(call);
        if (!phase.compareAndSet(from, to)) {
            throw refused(from, call);
        }
        stepSince = System.nanoTime();
    }

    private void refuseWhileCalling(String call) throws EngineException {
        String running = calling.get();
        Phase p = phase.get();
        if (running != null || p == Phase.INITIALISING || p == Phase.STARTING || p == Phase.RESUMING) {
            long s = Duration.ofNanos(System.nanoTime() - stepSince).toSeconds();
            String doing = p == Phase.RESUMING ? "resuming" : running != null && !starting() ? "in " + running : "starting";
            throw new EngineException("ENG-5020", Kind.REFUSED, id + " is " + doing + " (" + s + " s); ask again", Map.of("call", call), null);
        }
    }

    private EngineException refused(Phase expected, String call) {
        return new EngineException("ENG-5020", Kind.REFUSED, id + " is " + state() + "; " + call + " needs " + state(expected));
    }

    private static LifecycleState state(Phase p) {
        return switch (p) {
            case NEW, INITIALISING -> LifecycleState.NEW;
            case INITIALISED, STARTING -> LifecycleState.INITIALISED;
            case RUNNING -> LifecycleState.RUNNING;
            case SUSPENDED, RESUMING -> LifecycleState.SUSPENDED;
            case FAILED -> LifecycleState.FAILED;
            case SHUTDOWN -> LifecycleState.SHUTDOWN;
        };
    }

    /**
     * Runs one lifecycle call of the engine, on the gate's thread when there is one (bounded) or on this thread. The call's own tail runs
     * on the thread that ran it: {@code during} to {@code after}; a refusal or failure FAILED with the engine's words; a return after the
     * instance left {@code during} (late and failed, shut down meanwhile) discarded by shutting the engine down there and then.
     */
    private void step(String name, Phase during, Phase after, Step call) throws EngineException {
        java.util.concurrent.Callable<Void> work = () -> {
            calling.set(name);
            try {
                within(() -> {
                    call.run();
                    return null;
                });
            } catch (EngineException e) {
                calling.set(null);
                if (phase.compareAndSet(during, Phase.FAILED)) {
                    failure = e.getMessage();
                } else {
                    discardIfGone();
                }
                throw e;
            } finally {
                calling.set(null);
            }
            if (!phase.compareAndSet(during, after)) {
                discardIfGone();
            }
            return null;
        };
        if (gate == null) {
            try {
                work.call();
            } catch (EngineException e) {
                throw e;
            } catch (Exception e) {
                throw new EngineException("ENG-9000", Kind.FAILED, id + " failed: " + e, Map.of(), e);
            }
            return;
        }
        try {
            gate.call(name, bound, work, null);
        } catch (EngineException e) {
            if ("ENG-1017".equals(e.code())) {
                failStart(e.getMessage());                             // late: the generation is FAILED in words; its return is discarded
            }
            throw e;
        }
    }

    /** A late return into an instance that is FAILED or SHUTDOWN: what the engine acquired is released at once (shutdown, once). */
    private void discardIfGone() {
        Phase p = phase.get();
        if (p == Phase.FAILED || p == Phase.SHUTDOWN) {
            shutEngineOnce();
        }
    }

    private void shutEngineOnce() {
        if (engineShut.compareAndSet(false, true)) {
            try {
                within(() -> {
                    engine.shutdown();
                    return null;
                });
            } catch (EngineException e) {
                failure = failure == null ? "shutdown failed" : failure;
            }
        }
    }

    /**
     * The instance's health (specification 7.4): the engine's own verdict, corrected by the host where it contradicts the lifecycle
     * state the host owns (the host's words are added, the engine's kept). A suspended instance says the suspension's words, a failed or
     * quarantined one its failure's, whatever the engine says. An engine that throws is DEGRADED while running. Cheap; calls no I/O of
     * its own; safe from any thread in any state.
     */
    public Health health() {
        Instant now = Instant.now();
        if (starting()) {                                              // the engine is not asked while its init or start runs
            return Health.down(now, "starting (" + Duration.ofNanos(System.nanoTime() - stepSince).toSeconds() + " s)");
        }
        LifecycleState s = state();
        if (s == LifecycleState.SUSPENDED && reason != null || s == LifecycleState.FAILED && failure != null) {
            return withState(Health.of(s, now), s);
        }
        if (s == LifecycleState.RUNNING && stuckWords != null) {
            return Health.degraded(now, stuckWords);
        }
        Health own;
        try {
            own = engine.health();
        } catch (RuntimeException | LinkageError e) {
            own = null;
        } catch (VirtualMachineError e) {
            contain(e);
            own = null;
            s = state();
        }
        if (own == null) {
            Health base = Health.of(s, now);
            return s == LifecycleState.RUNNING ? Health.degraded(now, "the engine's health check failed") : withState(base, s);
        }
        if (Health.consistent(own.state(), s)) {
            return own;
        }
        List<String> why = new ArrayList<>(own.reasons());
        why.add("the engine reported " + own.state() + " while the instance is " + s);
        Health.State want = s == LifecycleState.RUNNING ? Health.State.DEGRADED
                : s == LifecycleState.SUSPENDED ? Health.State.SUSPENDED : Health.State.DOWN;
        return new Health(want, why, own.checkedAt());
    }

    private Health withState(Health base, LifecycleState s) {
        if (s == LifecycleState.SUSPENDED && reason != null) {
            return Health.suspended(base.checkedAt(), reason);
        }
        if (s == LifecycleState.FAILED && failure != null) {
            return Health.down(base.checkedAt(), failure);
        }
        return base;
    }

    /** The engine's counters (specification 7.5); empty when the engine's {@code stats()} throws. */
    public EngineStats stats() {
        try {
            EngineStats own = engine.stats();
            return own == null ? EngineStats.empty(Instant.now()) : own;
        } catch (RuntimeException | LinkageError e) {
            return EngineStats.empty(Instant.now());
        } catch (VirtualMachineError e) {
            contain(e);
            return EngineStats.empty(Instant.now());
        }
    }

    /** A session of the running instance. */
    public Session session(Snapshot snapshot, Inputs inputs, Control control) throws EngineException {
        admit();
        return within(() -> engine.session(snapshot, inputs, control));
    }

    /** Throws {@code ENG-5023} when suspended, {@code ENG-5020} when not running at all; returns when requests are served. */
    public void admit() throws EngineException {
        LifecycleState s = state();
        if (s == LifecycleState.RUNNING) {
            return;
        }
        if (s == LifecycleState.SUSPENDED) {
            throw new EngineException("ENG-5023", Kind.REFUSED, id + " is suspended" + (reason == null ? "" : ": " + reason));
        }
        if (s == LifecycleState.FAILED && quarantined) {
            throw new EngineException(quarantineCode, Kind.UNAVAILABLE, id + " is quarantined: " + failure);
        }
        throw new EngineException("ENG-5020", Kind.REFUSED, id + " is " + s + "; requests and sessions need a running instance");
    }

    /** A request on a session: refused unless RUNNING, counted while it runs (suspend waits for it). No deadline, on the caller's thread. */
    public <T> T request(Callable<T> call) throws EngineException {
        return request(call, null, () -> { }, late -> { });
    }

    /**
     * A request on a session (MK-2). Counted from this call; the count falls in the task's {@code finally}, after the call and before the
     * caller is told. With a pool the call runs on an ask thread and this thread waits for its result or the control's deadline: at the
     * deadline the control is cancelled, the task goes to the watchdog and the caller gets {@code ENG-5011}; interrupted, the control is
     * cancelled and the caller gets {@code ENG-5010}. A full pool is {@code ENG-5001} at once. A request made on an ask thread of this
     * pool runs inline. Without a pool the call runs on this thread.
     *
     * <p>{@code onEnd} runs exactly once: on the ask thread when the call ends (before the caller returns), or on this thread when the call
     * never started (refused, pool full) or ran inline. {@code onLate} gets the result of a call that ended after its caller left.
     */
    public <T> T request(Callable<T> call, Control control, Runnable onEnd, Consumer<T> onLate) throws EngineException {
        inFlight.incrementAndGet();
        if (pool == null || pool.onAskThread()) {
            try {
                admit();
                return within(call);
            } finally {
                inFlight.decrementAndGet();
                onEnd.run();
            }
        }
        try {
            admit();
        } catch (EngineException | RuntimeException e) {
            inFlight.decrementAndGet();
            onEnd.run();
            throw e;
        }
        Task<T> task = new Task<>();
        Runnable run = () -> pool.runAsk(() -> task.run(call, onEnd, onLate));
        try {
            pool.asks().execute(run);
        } catch (RejectedExecutionException e) {
            inFlight.decrementAndGet();
            onEnd.run();
            throw new EngineException("ENG-5001", Kind.LIMIT, id + " is answering as many requests as it has threads; ask again");
        }
        return await(task, control);
    }

    /** One request on an ask thread: the caller waits on {@code result}; {@code state} decides who gets the answer. */
    private final class Task<T> {
        static final int RUNNING = 0, DONE = 1, ABANDONED = 2;
        final java.util.concurrent.atomic.AtomicInteger state = new java.util.concurrent.atomic.AtomicInteger(RUNNING);
        final CompletableFuture<T> result = new CompletableFuture<>();
        volatile Thread thread;
        volatile boolean ended;
        volatile Watchdog.Ticket ticket;

        void run(Callable<T> call, Runnable onEnd, Consumer<T> onLate) {
            beforeStart.run();
            thread = Thread.currentThread();                           // set first: a caller that leaves from here on hands a known thread to the watchdog
            if (state.get() == ABANDONED) {                            // the caller left before this thread started: nothing is owed, nothing to watch
                ended = true;
                Watchdog w = watchdog;
                Watchdog.Ticket t = ticket;
                if (w != null) {
                    if (t != null) {
                        w.forget(t);
                    }
                    w.settle();                                        // a tick that read "not ended" is finished before the flag is cleared
                }
                Thread.interrupted();
                inFlight.decrementAndGet();
                try {
                    onEnd.run();
                } catch (RuntimeException | Error e) {
                    // the end of a call nobody waits for
                }
                return;
            }
            T value = null;
            Throwable failed = null;
            try {
                value = within(call);
            } catch (EngineException | RuntimeException | Error e) {
                failed = e;
            } finally {
                ended = true;
                Watchdog w = watchdog;
                Watchdog.Ticket t = ticket;
                if (w != null) {
                    if (t != null) {
                        w.forget(t);                                   // after this the watchdog never interrupts this thread again
                    }
                    w.settle();                                        // and a tick already past its "ended" read has finished its interrupt
                }
                Thread.interrupted();                                  // an interrupt of the watchdog's ends with the task
                inFlight.decrementAndGet();
                try {
                    onEnd.run();
                } catch (RuntimeException | Error e) {
                    failed = failed == null ? e : failed;
                }
            }
            if (failed != null) {
                if (state.compareAndSet(RUNNING, DONE)) {
                    beforeComplete.run();
                    result.completeExceptionally(failed);
                }
            } else if (state.compareAndSet(RUNNING, DONE)) {
                beforeComplete.run();
                result.complete(value);
            } else {
                try {
                    onLate.accept(value);
                } catch (RuntimeException | Error e) {
                    // a late answer nobody can keep is dropped
                }
            }
        }
    }

    /** Test seam: runs first on the ask thread, before the task is known to it (a caller that left before the start). */
    volatile Runnable beforeStart = () -> { };

    /** Test seam: runs between a task's winning compare-and-set and the completion of its future (the deadline tie). */
    volatile Runnable beforeComplete = () -> { };

    private <T> T await(Task<T> task, Control control) throws EngineException {
        Instant deadline = control == null ? Instant.MAX : control.deadline();
        try {
            if (deadline == null || deadline == Instant.MAX) {
                return task.result.get();
            }
            long wait = Duration.between(Instant.now(), deadline).toNanos();
            return task.result.get(Math.max(0, wait), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            if (!task.state.compareAndSet(Task.RUNNING, Task.ABANDONED)) {
                return finished(task);                                 // it finished in the same instant: its completion follows at once
            }
            cancel(control);
            hand(task, deadline);
            throw new EngineException("ENG-5011", Kind.TIMED_OUT, "the deadline passed");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (task.state.compareAndSet(Task.RUNNING, Task.ABANDONED)) {
                cancel(control);
                hand(task, deadline);
            }
            // a task that finished in the same instant is dropped with the caller's cancellation (ENG-5010): the caller was interrupted, so
            // it is owed no answer, and the answer is not kept; a deadline that ties is the other branch above, which does return it
            throw new EngineException("ENG-5010", Kind.CANCELLED, "interrupted while the request ran");
        } catch (ExecutionException e) {
            throw rethrow(e.getCause());
        }
    }

    /** The task won the compare-and-set: wait (blocking, interrupt remembered and restored) for its completion and unwrap it. */
    private <T> T finished(Task<T> task) throws EngineException {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return task.result.get();
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (ExecutionException e) {
                    throw rethrow(e.getCause());
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private EngineException rethrow(Throwable c) throws EngineException {
        if (c instanceof EngineException x) {
            throw x;
        }
        if (c instanceof RuntimeException x) {
            throw x;
        }
        if (c instanceof Error x) {
            throw x;
        }
        throw new EngineException("ENG-9000", Kind.FAILED, id + " failed: " + c, Map.of(), c);
    }

    private static void cancel(Control control) {
        if (control instanceof HostControl h) {
            h.cancel();
        }
    }

    /** The caller left: the running task is the watchdog's (a task with no deadline, or no watchdog, is not watched). */
    private <T> void hand(Task<T> task, Instant deadline) {
        Watchdog w = watchdog;
        Thread t = task.thread;
        if (w == null || t == null || deadline == null || deadline == Instant.MAX) {
            return;
        }
        Watchdog.Ticket ticket = w.watch(this, Watchdog.Handle.of(t), deadline.toEpochMilli(), cancelLatencyMillis, stuckLimit, () -> task.ended);
        task.ticket = ticket;
        if (task.ended) {
            w.forget(ticket);
        }
    }

    /**
     * Runs {@code call} with the engine's loader as the context loader: the boundary for errors. An EngineException passes; any other
     * exception, a linkage error and a stack overflow are {@code ENG-9000} for this call only; an out-of-memory error or another error of
     * the virtual machine quarantines the instance and is {@code ENG-5027}.
     */
    public <T> T within(Callable<T> call) throws EngineException {
        Thread t = Thread.currentThread();
        ClassLoader before = t.getContextClassLoader();
        t.setContextClassLoader(loader);
        try {
            return call.call();
        } catch (EngineException e) {
            throw e;
        } catch (Exception | LinkageError | StackOverflowError e) {
            throw new EngineException("ENG-9000", Kind.FAILED, id + " failed: " + e, Map.of(), e);
        } catch (VirtualMachineError e) {
            throw contain(e);
        } finally {
            t.setContextClassLoader(before);
        }
    }

    /**
     * An error of the virtual machine met at the boundary. A stack overflow is the call's alone. Anything else (out of memory, an internal
     * error) leaves the engine's state untrustworthy: the instance is quarantined, FAILED with the words, and refuses every later request.
     * Its sessions are the host's to abandon (never to close: a call may still run on them): the host's {@link #onQuarantine} hook.
     */
    private EngineException contain(VirtualMachineError e) {
        if (e instanceof StackOverflowError) {
            return new EngineException("ENG-9000", Kind.FAILED, id + " failed: " + e, Map.of(), e);
        }
        String words = (e instanceof OutOfMemoryError ? "out of memory" : "an error of the virtual machine (" + e.getClass().getSimpleName() + ")")
                + " in a call: quarantined; start it again or restart the node";
        quarantine("ENG-5027", words);
        return new EngineException("ENG-5027", Kind.UNAVAILABLE, id + " is quarantined: " + words, Map.of(), e);
    }

    /**
     * Quarantines the instance: FAILED with {@code words}, refusing every later request with {@code code} ({@code ENG-5027} for an error of
     * the virtual machine, {@code ENG-5026} for a request that did not stop), the {@link #onQuarantine} hook run once. From any thread, no
     * lock. Nothing when the instance is shut down or quarantined already.
     */
    public void quarantine(String code, String words) {
        boolean first = false;
        if (phase.get() != Phase.SHUTDOWN && !quarantined) {           // no lock: the thread may meet the error under any monitor
            failure = words;
            quarantineCode = code;
            quarantined = true;
            Phase p;
            do {
                p = phase.get();
            } while (p != Phase.SHUTDOWN && !phase.compareAndSet(p, Phase.FAILED));
            first = true;                                               // two threads at once may both run the hook: abandon is idempotent
        }
        if (first) {
            try {
                onQuarantine.run();                                     // the host abandons the sessions (never closes them under a call)
            } catch (RuntimeException | Error x) {
                // the quarantine stands; the host's own words say what it could not release
            }
        }
    }

    /**
     * Any state to SHUTDOWN (sessions are the caller's to abandon first: {@link Sessions#abandon}); harmless twice. When a lifecycle call
     * of the engine still runs (a stuck or slow init or start), it is not waited for: that call ends by shutting the engine down on its
     * own thread, and nothing it holds is unmapped meanwhile. Otherwise the engine's shutdown runs bounded like the other calls; a late
     * one leaves the instance SHUTDOWN with the words (its thread runs on; what it holds stays pinned).
     */
    public void shutdown() {
        Phase was = phase.getAndSet(Phase.SHUTDOWN);
        if (was == Phase.SHUTDOWN) {
            return;
        }
        reason = null;
        if (calling.get() != null || gate != null && gate.busy()) {
            return;                                                    // the running call's tail shuts the engine down when it returns
        }
        if (gate == null) {
            shutEngineOnce();
            return;
        }
        if (!engineShut.compareAndSet(false, true)) {
            return;
        }
        try {
            gate.call("shutdown", bound, () -> within(() -> {
                engine.shutdown();
                return null;
            }), null);
        } catch (EngineException e) {
            failure = "ENG-1017".equals(e.code()) ? e.getMessage() : "shutdown failed";
        }
    }

    /** Same as {@link #shutdown}. */
    @Override
    public void close() {
        shutdown();
    }

    private void drain(Duration grace) {
        long end = System.nanoTime() + Math.max(grace == null ? 0 : grace.toNanos(), 1_000_000L);
        while (inFlight.get() > 0 && System.nanoTime() < end) {
            Thread.onSpinWait();
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}

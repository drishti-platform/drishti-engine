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
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One engine instance and its lifecycle (specification 7.1): init, start, suspend, resume, shutdown. Every call into the engine runs
 * with the engine's loader as the thread's context loader. A call in a state that does not allow it is {@code ENG-5020}; a request or
 * a session on a suspended instance is {@code ENG-5023} ("suspended").
 *
 * <p>It is also the boundary for errors (specification 7.4 rule 3, 8.5 rule 7): an exception of the engine is {@code ENG-9000} and the
 * instance runs on; a stack overflow fails that call only; an out-of-memory error, or any other error of the virtual machine, quarantines
 * the instance ({@code ENG-5027}): it is FAILED, says why in its health, and refuses every later request until it is started again.
 */
public final class EngineInstance implements AutoCloseable {

    private final Engine engine;
    private final ClassLoader loader;
    private final String id;
    private final AtomicInteger inFlight = new AtomicInteger();
    private volatile LifecycleState state = LifecycleState.NEW;
    private volatile String failure;
    private volatile String reason;
    private volatile boolean quarantined;
    private volatile Runnable onQuarantine = () -> { };

    public EngineInstance(String id, Engine engine, ClassLoader loader) {
        this.id = id;
        this.engine = engine;
        this.loader = loader;
    }

    public LifecycleState state() {
        return state;
    }

    /** Why init failed, in the engine's words (null when it did not). */
    public String failure() {
        return failure;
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
        return state == LifecycleState.SUSPENDED ? reason : null;
    }

    public Engine engine() {
        return engine;
    }

    /** Requests running now (calls made through {@link #request}). */
    public int inFlight() {
        return inFlight.get();
    }

    /** NEW to INITIALISED; a refusal leaves it FAILED with the engine's words. */
    public synchronized void init(EngineContext context) throws EngineException {
        require(LifecycleState.NEW, "init");
        try {
            within(() -> {
                engine.init(context);
                return null;
            });
            state = LifecycleState.INITIALISED;
        } catch (EngineException e) {
            state = LifecycleState.FAILED;
            failure = e.getMessage();
            throw e;
        }
    }

    /** INITIALISED to RUNNING; a refusal leaves it FAILED (only shutdown follows). */
    public synchronized void start() throws EngineException {
        require(LifecycleState.INITIALISED, "start");
        try {
            within(() -> {
                engine.start();
                return null;
            });
            state = LifecycleState.RUNNING;
        } catch (EngineException e) {
            state = LifecycleState.FAILED;
            failure = e.getMessage();
            throw e;
        }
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
        synchronized (this) {
            require(LifecycleState.RUNNING, "suspend");
            reason = why == null || why.isBlank() ? "suspended by the administrator" : why;
            state = LifecycleState.SUSPENDED;                              // the gate: request() and session() refuse from here
        }
        drain(grace);
        if (inFlight.get() > 0 && cancelInFlight != null) {
            cancelInFlight.run();
            drain(grace);
        }
        synchronized (this) {
            if (state != LifecycleState.SUSPENDED) {
                return;                                                    // shut down meanwhile
            }
            try {
                within(() -> {
                    engine.suspend();
                    return null;
                });
            } catch (EngineException e) {
                state = LifecycleState.FAILED;
                failure = e.getMessage();
                throw e;
            }
        }
    }

    /** SUSPENDED to RUNNING; cheap. */
    public synchronized void resume() throws EngineException {
        require(LifecycleState.SUSPENDED, "resume");
        try {
            within(() -> {
                engine.resume();
                return null;
            });
            reason = null;
            state = LifecycleState.RUNNING;
        } catch (EngineException e) {
            state = LifecycleState.FAILED;
            failure = e.getMessage();
            throw e;
        }
    }

    /**
     * The instance's health (specification 7.4): the engine's own verdict, corrected by the host where it contradicts the lifecycle
     * state the host owns (the host's words are added, the engine's kept). A suspended instance says the suspension's words, a failed or
     * quarantined one its failure's, whatever the engine says. An engine that throws is DEGRADED while running. Cheap; calls no I/O of
     * its own; safe from any thread in any state.
     */
    public Health health() {
        LifecycleState s = state;
        Instant now = Instant.now();
        if (s == LifecycleState.SUSPENDED && reason != null || s == LifecycleState.FAILED && failure != null) {
            return withState(Health.of(s, now), s);
        }
        Health own;
        try {
            own = engine.health();
        } catch (RuntimeException | LinkageError e) {
            own = null;
        } catch (VirtualMachineError e) {
            contain(e);
            own = null;
            s = state;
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
        LifecycleState s = state;
        if (s == LifecycleState.RUNNING) {
            return;
        }
        if (s == LifecycleState.SUSPENDED) {
            throw new EngineException("ENG-5023", Kind.REFUSED, id + " is suspended" + (reason == null ? "" : ": " + reason));
        }
        if (s == LifecycleState.FAILED && quarantined) {
            throw new EngineException("ENG-5027", Kind.UNAVAILABLE, id + " is quarantined: " + failure);
        }
        throw new EngineException("ENG-5020", Kind.REFUSED, id + " is " + s + "; requests and sessions need a running instance");
    }

    /** A request on a session: refused unless RUNNING, counted while it runs (suspend waits for it). */
    public <T> T request(Callable<T> call) throws EngineException {
        inFlight.incrementAndGet();
        try {
            admit();
            return within(call);
        } finally {
            inFlight.decrementAndGet();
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
        boolean first = false;
        if (state != LifecycleState.SHUTDOWN && !quarantined) {         // no lock: the thread may meet the error under any monitor
            failure = words;
            quarantined = true;
            state = LifecycleState.FAILED;
            first = true;                                               // two threads at once may both run the hook: abandon is idempotent
        }
        if (first) {
            try {
                onQuarantine.run();                                     // the host abandons the sessions (never closes them under a call)
            } catch (RuntimeException | Error x) {
                // the quarantine stands; the host's own words say what it could not release
            }
        }
        return new EngineException("ENG-5027", Kind.UNAVAILABLE, id + " is quarantined: " + words, Map.of(), e);
    }

    /** Any state to SHUTDOWN (sessions are the caller's to abandon first: {@link Sessions#abandon}); harmless twice. */
    public synchronized void shutdown() {
        if (state == LifecycleState.SHUTDOWN) {
            return;
        }
        state = LifecycleState.SHUTDOWN;
        reason = null;
        try {
            within(() -> {
                engine.shutdown();
                return null;
            });
        } catch (EngineException e) {
            failure = "shutdown failed";
        }
    }

    /** Same as {@link #shutdown}. */
    @Override
    public void close() {
        shutdown();
    }

    private void require(LifecycleState expected, String call) throws EngineException {
        if (state != expected) {
            throw new EngineException("ENG-5020", Kind.REFUSED, id + " is " + state + "; " + call + " needs " + expected);
        }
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

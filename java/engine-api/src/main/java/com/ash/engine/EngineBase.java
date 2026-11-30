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

import com.ash.engine.EngineException.Kind;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * The behaviour every engine shares, written once (specification 7.1, 7.4, 7.5): the lifecycle state and its transition rules (a call
 * in a state that does not allow it is {@code ENG-5020} and changes nothing), the meter, the descriptor read from the JAR's own file, the
 * failure words, {@link #health()} that always agrees with the lifecycle, {@link #stats()}, and {@link #requireServing()}. An engine
 * extends it and writes only its own work in the hooks ({@link #onInit}, {@link #onStart}, {@link #onSuspend}, {@link #onResume},
 * {@link #onShutdown}), its sessions, and, when it can be impaired while running, {@link #healthReasons()}.
 *
 * <p>The lifecycle methods are synchronised with each other; {@link #health()} and {@link #stats()} take no lock and do no I/O, so they
 * answer in any state, from any thread, also while a request or a lifecycle call runs. A hook that throws leaves the engine
 * {@code FAILED} with its words (only {@link #shutdown()} follows) and its exception passes to the host unchanged.
 */
public abstract class EngineBase implements Engine {

    private final String id;
    private volatile Descriptor descriptor;
    private volatile EngineContext context;
    private volatile EngineMeter meter = EngineMeter.unstarted();
    private volatile LifecycleState lifecycle = LifecycleState.NEW;
    private volatile String failure;

    /** @param id the engine id: its descriptor is {@code META-INF/drishti-engine/<id>.engine.yaml} beside the class. Does no work. */
    protected EngineBase(String id) {
        this.id = Objects.requireNonNull(id, "id");
    }

    /** @param descriptor the engine's descriptor, supplied at construction (an engine whose declaration is not a file beside its class). Does no work. */
    protected EngineBase(Descriptor descriptor) {
        this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
        this.id = descriptor.id();
    }

    /** The descriptor, read from the JAR's own file at the first call and kept by this object (4.1: constant, at constant cost). */
    @Override
    public final Descriptor descriptor() {
        Descriptor d = descriptor;
        if (d == null) {
            d = Descriptors.of(getClass(), id);
            descriptor = d;
        }
        return d;
    }

    /** NEW to INITIALISED: keeps the context, starts the meter on its clock, then {@link #onInit}. */
    @Override
    public final synchronized void init(EngineContext context) throws EngineException {
        require(LifecycleState.NEW, "init is called once, on a new engine");
        this.context = context;
        this.meter = new EngineMeter(context.clock());
        try {
            onInit(context);
        } catch (EngineException | RuntimeException e) {
            fail(e);
            throw e;
        }
        lifecycle = LifecycleState.INITIALISED;
    }

    /** INITIALISED to RUNNING through {@link #onStart}. */
    @Override
    public final synchronized void start() throws EngineException {
        require(LifecycleState.INITIALISED, "start follows init");
        try {
            onStart();
        } catch (EngineException | RuntimeException e) {
            fail(e);
            throw e;
        }
        lifecycle = LifecycleState.RUNNING;
    }

    /** RUNNING to SUSPENDED through {@link #onSuspend}: state and resources stay. */
    @Override
    public final synchronized void suspend() throws EngineException {
        require(LifecycleState.RUNNING, "only a running engine is suspended");
        try {
            onSuspend();
        } catch (EngineException | RuntimeException e) {
            fail(e);
            throw e;
        }
        lifecycle = LifecycleState.SUSPENDED;
    }

    /** SUSPENDED to RUNNING through {@link #onResume}: cheap, nothing reloaded. */
    @Override
    public final synchronized void resume() throws EngineException {
        require(LifecycleState.SUSPENDED, "only a suspended engine resumes");
        try {
            onResume();
        } catch (EngineException | RuntimeException e) {
            fail(e);
            throw e;
        }
        lifecycle = LifecycleState.RUNNING;
    }

    /** Any state to SHUTDOWN through {@link #onShutdown}; harmless twice; never throws (a hook's exception is dropped: everything is released). */
    @Override
    public final synchronized void shutdown() {
        if (lifecycle == LifecycleState.SHUTDOWN) {
            return;
        }
        try {
            onShutdown();
        } catch (RuntimeException e) {
            failure = words(e);
        } finally {
            lifecycle = LifecycleState.SHUTDOWN;
        }
    }

    /**
     * The verdict (7.4), always consistent with the lifecycle: FAILED is DOWN with the failure's words; RUNNING is UP, or DEGRADED with
     * {@link #healthReasons()} when there are any; every other state its own verdict ({@link Health#of}). The time is the context's clock.
     */
    @Override
    public final Health health() {
        LifecycleState s = lifecycle;
        EngineContext c = context;
        Instant at = c == null ? Instant.EPOCH : c.clock().instant();
        String f = failure;
        if (s == LifecycleState.FAILED && f != null) {
            return Health.down(at, f);
        }
        if (s == LifecycleState.RUNNING) {
            List<String> why = healthReasons();
            return why == null || why.isEmpty() ? Health.up(at) : Health.degraded(at, why);
        }
        return Health.of(s, at);
    }

    /** The meter's snapshot (7.5). */
    @Override
    public final EngineStats stats() {
        return meter.snapshot();
    }

    /** The lifecycle state this engine is in. */
    public final LifecycleState lifecycle() {
        return lifecycle;
    }

    /** Refuses work unless running: suspended in its own words ({@code ENG-5023}), any other state as a call out of order ({@code ENG-5020}). */
    protected final void requireServing() throws EngineException {
        LifecycleState s = lifecycle;
        if (s == LifecycleState.SUSPENDED) {
            throw new EngineException("ENG-5023", Kind.REFUSED, id + " is suspended");
        }
        if (s != LifecycleState.RUNNING) {
            throw new EngineException("ENG-5020", Kind.REFUSED, id + " is " + s + ", not running");
        }
    }

    /** The context {@link #init} kept (null before it). */
    protected final EngineContext context() {
        return context;
    }

    /** The meter on the context's clock (an unstarted one before {@link #init}); sessions record their requests on it. */
    protected final EngineMeter meter() {
        return meter;
    }

    /** Why the engine failed, in its words (null when it did not). */
    protected final String failure() {
        return failure;
    }

    /** The engine's own work at {@code init}: read and validate the options; acquire nothing heavy (7.1 rule 1). */
    protected void onInit(EngineContext context) throws EngineException {
    }

    /** The engine's own work at {@code start}: acquire resources, warm caches (7.1 rule 2). */
    protected void onStart() throws EngineException {
    }

    /** The engine's own work at {@code suspend}; MUST be cheap (7.1 rule 3). */
    protected void onSuspend() throws EngineException {
    }

    /** The engine's own work at {@code resume}; MUST be cheap (7.1 rule 4). */
    protected void onResume() throws EngineException {
    }

    /** Releases the engine's own resources (7.1 rule 5); called once, in any state. */
    protected void onShutdown() {
    }

    /**
     * Why the running engine is impaired, one line per failed check, each starting with the check's name (empty: UP). Asked only while
     * RUNNING. Same rules as {@link #health()}: cheap, no lock a request holds, no I/O; it reads what the engine already knows.
     */
    protected List<String> healthReasons() {
        return List.of();
    }

    private void require(LifecycleState expected, String rule) throws EngineException {
        LifecycleState s = lifecycle;
        if (s != expected) {
            throw new EngineException("ENG-5020", Kind.REFUSED, id + ": " + rule + "; this engine is " + s);
        }
    }

    private void fail(Exception e) {
        failure = words(e);
        lifecycle = LifecycleState.FAILED;
    }

    private static String words(Exception e) {
        return e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
    }
}

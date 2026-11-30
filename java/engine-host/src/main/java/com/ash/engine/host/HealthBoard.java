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

import com.ash.engine.EngineStats;
import com.ash.engine.Health;
import com.ash.engine.LifecycleState;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * What the host does with the engines' health and stats (specification 7.6): polls every registered instance, keeps the last answer of
 * each (so a health page or a metrics scrape reads memory, never an engine), and derives the health of the packs that depend on an
 * engine: a DOWN or SUSPENDED engine makes each dependent pack DEGRADED.
 *
 * <p>Each engine is polled apart from the others and each call is bounded (7.4 rule 2, 7.6 rule 1): the calls of a round run at once on
 * the board's poll threads (daemon threads, at most one call in flight per engine), and a round waits at most the bound. A call that is
 * late keeps the engine's last verdict; a call still running at the next round makes the engine DEGRADED ("health check late"), so one
 * slow check never flickers and one hanging check never stops the board for the others. The host brings its own scheduler for the rounds.
 */
public final class HealthBoard {

    /** The bound of one health and stats call (specification 7.4 rule 2). */
    public static final Duration BOUND = Duration.ofMillis(50);

    /** The first words of the reason a late check gives. */
    public static final String LATE = "health check late";

    /** One engine's last poll. */
    public record Entry(String engineId, Health health, EngineStats stats, Instant polledAt) {
    }

    /** A pack's derived health: UP, or DEGRADED with the engines that are not serving. */
    public record PackHealth(String packId, Health.State state, List<String> reasons) {
    }

    /** The whole board: every engine, every pack, and the roll-up of all ({@link Health#with}: a suspended engine reads DEGRADED). */
    public record Report(List<Entry> engines, List<PackHealth> packs, Health.State overall, Instant at) {
    }

    /** A call in flight and when it was made. */
    private record Call(CompletableFuture<Entry> answer, long since) {
    }

    private final Duration bound;
    private final Executor polls;
    private final Map<String, EngineInstance> instances = new ConcurrentHashMap<>();
    private final Map<String, List<String>> packs = new ConcurrentHashMap<>();
    private final Map<String, Entry> last = new ConcurrentHashMap<>();
    private final Map<String, Call> inFlight = new ConcurrentHashMap<>();

    /** A board with the specification's bound and its own poll threads (daemon; idle ones end after a minute). */
    public HealthBoard() {
        this(BOUND);
    }

    /** A board with another bound (a test's, a slow machine's), and its own poll threads. */
    public HealthBoard(Duration bound) {
        this(bound, pollThreads());
    }

    /** A board whose calls run on the host's {@code polls}: give each call a thread of its own, or one hanging check holds the others. */
    public HealthBoard(Duration bound, Executor polls) {
        this.bound = bound;
        this.polls = polls;
    }

    private static ExecutorService pollThreads() {
        return Executors.newCachedThreadPool(Thread.ofPlatform().daemon(true).name("engine-health-", 0).factory());
    }

    /** Adds an engine instance to the board and polls it once (bounded). */
    public void register(String engineId, EngineInstance instance) {
        instances.put(engineId, instance);
        round(Map.of(engineId, instance));
    }

    public void unregister(String engineId) {
        instances.remove(engineId);
        last.remove(engineId);
        inFlight.remove(engineId);
    }

    /** Declares that {@code packId} binds inputs or outputs of these engines (section 10). */
    public void pack(String packId, List<String> engineIds) {
        packs.put(packId, List.copyOf(engineIds));
    }

    /** Polls every instance now: all at once, each bounded; returns within the bound whatever an engine does. */
    public void pollAll() {
        round(Map.copyOf(instances));
    }

    /** Polls on the host's scheduler; cancel the returned future to stop. */
    public ScheduledFuture<?> every(ScheduledExecutorService scheduler, long period, TimeUnit unit) {
        return scheduler.scheduleWithFixedDelay(this::pollAll, period, period, unit);
    }

    /** The last polled state, no engine called. */
    public Report report() {
        List<Entry> engines = new ArrayList<>(new TreeMap<>(last).values());
        Map<String, Health.State> byId = new LinkedHashMap<>();
        engines.forEach(e -> byId.put(e.engineId(), e.health().state()));
        List<PackHealth> out = new ArrayList<>();
        new TreeMap<>(packs).forEach((pack, ids) -> {
            List<String> why = new ArrayList<>();
            for (String id : ids) {
                Health.State s = byId.get(id);
                if (s == null) {
                    why.add("engine " + id + " is not registered");
                } else if (!s.serving()) {
                    why.add("engine " + id + " is " + s);
                }
            }
            out.add(new PackHealth(pack, why.isEmpty() ? Health.State.UP : Health.State.DEGRADED, why));
        });
        Instant now = Instant.now();
        Health all = Health.up(now);
        for (Entry e : engines) {
            all = all.with(e.health(), e.engineId());
        }
        for (PackHealth p : out) {
            all = all.with(new Health(p.state(), p.reasons(), now), p.packId());
        }
        return new Report(engines, out, all.state(), now);
    }

    private void round(Map<String, EngineInstance> which) {
        long start = System.nanoTime();
        Map<String, CompletableFuture<Entry>> asked = new LinkedHashMap<>();
        which.forEach((id, i) -> {
            Call busy = inFlight.get(id);
            if (busy != null && !busy.answer().isDone()) {
                last.put(id, late(id, i, start - busy.since()));          // still on the last round's call: one call in flight per engine
                return;
            }
            CompletableFuture<Entry> f = CompletableFuture.supplyAsync(() -> poll(id, i), polls);
            inFlight.put(id, new Call(f, start));
            asked.put(id, f);
        });
        long deadline = start + bound.toNanos();
        asked.forEach((id, f) -> {
            try {
                last.put(id, f.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
                inFlight.remove(id);
            } catch (TimeoutException e) {
                if (!last.containsKey(id)) {
                    last.put(id, late(id, which.get(id), System.nanoTime() - start));
                }                                                          // else: late once keeps the last verdict
            } catch (ExecutionException e) {
                last.put(id, late(id, which.get(id), System.nanoTime() - start));
                inFlight.remove(id);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    /** The verdict for a call that did not answer in time: the lifecycle state the host owns (no engine call), DEGRADED while running. */
    private Entry late(String id, EngineInstance i, long nanos) {
        Instant now = Instant.now();
        String why = LATE + ": no answer for " + TimeUnit.NANOSECONDS.toMillis(nanos) + " ms (bound " + bound.toMillis() + " ms)";
        LifecycleState s = i.state();
        Health was = Health.of(s, now);
        Health h = s == LifecycleState.RUNNING ? Health.degraded(now, why)
                : new Health(was.state(), concat(was.reasons(), why), now);
        Entry before = last.get(id);
        return new Entry(id, h, before == null ? EngineStats.empty(now) : before.stats(), now);
    }

    private static List<String> concat(List<String> a, String b) {
        List<String> out = new ArrayList<>(a);
        out.add(b);
        return out;
    }

    private static Entry poll(String id, EngineInstance i) {
        return new Entry(id, i.health(), i.stats(), Instant.now());
    }
}

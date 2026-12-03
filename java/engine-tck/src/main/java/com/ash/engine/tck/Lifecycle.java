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
package com.ash.engine.tck;

import com.ash.engine.Descriptor;
import com.ash.engine.Engine;
import com.ash.engine.EngineContext;
import com.ash.engine.EngineException;
import com.ash.engine.LifecycleState;
import com.ash.engine.Request;
import com.ash.engine.Session;
import com.ash.engine.Snapshot;
import com.ash.engine.Workers;
import com.ash.engine.host.EngineInstance;
import com.ash.engine.host.HostControl;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * The lifecycle law (specification 7.1): every legal transition, every illegal one refused as {@code ENG-5020}, suspend then resume keeps
 * answers bit-identical and is cheap, a suspended instance refuses with {@code ENG-5023} in the word "suspended", shutdown is idempotent
 * and leaves no thread and no file of the engine; on a host without the worker seam the engine starts or refuses in words (law
 * {@code workers}).
 */
final class Lifecycle {

    private static final String GROUP = "lifecycle";

    private Lifecycle() {
    }

    /** The law on one case. */
    static List<Result> law(KitHost host, Cases.Case c, Outcome base) {
        List<Result> out = new ArrayList<>();
        String s = c.name();
        Descriptor d = host.descriptor();
        Set<Thread> before = new HashSet<>(Thread.getAllStackTraces().keySet());
        try (KitHost.Opened o = host.open(c, KitHost.Variation.PLAIN)) {
            Engine engine = host.within(() -> host.subject().create());
            EngineInstance inst = new EngineInstance(d.id() + "-1", engine, Thread.currentThread().getContextClassLoader());
            out.add(Result.of(GROUP, s, "legal transitions", transitions(inst, o), null));
            out.add(Result.of(GROUP, s, "no worker seam is words", noSeam(host, o), null));
            if (usesApi013(d)) {
                out.add(Result.of(GROUP, s, "no table files is words", noTableFiles(host, o), null));
            }
            // a second instance, running, for the suspend and resume law
            Engine second = host.within(() -> host.subject().create());
            EngineInstance run = new EngineInstance(d.id() + "-2", second, Thread.currentThread().getContextClassLoader());
            run.boot(o.siblingContext());
            Duration latency = d.limits().cancelLatency();
            Session session = run.session(Snapshot.of(c.given().snapshot()), Checks.inputsOf(host, c), o.control());
            Request req = KitHost.request(d, c, KitHost.Variation.PLAIN);
            Outcome one = Outcome.of(run.request(() -> session.ask(req, o.control())));
            long held = session.memoryBytes();
            long t0 = System.nanoTime();
            run.suspend("the kit suspends the engine", latency, null);
            long suspendMs = (System.nanoTime() - t0) / 1_000_000;
            out.add(Result.of(GROUP, s, "suspended refuses", suspendedRefuses(run, session, req, c, host, o), null));
            String kept = session.memoryBytes() == held ? null : "memoryBytes() was " + held + " before suspend and " + session.memoryBytes() + " during it";
            long t1 = System.nanoTime();
            run.resume();
            long resumeMs = (System.nanoTime() - t1) / 1_000_000;
            Outcome two = Outcome.of(run.request(() -> session.ask(req, o.control())));
            String diff = Compare.same(one, two);
            out.add(Result.of(GROUP, s, "suspend and resume keep the answer", kept != null ? kept : diff, one.hash()));
            long bound = Math.max(latency.toMillis(), 1) * 2 + 50;
            out.add(Result.of(GROUP, s, "suspend and resume are cheap", suspendMs <= bound && resumeMs <= bound ? null
                    : "suspend took " + suspendMs + " ms and resume " + resumeMs + " ms (bound " + bound + " ms)", null));
            run.within(() -> {
                session.close();
                return null;
            });
            run.shutdown();
            run.shutdown();
            out.add(Result.of(GROUP, s, "shutdown is idempotent", run.state() == LifecycleState.SHUTDOWN ? null
                    : "the state after shutdown is " + run.state(), null));
            engine.shutdown();
            String leftover = files(o.workDir());
            out.add(Result.of(GROUP, s, "no file left after shutdown", leftover, null));
        } catch (Exception e) {
            out.add(Result.fail(GROUP, s, "lifecycle states", e.toString()));
        }
        out.add(Result.of(GROUP, s, "no thread left after shutdown", threads(before), null));
        return out;
    }

    /**
     * The law {@code workers} (specification 5.4, review D7): on a host without the worker seam ({@link Workers#NONE}) the engine starts,
     * or refuses its init or start in words (an {@code EngineException} of its own code, typically from {@code ENG-7005}); it never throws
     * anything else. Null when it holds.
     */
    private static String noSeam(KitHost host, KitHost.Opened o) {
        return boots(host, withoutWorkers(o.context()), "worker seam", "-3");
    }

    /**
     * The law {@code table files} (specification 5.4, engine API 0.1.3), for an engine whose descriptor says {@code api} 0.1.3 or later: on a
     * host whose {@code tableFiles()} is {@link com.ash.engine.TableFiles#NONE} the engine starts, or refuses its init or start in words (an
     * {@code EngineException}, typically {@code ENG-7006}); it never throws a {@link LinkageError} or any other runtime exception.
     */
    private static String noTableFiles(KitHost host, KitHost.Opened o) {
        return boots(host, withoutTableFiles(o.context()), "table files", "-4");
    }

    /** True when the descriptor's {@code api} is 0.1.3 or later (a host of 0.1.2 would not run it). */
    private static boolean usesApi013(Descriptor d) {
        return d.api() != null && !com.ash.engine.host.Versions.compatible("0.1.2", d.api());
    }

    private static String boots(KitHost host, EngineContext none, String missing, String suffix) {
        Descriptor d = host.descriptor();
        try {
            Engine e = host.within(() -> host.subject().create());
            EngineInstance i = new EngineInstance(d.id() + suffix, e, Thread.currentThread().getContextClassLoader());
            try {
                i.init(none);
                i.start();
                return null;
            } catch (EngineException x) {
                return "ENG-9000".equals(x.code()) ? "without a " + missing + " the engine threw instead of refusing in words: " + x.getMessage() : null;
            } finally {
                i.shutdown();
            }
        } catch (Exception x) {
            return "the engine could not be created: " + x;
        }
    }

    /** The context {@code c} with no worker seam. */
    private static EngineContext withoutWorkers(EngineContext c) {
        return bare(c, Workers.NONE, c.tableFiles());
    }

    /** The context {@code c} with no table files. */
    private static EngineContext withoutTableFiles(EngineContext c) {
        return bare(c, c.workers(), com.ash.engine.TableFiles.NONE);
    }

    private static EngineContext bare(EngineContext c, Workers workers, com.ash.engine.TableFiles files) {
        return new EngineContext() {
            @Override public com.ash.engine.Options options() { return c.options(); }
            @Override public Path workDir() { return c.workDir(); }
            @Override public java.time.Clock clock() { return c.clock(); }
            @Override public java.util.concurrent.ExecutorService executor() { return c.executor(); }
            @Override public com.ash.engine.MemoryBudget memory() { return c.memory(); }
            @Override public com.ash.engine.Audit audit() { return c.audit(); }
            @Override public com.ash.engine.Log log() { return c.log(); }
            @Override public java.util.Optional<com.ash.engine.Supplier> supplier(String port) { return c.supplier(port); }
            @Override public java.util.Optional<com.ash.engine.Supplier> peer(Snapshot other) { return c.peer(other); }
            @Override public com.ash.engine.Stamp stamp(Snapshot snapshot, Request request) { return c.stamp(snapshot, request); }
            @Override public com.ash.engine.Kept kept() { return c.kept(); }
            @Override public Workers workers() { return workers; }
            @Override public com.ash.engine.TableFiles tableFiles() { return files; }
        };
    }

    /** NEW to SHUTDOWN, every legal step taken and every illegal call refused as ENG-5020. Null when it holds. */
    private static String transitions(EngineInstance i, KitHost.Opened o) {
        List<String> bad = new ArrayList<>();
        EngineContext own = o.siblingContext();                         // not the opened engine's context: its worker sets are its own
        expect(bad, i, LifecycleState.NEW);
        refused(bad, "start on NEW", () -> i.start());
        refused(bad, "resume on NEW", () -> i.resume());
        refused(bad, "suspend on NEW", () -> i.suspend(null, Duration.ZERO, null));
        step(bad, "init", () -> i.init(own));
        expect(bad, i, LifecycleState.INITIALISED);
        refused(bad, "init twice", () -> i.init(own));
        refused(bad, "resume on INITIALISED", () -> i.resume());
        refused(bad, "suspend on INITIALISED", () -> i.suspend(null, Duration.ZERO, null));
        step(bad, "start", () -> i.start());
        expect(bad, i, LifecycleState.RUNNING);
        refused(bad, "start on RUNNING", () -> i.start());
        refused(bad, "resume on RUNNING", () -> i.resume());
        step(bad, "suspend", () -> i.suspend(null, Duration.ofMillis(50), null));
        expect(bad, i, LifecycleState.SUSPENDED);
        refused(bad, "suspend on SUSPENDED", () -> i.suspend(null, Duration.ZERO, null));
        refused(bad, "start on SUSPENDED", () -> i.start());
        step(bad, "resume", () -> i.resume());
        expect(bad, i, LifecycleState.RUNNING);
        i.shutdown();
        expect(bad, i, LifecycleState.SHUTDOWN);
        refused(bad, "start on SHUTDOWN", () -> i.start());
        refused(bad, "resume on SHUTDOWN", () -> i.resume());
        i.shutdown();
        expect(bad, i, LifecycleState.SHUTDOWN);
        return bad.isEmpty() ? null : String.join("; ", bad);
    }

    private interface Call {
        void run() throws EngineException;
    }

    private static void step(List<String> bad, String what, Call call) {
        try {
            call.run();
        } catch (EngineException | RuntimeException e) {
            bad.add(what + " was refused: " + e.getMessage());
        }
    }

    private static void refused(List<String> bad, String what, Call call) {
        try {
            call.run();
            bad.add(what + " was accepted");
        } catch (EngineException e) {
            if (!"ENG-5020".equals(e.code()) || e.kind() != EngineException.Kind.REFUSED) {
                bad.add(what + " gave " + e.code() + " " + e.kind() + ", not ENG-5020 REFUSED");
            }
        } catch (RuntimeException e) {
            bad.add(what + " threw " + e);
        }
    }

    private static void expect(List<String> bad, EngineInstance i, LifecycleState want) {
        if (i.state() != want) {
            bad.add("the state is " + i.state() + ", expected " + want);
        }
    }

    /** A request and a new session on a suspended instance are ENG-5023 REFUSED with the word "suspended". */
    private static String suspendedRefuses(EngineInstance run, Session session, Request req, Cases.Case c, KitHost host, KitHost.Opened o) {
        try {
            run.request(() -> session.ask(req, o.control()));
            return "a request on a suspended engine was answered";
        } catch (EngineException e) {
            if (!"ENG-5023".equals(e.code()) || e.kind() != EngineException.Kind.REFUSED || !e.getMessage().contains("suspended")) {
                return "a request on a suspended engine gave " + e.code() + " " + e.kind() + " \"" + e.getMessage() + "\", not ENG-5023 REFUSED with the word suspended";
            }
        }
        try {
            run.session(Snapshot.of(c.given().snapshot()), Checks.inputsOf(host, c), o.control());
            return "a session was opened on a suspended engine";
        } catch (EngineException e) {
            return "ENG-5023".equals(e.code()) ? null : "a session on a suspended engine gave " + e.code() + ", not ENG-5023";
        }
    }

    /** Files the engine left under its work folder after shutdown (null: none). */
    private static String files(Path work) throws java.io.IOException {
        if (work == null || !Files.exists(work)) {
            return null;
        }
        try (Stream<Path> w = Files.walk(work)) {
            List<Path> left = w.filter(Files::isRegularFile).toList();
            return left.isEmpty() ? null : left.size() + " file(s) remain under the work folder, first " + work.relativize(left.get(0));
        }
    }

    /** Threads alive that were not alive before the run, once the host's own executor is down (null: none). */
    private static String threads(Set<Thread> before) {
        long end = System.nanoTime() + 2_000_000_000L;
        Supplier<List<Thread>> extra = () -> Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.isAlive() && !before.contains(t) && t != Thread.currentThread()).toList();
        List<Thread> left = extra.get();
        while (!left.isEmpty() && System.nanoTime() < end) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            left = extra.get();
        }
        return left.isEmpty() ? null : left.size() + " thread(s) still run after shutdown, first " + left.get(0).getName();
    }
}

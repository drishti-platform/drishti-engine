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

import com.ash.engine.Control;
import com.ash.engine.EngineException;
import com.ash.engine.EngineException.Kind;
import com.ash.engine.RequestClass;
import com.ash.engine.Worker;
import com.ash.engine.WorkerSpec;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One {@link Worker}: 0 to {@code max} processes of one spec, run by the supervisor. A call waits its turn in a fair queue (interactive,
 * then event, then batch; batch at most {@code ceil(max x batch-share)} at once), takes an idle process or starts one (after the
 * breaker's back-off), sends its frame and waits for the answer on the caller's own thread, to the control's deadline. A cancelled or
 * late call is cancelled in the worker, and its process killed when it does not stop within {@link #CANCEL_GRACE}: a kill by the
 * supervisor is never an exit. A process that exits under a call is {@code ENG-7001} with a retry time; {@link Breaker#LIMIT} exits in
 * the window leave the set failed in words. Idle processes beyond {@code min} stop after {@code idle-stop}; a process is replaced after
 * {@code recycle-after} calls; {@link #tend} (the supervisor's one housekeeping thread) keeps {@code min} running.
 */
final class WorkerSet implements Worker {

    static final Duration CANCEL_GRACE = Duration.ofSeconds(2);
    private static final long SLICE = TimeUnit.MILLISECONDS.toNanos(50);

    private final String engineId;
    private final WorkerSpec spec;
    private final List<String> command;
    private final Map<String, String> env;
    private final Path cwd;
    private final Path records;
    private final int batchSlots;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition given = lock.newCondition();
    private final ArrayDeque<Channel> idle = new ArrayDeque<>();
    private final Set<Channel> all = new HashSet<>();
    private final Map<Channel, Path> recordOf = new HashMap<>();
    private final EnumMap<RequestClass, ArrayDeque<Waiter>> waiting = new EnumMap<>(RequestClass.class);
    private final Breaker breaker = new Breaker();
    private final Map<Long, Call> calls = new ConcurrentHashMap<>();
    private final AtomicLong ids = new AtomicLong();
    private final AtomicLong answered = new AtomicLong();
    private final AtomicLong started = new AtomicLong();
    private int busy;
    private int runningBatch;
    private int starting;
    private boolean restarting;
    private String failCode = "ENG-7001";
    private volatile boolean closed;
    private volatile String killedBecause;
    private volatile String readyWords;

    /** A caller waiting for its turn. */
    private final class Waiter {
        final RequestClass cls;
        final Condition go = lock.newCondition();
        boolean granted;

        Waiter(RequestClass cls) {
            this.cls = cls;
        }
    }

    /** A call from its first wait to its answer: what {@link #cancel} marks. */
    private static final class Call {
        final long id;
        final String requestId;
        volatile boolean cancelled;

        Call(long id, String requestId) {
            this.id = id;
            this.requestId = requestId;
        }
    }

    WorkerSet(String engineId, WorkerSpec spec, List<String> command, Map<String, String> env, Path cwd, Path records) {
        this.engineId = engineId;
        this.spec = spec;
        this.command = List.copyOf(command);
        this.env = Map.copyOf(env);
        this.cwd = cwd;
        this.records = records;
        this.batchSlots = Math.max(1, (int) Math.ceil(spec.max() * spec.batchShare()));
        for (RequestClass c : RequestClass.values()) {
            waiting.put(c, new ArrayDeque<>());
        }
    }

    WorkerSpec spec() {
        return spec;
    }

    /** The {@code ready} words of the last process started ({@code wire=1;pid=..;runtime=..}), null before any. */
    String readyWords() {
        return readyWords;
    }

    private String label() {
        return engineId + "/" + spec.name();
    }

    @Override
    public byte[] call(String requestId, String op, byte[] body, RequestClass c, Control control) throws EngineException {
        return call(requestId, op, body, c, control, null);
    }

    @Override
    public byte[] call(String requestId, String op, byte[] body, RequestClass c, Control control, Progress progress) throws EngineException {
        RequestClass cls = c == null ? RequestClass.INTERACTIVE : c;
        long deadlineMillis = millis(control);
        long deadline = nanosAt(deadlineMillis);
        Call call = new Call(ids.incrementAndGet(), requestId);
        calls.put(call.id, call);
        try {
            refuseIfDown();
            acquire(cls, call, control, deadline);
            try {
                Channel ch = take(call, control, deadline);
                try {
                    return run(ch, call, op == null ? "" : op, body, deadlineMillis, deadline, control, progress);
                } finally {
                    giveBack(ch);
                }
            } finally {
                release(cls);
            }
        } finally {
            calls.remove(call.id);
        }
    }

    private static long millis(Control control) {
        if (control == null || control.deadline() == null) {
            return 0;
        }
        try {
            return control.deadline().toEpochMilli();
        } catch (ArithmeticException e) {
            return 0;                                                   // Instant.MAX: no deadline
        }
    }

    /** The deadline on the nano clock; {@link Long#MAX_VALUE} for none or one too far to matter (a day or more). */
    private static long nanosAt(long deadlineMillis) {
        if (deadlineMillis == 0) {
            return Long.MAX_VALUE;
        }
        long ms = Math.max(0, deadlineMillis - System.currentTimeMillis());
        return ms >= TimeUnit.DAYS.toMillis(1) ? Long.MAX_VALUE : System.nanoTime() + ms * 1_000_000L;
    }

    private static long left(long deadline, long now) {
        return deadline == Long.MAX_VALUE ? SLICE : deadline - now;
    }

    private EngineException stopped(Call call, Control control, long deadline, long now) {
        if (call.cancelled || control != null && control.cancelled()) {
            return new EngineException("ENG-5010", Kind.CANCELLED, "worker " + label() + ": the call was cancelled");
        }
        if (deadline != Long.MAX_VALUE && now >= deadline) {
            return new EngineException("ENG-5011", Kind.TIMED_OUT, "worker " + label() + ": the call passed its deadline and was stopped");
        }
        return null;
    }

    private void refuseIfDown() throws EngineException {
        if (closed) {
            throw new EngineException("ENG-7001", Kind.UNAVAILABLE, "worker " + label() + " is stopped (its engine closed it or was stopped)");
        }
        String f;
        String code;
        lock.lock();
        try {
            f = breaker.failed();
            code = failCode;
        } finally {
            lock.unlock();
        }
        if (f != null) {
            throw new EngineException(code, code.equals("ENG-7002") ? Kind.FAILED : Kind.UNAVAILABLE, "worker " + label() + " failed: " + f
                    + "; the engine's health says so; it runs again when the engine is started again");
        }
    }

    /** Waits the call's turn: interactive, then event, then batch within its share. */
    private void acquire(RequestClass cls, Call call, Control control, long deadline) throws EngineException {
        Waiter w = new Waiter(cls);
        lock.lock();
        try {
            waiting.get(cls).addLast(w);
            grant();
            while (!w.granted) {
                long now = System.nanoTime();
                EngineException why = closed ? new EngineException("ENG-7001", Kind.UNAVAILABLE, "worker " + label() + " is stopped")
                        : stopped(call, control, deadline, now);
                if (why != null) {
                    waiting.get(cls).remove(w);
                    throw why;
                }
                w.go.awaitNanos(Math.min(left(deadline, now), SLICE));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (w.granted) {
                busy--;
                if (cls == RequestClass.BATCH) {
                    runningBatch--;
                }
                grant();
            } else {
                waiting.get(cls).remove(w);
            }
            throw new EngineException("ENG-5010", Kind.CANCELLED, "worker " + label() + ": interrupted while waiting for its turn");
        } finally {
            lock.unlock();
        }
    }

    /** Hands free turns to the waiters, in class order. The lock is held. */
    private void grant() {
        while (busy < spec.max()) {
            Waiter next = null;
            for (RequestClass c : RequestClass.values()) {
                ArrayDeque<Waiter> q = waiting.get(c);
                if (q.isEmpty() || c == RequestClass.BATCH && runningBatch >= batchSlots) {
                    continue;
                }
                next = q.pollFirst();
                break;
            }
            if (next == null) {
                return;
            }
            next.granted = true;
            busy++;
            if (next.cls == RequestClass.BATCH) {
                runningBatch++;
            }
            next.go.signal();
        }
    }

    private void release(RequestClass cls) {
        lock.lock();
        try {
            busy--;
            if (cls == RequestClass.BATCH) {
                runningBatch--;
            }
            grant();
        } finally {
            lock.unlock();
        }
    }

    /** An idle process, or a new one once the breaker's back-off has passed and fewer than max are alive or starting. */
    private Channel take(Call call, Control control, long deadline) throws EngineException {
        while (true) {
            long now = System.nanoTime();
            long backoff;
            lock.lock();
            try {
                if (closed) {
                    throw new EngineException("ENG-7001", Kind.UNAVAILABLE, "worker " + label() + " is stopped");
                }
                Channel ch;
                while ((ch = idle.pollFirst()) != null) {
                    if (ch.alive() && !ch.stopping()) {
                        return ch;
                    }
                }
                EngineException why = stopped(call, control, deadline, now);
                if (why != null) {
                    throw why;
                }
                if (all.size() + starting >= spec.max()) {             // a process is starting or ending: wait for it
                    given.awaitNanos(Math.min(left(deadline, now), SLICE));
                    continue;
                }
                backoff = breaker.waitNanos(now);
                if (backoff == 0) {
                    starting++;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new EngineException("ENG-5010", Kind.CANCELLED, "worker " + label() + ": interrupted while waiting for a process");
            } finally {
                lock.unlock();
            }
            if (backoff > 0) {
                if (deadline != Long.MAX_VALUE && now + backoff > deadline) {
                    long retry = Math.max(1, (backoff + 999_999_999L) / 1_000_000_000L);
                    throw new EngineException("ENG-7001", Kind.UNAVAILABLE, "worker " + label() + " is restarting after an exit; ask again in "
                            + retry + " s", Map.of("retry-after-seconds", Long.toString(retry)), null);
                }
                sleep(Math.min(backoff, SLICE), call);
                continue;
            }
            try {
                return startProcess();
            } finally {
                lock.lock();
                try {
                    starting--;
                    given.signalAll();
                } finally {
                    lock.unlock();
                }
            }
        }
    }

    private void sleep(long nanos, Call call) throws EngineException {
        try {
            TimeUnit.NANOSECONDS.sleep(nanos);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EngineException("ENG-5010", Kind.CANCELLED, "worker " + label() + ": interrupted while waiting for a restart");
        }
        if (call != null && call.cancelled) {
            throw new EngineException("ENG-5010", Kind.CANCELLED, "worker " + label() + ": the call was cancelled");
        }
    }

    /** Starts one process and waits for its {@code ready} (a late one is killed: not an exit); checks the wire version. */
    Channel startProcess() throws EngineException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.environment().clear();
        pb.environment().putAll(env);
        pb.directory(cwd.toFile());
        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            throw new EngineException("ENG-7001", Kind.UNAVAILABLE, "worker " + label() + " could not be started (" + command.get(0) + "): "
                    + e.getMessage(), Map.of("retry-after-seconds", "30"), null);
        }
        Channel ch = new Channel(label() + "#" + started.incrementAndGet(), p, this::ended);
        Path record = PidRecord.write(records, spec.name(), ch.pid(), ch.startedAt());
        lock.lock();
        try {
            recordOf.put(ch, record);
        } finally {
            lock.unlock();
        }
        Frames.Frame ready;
        try {
            ready = ch.ready().get(spec.startTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            ch.kill();                                                  // late: killed by the supervisor, so never a breaker exit (K D9)
            throw new EngineException("ENG-7001", Kind.UNAVAILABLE, "worker " + label() + " did not start within " + seconds(spec.startTimeout())
                    + " s; ask again", Map.of("retry-after-seconds", "2"), null);
        } catch (ExecutionException e) {
            long retry;
            lock.lock();
            try {
                retry = breaker.retryAfterSeconds(System.nanoTime());
            } finally {
                lock.unlock();
            }
            throw new EngineException("ENG-7001", Kind.UNAVAILABLE, "worker " + label() + " exited at start (" + e.getCause().getMessage()
                    + "); ask again in " + retry + " s", Map.of("retry-after-seconds", Long.toString(retry)), null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ch.kill();
            throw new EngineException("ENG-5010", Kind.CANCELLED, "worker " + label() + ": interrupted while it started");
        }
        int wire = wireOf(ready.op());
        if (wire != Channel.WIRE) {
            ch.kill();
            String words = "it speaks wire version " + wire + " and this host speaks " + Channel.WIRE + ": install an engine and a host of one release";
            lock.lock();
            try {
                breaker.fail(words);
                failCode = "ENG-7002";
            } finally {
                lock.unlock();
            }
            throw new EngineException("ENG-7002", Kind.FAILED, "worker " + label() + ": " + words);
        }
        lock.lock();
        try {
            if (closed) {
                ch.kill();
                throw new EngineException("ENG-7001", Kind.UNAVAILABLE, "worker " + label() + " is stopped");
            }
            all.add(ch);
            restarting = false;
        } finally {
            lock.unlock();
        }
        readyWords = ready.op();
        return ch;
    }

    private static long seconds(Duration d) {
        return Math.max(1, d.toSeconds());
    }

    private static int wireOf(String readyOp) {
        for (String part : readyOp.split(";")) {
            if (part.startsWith("wire=")) {
                try {
                    return Integer.parseInt(part.substring(5).strip());
                } catch (NumberFormatException e) {
                    return -1;
                }
            }
        }
        return -1;
    }

    /** Sends the call and waits for its answer, cancelling (then killing) at the deadline or a cancel. */
    private byte[] run(Channel ch, Call call, String op, byte[] body, long deadlineMillis, long deadline, Control control,
            Progress progress) throws EngineException {
        CompletableFuture<Frames.Frame> f = ch.call(call.id, op, body, deadlineMillis, progress != null);
        EngineException stopped = null;
        long killAt = Long.MAX_VALUE;
        try {
            while (true) {
                long now = System.nanoTime();
                if (stopped == null) {
                    stopped = stopped(call, control, deadline, now);
                    if (stopped != null) {
                        ch.cancel(call.id);
                        killAt = now + CANCEL_GRACE.toNanos();
                    }
                } else if (now >= killAt) {
                    ch.kill();                                          // it did not stop: the process goes (the supervisor's kill, no exit)
                    throw stopped;
                }
                Frames.Frame fr;
                try {
                    fr = f.get(20, TimeUnit.MILLISECONDS);
                } catch (TimeoutException t) {
                    relay(ch, call, progress);
                    continue;
                } catch (ExecutionException x) {
                    if (stopped != null) {
                        throw stopped;
                    }
                    throw exited(x.getCause());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    ch.cancel(call.id);
                    ch.kill();
                    throw new EngineException("ENG-5010", Kind.CANCELLED, "worker " + label() + ": interrupted during the call");
                }
                if (stopped != null) {
                    throw stopped;                                      // the caller has given up: whatever arrived is not served
                }
                relay(ch, call, progress);
                if (fr.type() == Frames.RESULT) {
                    answered.incrementAndGet();
                    lock.lock();
                    try {
                        breaker.answered();
                    } finally {
                        lock.unlock();
                    }
                    return fr.body();
                }
                throw answeredError(fr);
            }
        } finally {
            ch.done(call.id);
        }
    }

    /** Hands the latest progress frame to the engine's callback, on the calling engine thread; a callback that throws never harms the call. */
    private void relay(Channel ch, Call call, Progress progress) {
        if (progress == null) {
            return;
        }
        Frames.Frame p = ch.takeProgress(call.id);
        if (p != null) {
            try {
                progress.frame(p.op(), p.body());
            } catch (RuntimeException e) {
                // the engine's callback is its own business: the call goes on
            }
        }
    }

    private EngineException exited(Throwable cause) {
        if (cause instanceof Channel.Exited e && e.stopped) {
            String why = killedBecause;
            return new EngineException("ENG-7001", Kind.UNAVAILABLE, "worker " + label() + " was stopped by the host during the call"
                    + (why == null ? "" : ": " + why) + "; ask again", Map.of("retry-after-seconds", "1"), null);
        }
        long retry;
        lock.lock();
        try {
            retry = breaker.retryAfterSeconds(System.nanoTime());
        } finally {
            lock.unlock();
        }
        String how = cause instanceof Channel.Exited ex ? "exit code " + ex.code : String.valueOf(cause);
        return new EngineException("ENG-7001", Kind.UNAVAILABLE, "worker " + label() + " exited during the call (" + how + "); ask again in "
                + retry + " s", Map.of("retry-after-seconds", Long.toString(retry)), null);
    }

    /** An ERROR frame as the engine reads it: the worker's code and words, the kind by the code. */
    private static EngineException answeredError(Frames.Frame fr) {
        String code = fr.op().isBlank() ? "ENG-9000" : fr.op();
        Kind kind = switch (code) {
            case "ENG-5010" -> Kind.CANCELLED;
            case "ENG-5011" -> Kind.TIMED_OUT;
            case "ENG-5001", "ENG-5002", "ENG-5003", "ENG-5004" -> Kind.LIMIT;
            case "ENG-7001" -> Kind.UNAVAILABLE;
            case "ENG-9000", "ENG-7002" -> Kind.FAILED;
            default -> code.startsWith("ENG-4") ? Kind.NOT_PERMITTED : code.startsWith("ENG-") ? Kind.REFUSED : Kind.FAILED;
        };
        String words = fr.text();
        return new EngineException(code, kind, words.isBlank() ? "the worker answered " + code : words);
    }

    /** A process back from a call: idle again, replaced after recycle-after calls, or dropped when it ended. */
    private void giveBack(Channel ch) {
        Channel recycle = null;
        lock.lock();
        try {
            if (!closed && ch.alive() && !ch.stopping()) {
                if (spec.recycleAfter() > 0 && ch.served() >= spec.recycleAfter()) {
                    all.remove(ch);
                    recycle = ch;
                } else {
                    idle.addFirst(ch);                                  // the most recently used is used next; idle stop takes from the tail
                }
            }
            given.signalAll();
        } finally {
            lock.unlock();
        }
        if (recycle != null) {
            recycle.close();
        } else if (closed) {
            ch.close();
        }
    }

    /** A process ended (on its reader thread): its record removed; an exit the supervisor did not cause counted by the breaker. */
    private void ended(Channel ch) {
        Path record;
        lock.lock();
        try {
            all.remove(ch);
            idle.remove(ch);
            record = recordOf.remove(ch);
            if (!ch.stopping() && !closed) {
                breaker.exit(ch.exit(), System.nanoTime());
                restarting = true;
            }
            given.signalAll();
        } finally {
            lock.unlock();
        }
        PidRecord.remove(record);
    }

    /** The supervisor's housekeeping, about once a second: idle processes beyond min stop; min kept running. */
    void tend() {
        List<Channel> stop = new ArrayList<>();
        boolean topUp;
        lock.lock();
        try {
            if (closed || breaker.failed() != null) {
                return;
            }
            long limit = spec.idleStop().toNanos();
            while (all.size() - stop.size() > spec.min() && !idle.isEmpty() && idle.peekLast().idleNanos() > limit) {
                stop.add(idle.pollLast());
            }
            topUp = all.size() - stop.size() + starting < spec.min() && breaker.waitNanos(System.nanoTime()) == 0;
            if (topUp) {
                starting++;
            }
        } finally {
            lock.unlock();
        }
        stop.forEach(Channel::close);
        if (topUp) {
            try {
                Channel ch = startProcess();
                giveBack(ch);
            } catch (EngineException e) {
                System.getLogger("com.ash.engine.host.process").log(System.Logger.Level.WARNING, "worker {0}: {1}", label(), e.getMessage());
            } finally {
                lock.lock();
                try {
                    starting--;
                    given.signalAll();
                } finally {
                    lock.unlock();
                }
            }
        }
    }

    @Override
    public void cancel(String requestId) {
        if (requestId == null) {
            return;
        }
        calls.values().stream().filter(c -> requestId.equals(c.requestId)).forEach(c -> c.cancelled = true);
        lock.lock();
        try {
            waiting.values().forEach(q -> q.forEach(w -> w.go.signal()));
            given.signalAll();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void kill(String why) {
        List<Channel> now;
        lock.lock();
        try {
            killedBecause = why == null || why.isBlank() ? "killed by the host" : why;
            now = new ArrayList<>(all);
            idle.clear();
        } finally {
            lock.unlock();
        }
        now.forEach(Channel::kill);
    }

    @Override
    public Status status() {
        lock.lock();
        try {
            String f = breaker.failed();
            String state = closed ? Status.STOPPED : f != null ? Status.FAILED : restarting ? Status.RESTARTING : Status.RUNNING;
            String words = closed ? "stopped" : f != null ? "worker " + label() + " failed: " + f
                    : restarting ? "restarting after an exit (exit code " + breaker.lastExit() + ")" : "";
            int queued = waiting.values().stream().mapToInt(ArrayDeque::size).sum();
            return new Status(state, words, all.size(), busy, queued, breaker.total(), breaker.lastExit(), answered.get());
        } finally {
            lock.unlock();
        }
    }

    /** Closes every process's standard input without a shutdown frame (the tests' stand-in for a host that died). */
    void closeInputs() {
        List<Channel> now;
        lock.lock();
        try {
            now = new ArrayList<>(all);
        } finally {
            lock.unlock();
        }
        now.forEach(Channel::closeInput);
    }

    /** RAM this set may hold outside the heap: max processes times the memory limit. */
    long ramBytes() {
        return closed ? 0 : spec.max() * spec.memoryBytes();
    }

    boolean closed() {
        return closed;
    }

    @Override
    public void close() {
        List<Channel> resting;
        List<Channel> working;
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            killedBecause = "the worker set was closed";
            resting = new ArrayList<>(idle);
            idle.clear();
            working = new ArrayList<>(all);
            working.removeAll(resting);
            waiting.values().forEach(q -> q.forEach(w -> w.go.signal()));
            given.signalAll();
        } finally {
            lock.unlock();
        }
        working.forEach(Channel::kill);
        resting.forEach(Channel::close);
    }

    @Override
    public String toString() {
        return "worker " + label() + " " + status().state() + " since " + Instant.now();
    }
}

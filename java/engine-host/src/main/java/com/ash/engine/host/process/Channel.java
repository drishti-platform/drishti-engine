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

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * One worker process and its framed channel ({@link Frames}): calls by id, the {@code ready} frame, the exit watch. A reader thread per
 * stream (standard output: frames; standard error: the log, its last lines kept for the words of a crash). Calls in flight when the
 * process ends complete with {@link Exited}; {@link #stopping()} says whether the supervisor ended it (a kill for a deadline, a recycle,
 * an idle stop: never an exit the breaker counts).
 */
final class Channel implements AutoCloseable {

    /** The wire version this host speaks; a worker's {@code ready} names its own. */
    static final int WIRE = 1;

    private static final System.Logger LOG = System.getLogger("com.ash.engine.host.process");

    /** The process ended under a call (or before ready): its exit code, -1 when it could not be read. */
    static final class Exited extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final int code;
        final boolean stopped;

        Exited(int code, boolean stopped, String tail) {
            super("exit code " + code + (tail.isEmpty() ? "" : ": " + tail), null, false, false);
            this.code = code;
            this.stopped = stopped;
        }
    }

    private final String name;
    private final Process process;
    private final DataOutputStream out;
    private final Map<Long, CompletableFuture<Frames.Frame>> pending = new ConcurrentHashMap<>();
    /** Per call that asked for them: the latest PROGRESS frame not yet taken. */
    private final Map<Long, AtomicReference<Frames.Frame>> latest = new ConcurrentHashMap<>();
    private final CompletableFuture<Frames.Frame> ready = new CompletableFuture<>();
    private final CompletableFuture<Integer> ended = new CompletableFuture<>();
    private final ArrayDeque<String> tail = new ArrayDeque<>();
    private final AtomicInteger served = new AtomicInteger();
    private final Instant startedAt;
    private final Consumer<Channel> onEnd;
    private volatile boolean stopping;
    private volatile long lastUsed = System.nanoTime();
    private volatile int exit = Integer.MIN_VALUE;

    Channel(String name, Process process, Consumer<Channel> onEnd) {
        this.name = name;
        this.process = process;
        this.onEnd = onEnd;
        this.startedAt = process.toHandle().info().startInstant().orElse(null);
        this.out = new DataOutputStream(new BufferedOutputStream(process.getOutputStream(), 1 << 16));
        Thread.ofPlatform().daemon().name("drishti-worker-" + name + "-out").start(this::readFrames);
        Thread.ofPlatform().daemon().name("drishti-worker-" + name + "-err").start(this::readLog);
    }

    String name() {
        return name;
    }

    long pid() {
        return process.pid();
    }

    /** The process's start instant as the operating system tells it (null where it cannot): the sweep's proof of identity. */
    Instant startedAt() {
        return startedAt;
    }

    /** Completes with the {@code ready} frame, or with {@link Exited} when the process ends first. */
    CompletableFuture<Frames.Frame> ready() {
        return ready;
    }

    /** The exit code once the process has ended ({@link Integer#MIN_VALUE} before; -1 when it could not be read). */
    int exit() {
        return exit;
    }

    /** Completes with the exit code once the process has ended and every call in flight is completed. */
    CompletableFuture<Integer> ended() {
        return ended;
    }

    boolean alive() {
        return !ended.isDone() && process.isAlive();
    }

    /** True when the supervisor is ending this process (its end is not an exit the breaker counts). */
    boolean stopping() {
        return stopping;
    }

    int served() {
        return served.get();
    }

    long idleNanos() {
        return System.nanoTime() - lastUsed;
    }

    /** Sends a call; the future completes with its RESULT or ERROR frame, or {@link Exited}. */
    CompletableFuture<Frames.Frame> call(long id, String op, byte[] body, long deadlineMillis) {
        return call(id, op, body, deadlineMillis, false);
    }

    /** As above; with {@code progress} the call's PROGRESS frames are kept, the latest only ({@link #takeProgress}). */
    CompletableFuture<Frames.Frame> call(long id, String op, byte[] body, long deadlineMillis, boolean progress) {
        CompletableFuture<Frames.Frame> f = new CompletableFuture<>();
        if (progress) {
            latest.put(id, new AtomicReference<>());
        }
        lastUsed = System.nanoTime();
        served.incrementAndGet();
        pending.put(id, f);
        try {
            send(Frames.CALL, id, deadlineMillis, op, body);
        } catch (IOException e) {
            pending.remove(id);
            f.completeExceptionally(new Exited(exitCode(), stopping, tail()));
        }
        if (ended.isDone()) {                                           // ended between the put and the send: nobody else completes it
            CompletableFuture<Frames.Frame> left = pending.remove(id);
            if (left != null) {
                left.completeExceptionally(new Exited(exitCode(), stopping, tail()));
            }
        }
        return f;
    }

    /** The call ended on the host's side (answered, cancelled, killed): its future is forgotten. */
    void done(long id) {
        pending.remove(id);
        latest.remove(id);
        lastUsed = System.nanoTime();
    }

    /** The latest PROGRESS frame of call {@code id} not yet taken (null when none): older ones were replaced, so a chatty worker grows nothing. */
    Frames.Frame takeProgress(long id) {
        AtomicReference<Frames.Frame> r = latest.get(id);
        return r == null ? null : r.getAndSet(null);
    }

    /** Asks the worker to stop call {@code id} (a fork child is killed; a warm call is interrupted). */
    void cancel(long id) {
        try {
            send(Frames.CANCEL, id, 0, "", null);
        } catch (IOException e) {
            // the process is ending: the call completes through the exit watch
        }
    }

    private void send(int type, long id, long deadline, String op, byte[] body) throws IOException {
        synchronized (out) {
            Frames.write(out, type, id, deadline, op, body);
            out.flush();
        }
    }

    /** Ends the process at once, and everything it started (by exact process handle, never by name). */
    void kill() {
        stopping = true;
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    /** Closes the worker's standard input without a shutdown frame: the worker must end by itself (the host gone; K D9). */
    void closeInput() {
        try {
            synchronized (out) {
                out.close();
            }
        } catch (IOException e) {
            // already closed
        }
    }

    /** Asks the worker to end (a shutdown frame, then its input closed), then makes sure it has within two seconds. */
    @Override
    public void close() {
        stopping = true;
        try {
            send(Frames.SHUTDOWN, 0, 0, "", null);
        } catch (IOException e) {
            // ending already
        }
        closeInput();
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                kill();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            kill();
        }
        process.descendants().forEach(ProcessHandle::destroyForcibly);
    }

    /** The last lines the worker wrote to standard error, for the words of a crash (never row values: the worker logs none). */
    String tail() {
        synchronized (tail) {
            return String.join(" | ", tail);
        }
    }

    private int exitCode() {
        try {
            return process.waitFor(2, TimeUnit.SECONDS) ? process.exitValue() : -1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        }
    }

    private void readFrames() {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(process.getInputStream(), 1 << 16))) {
            Frames.Frame f;
            while ((f = Frames.read(in)) != null) {
                switch (f.type()) {
                    case Frames.READY -> ready.complete(f);
                    case Frames.RESULT, Frames.ERROR -> {
                        CompletableFuture<Frames.Frame> p = pending.remove(f.id());
                        if (p != null) {
                            p.complete(f);
                        }
                    }
                    case Frames.PROGRESS -> {
                        AtomicReference<Frames.Frame> r = latest.get(f.id());
                        if (r != null) {
                            r.set(f);                                   // latest wins: the engine thread takes it in its wait loop
                        }
                    }
                    default -> { }                                      // STARTED: nothing waits on it here
                }
            }
        } catch (IOException e) {
            if (!stopping) {
                LOG.log(System.Logger.Level.WARNING, "worker {0}: the channel broke ({1}); the process is ended", name, e.getMessage());
            }
            kill();
        } finally {
            end();
        }
    }

    private void end() {
        int code = exitCode();
        if (process.isAlive()) {
            kill();                                                     // its output closed but it lives on: it can no longer be spoken to
            code = exitCode();
        }
        exit = code;
        try {
            onEnd.accept(this);                                         // first: the breaker counts the exit before any caller hears of it
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "worker {0}: the end of the process could not be recorded: {1}", name, e.getMessage());
        }
        Exited x = new Exited(code, stopping, tail());
        ready.completeExceptionally(x);
        for (Long id : pending.keySet()) {
            CompletableFuture<Frames.Frame> p = pending.remove(id);
            if (p != null) {
                p.completeExceptionally(x);
            }
        }
        ended.complete(code);
    }

    private void readLog() {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                synchronized (tail) {
                    tail.addLast(line);
                    while (tail.size() > 40) {
                        tail.removeFirst();
                    }
                }
                LOG.log(System.Logger.Level.INFO, "worker {0}: {1}", name, line);
            }
        } catch (IOException e) {
            // the process ended
        }
    }
}

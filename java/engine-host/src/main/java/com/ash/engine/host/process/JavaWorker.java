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

import com.ash.engine.EngineException;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * The worker side of the channel for a Java worker process (phase 2 of the microkernel; the kit's and the tests' echo worker): the
 * process's {@code main} calls {@link #serve}. It says {@code ready} with the wire version, runs one call at a time on a thread of its
 * own, answers RESULT or ERROR by call id, interrupts a call on CANCEL, and ends itself (Windows has no job object, review D9): when its
 * standard input closes (the host is gone), at SHUTDOWN, and when a call runs past its deadline by more than {@link #GRACE_MILLIS}.
 * {@code System.out} is moved to standard error: the channel is the only thing on standard output.
 */
public final class JavaWorker {

    /** What a call past its deadline is allowed before the worker ends itself. */
    public static final long GRACE_MILLIS = 5_000;

    /** One call: the op, the body, the deadline in epoch milliseconds (0: none). Throw an {@link EngineException} to answer a refusal. */
    @FunctionalInterface
    public interface Handler {
        byte[] handle(String op, byte[] body, long deadlineMillis) throws Exception;
    }

    /** A handler that reports progress while it runs (the host relays the latest frame to the engine's {@code Worker.Progress}). */
    @FunctionalInterface
    public interface Reporting extends Handler {
        byte[] handle(String op, byte[] body, long deadlineMillis, Reporter reporter) throws Exception;

        @Override
        default byte[] handle(String op, byte[] body, long deadlineMillis) throws Exception {
            return handle(op, body, deadlineMillis, (words, b) -> { });
        }
    }

    /** Sends one PROGRESS frame of the running call: the words, and a body (the fraction as text for the Python worker). */
    @FunctionalInterface
    public interface Reporter {
        void progress(String words, byte[] body);
    }

    private final DataOutputStream out;
    private volatile Thread running;
    private volatile long runningId = -1;
    private volatile long runningDeadline;

    private JavaWorker(DataOutputStream out) {
        this.out = out;
    }

    /** Serves calls until standard input closes or a shutdown frame arrives; then the process ends. */
    public static void serve(Handler handler) throws IOException {
        serve(handler, Channel.WIRE);
    }

    static void serve(Handler handler, int wire) throws IOException {
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(FileDescriptor.out), 1 << 16));
        System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8));
        JavaWorker w = new JavaWorker(out);
        Thread watch = Thread.ofPlatform().daemon().name("drishti-worker-deadline").unstarted(w::watch);
        watch.start();
        w.send(Frames.READY, 0, "wire=" + wire + ";pid=" + ProcessHandle.current().pid() + ";runtime=java " + Runtime.version(), null);
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(FileDescriptor.in), 1 << 16))) {
            Frames.Frame f;
            while ((f = Frames.read(in)) != null) {
                if (f.type() == Frames.SHUTDOWN) {
                    break;
                }
                if (f.type() == Frames.CANCEL) {
                    Thread t = w.running;
                    if (t != null && w.runningId == f.id()) {
                        t.interrupt();
                    }
                    continue;
                }
                if (f.type() == Frames.CALL) {
                    w.run(handler, f);
                }
            }
        } catch (IOException e) {
            // the host is gone, or the channel broke: end
        }
        out.flush();
        Runtime.getRuntime().halt(0);                                   // a call still running is not waited for: the host has gone
    }

    private void run(Handler handler, Frames.Frame f) throws IOException {
        Thread previous = running;
        if (previous != null) {
            try {
                previous.join();                                        // one call at a time: the host never sends a second, but be safe
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        runningId = f.id();
        runningDeadline = f.deadline();
        running = Thread.ofPlatform().name("drishti-worker-call").start(() -> {
            try {
                byte[] r = handler instanceof Reporting rep
                        ? rep.handle(f.op(), f.body(), f.deadline(), (words, b) -> send(Frames.PROGRESS, f.id(), words == null ? "" : words, b))
                        : handler.handle(f.op(), f.body(), f.deadline());
                send(Frames.RESULT, f.id(), "", r);
            } catch (EngineException e) {
                send(Frames.ERROR, f.id(), e.code(), e.getMessage() == null ? null : e.getMessage().getBytes(StandardCharsets.UTF_8));
            } catch (InterruptedException e) {
                send(Frames.ERROR, f.id(), "ENG-5010", "cancelled".getBytes(StandardCharsets.UTF_8));
            } catch (Exception | Error e) {
                send(Frames.ERROR, f.id(), "ENG-9000", ("the worker's call failed (" + e.getClass().getSimpleName() + ")").getBytes(StandardCharsets.UTF_8));
            } finally {
                runningId = -1;
                runningDeadline = 0;
                running = null;
            }
        });
    }

    private void send(int type, long id, String op, byte[] body) {
        try {
            synchronized (out) {
                Frames.write(out, type, id, 0, op, body);
                out.flush();
            }
        } catch (IOException e) {
            Runtime.getRuntime().halt(0);                               // the host is gone
        }
    }

    private void watch() {
        while (true) {
            long d = runningDeadline;
            if (d > 0 && runningId >= 0 && System.currentTimeMillis() > d + GRACE_MILLIS) {
                System.err.println("worker: a call ran past its deadline by more than " + GRACE_MILLIS + " ms; the worker ends itself");
                Runtime.getRuntime().halt(75);
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                return;
            }
        }
    }
}

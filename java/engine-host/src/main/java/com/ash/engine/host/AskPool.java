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

import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The threads of one engine instance (MK-2): asks run on platform daemon threads named {@code drishti-engine-<id>-ask-N}, session opens
 * on {@code drishti-engine-<id>-open-N}. Each executor is a {@link ThreadPoolExecutor} over a {@link SynchronousQueue}, core 0: a full pool
 * refuses at once (a rejected task; the instance says {@code ENG-5001}), never queues. A thread idle for 30 s ends. The pool belongs to the
 * instance's generation: {@link #close()} ends both executors with it. JDK only; no static state.
 */
public final class AskPool implements AutoCloseable {

    private static final long KEEP_ALIVE_SECONDS = 30;

    private final ThreadPoolExecutor asks;
    private final ThreadPoolExecutor opens;
    /** True on the threads of this pool's ask executor while a task runs (the thread-local is the pool's own, not a static holder). */
    private final ThreadLocal<Boolean> inTask = new ThreadLocal<>();

    /** A pool for engine {@code id}: at most {@code maxAsks} asks and {@code maxOpens} opens at once (each at least 1). */
    public AskPool(String id, int maxAsks, int maxOpens) {
        this.asks = executor(Math.max(1, maxAsks), "drishti-engine-" + id + "-ask-");
        this.opens = executor(Math.max(1, maxOpens), "drishti-engine-" + id + "-open-");
    }

    private static ThreadPoolExecutor executor(int max, String prefix) {
        AtomicInteger n = new AtomicInteger();
        ThreadFactory factory = r -> Thread.ofPlatform().daemon(true).name(prefix + n.incrementAndGet()).unstarted(r);
        return new ThreadPoolExecutor(0, max, KEEP_ALIVE_SECONDS, TimeUnit.SECONDS, new SynchronousQueue<>(), factory);
    }

    /** The executor of asks: a rejected task is a full pool. */
    ExecutorService asks() {
        return asks;
    }

    /** The executor of session opens: a rejected task is a full pool. */
    public ExecutorService opens() {
        return opens;
    }

    /** Runs {@code task} as an ask task: this thread is known as an ask thread of this pool until it ends. */
    void runAsk(Runnable task) {
        inTask.set(Boolean.TRUE);
        try {
            task.run();
        } finally {
            inTask.remove();
        }
    }

    /** True on an ask thread of this pool inside a task (a request made there runs inline). */
    public boolean onAskThread() {
        return inTask.get() != null;
    }

    /** Ask threads alive now. */
    public int askThreads() {
        return asks.getPoolSize();
    }

    /** Asks running now. */
    public int asksRunning() {
        return asks.getActiveCount();
    }

    /** Ends both executors: threads are interrupted (a stuck one stays alive until it ends; it is the watchdog's). */
    @Override
    public void close() {
        asks.shutdownNow();
        opens.shutdownNow();
    }
}

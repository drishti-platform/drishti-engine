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

/**
 * A supervised set of 0 to {@code max} worker processes of one {@link WorkerSpec} (specification 5.4, engine API 0.1.1). The host owns
 * the processes, the channel, restarts with back-off, the breaker and the fair queue; the engine owns what a call means. Thread-safe.
 */
public interface Worker extends AutoCloseable {

    /**
     * Runs {@code op} on one process of the set and answers its result. Blocks the calling engine thread until the answer or the
     * control's deadline; a call waits its turn (interactive before event before batch, batch at most its share). A cancelled or late
     * call is cancelled in the worker, then its process is killed if it does not stop ({@code ENG-5010}, {@code ENG-5011}). A process
     * that exits during the call is {@code ENG-7001} (UNAVAILABLE) with a retry time; a worker that cannot start is {@code ENG-7001} in
     * words; another wire version is {@code ENG-7002}; an error the worker answers keeps its code and words.
     *
     * @param requestId the request the call serves ({@link #cancel} names it); null for a call no one cancels by name
     */
    byte[] call(String requestId, String op, byte[] body, RequestClass c, Control control) throws EngineException;

    /** {@link #call(String, String, byte[], RequestClass, Control)} for a call cancelled only through its control. */
    default byte[] call(String op, byte[] body, RequestClass c, Control control) throws EngineException {
        return call(null, op, body, c, control);
    }

    /**
     * {@link #call(String, String, byte[], RequestClass, Control)} that also hands over the worker's progress frames (API 0.1.3): the host
     * delivers the latest one on the calling engine thread while it waits (an older one not yet delivered is replaced, so a chatty worker
     * grows nothing). A host without the relay answers the call as the shorter form does and never calls {@code progress}.
     */
    default byte[] call(String requestId, String op, byte[] body, RequestClass c, Control control, Progress progress) throws EngineException {
        return call(requestId, op, body, c, control);
    }

    /** What the worker reported (API 0.1.3): {@code words} as it wrote them, {@code body} its bytes (the fraction as text for the Python worker). */
    @FunctionalInterface
    interface Progress {
        void frame(String words, byte[] body);
    }

    /** Cancels every call of {@code requestId}, waiting or running (it ends {@code ENG-5010}); nothing when there is none. */
    void cancel(String requestId);

    /** Kills every process of the set now (calls in flight end {@code ENG-7001} with {@code why}); the next call starts a process again. */
    void kill(String why);

    /** The set as the host's health and Admin show it. Cheap. */
    Status status();

    /** Stops every process (a call in flight ends {@code ENG-7001}); later calls are refused. Idempotent. */
    @Override
    void close();

    /**
     * The set's state: {@code running}, {@code restarting} (a process is being started again after an exit), {@code failed} (the breaker
     * opened: {@code words} say why) or {@code stopped} (closed); the processes alive, the calls running and waiting, the exits counted by
     * the breaker (never a kill by the host or a start time-out), the last exit code (null when none), the calls answered.
     */
    record Status(String state, String words, int processes, int busy, int waiting, long exits, Integer lastExit, long calls) {

        public static final String RUNNING = "running";
        public static final String RESTARTING = "restarting";
        public static final String FAILED = "failed";
        public static final String STOPPED = "stopped";

        /** True when the breaker opened. */
        public boolean failed() {
            return FAILED.equals(state);
        }
    }
}

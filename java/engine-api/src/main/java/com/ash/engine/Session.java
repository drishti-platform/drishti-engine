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

/** The engine's loaded state for one snapshot: answers any number of requests, concurrently. */
public interface Session extends AutoCloseable {

    Snapshot snapshot();

    /** Bytes held now: heap, direct and mapped. Cheap; called often. */
    long memoryBytes();

    /** Thread-safe: called for many requests at once. Never returns null. */
    Answer ask(Request request, Control control) throws EngineException;

    /**
     * Gives back up to about {@code bytes} of warm heap state, the least recently used first: state the session rebuilds or maps again
     * at the next ask that needs it (market-risk: other currencies', matured and override books), never what it was opened for (its
     * reporting book, its image). Answers the bytes released ({@code memoryBytes()} falls by as much; it may be more than asked when
     * state goes whole). Called by the host when memory is short (specification 7.2 rule 6), outside every lock of the host and
     * concurrently with asks: a running ask keeps what it reads. Engine API 0.1.1; the default gives nothing back.
     */
    default long trim(long bytes) {
        return 0;
    }

    /** Idempotent. After it, memoryBytes() is 0 and no thread of the host's executor still runs this session's work. */
    @Override
    void close();
}

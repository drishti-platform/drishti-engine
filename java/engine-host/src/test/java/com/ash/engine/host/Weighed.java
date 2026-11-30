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

import com.ash.engine.Answer;
import com.ash.engine.Control;
import com.ash.engine.Descriptor;
import com.ash.engine.Engine;
import com.ash.engine.EngineContext;
import com.ash.engine.EngineException;
import com.ash.engine.EngineStats;
import com.ash.engine.Health;
import com.ash.engine.Inputs;
import com.ash.engine.MemoryBudget;
import com.ash.engine.Request;
import com.ash.engine.Session;
import com.ash.engine.Snapshot;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The S2 tests' engine: each session reserves {@code size} bytes from the given budget at open (its weight, {@code memoryBytes}), of which
 * {@code warm} bytes are warm state that {@link Session#trim} gives back (as market-risk's other-currency books); close releases all.
 * Every trim and close is written to {@link #events} in order ({@code trim 2026-01-13}, {@code close 2026-01-13}).
 */
final class Weighed implements Engine {

    final Budget budget;
    final long size;
    final long warm;
    final List<String> events = new CopyOnWriteArrayList<>();

    Weighed(Budget budget, long size, long warm) {
        this.budget = budget;
        this.size = size;
        this.warm = warm;
    }

    static Snapshot day(String date) {
        return Snapshot.of(Map.of("date", date));
    }

    static Sessions.Key key(String date) {
        return new Sessions.Key(day(date), null);
    }

    static Sessions.Key key(String date, String viewer) {
        return new Sessions.Key(day(date), viewer);
    }

    long closes() {
        return events.stream().filter(e -> e.startsWith("close")).count();
    }

    @Override public Descriptor descriptor() { return null; }
    @Override public void init(EngineContext context) { }
    @Override public void start() { }
    @Override public void suspend() { }
    @Override public void resume() { }
    @Override public Health health() { return Health.up(Instant.EPOCH); }
    @Override public EngineStats stats() { return EngineStats.empty(Instant.EPOCH); }
    @Override public void shutdown() { }

    @Override
    public Session session(Snapshot snapshot, Inputs inputs, Control control) throws EngineException {
        MemoryBudget.Reservation r = budget.reserve(size, "the book of " + snapshot.text());
        String date = snapshot.dimensions().get("date");
        return new Session() {
            private long held = size;
            private long trimmable = warm;
            private boolean closed;

            @Override public Snapshot snapshot() { return snapshot; }

            @Override public synchronized long memoryBytes() { return closed ? 0 : held; }

            @Override public Answer ask(Request request, Control c) { return null; }

            @Override
            public synchronized long trim(long bytes) {
                long give = trimmable;                              // its warm books go whole: perhaps more than asked
                if (closed || give <= 0) {
                    return 0;
                }
                try {
                    r.resize(held - give);
                } catch (EngineException e) {
                    return 0;
                }
                held -= give;
                trimmable -= give;
                events.add("trim " + date);
                return give;
            }

            @Override
            public synchronized void close() {
                if (!closed) {
                    closed = true;
                    r.close();
                    events.add("close " + date);
                }
            }
        };
    }
}

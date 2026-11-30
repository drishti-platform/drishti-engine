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

import com.ash.engine.EngineException;
import com.ash.engine.EngineException.Kind;
import com.ash.engine.MemoryBudget;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A host's memory budget for one engine: reservations up to a limit; over it, {@code ENG-5002} in words and the engine stays usable.
 *
 * <p>State by bytes (design section 4, owner O1 and O2): in a {@link BudgetPool} the limit is a <b>floor</b>, the engine's own, and the
 * engine may borrow beyond it up to its ceiling while the pool as a whole has room (the loan); bytes over the floor are warm by
 * definition and yield first. A reservation that does not fit asks for room before it refuses, outside every lock, at most twice
 * through the whole ladder: (1) this engine's warm sessions no call holds, least recently used first; (2) {@code Session.trim} on its
 * remaining sessions; (3) the bytes other engines of the pool borrowed over their floor, the same two steps; (4) this engine's pinned
 * sessions no call holds, previous before newest; then (5) {@code ENG-5002}, whose words say what was given back and what running calls
 * hold. A reservation within the floor is always given; when the pool is then over, the others give back what they borrowed. What can
 * never fit (more than the limit, or the ceiling in a pool) is refused at once. A session a call holds is never closed (review D1).
 */
public final class Budget implements MemoryBudget {

    /** What a host's sessions give back, each answering the bytes it released (by the sessions' weights); called outside every lock. */
    public interface Yield {

        /** (1) Closes warm sessions no call holds, least recently used first, until about {@code bytes} are released. */
        long yieldWarm(long bytes);

        /** (2) Asks the sessions left ({@code Session.trim}) for their warm state, warm sessions before pinned ones. */
        long trim(long bytes);

        /** (4) Closes pinned sessions no call holds, previous before newest, until about {@code bytes} are released. */
        long yieldPinned(long bytes);

        /** Words of what running calls hold now ("held by running calls: 2026-01-13 (2 calls)"); empty when none. */
        default String held() {
            return "";
        }
    }

    private volatile long limit;
    private final long ceiling;
    private final BudgetPool pool;
    private final AtomicLong used = new AtomicLong();
    private final AtomicLong peak = new AtomicLong();
    private final AtomicLong refusals = new AtomicLong();
    private final AtomicLong yields = new AtomicLong();
    private volatile Yield yield;
    private volatile String lastYield = "";

    /** A budget of its own: {@code limitBytes} is a hard limit (the kit, the command line, an i9a host). */
    public Budget(long limitBytes) {
        this.limit = limitBytes;
        this.ceiling = Long.MAX_VALUE;
        this.pool = null;
    }

    /**
     * A slice of {@code pool}: {@code floorBytes} its own, at most {@code ceilingBytes} with the loan (an explicit {@code memory-mb} beside
     * a share; {@link Long#MAX_VALUE} for none). It joins the pool.
     */
    public Budget(long floorBytes, long ceilingBytes, BudgetPool pool) {
        this.limit = floorBytes;
        this.ceiling = Math.max(floorBytes, ceilingBytes);
        this.pool = pool;
        if (pool != null) {
            pool.join(this);
        }
    }

    /** Where the host's sessions give back room ({@link Sessions} implements it); null: refuse without asking. */
    public void yielding(Yield y) {
        this.yield = y;
    }

    Yield yield() {
        return yield;
    }

    @Override
    public Reservation reserve(long bytes, String what) throws EngineException {
        take(bytes, what);
        return new Held(bytes, what);
    }

    private void take(long bytes, String what) throws EngineException {
        if (bytes < 0) {
            throw new IllegalArgumentException("a reservation of " + bytes + " bytes");
        }
        if (fits(bytes)) {
            reclaimOver();
            return;
        }
        if (bytes > ceiling()) {
            refusals.incrementAndGet();
            throw refusal(bytes, what, "it is more than the engine may ever hold");
        }
        List<String> gave = new ArrayList<>();
        for (int round = 0; round < 2; round++) {
            Yield y = yield;
            if (y != null) {
                note(gave, "closed warm sessions worth", y.yieldWarm(shortfall(bytes)));
                if (fits(bytes)) {
                    done(gave);
                    return;
                }
                note(gave, "trimmed warm state worth", y.trim(shortfall(bytes)));
                if (fits(bytes)) {
                    done(gave);
                    return;
                }
            }
            if (pool != null) {
                note(gave, "other engines gave back", pool.reclaim(this, shortfall(bytes)));
                if (fits(bytes)) {
                    done(gave);
                    return;
                }
            }
            if (y != null) {
                note(gave, "closed pinned sessions worth", y.yieldPinned(shortfall(bytes)));
                if (fits(bytes)) {
                    done(gave);
                    return;
                }
            }
        }
        refusals.incrementAndGet();
        Yield y = yield;
        String held = y == null ? "" : y.held();
        throw refusal(bytes, what, (gave.isEmpty() ? "nothing could be given back" : String.join(", ", gave))
                + (held.isEmpty() ? "" : "; " + held));
    }

    private void done(List<String> gave) {
        yields.incrementAndGet();
        lastYield = String.join(", ", gave);
    }

    private static void note(List<String> gave, String words, long bytes) {
        if (bytes > 0) {
            gave.add(words + " " + mb(bytes));
        }
    }

    /** How much must be given back for {@code bytes} to fit: over the limit or ceiling, or over the pool (at least 1). */
    private long shortfall(long bytes) {
        long own = used.get() + bytes - ceiling();
        long shared = pool == null ? 0 : pool.used() + bytes - pool.total();
        return Math.max(1, Math.max(own, shared));
    }

    /** Takes {@code bytes} when they fit now: within the floor always; over it while under the ceiling and the pool has room. */
    private boolean fits(long bytes) {
        while (true) {
            long u = used.get();
            long n = u + bytes;
            if (pool == null) {
                if (n > limit) {
                    return false;
                }
                if (used.compareAndSet(u, n)) {
                    peak.accumulateAndGet(n, Math::max);
                    return true;
                }
                continue;
            }
            if (n > ceiling) {
                return false;
            }
            boolean floor = n <= limit;
            if (!floor && !pool.tryAdd(bytes)) {
                return false;                                           // the loan: only while the pool as a whole has room
            }
            if (used.compareAndSet(u, n)) {
                if (floor) {
                    pool.add(bytes);                                    // the floor is the engine's own: counted, never refused
                }
                peak.accumulateAndGet(n, Math::max);
                return true;
            }
            if (!floor) {
                pool.add(-bytes);
            }
        }
    }

    /** After a reservation: when the pool is over, the others give back what they borrowed (outside every lock). */
    private void reclaimOver() {
        if (pool != null) {
            long over = pool.used() - pool.total();
            if (over > 0) {
                pool.reclaim(this, over);
            }
        }
    }

    private void release(long bytes) {
        used.addAndGet(-bytes);
        if (pool != null) {
            pool.add(-bytes);
        }
    }

    private EngineException refusal(long bytes, String what, String tail) {
        long u = used.get();
        String of = pool == null ? mb(limit) : mb(limit) + " (its floor; " + mb(pool.used()) + " of the engines' " + mb(pool.total()) + " are held)";
        return new EngineException("ENG-5002", Kind.LIMIT, "the memory budget cannot give " + mb(bytes) + " for " + what + ": " + mb(u)
                + " of " + of + " are held; " + tail + ". Ask again later, or raise the engine's memory limit.");
    }

    private static String mb(long b) {
        return b < 1 << 20 ? b + " bytes" : String.format("%.1f MB", b / 1048576.0);
    }

    /** Bytes reserved now. */
    public long used() {
        return used.get();
    }

    /** The most bytes ever reserved at once. */
    public long peak() {
        return peak.get();
    }

    /** How many reservations were refused. */
    public long refusals() {
        return refusals.get();
    }

    /** How many reservations fitted only after something was given back (the engine card's yields). */
    public long yields() {
        return yields.get();
    }

    /** What the last yield gave back, in words ("closed warm sessions worth 100 bytes"); empty before any. */
    public String lastYield() {
        return lastYield;
    }

    /** The limit: in a pool, the floor. */
    public long limit() {
        return limit;
    }

    /** The floor in a pool (the limit otherwise). */
    public long floor() {
        return limit;
    }

    /** The most this engine may hold: the ceiling in a pool ({@link Long#MAX_VALUE} when none is named), the limit otherwise. */
    public long ceiling() {
        return pool == null ? limit : ceiling;
    }

    /** Bytes held over the floor: borrowed from the pool, warm by definition, the first to yield. */
    public long borrowed() {
        return Math.max(0, used.get() - limit);
    }

    /** The pool this budget is a slice of, or null. */
    public BudgetPool pool() {
        return pool;
    }

    /** Sets a new limit (a kit lowers it to prove a refusal is words, then raises it to prove the engine is still usable). */
    public void limit(long bytes) {
        this.limit = bytes;
    }

    /** Leaves the pool (the engine's generation ended); what it still holds stays counted until it is released. */
    public void leave() {
        if (pool != null) {
            pool.leave(this);
        }
    }

    private final class Held implements Reservation {
        private long bytes;
        private final String what;
        private boolean closed;

        Held(long bytes, String what) {
            this.bytes = bytes;
            this.what = what;
        }

        /** Growing asks for room outside this reservation's lock (a yield may close other sessions); one thread resizes it at a time. */
        @Override
        public void resize(long next) throws EngineException {
            long now;
            synchronized (this) {
                if (closed) {
                    throw new IllegalStateException("the reservation for " + what + " is closed");
                }
                now = bytes;
                if (next <= now) {
                    release(now - next);
                    bytes = next;
                    return;
                }
            }
            take(next - now, what);
            synchronized (this) {
                if (closed) {
                    release(next - now);                                // closed while it grew: the growth is given back too
                    return;
                }
                bytes += next - now;
            }
        }

        @Override
        public synchronized void close() {
            if (!closed) {
                closed = true;
                release(bytes);
            }
        }
    }
}

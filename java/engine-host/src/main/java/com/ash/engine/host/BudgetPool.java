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

import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The engines pool of a host (design section 4, owner O2): the heap the engines share, one {@link Budget} a slice of it. A slice's floor
 * is its engine's own; beyond it an engine borrows while the pool as a whole has room (the loan), and gives back what it borrowed when
 * another engine needs its floor or the pool is short ({@link #reclaim}: warm sessions first, then trim). One a host. Thread-safe.
 */
public final class BudgetPool {

    private volatile long total;
    private final AtomicLong used = new AtomicLong();
    private final List<Budget> members = new CopyOnWriteArrayList<>();

    /** A pool of {@code totalBytes} (heap x (squeeze-at - cache share - in-flight share), resolved by the host). */
    public BudgetPool(long totalBytes) {
        this.total = totalBytes;
    }

    /** The pool's bytes. */
    public long total() {
        return total;
    }

    /** Sets the pool's bytes (a host that resolves its shares again). */
    public void total(long bytes) {
        this.total = bytes;
    }

    /** Bytes the slices hold now, floors and loans together (may pass {@link #total} for a moment while a floor is given). */
    public long used() {
        return used.get();
    }

    /** The slices, in the order they joined. */
    public List<Budget> members() {
        return List.copyOf(members);
    }

    void join(Budget b) {
        members.add(b);
    }

    void leave(Budget b) {
        members.remove(b);
    }

    /** Adds {@code bytes} when the pool keeps within its total (a loan); false when it would not. */
    boolean tryAdd(long bytes) {
        while (true) {
            long u = used.get();
            if (u + bytes > total) {
                return false;
            }
            if (used.compareAndSet(u, u + bytes)) {
                return true;
            }
        }
    }

    void add(long bytes) {
        used.addAndGet(bytes);
    }

    /**
     * Asks the slices other than {@code asking}, most borrowed first, to give back up to {@code bytes} of what they borrowed over their
     * floor: their warm sessions no call holds, then their sessions' warm state (trim). Never a pinned session of another engine, never a
     * session a call holds. Outside every lock. Answers the bytes given back.
     */
    public long reclaim(Budget asking, long bytes) {
        long freed = 0;
        List<Budget> lenders = members.stream().filter(m -> m != asking && m.borrowed() > 0)
                .sorted(Comparator.comparingLong(Budget::borrowed).reversed()).toList();
        for (Budget m : lenders) {
            if (freed >= bytes) {
                break;
            }
            Budget.Yield y = m.yield();
            if (y == null) {
                continue;
            }
            long want = Math.min(m.borrowed(), bytes - freed);
            long before = m.used();
            y.yieldWarm(want);
            long gave = before - m.used();
            if (gave < want && m.borrowed() > 0) {
                y.trim(want - gave);
                gave = before - m.used();
            }
            freed += Math.max(0, gave);
        }
        return freed;
    }
}

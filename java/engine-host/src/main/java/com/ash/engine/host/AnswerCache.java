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
import com.ash.engine.ColumnSchema;
import com.ash.engine.Table;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * The host's answer cache (specification 13 rule 6), one per host for every engine it runs: a final answer kept by its stamp (engine,
 * version, descriptor, options, the input stamps of the session that answered, the request with its visibility signature), so a kept
 * answer is served only to the same question over the same data and the same rows. Bounded by bytes: each entry weighs its tables'
 * arrays and what the host keeps derived from it ({@link Kept#shaped}, {@link #grow}); least recently used leave first while the total
 * passes the maximum ({@link #maximum}, set by the host's memory budget). An interim answer is never kept. Entries leave eagerly when
 * their session closes or goes stale, when their engine restarts or its options change, and by the operator ({@link #removeIf}).
 */
public final class AnswerCache {

    /**
     * One kept answer: the answer, the engine and snapshot it belongs to, and the values the host derived from it ({@code shaped}: built
     * once per answer by whoever reads it, reachable only through the same stamp, evicted, purged and counted with the answer).
     */
    public static final class Kept {

        private final Answer answer;
        private final String engine;
        private final String snapshot;
        private final ConcurrentMap<String, Object> shaped = new ConcurrentHashMap<>();
        private long bytes;
        private final long mappedBytes;
        private volatile long trimmedAt = -1;                          // the purge count when it was evicted for bytes; -1: it was not

        Kept(Answer answer, String engine, String snapshot, long bytes) {
            this.answer = answer;
            this.engine = engine;
            this.snapshot = snapshot;
            this.bytes = bytes;
            this.mappedBytes = AnswerSpill.mappedBytes(answer);
        }

        /** The bytes of the answer file this entry's tables read in place (disk and page cache, never heap); 0 for an answer on the heap. */
        public long mappedBytes() {
            return mappedBytes;
        }

        public Answer answer() {
            return answer;
        }

        public String engine() {
            return engine;
        }

        /** The snapshot's text ({@code Snapshot.text()}) the answer was asked for. */
        public String snapshot() {
            return snapshot;
        }

        /** The values derived from this answer, by name; add through {@link AnswerCache#grow} so their bytes are counted. */
        public ConcurrentMap<String, Object> shaped() {
            return shaped;
        }

        public synchronized long bytes() {
            return bytes;
        }
    }

    private final LinkedHashMap<String, Kept> map = new LinkedHashMap<>(64, 0.75f, true);
    /** The most spilled entries one host keeps: each is one mapping (Linux allows 65,530 a process). */
    public static final int MAX_MAPPED_ENTRIES = 16_384;

    private volatile long maximum;
    private volatile long maximumMapped;
    private final int maximumMappedEntries;
    private volatile Consumer<Kept> onEvict = k -> { };
    private volatile UnaryOperator<Answer> demoter;
    private long purges;                                                // removeIf calls so far (under the monitor): a demotion never outlives one
    private static final ThreadLocal<Boolean> DEMOTING = ThreadLocal.withInitial(() -> false);
    private final AtomicLong demotions = new AtomicLong();
    private long bytes;
    private long mappedBytes;
    private int mappedEntries;
    private long evictions;
    private long oversized;

    /** @param maximumBytes the most bytes kept (at least one entry is always kept) */
    public AnswerCache(long maximumBytes) {
        this(maximumBytes, MAX_MAPPED_ENTRIES);
    }

    /**
     * @param maximumBytes the most bytes kept (at least one entry is always kept)
     * @param maximumMappedEntries the most spilled entries kept (each is one mapping; at least 1; {@link #MAX_MAPPED_ENTRIES} for the
     *                             one-argument constructor)
     */
    public AnswerCache(long maximumBytes, int maximumMappedEntries) {
        this.maximum = Math.max(1, maximumBytes);
        this.maximumMappedEntries = Math.max(1, maximumMappedEntries);
    }

    /**
     * The hook called once for every entry that leaves the cache (evicted, removed, too heavy to keep, or the cache's own growth over
     * its maximum), after the cache's monitor is released: the host drops the answer's file there ({@link AnswerSpill#drop}).
     */
    public void onEvict(Consumer<Kept> hook) {
        this.onEvict = hook == null ? k -> { } : hook;
    }

    /**
     * The host's one way to keep a small answer askable after the cache evicts it for bytes: {@code d} turns it into an answer read in
     * place from a file ({@link AnswerSpill#demote}); the cache keeps that, which weighs its handles only. Null (the default): an evicted
     * answer is gone. An answer that is spilled already, or that left for another reason (removed, too heavy), is not demoted.
     */
    public void demoter(UnaryOperator<Answer> d) {
        this.demoter = d;
    }

    /** Answers demoted into the spill since the cache was made. */
    public long demotions() {
        return demotions.get();
    }

    private void fire(List<Kept> left) {
        Consumer<Kept> h = onEvict;
        boolean warned = false;
        for (Kept k : left) {
            try {
                h.accept(k);
            } catch (RuntimeException e) {                              // a host's hook must not skip the other files or fail a put
                if (!warned) {
                    warned = true;
                    java.util.logging.Logger.getLogger(AnswerCache.class.getName())
                            .log(java.util.logging.Level.WARNING, "the eviction hook failed: " + e, e);
                }
            }
        }
        UnaryOperator<Answer> d = demoter;
        if (d == null || DEMOTING.get()) {                              // what a demotion's own put evicts is not demoted in turn: no chain, no recursion
            return;
        }
        DEMOTING.set(true);
        try {
            for (Kept k : left) {                                       // outside the monitor: the demotion writes a file
                if (k.trimmedAt < 0 || AnswerSpill.spilled(k.answer) || demotedWeight(k.answer) >= weigh(k.answer)) {
                    continue;                                           // not evicted for bytes, spilled already, or lighter on the heap than its handles
                }
                try {
                    Answer light = d.apply(k.answer);
                    if (light == null || light == k.answer || !AnswerSpill.spilled(light)) {
                        continue;
                    }
                    List<Kept> out = new ArrayList<>();
                    Kept now = null;
                    synchronized (this) {
                        if (purges == k.trimmedAt) {                    // an engine purged since: nothing comes back
                            now = putLocked(light, k.engine, k.snapshot, out);
                        } else {
                            out.add(new Kept(light, k.engine, k.snapshot, 0));   // its file goes
                        }
                    }
                    fire(out);                                          // the files of losers and of what this put pushed out go; none is demoted
                    if (now != null && now.answer == light) {
                        demotions.incrementAndGet();                    // a put that lost to another caller is not a demotion
                    }
                } catch (RuntimeException e) {
                    // a demotion that fails leaves the answer evicted, as without one
                }
            }
        } finally {
            DEMOTING.set(false);
        }
    }

    /** What an answer weighs once demoted: its handles only (the weight of an in-place table, and the key's share). */
    static long demotedWeight(Answer a) {
        long b = 64 + 200;
        for (Table t : a.tables()) {
            b += 64 + 512 + 96L * t.schema().columns().size();
        }
        return b;
    }

    /** The answer kept for {@code stampText}, or null. */
    public synchronized Kept get(String stampText) {
        return map.get(stampText);
    }

    /**
     * Keeps a final answer under its own stamp for {@code engine} and {@code snapshot}; returns what is kept for that stamp (the one
     * already there when another caller kept it first), or null when the answer is not kept (interim, no stamp).
     */
    public Kept put(Answer a, String engine, String snapshot) {
        List<Kept> left = new ArrayList<>();
        Kept r;
        synchronized (this) {
            r = putLocked(a, engine, snapshot, left);
        }
        fire(left);
        return r;
    }

    private Kept putLocked(Answer a, String engine, String snapshot, List<Kept> left) {
        if (a == null || a.stamp() == null || a.status() == com.ash.engine.Status.INTERIM) {
            return null;
        }
        String key = a.stamp().text();
        Kept have = map.get(key);
        if (have != null) {
            if (have.answer != a && AnswerSpill.spilled(a) && !sharesATable(have.answer, a)) {
                left.add(new Kept(a, engine, snapshot, 0));             // the loser's file goes (fired after the monitor)
            }
            return have;
        }
        Kept k = new Kept(a, engine, snapshot, weigh(a) + key.length() * 2L + 160);
        long mx = maximumMapped;
        if (k.bytes > maximum || mx > 0 && k.mappedBytes > mx) {        // kept, it would push every other entry out: not kept
            tooLarge(engine, k.bytes);
            left.add(k);                                                // its file, if it has one, goes
            return null;
        }
        map.put(key, k);
        bytes += k.bytes;
        mappedBytes += k.mappedBytes;
        if (k.mappedBytes > 0) {
            mappedEntries++;
        }
        trim(left);
        return k;
    }

    private static boolean sharesATable(Answer x, Answer y) {
        for (Table t : y.tables()) {
            for (Table u : x.tables()) {
                if (t == u) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Counts {@code delta} more bytes for a kept answer (a value derived from it was added); trims when over the maximum. */
    public void grow(Kept k, long delta) {
        List<Kept> left = new ArrayList<>();
        synchronized (this) {
            growLocked(k, delta, left);
        }
        fire(left);
    }

    private void growLocked(Kept k, long delta, List<Kept> left) {
        if (map.get(k.answer.stamp().text()) != k) {
            return;                                                     // evicted meanwhile: nothing counted
        }
        synchronized (k) {
            k.bytes += delta;
        }
        bytes += delta;
        if (k.bytes > maximum) {                                        // with what was derived from it, heavier than the whole cache
            map.remove(k.answer.stamp().text());
            forget(k);
            left.add(k);
            tooLarge(k.engine, k.bytes);
            return;
        }
        trim(left);
    }

    /** Takes a removed entry out of the totals. */
    private void forget(Kept k) {
        bytes -= k.bytes();
        mappedBytes -= k.mappedBytes;
        if (k.mappedBytes > 0) {
            mappedEntries--;
        }
    }

    /** Removes every entry that {@code which} selects (an engine's, a snapshot's, a business date's); returns how many. */
    public int removeIf(Predicate<Kept> which) {
        List<Kept> left = new ArrayList<>();
        synchronized (this) {
            for (Iterator<Kept> it = map.values().iterator(); it.hasNext(); ) {
                Kept k = it.next();
                if (which.test(k)) {
                    it.remove();
                    forget(k);
                    left.add(k);
                }
            }
            purges++;
        }
        fire(left);
        return left.size();
    }

    /** Sets the most bytes kept (the host's memory budget gives each cache its share) and trims to it. */
    public void maximum(long maximumBytes) {
        List<Kept> left = new ArrayList<>();
        synchronized (this) {
            this.maximum = Math.max(1, maximumBytes);
            trim(left);
        }
        fire(left);
    }

    /** Sets the most mapped bytes kept (disk and page cache, never heap; 0: no bound) and trims to it. */
    public void maximumMapped(long maximumBytes) {
        List<Kept> left = new ArrayList<>();
        synchronized (this) {
            this.maximumMapped = Math.max(0, maximumBytes);
            trim(left);
        }
        fire(left);
    }

    public long maximumMapped() {
        return maximumMapped;
    }

    /** The most spilled entries kept (one mapping each). */
    public int maximumMappedEntries() {
        return maximumMappedEntries;
    }

    /** The bytes of answer files the kept entries read in place. */
    public synchronized long mappedBytes() {
        return mappedBytes;
    }

    /** The kept entries that read an answer file. */
    public synchronized int mappedEntries() {
        return mappedEntries;
    }

    public long maximum() {
        return maximum;
    }

    public synchronized long bytes() {
        return bytes;
    }

    public synchronized int size() {
        return map.size();
    }

    /** Entries removed to stay within the maximum since the cache was made. */
    public synchronized long evictions() {
        return evictions;
    }

    /** An answer (with what was derived from it) heavier than the maximum: not kept, counted, and said in the log in words. */
    private void tooLarge(String engine, long weight) {
        oversized++;
        if (oversized > 1 && oversized % 100 != 0) {
            return;                                                     // said the first time and every hundredth
        }
        System.getLogger(AnswerCache.class.getName()).log(System.Logger.Level.WARNING, "engine " + engine + ": an answer of " + (weight >> 20)
                + " MB is heavier than the host's answer cache (" + (maximum >> 20) + " MB) and is not kept: every ask of it runs again; give the "
                + "cache more room (the host's answers setting, or its memory pool)");
    }

    /**
     * Answers not kept since the cache was made because alone they weighed more than the maximum: each pushed every other entry out, so a steady count
     * here means the cache cannot hold an answer that is asked for again and again (its maximum, or its pool's share, is too small).
     */
    public synchronized long oversized() {
        return oversized;
    }

    /** The entries of one engine: their count and bytes. */
    public synchronized long[] of(String engine) {
        long n = 0;
        long b = 0;
        for (Kept k : map.values()) {
            if (k.engine.equals(engine)) {
                n++;
                b += k.bytes();
            }
        }
        return new long[] {n, b};
    }

    private void trim(List<Kept> left) {
        Iterator<Kept> it = map.values().iterator();
        while ((bytes > maximum || maximumMapped > 0 && mappedBytes > maximumMapped || mappedEntries > maximumMappedEntries)
                && map.size() > 1 && it.hasNext()) {
            boolean forBytes = bytes > maximum;                         // only a removal that bytes asked for may be demoted
            Kept k = it.next();
            it.remove();
            forget(k);
            if (forBytes) {
                k.trimmedAt = purges;
            }
            left.add(k);
            evictions++;
        }
    }

    /** An answer's weight: its tables' arrays (8 bytes a number, the texts' characters, the lists' items) and a fixed part per row. */
    public static long weigh(Answer a) {
        long b = 64;
        for (Table t : a.tables()) {
            int rows = t.rows();
            b += 64;
            if (t.inPlace()) {                                          // read from a mapped file: only the handles are on the heap
                b += 512 + 96L * t.schema().columns().size() + (t instanceof AnswerFiles.MappedTable m ? m.heapBytes() : 0);
                continue;
            }
            for (ColumnSchema c : t.schema().columns()) {
                b += 16;
                switch (c.carrier()) {
                    case TEXT -> {
                        String[] s = t.texts(c.name());
                        b += 16L + 4L * rows;
                        // a text held by many rows (a column's name, a desk) is one object in memory: weighed once per column
                        java.util.Set<String> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
                        for (int i = 0; s != null && i < s.length; i++) {
                            if (s[i] != null && seen.add(s[i])) {
                                b += 40 + s[i].length();
                            }
                        }
                    }
                    case INTEGER, NUMBER -> b += 16L + 8L * rows;
                    case FLAG -> b += 16L + rows;
                    case LIST -> {
                        double[][] l = t.lists(c.name());
                        b += 16L + 4L * rows;
                        for (int i = 0; l != null && i < l.length; i++) {
                            b += l[i] == null ? 0 : 16 + 8L * l[i].length;
                        }
                    }
                }
            }
        }
        return b;
    }

    /** The stamps kept now, least recently used first (for a test or an operator's listing). */
    public synchronized List<String> keys() {
        return new ArrayList<>(map.keySet());
    }
}

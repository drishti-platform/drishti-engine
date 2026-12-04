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
import com.ash.engine.Status;
import com.ash.engine.Table;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Keeps a final answer's tables off the heap (specification 13 rule 6): an answer whose heap weight ({@link AnswerCache#weigh}) is at
 * least the threshold is written once to {@code <folder>/<2 hex>/<40 hex of SHA-384 of the stamp text>.ans}, mapped whole, and returned
 * with tables that read the mapping in place ({@link Table#inPlace}); status, missing, stamp and notes stay on the heap.
 *
 * <p><b>The mapping is released by the garbage collector, never by a call.</b> Module code holds answers with no lease, so an explicit
 * unmap could be a read of freed memory. {@link #drop} deletes the file (Linux and macOS: the mapping stays valid until collected;
 * Windows: the delete fails while mapped and is retried by {@link #sweep}); the mapping goes when the last table that reads it is
 * unreachable. A file is never rewritten or truncated, and a name is never reused while its file exists. The folder is the host's own:
 * {@link #clear} at its start and its close.
 */
public final class AnswerSpill {

    /** Deletes a file; injected by a test. */
    @FunctionalInterface
    interface Deleter {
        void delete(Path file) throws IOException;
    }

    private final Path folder;
    private final KeptImages.Mapper mapper;
    private final long threshold;
    private final Deleter deleter;
    private final Set<Path> pending = ConcurrentHashMap.newKeySet();
    private final Set<String> writing = ConcurrentHashMap.newKeySet();
    private final AtomicLong keeps = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();

    /** @param thresholdBytes the heap weight from which an answer is spilled (the host's answers spill threshold, 8 KB by default) */
    public AnswerSpill(Path folder, KeptImages.Mapper mapper, long thresholdBytes) {
        this(folder, mapper, thresholdBytes, Files::deleteIfExists);
    }

    AnswerSpill(Path folder, KeptImages.Mapper mapper, long thresholdBytes, Deleter deleter) {
        this.folder = folder;
        this.mapper = mapper;
        this.threshold = thresholdBytes;
        this.deleter = deleter;
    }

    /**
     * The answer to keep: {@code a} itself when it is interim, has no stamp, is light, is spilled already or cannot be written (counted in
     * {@link #failures}; never thrown); else the same answer with tables read in place from its file.
     */
    public Answer keep(Answer a) {
        return keep(a, threshold);
    }

    /**
     * A light answer the cache is evicting for bytes, written to its file whatever its weight so that it stays askable at the cost of its
     * handles ({@link AnswerCache#demoter}); {@code a} itself when it is spilled already, interim, unstamped or cannot be written.
     */
    public Answer demote(Answer a) {
        return keep(a, 0);
    }

    private Answer keep(Answer a, long minimumWeight) {
        if (keeps.incrementAndGet() % 256 == 0) {
            sweep();
        }
        if (a == null || a.stamp() == null || a.status() == Status.INTERIM || a.tables().isEmpty() || spilled(a)
                || AnswerCache.weigh(a) < minimumWeight) {
            return a;
        }
        String name = name(a.stamp().text());
        Path file = folder.resolve(name.substring(0, 2)).resolve(name + ".ans");
        if (!writing.add(name)) {
            return a;                                                   // another caller is writing this stamp's file
        }
        try {
            if (Files.exists(file)) {
                return a;                                               // a name is never reused while its file exists
            }
            AnswerFiles.write(file, a.tables());
            List<Table> mapped = AnswerFiles.open(file, a.tables(), mapper);
            return new Answer(a.status(), mapped, a.missing(), a.stamp(), a.notes());
        } catch (IOException | RuntimeException e) {
            failures.incrementAndGet();
            try {
                Files.deleteIfExists(file);
            } catch (IOException | RuntimeException x) {
                pending.add(file);
            }
            return a;
        } finally {
            writing.remove(name);
        }
    }

    /** Deletes the file of a spilled answer (the cache evicted it); a delete that fails is retried by {@link #sweep}. Never unmaps. */
    public void drop(Answer a) {
        if (a == null) {
            return;
        }
        Set<Path> files = new HashSet<>();
        for (Table t : a.tables()) {
            if (t instanceof AnswerFiles.MappedTable m) {
                files.add(m.file());
            }
        }
        files.forEach(this::delete);
    }

    private void delete(Path file) {
        try {
            deleter.delete(file);
            pending.remove(file);
        } catch (IOException | RuntimeException e) {
            pending.add(file);
        }
    }

    /** Retries the deletes that failed. */
    public void sweep() {
        for (Path f : new ArrayList<>(pending)) {
            delete(f);
        }
    }

    /** Empties the folder (the host's start and close). A file that cannot be deleted (mapped, on Windows) is left to the next start. */
    public void clear() {
        pending.clear();
        if (!Files.isDirectory(folder)) {
            return;
        }
        try (Stream<Path> s = Files.walk(folder)) {
            s.sorted(java.util.Comparator.reverseOrder()).filter(p -> !p.equals(folder)).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException | RuntimeException e) {
                    // left for the next start
                }
            });
        } catch (IOException | RuntimeException e) {
            // the folder is the host's own: nothing else reads it
        }
    }

    /** Answers that could not be written to a file and were kept on the heap instead. */
    public long failures() {
        return failures.get();
    }

    /** The bytes of the file {@code a}'s tables read; 0 for an answer on the heap. */
    public static long mappedBytes(Answer a) {
        long n = 0;
        Set<Path> seen = new HashSet<>();
        for (Table t : a.tables()) {
            if (t instanceof AnswerFiles.MappedTable m && seen.add(m.file())) {
                n += m.fileBytes();
            }
        }
        return n;
    }

    /** True when any table of {@code a} is read in place from an answer file. */
    public static boolean spilled(Answer a) {
        for (Table t : a.tables()) {
            if (t instanceof AnswerFiles.MappedTable) {
                return true;
            }
        }
        return false;
    }

    private static String name(String stampText) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-384").digest(stampText.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder(40);
            for (int i = 0; b.length() < 40; i++) {
                b.append(Character.forDigit((d[i] >> 4) & 15, 16)).append(Character.forDigit(d[i] & 15, 16));
            }
            return b.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

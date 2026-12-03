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

import static org.assertj.core.api.Assertions.assertThat;

import com.ash.engine.Answer;
import com.ash.engine.Status;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The lifetime of a mapped answer (the one deep step of 0.1.2): nothing ever unmaps; a reader that holds an answer after the cache has
 * evicted it, its file deleted and the collector run, reads the same sums to the end.
 */
class MappedAnswerSurvivesEvictionTest {

    @Test
    void aReaderOutlivesTheEvictionAndTheFileDelete(@TempDir Path dir) throws Exception {
        AnswerSpill spill = new AnswerSpill(dir, KeptImages.Mapper.JDK, 0);
        AnswerCache cache = new AnswerCache(1L << 30);
        cache.onEvict(k -> spill.drop(k.answer()));
        long one = AnswerSpill.mappedBytes(spill.keep(AnswerSpillTest.answer("probe", 2000, Status.COMPLETE)));
        spill.clear();
        cache.maximumMapped(8 * one + one / 2);
        List<Answer> all = new ArrayList<>();
        AtomicReference<Answer> first = new AtomicReference<>();
        for (int i = 0; i < 64; i++) {
            Answer k = spill.keep(AnswerSpillTest.answer("a" + i, 2000, Status.COMPLETE));
            assertThat(AnswerSpill.spilled(k)).isTrue();
            if (i == 0) {
                first.set(k);
            }
            all.add(k);
            cache.put(k, "e", "date=" + i);
        }
        assertThat(cache.mappedEntries()).isLessThanOrEqualTo(8);
        assertThat(cache.get(first.get().stamp().text())).as("the first left long ago").isNull();
        String col = first.get().tables().get(0).schema().columns().get(0).name();
        assertThat(first.get().tables().get(0).schema().column("numR")).isNotNull();
        double expected = sum(first.get());
        AtomicBoolean stop = new AtomicBoolean();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        AtomicReference<Double> wrong = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            try {
                while (!stop.get()) {
                    double s = sum(first.get());
                    if (s != expected) {
                        wrong.set(s);
                    }
                }
            } catch (Throwable t) {
                failed.set(t);
            }
        });
        reader.start();
        long end = System.nanoTime() + 2_000_000_000L;
        int i = 64;
        while (System.nanoTime() < end) {
            Answer k = spill.keep(AnswerSpillTest.answer("b" + i, 2000, Status.COMPLETE));
            cache.put(k, "e", "date=" + i++);
            if (i % 8 == 0) {
                System.gc();
            }
        }
        for (int g = 0; g < 20; g++) {
            System.gc();
        }
        stop.set(true);
        reader.join();
        assertThat(failed.get()).isNull();
        assertThat(wrong.get()).isNull();
        assertThat(sum(first.get())).isEqualTo(expected);
        assertThat(col).isNotEmpty();
        cache.removeIf(k -> true);
        all.clear();
        assertThat(AnswerSpillTest.files(dir)).as("the files of evicted entries are gone").isEmpty();
    }

    private static double sum(Answer a) {
        double s = 0;
        java.nio.DoubleBuffer b = a.tables().get(0).columns().numbers("numR");
        for (int i = 0; i < b.remaining(); i++) {
            s += Double.isNaN(b.get(i)) ? 0 : b.get(i) % 1_000_003;
        }
        return s;
    }
}

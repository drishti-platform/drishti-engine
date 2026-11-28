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
import com.ash.engine.ColumnSchema;
import com.ash.engine.Stamp;
import com.ash.engine.Status;
import com.ash.engine.Table;
import com.ash.engine.TableSchema;
import com.ash.engine.Tables;
import java.util.List;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class AnswerCacheTest {

    private static Answer answer(String request, int rows, Status status) {
        TableSchema schema = new TableSchema("t", List.of(new ColumnSchema("X", "number", false, true, null, null, null)), List.of(), List.of());
        Tables.Builder b = Tables.of(schema);
        for (int i = 0; i < rows; i++) {
            b.row((double) i);
        }
        Table t = b.build();
        return new Answer(status, List.of(t), List.of(), new Stamp("e", "1", "d", "o", new TreeMap<>(), request, 0), List.of());
    }

    @Test
    void keptByStampWeighedInBytesLeastRecentlyUsedOutFirst() {
        AnswerCache c = new AnswerCache(1 << 20);
        AnswerCache.Kept a = c.put(answer("a", 10_000, Status.COMPLETE), "e", "date=2026-01-13");
        assertThat(a.bytes()).as("10,000 numbers").isGreaterThan(80_000);
        assertThat(c.get(a.answer().stamp().text())).isSameAs(a);
        assertThat(c.put(answer("a", 10_000, Status.COMPLETE), "e", "date=2026-01-13")).as("the one kept first").isSameAs(a);
        c.grow(a, 1000);
        assertThat(c.bytes()).isEqualTo(a.bytes());
        c.put(answer("b", 10_000, Status.COMPLETE), "e", "date=2026-01-14");
        c.get(a.answer().stamp().text());                                     // a used last: b leaves first
        c.maximum(a.bytes() + 10);
        assertThat(c.size()).isEqualTo(1);
        assertThat(c.get(a.answer().stamp().text())).isSameAs(a);
        assertThat(c.evictions()).isEqualTo(1);
        assertThat(c.put(answer("i", 1, Status.INTERIM), "e", "date=2026-01-13")).as("an interim answer is never kept").isNull();
        assertThat(c.removeIf(k -> k.snapshot().equals("date=2026-01-13"))).isEqualTo(1);
        assertThat(c.bytes()).isZero();
    }

    /**
     * An answer heavier than the whole cache (the 100,000-position index against a share of the pool) is not kept and never pushes the
     * others out: three small answers asked round robin with it hit from their second round, nothing is evicted, the heavy one is counted.
     */
    @Test
    void anAnswerHeavierThanTheCacheIsNotKeptAndNeverFlushesTheOthers() {
        AnswerCache c = new AnswerCache(200_000);
        int hits = 0;
        for (int round = 0; round < 2; round++) {
            assertThat(c.put(answer("index", 100_000, Status.COMPLETE), "e", "date=2026-09-30")).as("800 KB of numbers: not kept").isNull();
            for (String r : List.of("a", "b", "c")) {
                Answer a = answer(r, 1_000, Status.COMPLETE);
                if (c.get(a.stamp().text()) != null) {
                    hits++;
                } else {
                    c.put(a, "e", "date=2026-09-30");
                }
            }
        }
        assertThat(hits).as("the small answers' second round").isEqualTo(3);
        assertThat(c.evictions()).isZero();
        assertThat(c.oversized()).isEqualTo(2);
        AnswerCache.Kept k = c.get(answer("a", 1_000, Status.COMPLETE).stamp().text());
        c.grow(k, 300_000);                                                   // what was derived from it makes it heavier than the cache
        assertThat(c.get(k.answer().stamp().text())).as("it leaves alone").isNull();
        assertThat(c.size()).isEqualTo(2);
        assertThat(c.oversized()).isEqualTo(3);
    }

    /** A text many rows hold (a column's name in a long-form table) is one object: weighed once, not once a row. */
    @Test
    void aTextHeldByManyRowsIsWeighedOnce() {
        TableSchema schema = new TableSchema("t", List.of(ColumnSchema.of("COLUMN", "string", false)), List.of(), List.of());
        String name = "SOME_COLUMN_NAME";
        Tables.Builder shared = Tables.of(schema);
        Tables.Builder distinct = Tables.of(schema);
        for (int i = 0; i < 10_000; i++) {
            shared.row(name);
            distinct.row(new String(name.toCharArray()));
        }
        Stamp st = new Stamp("e", "1", "d", "o", new TreeMap<>(), "r", 0);
        long one = AnswerCache.weigh(new Answer(Status.COMPLETE, List.of(shared.build()), List.of(), st, List.of()));
        long many = AnswerCache.weigh(new Answer(Status.COMPLETE, List.of(distinct.build()), List.of(), st, List.of()));
        assertThat(one).isLessThan(50_000);
        assertThat(many).isGreaterThan(500_000);
    }
}

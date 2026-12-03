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
import com.ash.engine.Missing;
import com.ash.engine.Stamp;
import com.ash.engine.Status;
import com.ash.engine.Table;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link AnswerSpill}: the threshold, the file, the failures that fall back to the heap, and the delete that is retried. */
class AnswerSpillTest {

    static Answer answer(String request, int rows, Status status) {
        Table t = AnswerFilesRoundTripTest.randomTable(new Random(request.hashCode()), "t", rows);
        return new Answer(status, List.of(t), List.of(), new Stamp("e", "1", "d", "o", new TreeMap<>(), request, 0), List.of("note"));
    }

    static List<Path> files(Path dir) throws IOException {
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(Files::isRegularFile).toList();
        }
    }

    @Test
    void underTheThresholdTheSameObjectAtItAFileAndTablesInPlace(@TempDir Path dir) throws Exception {
        Answer a = answer("a", 500, Status.COMPLETE);
        long w = AnswerCache.weigh(a);
        AnswerSpill under = new AnswerSpill(dir, KeptImages.Mapper.JDK, w + 1);
        assertThat(under.keep(a)).isSameAs(a);
        assertThat(files(dir)).isEmpty();
        AnswerSpill spill = new AnswerSpill(dir, KeptImages.Mapper.JDK, w);
        Answer k = spill.keep(a);
        assertThat(k).isNotSameAs(a);
        assertThat(k.stamp()).isEqualTo(a.stamp());
        assertThat(k.status()).isEqualTo(Status.COMPLETE);
        assertThat(k.notes()).containsExactly("note");
        assertThat(AnswerSpill.spilled(k)).isTrue();
        assertThat(AnswerSpill.spilled(a)).isFalse();
        assertThat(k.tables().get(0).inPlace()).isTrue();
        List<Path> fs = files(dir);
        assertThat(fs).hasSize(1);
        assertThat(fs.get(0).getParent().getFileName().toString()).hasSize(2);
        assertThat(fs.get(0).getFileName().toString()).matches("[0-9a-f]{40}\\.ans");
        assertThat(AnswerSpill.mappedBytes(k)).isEqualTo(Files.size(fs.get(0))).isPositive();
        assertThat(AnswerSpill.mappedBytes(a)).isZero();
        AnswerFilesRoundTripTest.assertSame(a.tables().get(0), k.tables().get(0));
        assertThat(spill.keep(k)).as("already spilled").isSameAs(k);
        assertThat(spill.keep(a)).as("a name is not reused while its file exists").isSameAs(a);
        assertThat(AnswerCache.weigh(k)).isEqualTo(64 + 64 + 512 + 96L * a.tables().get(0).schema().columns().size()
                + ((AnswerFiles.MappedTable) k.tables().get(0)).heapBytes());
    }

    @Test
    void anInterimAnswerOrOneWithoutAStampIsNeverSpilled(@TempDir Path dir) throws Exception {
        AnswerSpill spill = new AnswerSpill(dir, KeptImages.Mapper.JDK, 0);
        Answer interim = answer("i", 100, Status.INTERIM);
        assertThat(spill.keep(interim)).isSameAs(interim);
        Answer none = new Answer(Status.COMPLETE, answer("n", 100, Status.COMPLETE).tables(), List.of(), null, List.of());
        assertThat(spill.keep(none)).isSameAs(none);
        assertThat(spill.keep(null)).isNull();
        assertThat(files(dir)).isEmpty();
    }

    @Test
    void dropDeletesTheFileAndAFailedDeleteIsRetriedBySweep(@TempDir Path dir) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AnswerSpill spill = new AnswerSpill(dir, KeptImages.Mapper.JDK, 0, f -> {
            if (calls.incrementAndGet() == 1) {
                throw new IOException("mapped (windows)");
            }
            Files.deleteIfExists(f);
        });
        Answer k = spill.keep(answer("a", 50, Status.COMPLETE));
        assertThat(AnswerSpill.spilled(k)).isTrue();
        spill.drop(k);
        assertThat(files(dir)).as("the first delete failed").hasSize(1);
        spill.sweep();
        assertThat(files(dir)).isEmpty();
        assertThat(calls.get()).isEqualTo(2);
        spill.sweep();
        assertThat(calls.get()).as("nothing pending").isEqualTo(2);
    }

    @Test
    void clearLeavesTheFolderEmpty(@TempDir Path dir) throws Exception {
        AnswerSpill spill = new AnswerSpill(dir.resolve("answers"), KeptImages.Mapper.JDK, 0);
        spill.clear();                                                  // a folder that is not there yet
        for (String r : List.of("a", "b", "c")) {
            assertThat(AnswerSpill.spilled(spill.keep(answer(r, 40, Status.COMPLETE)))).isTrue();
        }
        assertThat(files(dir.resolve("answers"))).hasSize(3);
        spill.clear();
        assertThat(files(dir.resolve("answers"))).isEmpty();
    }

    @Test
    void aWriteThatFailsKeepsTheHeapAnswerAndCounts(@TempDir Path dir) throws Exception {
        Path notAFolder = dir.resolve("file");
        Files.writeString(notAFolder, "x");                             // the answers folder cannot be made
        AnswerSpill spill = new AnswerSpill(notAFolder, KeptImages.Mapper.JDK, 0);
        Answer a = answer("a", 40, Status.COMPLETE);
        assertThat(spill.keep(a)).isSameAs(a);
        assertThat(spill.failures()).isEqualTo(1);
        AnswerSpill refusingMapper = new AnswerSpill(dir.resolve("m"), (ch, o, l) -> {
            throw new IOException("no mapping");
        }, 0);
        assertThat(refusingMapper.keep(a)).isSameAs(a);
        assertThat(refusingMapper.failures()).isEqualTo(1);
        assertThat(files(dir.resolve("m"))).as("a failed spill leaves no file").isEmpty();
    }

    @Test
    void aTableOverOneGigabyteOfPartsStaysOnTheHeap(@TempDir Path dir) throws Exception {
        // a text column whose data part passes 1 GB: 17 texts of 64 MB each, shared (one array of one reference)
        String big = "x".repeat(64 << 20);
        String[] v = new String[17];
        java.util.Arrays.fill(v, big);
        com.ash.engine.TableSchema s = new com.ash.engine.TableSchema("b", List.of(com.ash.engine.ColumnSchema.of("t", "string", false)), List.of(), List.of());
        Table t = com.ash.engine.Tables.of(s).columns(java.util.Map.of("t", v)).build();
        Answer a = new Answer(Status.COMPLETE, List.of(t), List.<Missing>of(), new Stamp("e", "1", "d", "o", new TreeMap<>(), "big", 0), List.of());
        AnswerSpill spill = new AnswerSpill(dir, KeptImages.Mapper.JDK, 0);
        assertThat(spill.keep(a)).isSameAs(a);
        assertThat(spill.failures()).isEqualTo(1);
        assertThat(files(dir)).isEmpty();
    }
}

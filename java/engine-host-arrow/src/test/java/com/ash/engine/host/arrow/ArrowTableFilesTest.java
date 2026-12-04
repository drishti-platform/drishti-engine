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
package com.ash.engine.host.arrow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ash.engine.Batch;
import com.ash.engine.BatchSink;
import com.ash.engine.ColumnSchema;
import com.ash.engine.Control;
import com.ash.engine.EngineException;
import com.ash.engine.EngineException.Kind;
import com.ash.engine.GroupScan;
import com.ash.engine.InputTable;
import com.ash.engine.Scan;
import com.ash.engine.Table;
import com.ash.engine.TableFiles;
import com.ash.engine.TableSchema;
import com.ash.engine.VectorScan;
import com.ash.engine.VectorSink;
import com.ash.engine.host.Budget;
import com.ash.engine.host.HostControl;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.Float4Vector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.dictionary.Dictionary;
import org.apache.arrow.vector.dictionary.DictionaryProvider;
import org.apache.arrow.vector.ipc.ArrowStreamReader;
import org.apache.arrow.vector.ipc.ArrowStreamWriter;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.DictionaryEncoding;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The host's table files (API 0.1.3) over the official Arrow library: both directions, the limits, the memory, the refusals. */
class ArrowTableFilesTest {

    static final List<ColumnSchema> COLS = List.of(ColumnSchema.of("t", "string", true), ColumnSchema.of("i", "integer", true),
            ColumnSchema.of("n", "number", true), ColumnSchema.of("f", "boolean", true));

    @TempDir
    Path work;

    private ArrowTableFiles.Root root;
    private Budget budget;
    private ArrowTableFiles files;

    @BeforeEach
    void up() {
        root = new ArrowTableFiles.Root(256L << 20);
        budget = new Budget(512L << 20);
        files = new ArrowTableFiles(budget, work, "t1", root);
    }

    @AfterEach
    void down() {
        assertThat(root.allocated()).as("the one parent holds nothing after the call").isZero();
        assertThat(budget.used()).as("the budget is back to its start").isZero();
        root.close();
    }

    /** Row i: text null at i%7==0, integer null at i%5==0, number null at i%11==0, flag null at i%13==0. */
    record Fake(int count, int chunk, boolean knownRows) implements InputTable {
        public String name() { return "fake"; }
        public boolean present() { return true; }
        public Set<String> columns() { return Set.of("t", "i", "n", "f"); }
        public String stamp() { return "s"; }
        public long rows() { return knownRows ? count : -1; }
        public void scan(Scan scan, BatchSink sink) throws EngineException {
            for (int from = 0; from < count; from += chunk) {
                int n = Math.min(chunk, count - from);
                int base = from;
                sink.batch(new Batch() {
                    public int rows() { return n; }
                    public String[] texts(String c) { String[] a = new String[n]; for (int k = 0; k < n; k++) { a[k] = "t" + (base + k) + "é"; } return a; }
                    public long[] integers(String c) { long[] a = new long[n]; for (int k = 0; k < n; k++) { a[k] = base + k; } return a; }
                    public double[] numbers(String c) { double[] a = new double[n]; for (int k = 0; k < n; k++) { a[k] = (base + k) / 2.0; } return a; }
                    public boolean[] flags(String c) { boolean[] a = new boolean[n]; for (int k = 0; k < n; k++) { a[k] = (base + k) % 2 == 0; } return a; }
                    public boolean isNull(String c, int k) {
                        int r = base + k;
                        return switch (c) { case "t" -> r % 7 == 0; case "i" -> r % 5 == 0; case "n" -> r % 11 == 0; default -> r % 13 == 0; };
                    }
                });
            }
        }
        public void vectors(VectorScan scan, VectorSink sink) { throw new UnsupportedOperationException(); }
        public boolean offers(GroupScan scan) { return false; }
        public void groups(GroupScan scan, BatchSink sink) { throw new UnsupportedOperationException(); }
    }

    /** One text column of 400-byte cells: a 65,536-row batch of it needs more than a call's 16 MB. */
    record Wide(int count) implements InputTable {
        static final String CELL = "w".repeat(396);
        public String name() { return "wide"; }
        public boolean present() { return true; }
        public Set<String> columns() { return Set.of("t"); }
        public String stamp() { return "s"; }
        public long rows() { return count; }
        public void scan(Scan scan, BatchSink sink) throws EngineException {
            sink.batch(new Batch() {
                public int rows() { return count; }
                public String[] texts(String c) { String[] a = new String[count]; for (int k = 0; k < count; k++) { a[k] = CELL + String.format("%04d", k % 10_000); } return a; }
                public long[] integers(String c) { throw new UnsupportedOperationException(); }
                public double[] numbers(String c) { throw new UnsupportedOperationException(); }
                public boolean[] flags(String c) { throw new UnsupportedOperationException(); }
                public boolean isNull(String c, int k) { return false; }
            });
        }
        public void vectors(VectorScan scan, VectorSink sink) { throw new UnsupportedOperationException(); }
        public boolean offers(GroupScan scan) { return false; }
        public void groups(GroupScan scan, BatchSink sink) { throw new UnsupportedOperationException(); }
    }

    @Test
    void aWideTextColumnIsWrittenInSmallerBatchesAndReadsBackEqual() throws Exception {
        List<ColumnSchema> one = List.of(ColumnSchema.of("t", "string", true));
        Path f = work.resolve("wide.arrows");
        assertThat(files.write(new Wide(65_536), one, f, 1_000_000, open()).rows()).isEqualTo(65_536);
        Table t = files.read(f, schema(one), 1_000_000, open());
        assertThat(t.rows()).isEqualTo(65_536);
        assertThat(t.value("t", 65_535)).isEqualTo(Wide.CELL + String.format("%04d", 65_535 % 10_000));
        assertThat(t.value("t", 0)).isEqualTo(Wide.CELL + "0000");
    }

    private static TableSchema schema(List<ColumnSchema> cols) {
        return new TableSchema("out", cols, List.of(), List.of());
    }

    private static HostControl open() {
        return HostControl.open();
    }

    @Test
    void everyCarrierWithNullsIsReadBackByThePlainOfficialReader() throws Exception {
        Path f = work.resolve("a.arrows");
        TableFiles.Written w = files.write(new Fake(100, 100, true), COLS, f, 1000, open());
        assertThat(w.rows()).isEqualTo(100);
        assertThat(w.bytes()).isEqualTo(Files.size(f));
        try (RootAllocator a = new RootAllocator(); FileChannel ch = FileChannel.open(f); ArrowStreamReader r = new ArrowStreamReader(ch, a)) {
            assertThat(r.getVectorSchemaRoot().getSchema().getFields()).extracting(Field::getName).containsExactly("t", "i", "n", "f");
            assertThat(r.getVectorSchemaRoot().getSchema().getFields()).allMatch(Field::isNullable);
            assertThat(r.loadNextBatch()).isTrue();
            VectorSchemaRoot root = r.getVectorSchemaRoot();
            assertThat(root.getRowCount()).isEqualTo(100);
            VarCharVector t = (VarCharVector) root.getVector("t");
            BigIntVector i = (BigIntVector) root.getVector("i");
            Float8Vector n = (Float8Vector) root.getVector("n");
            BitVector fl = (BitVector) root.getVector("f");
            for (int k = 0; k < 100; k++) {
                assertThat(t.isNull(k)).isEqualTo(k % 7 == 0);
                assertThat(i.isNull(k)).isEqualTo(k % 5 == 0);
                assertThat(n.isNull(k)).isEqualTo(k % 11 == 0);
                assertThat(fl.isNull(k)).isEqualTo(k % 13 == 0);
                if (k % 7 != 0) {
                    assertThat(new String(t.get(k), java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("t" + k + "é");
                }
                if (k % 5 != 0) {
                    assertThat(i.get(k)).isEqualTo(k);
                }
                if (k % 11 != 0) {
                    assertThat(n.get(k)).isEqualTo(k / 2.0);
                }
                if (k % 13 != 0) {
                    assertThat(fl.get(k) == 1).isEqualTo(k % 2 == 0);
                }
            }
            assertThat(r.loadNextBatch()).isFalse();
        }
    }

    @Test
    void twoReadsOfTheSameFileAtOnceDoNotCollide() throws Exception {
        Path f = work.resolve("same.arrows");
        plain(f, 3_000);
        java.util.concurrent.ExecutorService ex = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            List<java.util.concurrent.Future<Integer>> all = new ArrayList<>();
            for (int th = 0; th < 2; th++) {
                all.add(ex.submit(() -> {
                    int bad = 0;
                    for (int r = 0; r < 50; r++) {
                        Table t = files.read(f, schema(COLS), 100_000, open());
                        if (t.rows() != 3_000) {
                            bad++;
                            continue;
                        }
                        for (int k = 0; k < 3_000; k += 7) {
                            if (k % 5 != 0 && !Long.valueOf(k).equals(t.value("i", k))) {
                                bad++;
                            }
                            if (k % 7 != 0 && !("t" + k + "\u00e9").equals(t.value("t", k))) {
                                bad++;
                            }
                        }
                    }
                    return bad;
                }));
            }
            for (var fu : all) {
                assertThat(fu.get()).isZero();
            }
        } finally {
            ex.shutdownNow();
        }
    }

    @Test
    void aBatchThatCanNeverFitItsAllocatorIsALimitInWordsNotBusy() throws Exception {
        List<ColumnSchema> one = List.of(ColumnSchema.of("t", "string", true));
        Path f = work.resolve("big.arrows");
        Schema schema = new Schema(List.of(new Field("t", FieldType.nullable(ArrowType.Utf8.INSTANCE), null)));
        byte[] cell = "x".repeat(400).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try (BufferAllocator a = new RootAllocator(); VectorSchemaRoot r = VectorSchemaRoot.create(schema, a);
                FileChannel ch = FileChannel.open(f, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                ArrowStreamWriter w = new ArrowStreamWriter(r, null, ch)) {
            w.start();
            VarCharVector v = (VarCharVector) r.getVector("t");
            v.allocateNew();
            for (int k = 0; k < 65_536; k++) {
                v.setSafe(k, cell);                                  // about 26 MB in one batch, over the 16 MB limit
            }
            v.setValueCount(65_536);
            r.setRowCount(65_536);
            w.writeBatch();
            w.end();
        }
        assertThatThrownBy(() -> files.read(f, schema(one), 1_000_000, open()))
                .isInstanceOfSatisfying(EngineException.class, e -> {
                    assertThat(e.kind()).isEqualTo(Kind.LIMIT);
                    assertThat(e.code()).isEqualTo("ENG-7008");
                    assertThat(e.detail()).doesNotContainKey("retry-after-seconds");
                    assertThat(e.getMessage()).contains("65,536 rows");
                });
    }

    @Test
    void aFileFromThePlainWriterIsReadAsAnInPlaceTable() throws Exception {
        Path f = work.resolve("b.arrows");
        plain(f, 70_000);                                               // two batches of the reader's own size
        Table t = files.read(f, schema(COLS), 1_000_000, open());
        assertThat(t.inPlace()).isTrue();
        assertThat(t.rows()).isEqualTo(70_000);
        for (int k : new int[] {0, 1, 5, 7, 11, 13, 65_535, 65_536, 69_999}) {
            assertThat(t.isNull("t", k)).isEqualTo(k % 7 == 0);
            assertThat(t.isNull("i", k)).isEqualTo(k % 5 == 0);
            assertThat(t.isNull("n", k)).isEqualTo(k % 11 == 0);
            assertThat(t.isNull("f", k)).isEqualTo(k % 13 == 0);
            if (k % 7 != 0) {
                assertThat(t.value("t", k)).isEqualTo("t" + k + "é");
            }
            if (k % 5 != 0) {
                assertThat(t.value("i", k)).isEqualTo((long) k);
            }
            if (k % 11 != 0) {
                assertThat(t.value("n", k)).isEqualTo(k / 2.0);
            }
            if (k % 13 != 0) {
                assertThat(t.value("f", k)).isEqualTo(k % 2 == 0);
            }
        }
        assertThat(t.columns().rows()).isEqualTo(70_000);
        assertThat(Files.exists(work.resolve("b.arrows.spill"))).as("the spill folder is removed").isFalse();
    }

    @Test
    void whatTheServiceWritesTheServiceReads() throws Exception {
        Path f = work.resolve("c.arrows");
        files.write(new Fake(150_000, 40_000, false), COLS, f, 1_000_000, open());      // more than one batch
        int batches = 0;
        try (RootAllocator a = new RootAllocator(); FileChannel ch = FileChannel.open(f); ArrowStreamReader r = new ArrowStreamReader(ch, a)) {
            while (r.loadNextBatch()) {
                assertThat(r.getVectorSchemaRoot().getRowCount()).isLessThanOrEqualTo(ArrowTableFiles.BATCH_ROWS);
                batches++;
            }
        }
        assertThat(batches).isGreaterThanOrEqualTo(3);
        Table t = files.read(f, schema(COLS), 1_000_000, open());
        assertThat(t.rows()).isEqualTo(150_000);
        assertThat(t.value("t", 149_999)).isEqualTo("t149999é");
        assertThat(t.value("i", 99_995)).isNull();
        assertThat(t.value("i", 99_998)).isEqualTo(99_998L);
        assertThat(t.value("n", 3)).isEqualTo(1.5);
        assertThat(t.value("f", 4)).isEqualTo(true);
        assertThat(t.value("f", 13)).isNull();
    }

    @Test
    void maxRowsIsRefusedWhenKnownBeforeReadingAndWhenCountedAndNothingIsLeft() throws Exception {
        Path f = work.resolve("d.arrows");
        assertThatThrownBy(() -> files.write(new Fake(500, 100, true), COLS, f, 499, open())).isInstanceOfSatisfying(EngineException.class, e -> {
            assertThat(e.code()).isEqualTo("ENG-7008");
            assertThat(e.kind()).isEqualTo(Kind.LIMIT);
        });
        assertThat(f).doesNotExist();
        assertThatThrownBy(() -> files.write(new Fake(500, 100, false), COLS, f, 499, open()))
                .isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.code()).isEqualTo("ENG-7008"));
        assertThat(f).as("the partial file is removed").doesNotExist();
    }

    @Test
    void aCancelledWriteStopsAndLeavesNoFile() {
        Path f = work.resolve("e.arrows");
        int[] checks = {0};
        Control c = new Control() {
            public boolean cancelled() { return false; }
            public void check() throws EngineException {
                if (++checks[0] > 3) {
                    throw new EngineException("ENG-5010", Kind.CANCELLED, "cancelled");
                }
            }
            public Instant deadline() { return null; }
            public void progress(double fraction, String words) { }
            public void interim(com.ash.engine.Answer answer) { }
        };
        assertThatThrownBy(() -> files.write(new Fake(1000, 100, true), COLS, f, 5000, c))
                .isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.code()).isEqualTo("ENG-5010"));
        assertThat(f).doesNotExist();
    }

    @Test
    void aPathOutsideTheWorkFolderIsRefused(@TempDir Path other) {
        assertThatThrownBy(() -> files.write(new Fake(5, 5, true), COLS, other.resolve("x.arrows"), 10, open()))
                .isInstanceOfSatisfying(EngineException.class, e -> {
                    assertThat(e.code()).isEqualTo("ENG-7010");
                    assertThat(e.getMessage()).contains("not under the engine's work folder");
                });
        assertThatThrownBy(() -> files.write(new Fake(5, 5, true), COLS, work.resolve("../x.arrows"), 10, open()))
                .isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.code()).isEqualTo("ENG-7010"));
        assertThatThrownBy(() -> files.read(other.resolve("x.arrows"), schema(COLS), 10, open()))
                .isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.code()).isEqualTo("ENG-7010"));
    }

    @Test
    void aListColumnIsRefusedInWordsOnBothSides() {
        List<ColumnSchema> cols = List.of(ColumnSchema.of("v", "list", true));
        assertThatThrownBy(() -> files.write(new Fake(5, 5, true), cols, work.resolve("l.arrows"), 10, open()))
                .isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.getMessage()).contains("is a list"));
        assertThatThrownBy(() -> files.read(work.resolve("l.arrows"), schema(cols), 10, open()))
                .isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.getMessage()).contains("is a list"));
    }

    @Test
    void aBudgetTooSmallIsEng5002AndTheNextCallWorks() throws Exception {
        ArrowTableFiles tight = new ArrowTableFiles(new Budget(1L << 20), work, "t2", root);
        assertThatThrownBy(() -> tight.write(new Fake(5, 5, true), COLS, work.resolve("g.arrows"), 10, open()))
                .isInstanceOfSatisfying(EngineException.class, e -> {
                    assertThat(e.code()).isEqualTo("ENG-5002");
                    assertThat(e.kind()).isEqualTo(Kind.LIMIT);
                });
        assertThat(files.write(new Fake(5, 5, true), COLS, work.resolve("g.arrows"), 10, open()).rows()).isEqualTo(5);
    }

    @Test
    void aParentOverItsCapIsBusyNotALargerLimit() {
        try (ArrowTableFiles.Root small = new ArrowTableFiles.Root(1L << 20)) {
            ArrowTableFiles f = new ArrowTableFiles(budget, work, "t3", small);
            assertThatThrownBy(() -> f.write(new Fake(60_000, 60_000, true), COLS, work.resolve("h.arrows"), 100_000, open()))
                    .isInstanceOfSatisfying(EngineException.class, e -> {
                        assertThat(e.code()).isEqualTo("ENG-7007");
                        assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE);
                        assertThat(e.retry()).isTrue();
                    });
            assertThat(small.allocated()).isZero();
        }
        assertThat(work.resolve("h.arrows")).doesNotExist();
    }

    @Test
    void aBadFileIsAnEngineExceptionEachTime() throws Exception {
        Path f = work.resolve("i.arrows");
        plain(f, 100);
        assertBad(f, schema(List.of(ColumnSchema.of("t", "integer", true))), "not an integer");                  // wrong type
        assertBad(f, schema(List.of(ColumnSchema.of("zzz", "string", true))), "is not in the file");              // missing column
        byte[] all = Files.readAllBytes(f);
        Path cut = work.resolve("cut.arrows");
        Files.write(cut, java.util.Arrays.copyOf(all, all.length / 2));
        assertBad(cut, schema(COLS), "not a readable Arrow stream");                                              // truncated
        Path junk = work.resolve("junk.arrows");
        Files.write(junk, "this is not arrow".getBytes());
        assertBad(junk, schema(COLS), "not a readable Arrow stream");
        assertBad(work.resolve("none.arrows"), schema(COLS), "no such file");
        assertThatThrownBy(() -> files.read(f, schema(COLS), 99, open())).isInstanceOfSatisfying(EngineException.class, e -> {
            assertThat(e.code()).isEqualTo("ENG-7008");                                                           // over maxRows
            assertThat(e.kind()).isEqualTo(Kind.LIMIT);
        });
    }

    private void assertBad(Path f, TableSchema s, String words) {
        assertThatThrownBy(() -> files.read(f, s, 1000, open())).isInstanceOfSatisfying(EngineException.class, e -> {
            assertThat(e.code()).isEqualTo("ENG-7009");
            assertThat(e.getMessage()).contains(words);
        });
        assertThat(work.resolve(f.getFileName() + ".spill")).doesNotExist();
    }

    @Test
    void narrowIntegersAndFloat32AreWidenedAndDictionaryTextIsDecoded() throws Exception {
        Path f = work.resolve("w.arrows");
        try (RootAllocator a = new RootAllocator()) {
            Field small = new Field("i", FieldType.nullable(new ArrowType.Int(32, true)), null);
            Field single = new Field("n", FieldType.nullable(new ArrowType.FloatingPoint(FloatingPointPrecision.SINGLE)), null);
            DictionaryEncoding enc = new DictionaryEncoding(7, false, new ArrowType.Int(32, true));
            Field coded = new Field("t", new FieldType(true, new ArrowType.Int(32, true), enc), null);
            Schema schema = new Schema(List.of(small, single, coded));
            VarCharVector words = new VarCharVector("dict", a);
            words.allocateNew();
            words.setSafe(0, "red".getBytes());
            words.setSafe(1, "green".getBytes());
            words.setValueCount(2);
            DictionaryProvider.MapDictionaryProvider provider = new DictionaryProvider.MapDictionaryProvider();
            provider.put(new Dictionary(words, enc));
            try (VectorSchemaRoot root = VectorSchemaRoot.create(schema, a);
                    FileChannel ch = FileChannel.open(f, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    ArrowStreamWriter w = new ArrowStreamWriter(root, provider, ch)) {
                IntVector i = (IntVector) root.getVector("i");
                Float4Vector n = (Float4Vector) root.getVector("n");
                IntVector t = (IntVector) root.getVector("t");
                i.allocateNew(3);
                n.allocateNew(3);
                t.allocateNew(3);
                for (int k = 0; k < 3; k++) {
                    i.set(k, 10 + k);
                    n.set(k, 0.5f * k);
                    t.set(k, k % 2);
                }
                t.setNull(2);
                i.setValueCount(3);
                n.setValueCount(3);
                t.setValueCount(3);
                root.setRowCount(3);
                w.start();
                w.writeBatch();
                w.end();
            } finally {
                words.close();
            }
        }
        Table t = files.read(f, schema(List.of(ColumnSchema.of("i", "integer", true), ColumnSchema.of("n", "number", true),
                ColumnSchema.of("t", "string", true))), 10, open());
        assertThat(t.value("i", 2)).isEqualTo(12L);
        assertThat(t.value("n", 1)).isEqualTo(0.5);
        assertThat(t.value("t", 0)).isEqualTo("red");
        assertThat(t.value("t", 1)).isEqualTo("green");
        assertThat(t.value("t", 2)).isNull();
    }

    @Test
    void anEmptyTableRoundTrips() throws Exception {
        Path f = work.resolve("z.arrows");
        assertThat(files.write(new Fake(0, 10, true), COLS, f, 10, open()).rows()).isZero();
        Table t = files.read(f, schema(COLS), 10, open());
        assertThat(t.rows()).isZero();
        assertThat(t.inPlace()).isTrue();
    }

    /** E-L4: a buffer whose contents lie (offsets that go backwards) is ENG-7009 in words, not a read past the data or a runtime exception. */
    @Test
    void aFileWhoseOffsetsLieIsRefusedByValidation() throws Exception {
        Path f = work.resolve("lie.arrows");
        Schema schema = new Schema(List.of(new Field("t", FieldType.nullable(ArrowType.Utf8.INSTANCE), null)));
        try (BufferAllocator a = new RootAllocator(); VectorSchemaRoot root = VectorSchemaRoot.create(schema, a);
                FileChannel ch = FileChannel.open(f, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                ArrowStreamWriter w = new ArrowStreamWriter(root, null, ch)) {
            w.start();
            VarCharVector v = (VarCharVector) root.getVector("t");
            v.allocateNew();
            for (int k = 0; k < 4; k++) {
                v.setSafe(k, ("row" + k).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            v.setValueCount(4);
            v.getOffsetBuffer().setInt(8L, 2);                             // the third offset is below the second: the framing holds, the contents lie
            root.setRowCount(4);
            w.writeBatch();
            w.end();
        }
        assertBad(f, schema(List.of(ColumnSchema.of("t", "string", true))), "does not hold what its batch says");
    }

    /** E-L1: a read leaves no spill folder and no bit file, maps no spill file; its image is in the host's folder, beside nothing of the request's. */
    @Test
    void aReadKeepsItsImageInTheHostFolderAndNothingElse() throws Exception {
        Path f = work.resolve("w.arrows");
        plain(f, 1_000);
        Table t = files.read(f, schema(COLS), 10_000, open());
        assertThat(t.value("t", 1)).isEqualTo("t1é");
        try (var all = Files.walk(work)) {
            List<String> names = all.map(p -> work.relativize(p).toString()).sorted().toList();
            assertThat(names).containsExactlyInAnyOrder("", "w.arrows", "table-images", "table-images/w.arrows.1.image");
        }
        assertThat(files.pendingImages()).isEmpty();
    }

    /** E-L1: a delete that fails is retried by the next read's sweep. */
    @Test
    void anImageThatCouldNotBeDeletedIsDeletedByTheNextSweep() throws Exception {
        Path stale = work.resolve("table-images/old.image");
        Files.createDirectories(stale.getParent());
        Files.write(stale, new byte[] {1});
        files.pendingImages().add(stale);
        Path f = work.resolve("s.arrows");
        plain(f, 10);
        files.read(f, schema(COLS), 100, open());
        assertThat(stale).doesNotExist();
        assertThat(files.pendingImages()).isEmpty();
    }

    /** E-L2: reads alive at once are bounded in words; the collector frees them and the next read works; a failed read counts nothing. */
    @Test
    void readTablesAliveAreBoundedAndTheCollectorFreesThem() throws Exception {
        files.maximumLiveImages(2);
        Path f = work.resolve("l.arrows");
        plain(f, 10);
        TableSchema s = schema(COLS);
        assertBad(work.resolve("none.arrows"), s, "no such file");
        assertThat(files.liveImages()).as("a failed read counts nothing").isZero();
        List<Table> held = new ArrayList<>(List.of(files.read(f, s, 100, open()), files.read(f, s, 100, open())));
        assertThat(files.liveImages()).isEqualTo(2);
        assertThatThrownBy(() -> files.read(f, s, 100, open())).isInstanceOfSatisfying(EngineException.class, e -> {
            assertThat(e.code()).isEqualTo("ENG-7007");
            assertThat(e.kind()).isEqualTo(Kind.UNAVAILABLE);
            assertThat(e.getMessage()).contains("2 tables read from table files are alive");
        });
        held.clear();
        long until = System.nanoTime() + 10_000_000_000L;
        while (files.liveImages() > 0 && System.nanoTime() < until) {
            System.gc();
            Thread.sleep(50);
        }
        assertThat(files.liveImages()).isZero();
        assertThat(files.read(f, s, 100, open()).rows()).isEqualTo(10);
    }

    /** E-L6: a text column over the part limit says so, and does not claim "more than <row> rows". */
    @Test
    void aTextSizeLimitIsInItsOwnWords() {
        EngineException e = ArrowTableFiles.textTooLarge("table file x.arrows", "t");
        assertThat(e.code()).isEqualTo("ENG-7008");
        assertThat(e.kind()).isEqualTo(Kind.LIMIT);
        assertThat(e.getMessage()).contains("the text of the column t is over").doesNotContain("rows;");
    }

    /** E-L6: the two poms name one Arrow version (the BOM's is what the host family is built and tested with). */
    @Test
    void theTwoPomsNameOneArrowVersion() throws Exception {
        java.util.regex.Pattern p = java.util.regex.Pattern.compile("<arrow\\.version>([^<]+)</arrow\\.version>");
        String[] found = new String[2];
        String[] files = {"../pom.xml", "../engine-bom/pom.xml"};
        for (int i = 0; i < 2; i++) {
            java.util.regex.Matcher m = p.matcher(Files.readString(Path.of(files[i])));
            assertThat(m.find()).as(files[i] + " names arrow.version").isTrue();
            found[i] = m.group(1);
        }
        assertThat(found[0]).isEqualTo(found[1]);
    }

    /** E-L5: one batch far over the slice size reads back exactly, across every slice boundary (the heap per call is one slice). */
    @Test
    void oneHugeBatchIsReadInSlicesAndKeepsEveryRow() throws Exception {
        Path f = work.resolve("huge.arrows");
        int rows = 150_000;
        Schema schema = new Schema(List.of(new Field("i", FieldType.nullable(new ArrowType.Int(64, true)), null),
                new Field("f", FieldType.nullable(ArrowType.Bool.INSTANCE), null)));
        try (BufferAllocator a = new RootAllocator(); VectorSchemaRoot root = VectorSchemaRoot.create(schema, a);
                FileChannel ch = FileChannel.open(f, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                ArrowStreamWriter w = new ArrowStreamWriter(root, null, ch)) {
            w.start();
            BigIntVector i = (BigIntVector) root.getVector("i");
            BitVector b = (BitVector) root.getVector("f");
            i.allocateNew(rows);
            b.allocateNew(rows);
            for (int k = 0; k < rows; k++) {
                if (k % 9 == 0) { i.setNull(k); } else { i.setSafe(k, k); }
                b.setSafe(k, k % 3 == 0 ? 1 : 0);
            }
            i.setValueCount(rows);
            b.setValueCount(rows);
            root.setRowCount(rows);
            w.writeBatch();
            w.end();
        }
        Table t = files.read(f, schema(List.of(ColumnSchema.of("i", "integer", true), ColumnSchema.of("f", "boolean", true))), 1_000_000, open());
        assertThat(t.rows()).isEqualTo(rows);
        for (int k : new int[] {0, 1, 65_535, 65_536, 65_537, 131_071, 131_072, 149_999}) {
            assertThat(t.isNull("i", k)).isEqualTo(k % 9 == 0);
            if (k % 9 != 0) {
                assertThat(t.value("i", k)).isEqualTo((long) k);
            }
            assertThat(t.value("f", k)).isEqualTo(k % 3 == 0);
        }
    }

    /** E-L4: the engine's reading rests on Arrow's bounds checks. */
    @Test
    void arrowsUnsafeMemoryAccessIsNeverOn() {
        assertThat(System.getProperty("arrow.enable_unsafe_memory_access", "false")).isNotEqualToIgnoringCase("true");
    }

    private void plain(Path f, int rows) throws IOException {
        Schema schema = new Schema(List.of(new Field("t", FieldType.nullable(ArrowType.Utf8.INSTANCE), null),
                new Field("i", FieldType.nullable(new ArrowType.Int(64, true)), null),
                new Field("n", FieldType.nullable(new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE)), null),
                new Field("f", FieldType.nullable(ArrowType.Bool.INSTANCE), null)));
        try (BufferAllocator a = new RootAllocator(); VectorSchemaRoot root = VectorSchemaRoot.create(schema, a);
                FileChannel ch = FileChannel.open(f, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                ArrowStreamWriter w = new ArrowStreamWriter(root, null, ch)) {
            w.start();
            for (int from = 0; from < rows; from += 65_536) {
                int n = Math.min(65_536, rows - from);
                List<FieldVector> v = root.getFieldVectors();
                v.forEach(x -> x.allocateNew());
                for (int k = 0; k < n; k++) {
                    int r = from + k;
                    if (r % 7 != 0) { ((VarCharVector) v.get(0)).setSafe(k, ("t" + r + "é").getBytes(java.nio.charset.StandardCharsets.UTF_8)); } else { ((VarCharVector) v.get(0)).setNull(k); }
                    if (r % 5 != 0) { ((BigIntVector) v.get(1)).setSafe(k, r); } else { ((BigIntVector) v.get(1)).setNull(k); }
                    if (r % 11 != 0) { ((Float8Vector) v.get(2)).setSafe(k, r / 2.0); } else { ((Float8Vector) v.get(2)).setNull(k); }
                    if (r % 13 != 0) { ((BitVector) v.get(3)).setSafe(k, r % 2 == 0 ? 1 : 0); } else { ((BitVector) v.get(3)).setNull(k); }
                }
                v.forEach(x -> x.setValueCount(n));
                root.setRowCount(n);
                w.writeBatch();
            }
            w.end();
        }
    }
}

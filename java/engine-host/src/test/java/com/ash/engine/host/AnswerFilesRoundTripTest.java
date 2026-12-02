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

import com.ash.engine.ColumnSchema;
import com.ash.engine.ColumnSchema.Carrier;
import com.ash.engine.Columns;
import com.ash.engine.Table;
import com.ash.engine.TableSchema;
import com.ash.engine.Tables;
import java.nio.DoubleBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The answer file format (specification 13 rule 6): every carrier written and read back in place cell by cell, bit by bit. */
class AnswerFilesRoundTripTest {

    static final double[] SPECIAL = {0.0, -0.0, Double.MIN_VALUE, -Double.MIN_VALUE, Double.MAX_VALUE, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 1e-310, 1.0 / 3};
    static final String[] WORDS = {"", "a", "desk-7", "😀 pair", "café", "日本語", "with space", "x".repeat(300)};

    /** A random table: every carrier, nullable and not, a dictionary-eligible text column, a list column. */
    static Table randomTable(Random rnd, String name, int rows) {
        List<ColumnSchema> cols = new ArrayList<>();
        Map<String, Object> data = new LinkedHashMap<>();
        for (boolean nullable : new boolean[] {true, false}) {
            String n = nullable ? "N" : "R";
            cols.add(ColumnSchema.of("num" + n, "number", nullable));
            cols.add(ColumnSchema.of("int" + n, "integer", nullable));
            cols.add(ColumnSchema.of("flag" + n, "boolean", nullable));
            cols.add(ColumnSchema.of("text" + n, "string", nullable));
            cols.add(ColumnSchema.of("dict" + n, "string", nullable));
            cols.add(ColumnSchema.of("list" + n, "list", nullable));
            Double[] num = new Double[rows];
            Long[] in = new Long[rows];
            Boolean[] fl = new Boolean[rows];
            String[] tx = new String[rows];
            String[] dc = new String[rows];
            double[][] ls = new double[rows][];
            for (int r = 0; r < rows; r++) {
                boolean nul = nullable && rnd.nextInt(6) == 0;
                num[r] = nul ? null : (rnd.nextInt(4) == 0 ? SPECIAL[rnd.nextInt(SPECIAL.length)] : rnd.nextGaussian() * 1e6);
                if (nullable && rnd.nextInt(40) == 0) {
                    num[r] = Double.NaN;                                // NaN is a null number
                }
                in[r] = nullable && rnd.nextInt(6) == 0 ? null : rnd.nextLong();
                fl[r] = nullable && rnd.nextInt(6) == 0 ? null : rnd.nextBoolean();
                tx[r] = nullable && rnd.nextInt(6) == 0 ? null : WORDS[rnd.nextInt(WORDS.length)] + (rnd.nextInt(3) == 0 ? rnd.nextInt(1000) : "");
                dc[r] = nullable && rnd.nextInt(9) == 0 ? null : "D" + rnd.nextInt(5);
                if (nullable && rnd.nextInt(6) == 0) {
                    ls[r] = null;
                } else {
                    ls[r] = new double[rnd.nextInt(5) == 0 ? 0 : 1 + rnd.nextInt(12)];
                    for (int k = 0; k < ls[r].length; k++) {
                        ls[r][k] = rnd.nextInt(5) == 0 ? SPECIAL[rnd.nextInt(SPECIAL.length)] : rnd.nextDouble();
                    }
                }
            }
            data.put("num" + n, num);
            data.put("int" + n, in);
            data.put("flag" + n, fl);
            data.put("text" + n, tx);
            data.put("dict" + n, dc);
            data.put("list" + n, ls);
        }
        return Tables.of(new TableSchema(name, cols, List.of(), List.of())).columns(data).build();
    }

    static void assertSame(Table heap, Table mapped) {
        assertThat(mapped.inPlace()).isTrue();
        assertThat(mapped.rows()).isEqualTo(heap.rows());
        assertThat(mapped.schema()).isSameAs(heap.schema());
        List<Object[]> h = Tables.rows(heap);
        List<Object[]> m = Tables.rows(mapped);
        for (int r = 0; r < h.size(); r++) {
            for (int c = 0; c < h.get(r).length; c++) {
                Object a = h.get(r)[c];
                Object b = m.get(r)[c];
                if (a instanceof double[] x) {
                    assertThat(b).isInstanceOf(double[].class);
                    assertThat(bits((double[]) b)).isEqualTo(bits(x));
                } else if (a instanceof Double x) {
                    assertThat(Double.doubleToRawLongBits((Double) b)).isEqualTo(Double.doubleToRawLongBits(x));
                } else {
                    assertThat(b).isEqualTo(a);
                }
                String col = heap.schema().columns().get(c).name();
                assertThat(mapped.isNull(col, r)).isEqualTo(heap.isNull(col, r));
            }
        }
        Columns hc = heap.columns();
        Columns mc = mapped.columns();
        assertThat(mc.names()).isEqualTo(hc.names());
        assertThat(mc.rows()).isEqualTo(hc.rows());
        for (ColumnSchema cs : heap.schema().columns()) {
            String n = cs.name();
            assertThat(mc.carrier(n)).isEqualTo(hc.carrier(n));
            switch (cs.carrier()) {
                case NUMBER -> {
                    assertThat(bits(mapped.numbers(n))).isEqualTo(bits(heap.numbers(n)));
                    for (int r = 0; r < heap.rows(); r++) {
                        assertThat(Double.doubleToRawLongBits(mc.numbers(n).get(r))).isEqualTo(Double.doubleToRawLongBits(hc.numbers(n).get(r)));
                    }
                }
                case INTEGER -> {
                    for (int r = 0; r < heap.rows(); r++) {
                        assertThat(mc.integers(n).get(r)).isEqualTo(hc.integers(n).get(r));
                    }
                    assertThat(mapped.integers(n)).isEqualTo(heap.integers(n));
                }
                case FLAG -> {
                    for (int r = 0; r < heap.rows(); r++) {
                        assertThat(mc.flag(n, r)).isEqualTo(hc.flag(n, r));
                    }
                    assertThat(mapped.flags(n)).isEqualTo(maskedFlags(heap, n));
                }
                case TEXT -> {
                    for (int r = 0; r < heap.rows(); r++) {
                        assertThat(mc.text(n, r)).isEqualTo(hc.text(n, r));
                    }
                    String[] ms = mapped.texts(n);
                    String[] hs = heap.texts(n);
                    for (int r = 0; r < heap.rows(); r++) {
                        assertThat(ms[r]).isEqualTo(heap.isNull(n, r) ? null : hs[r]);
                    }
                }
                case LIST -> {
                    double[][] ml = mapped.lists(n);
                    for (int r = 0; r < heap.rows(); r++) {
                        DoubleBuffer a = mc.list(n, r);
                        DoubleBuffer b = hc.list(n, r);
                        if (b == null) {
                            assertThat(a).isNull();
                            assertThat(ml[r]).isNull();
                        } else {
                            assertThat(a.remaining()).isEqualTo(b.remaining());
                            assertThat(a.isReadOnly()).isTrue();
                            for (int k = 0; k < b.remaining(); k++) {
                                assertThat(Double.doubleToRawLongBits(a.get(k))).isEqualTo(Double.doubleToRawLongBits(b.get(k)));
                            }
                            assertThat(bits(ml[r])).isEqualTo(bits(heap.lists(n)[r]));
                        }
                    }
                }
            }
        }
    }

    private static boolean[] maskedFlags(Table heap, String n) {
        boolean[] f = heap.flags(n).clone();
        for (int r = 0; r < f.length; r++) {
            f[r] &= !heap.isNull(n, r);
        }
        return f;
    }

    private static long[] bits(double[] d) {
        long[] b = new long[d.length];
        for (int i = 0; i < b.length; i++) {
            b[i] = Double.doubleToRawLongBits(d[i]);
        }
        return b;
    }

    @Test
    void twoHundredRandomTablesReadBackCellForCell(@TempDir Path dir) throws Exception {
        Random rnd = new Random(20261202);
        int tables = 0;
        int answers = 0;
        while (tables < 200) {
            int n = answers % 7;                                        // 0 to 6 tables an answer
            List<Table> heap = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int rows = rnd.nextInt(6) == 0 ? 0 : rnd.nextInt(5) == 0 ? 1 + rnd.nextInt(3) : rnd.nextInt(2500);
                heap.add(randomTable(rnd, "t" + i, rows));
            }
            Path f = dir.resolve("a" + answers++ + ".ans");
            AnswerFiles.write(f, heap);
            List<Table> mapped = AnswerFiles.open(f, heap, KeptImages.Mapper.JDK);
            assertThat(mapped).hasSize(n);
            for (int i = 0; i < n; i++) {
                assertSame(heap.get(i), mapped.get(i));
            }
            tables += n;
        }
        assertThat(answers).isGreaterThan(30);
    }

    @Test
    void theDictionaryRuleAtItsEdge(@TempDir Path dir) throws Exception {
        TableSchema s = new TableSchema("d", List.of(ColumnSchema.of("t", "string", true)), List.of(), List.of());
        for (int[] c : new int[][] {{64, 16, 1}, {64, 17, 0}, {63, 3, 0}, {400, 50, 1}, {400, 51, 0}}) {
            String[] v = new String[c[0]];
            for (int r = 0; r < v.length; r++) {
                v[r] = r == 5 ? null : "v" + (r % c[1]);
            }
            Table heap = Tables.of(s).columns(Map.of("t", v)).build();
            Path f = dir.resolve("d" + c[0] + "-" + c[1] + ".ans");
            AnswerFiles.write(f, List.of(heap));
            Table m = AnswerFiles.open(f, List.of(heap), KeptImages.Mapper.JDK).get(0);
            assertThat(m.columns().codes("t") != null).as(c[0] + " rows " + c[1] + " distinct").isEqualTo(c[2] == 1);
            assertThat(m.columns().dictionary("t") != null).isEqualTo(c[2] == 1);
            assertSame(heap, m);
            assertThat(m.columns().validity("t")).isNotNull();
        }
    }

    @Test
    void aTableOfNoRowsAndAnAnswerOfNoTables(@TempDir Path dir) throws Exception {
        Table empty = randomTable(new Random(1), "e", 0);
        Path f = dir.resolve("e.ans");
        AnswerFiles.write(f, List.of(empty));
        assertSame(empty, AnswerFiles.open(f, List.of(empty), KeptImages.Mapper.JDK).get(0));
        Path g = dir.resolve("none.ans");
        AnswerFiles.write(g, List.of());
        assertThat(AnswerFiles.open(g, List.of(), KeptImages.Mapper.JDK)).isEmpty();
    }

    @Test
    void aValueReadsOneCellNotTheColumn(@TempDir Path dir) throws Exception {
        int rows = 100_000;
        double[] v = new double[rows];
        for (int i = 0; i < rows; i++) {
            v[i] = i;
        }
        TableSchema s = new TableSchema("big", List.of(ColumnSchema.of("x", "number", false)), List.of(), List.of());
        Table heap = Tables.of(s).columns(Map.of("x", v)).build();
        Path f = dir.resolve("big.ans");
        AnswerFiles.write(f, List.of(heap));
        Table m = AnswerFiles.open(f, List.of(heap), KeptImages.Mapper.JDK).get(0);
        for (int i = 0; i < 20_000; i++) {                              // warm up
            m.value("x", i);
        }
        long t0 = System.nanoTime();
        double sum = 0;
        for (int i = 0; i < rows; i++) {
            sum += (Double) m.value("x", i);
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(sum).isEqualTo(rows * (rows - 1.0) / 2);
        assertThat(ms).as("100,000 cells one at a time (no copy of the column per cell)").isLessThan(200);
        assertThat(m.columns().carrier("x")).isEqualTo(Carrier.NUMBER);
    }
}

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
package com.ash.engine;

import com.ash.engine.ColumnSchema.Carrier;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Views over memory handed over by value or mapped by the host: a kit case's rows, a test's arrays, a mapped file's pieces, the host's
 * column arrays, a host without views yet (specification 18.3).
 */
public final class VectorViews {

    private VectorViews() {
    }

    /**
     * float64 rows on the heap, each wrapped read-only (no copy of the arrays); a shorter row reads as zeros past its end, and a null row is
     * a row with no vector ({@link DoubleVectors#length} -1, zeros).
     */
    public static DoubleVectors heap(List<double[]> rows, int width) {
        double[][] r = rows.toArray(new double[0][]);
        return new DoubleVectors() {
            @Override
            public int rows() {
                return r.length;
            }

            @Override
            public int width() {
                return width;
            }

            @Override
            public int length(int i) {
                return r[i] == null ? -1 : r[i].length;
            }

            @Override
            public Lease lease() {
                return Lease.FOREVER;
            }

            @Override
            public DoubleBuffer row(int i) {
                double[] a = r[i] == null ? new double[width] : r[i].length == width ? r[i] : java.util.Arrays.copyOf(r[i], width);
                return DoubleBuffer.wrap(a).asReadOnlyBuffer();
            }

            @Override
            public double value(int i, int j) {
                return r[i] != null && j < r[i].length ? r[i][j] : 0d;
            }

            @Override
            public void addInto(double[] acc, RowSet set) {
                set.forEachRun((from, to) -> {
                    for (int i = from; i < to; i++) {
                        double[] a = r[i];
                        if (a == null) {
                            continue;
                        }
                        for (int j = 0; j < a.length; j++) {
                            acc[j] += a[j];
                        }
                    }
                });
            }
        };
    }

    /** float32 rows in one read-only buffer, row-major, {@code width} values a row (a mapped file's slice, or a test's). */
    public static FloatVectors floats(FloatBuffer all, int width, Lease lease) {
        int n = width == 0 ? 0 : all.limit() / width;
        return floats(width == 0 ? List.of() : List.of(all.duplicate().clear().limit(n * width)), width, null, lease);
    }

    /** float64 rows in one read-only buffer, row-major, {@code width} values a row (a mapped file's slice, or a test's). */
    public static DoubleVectors doubles(DoubleBuffer all, int width, Lease lease) {
        int n = width == 0 ? 0 : all.limit() / width;
        return doubles(width == 0 ? List.of() : List.of(all.duplicate().clear().limit(n * width)), width, null, lease);
    }

    /**
     * float32 rows in pieces behind one view (API 0.1.1): each piece a read-only buffer of whole rows, row-major, {@code width} values a
     * row, the rows of a piece following those of the one before (a row never across two: a mapped file over 2 GB is mapped piece by
     * piece). {@code lengths}: each row's own length ({@link FloatVectors#length}; -1 no vector), or null when every row is full.
     */
    public static FloatVectors floats(List<FloatBuffer> pieces, int width, IntBuffer lengths, Lease lease) {
        FloatBuffer[] p = new FloatBuffer[pieces.size()];
        int[] limits = new int[p.length];
        for (int k = 0; k < p.length; k++) {
            p[k] = pieces.get(k).asReadOnlyBuffer();
            limits[k] = p[k].limit();
        }
        Pieces at = new Pieces(limits, width, lengths);
        return new FloatVectors() {
            @Override
            public int rows() {
                return at.rows;
            }

            @Override
            public int width() {
                return width;
            }

            @Override
            public int length(int i) {
                return at.length(i);
            }

            @Override
            public Lease lease() {
                return lease;
            }

            @Override
            public FloatBuffer row(int i) {
                open(lease);
                int k = at.piece(i);
                return k < 0 ? FloatBuffer.allocate(0).asReadOnlyBuffer() : p[k].slice((i - at.starts[k]) * width, width);
            }

            @Override
            public float value(int i, int j) {
                open(lease);
                int k = at.piece(i);
                return p[k].get((i - at.starts[k]) * width + j);
            }

            @Override
            public void addInto(double[] acc, RowSet rows) {
                open(lease);                                            // the rows in ascending order, each value widened: 19.4's order
                rows.forEachRun((from, to) -> {
                    for (int i = from; i < to; i++) {
                        int k = at.piece(i);
                        if (k < 0) {
                            continue;
                        }
                        FloatBuffer b = p[k];
                        int o = (i - at.starts[k]) * width;
                        for (int j = 0; j < width; j++) {
                            acc[j] += b.get(o + j);
                        }
                    }
                });
            }
        };
    }

    /** float64 rows in pieces behind one view (API 0.1.1); as {@link #floats(List, int, IntBuffer, Lease)}. */
    public static DoubleVectors doubles(List<DoubleBuffer> pieces, int width, IntBuffer lengths, Lease lease) {
        DoubleBuffer[] p = new DoubleBuffer[pieces.size()];
        int[] limits = new int[p.length];
        for (int k = 0; k < p.length; k++) {
            p[k] = pieces.get(k).asReadOnlyBuffer();
            limits[k] = p[k].limit();
        }
        Pieces at = new Pieces(limits, width, lengths);
        return new DoubleVectors() {
            @Override
            public int rows() {
                return at.rows;
            }

            @Override
            public int width() {
                return width;
            }

            @Override
            public int length(int i) {
                return at.length(i);
            }

            @Override
            public Lease lease() {
                return lease;
            }

            @Override
            public DoubleBuffer row(int i) {
                open(lease);
                int k = at.piece(i);
                return k < 0 ? DoubleBuffer.allocate(0).asReadOnlyBuffer() : p[k].slice((i - at.starts[k]) * width, width);
            }

            @Override
            public double value(int i, int j) {
                open(lease);
                int k = at.piece(i);
                return p[k].get((i - at.starts[k]) * width + j);
            }

            @Override
            public void addInto(double[] acc, RowSet rows) {
                open(lease);
                rows.forEachRun((from, to) -> {
                    for (int i = from; i < to; i++) {
                        int k = at.piece(i);
                        if (k < 0) {
                            continue;
                        }
                        DoubleBuffer b = p[k];
                        int o = (i - at.starts[k]) * width;
                        for (int j = 0; j < width; j++) {
                            acc[j] += b.get(o + j);
                        }
                    }
                });
            }
        };
    }

    /**
     * The rows {@code rows} of {@code base} as a view of their own (API 0.1.1): row {@code i} is the base's row {@code rows[i]}, read in
     * the base's memory (a viewer's rows over the one shared view, specification 18.6: no copy and no book per visibility). The index is
     * the host's and is not copied: it must not change while the view is read.
     */
    public static DoubleVectors indexed(DoubleVectors base, int[] rows) {
        check(base.rows(), rows);
        return new DoubleVectors() {
            @Override
            public int rows() {
                return rows.length;
            }

            @Override
            public int width() {
                return base.width();
            }

            @Override
            public int length(int i) {
                return base.length(rows[i]);
            }

            @Override
            public Lease lease() {
                return base.lease();
            }

            @Override
            public DoubleBuffer row(int i) {
                return base.row(rows[i]);
            }

            @Override
            public double value(int i, int j) {
                return base.value(rows[i], j);
            }

            @Override
            public void addInto(double[] acc, RowSet set) {
                open(base.lease());
                int w = base.width();
                set.forEachRun((from, to) -> {
                    for (int i = from; i < to; i++) {
                        DoubleBuffer r = base.row(rows[i]);
                        for (int j = 0; j < w; j++) {
                            acc[j] += r.get(j);
                        }
                    }
                });
            }
        };
    }

    /** The rows {@code rows} of a float32 view; as {@link #indexed(DoubleVectors, int[])}, each value widened when summed. */
    public static FloatVectors indexed(FloatVectors base, int[] rows) {
        check(base.rows(), rows);
        return new FloatVectors() {
            @Override
            public int rows() {
                return rows.length;
            }

            @Override
            public int width() {
                return base.width();
            }

            @Override
            public int length(int i) {
                return base.length(rows[i]);
            }

            @Override
            public Lease lease() {
                return base.lease();
            }

            @Override
            public FloatBuffer row(int i) {
                return base.row(rows[i]);
            }

            @Override
            public float value(int i, int j) {
                return base.value(rows[i], j);
            }

            @Override
            public void addInto(double[] acc, RowSet set) {
                open(base.lease());
                int w = base.width();
                set.forEachRun((from, to) -> {
                    for (int i = from; i < to; i++) {
                        FloatBuffer r = base.row(rows[i]);
                        for (int j = 0; j < w; j++) {
                            acc[j] += r.get(j);
                        }
                    }
                });
            }
        };
    }

    private static void check(int baseRows, int[] rows) {
        for (int i = 0; i < rows.length; i++) {
            if (rows[i] < 0 || rows[i] >= baseRows) {
                throw new IllegalArgumentException("index " + i + " names row " + rows[i] + "; the view holds " + baseRows + " rows");
            }
        }
    }

    /** Where each row of pieces lies, and each row's length. */
    private static final class Pieces {
        final int[] starts;
        final int rows;
        final int width;
        final IntBuffer lengths;

        Pieces(int[] limits, int width, IntBuffer lengths) {
            this.width = width;
            starts = new int[limits.length + 1];
            for (int k = 0; k < limits.length; k++) {
                if (width == 0 ? limits[k] != 0 : limits[k] % width != 0) {
                    throw new IllegalArgumentException("piece " + k + " holds " + limits[k] + " values: a piece holds whole rows of " + width);
                }
                starts[k + 1] = Math.addExact(starts[k], width == 0 ? 0 : limits[k] / width);
            }
            this.lengths = lengths == null ? null : lengths.asReadOnlyBuffer();
            int n = starts[limits.length];
            if (width == 0 && this.lengths != null) {
                n = this.lengths.limit();                               // rows that hold no values: as many as their lengths say
            } else if (this.lengths != null && this.lengths.limit() != n) {
                throw new IllegalArgumentException("the lengths name " + this.lengths.limit() + " rows; the pieces hold " + n);
            }
            rows = n;
        }

        /** The piece row {@code i} lies in; -1 for a row of width 0. */
        int piece(int i) {
            if (i < 0 || i >= rows) {
                throw new IndexOutOfBoundsException("row " + i + " of " + rows);
            }
            int last = starts.length - 2;
            if (last < 0 || starts[last + 1] == 0) {
                return -1;
            }
            int lo = 0;
            int hi = last;
            while (lo < hi) {
                int mid = (lo + hi + 1) >>> 1;
                if (starts[mid] <= i) {
                    lo = mid;
                } else {
                    hi = mid - 1;
                }
            }
            return lo;
        }

        int length(int i) {
            if (i < 0 || i >= rows) {
                throw new IndexOutOfBoundsException("row " + i + " of " + rows);
            }
            return lengths == null ? width : lengths.get(i);
        }
    }

    /**
     * Scalar columns over arrays the host hands over (API 0.1.1; {@link Columns}): each a {@code double[]} (numbers), {@code long[]}
     * (integers), {@code String[]} (texts) or {@code boolean[]} (flags) of at least {@code rows} values, wrapped read-only, never copied;
     * {@code columns}' order is the order of {@link Columns#names()}. {@code nulls}: a column's null rows; a column without one reads a NaN
     * number or a null text as null, and no integer or flag as null.
     */
    public static Columns columns(int rows, Map<String, ?> columns, Map<String, BitSet> nulls, Lease lease) {
        Map<String, Object> held = new LinkedHashMap<>();
        Map<String, Carrier> carriers = new LinkedHashMap<>();
        columns.forEach((name, a) -> {
            int n;
            Carrier c;
            if (a instanceof double[] d) {
                n = d.length;
                c = Carrier.NUMBER;
            } else if (a instanceof long[] l) {
                n = l.length;
                c = Carrier.INTEGER;
            } else if (a instanceof String[] t) {
                n = t.length;
                c = Carrier.TEXT;
            } else if (a instanceof boolean[] f) {
                n = f.length;
                c = Carrier.FLAG;
            } else {
                throw new IllegalArgumentException("the column " + name + " is a " + (a == null ? "null" : a.getClass().getSimpleName())
                        + ": a column is a double[], long[], String[] or boolean[]");
            }
            if (n < rows) {
                throw new IllegalArgumentException("the column " + name + " holds " + n + " values; the columns hold " + rows + " rows");
            }
            held.put(name, a);
            carriers.put(name, c);
        });
        Map<String, BitSet> nullRows = nulls == null ? Map.of() : Map.copyOf(nulls);
        List<String> names = List.copyOf(held.keySet());
        return new Columns() {
            @Override
            public int rows() {
                return rows;
            }

            @Override
            public List<String> names() {
                return names;
            }

            @Override
            public Carrier carrier(String column) {
                Carrier c = carriers.get(column);
                if (c == null) {
                    throw new IllegalArgumentException("the column " + column + " is not held here; held: " + names);
                }
                return c;
            }

            @Override
            public Lease lease() {
                return lease;
            }

            private Object array(String column, Carrier want) {
                open(lease);
                Carrier c = carrier(column);
                if (c != want) {
                    throw new IllegalArgumentException("the column " + column + " is held as " + c + ", not " + want);
                }
                return held.get(column);
            }

            @Override
            public DoubleBuffer numbers(String column) {
                return DoubleBuffer.wrap((double[]) array(column, Carrier.NUMBER), 0, rows).slice().asReadOnlyBuffer();
            }

            @Override
            public LongBuffer integers(String column) {
                return LongBuffer.wrap((long[]) array(column, Carrier.INTEGER), 0, rows).slice().asReadOnlyBuffer();
            }

            @Override
            public String text(String column, int row) {
                return ((String[]) array(column, Carrier.TEXT))[Objects.checkIndex(row, rows)];
            }

            @Override
            public boolean flag(String column, int row) {
                return ((boolean[]) array(column, Carrier.FLAG))[Objects.checkIndex(row, rows)];
            }

            @Override
            public boolean isNull(String column, int row) {
                open(lease);
                Objects.checkIndex(row, rows);
                BitSet b = nullRows.get(column);
                if (b != null) {
                    carrier(column);
                    return b.get(row);
                }
                return switch (carrier(column)) {
                    case NUMBER -> Double.isNaN(((double[]) held.get(column))[row]);
                    case TEXT -> ((String[]) held.get(column))[row] == null;
                    default -> false;
                };
            }
        };
    }

    /** {@link InputTable#columns(List)} for a host without views: one scan, each asked column copied out of the batches into the heap. */
    static Columns copied(InputTable table, List<ColumnSchema> asked) throws EngineException {
        for (ColumnSchema c : asked) {
            if (c.carrier() == Carrier.LIST) {
                throw new IllegalArgumentException("the column " + c.name() + " is a list: read it with vectorView");
            }
        }
        List<ColumnSchema> there = table.present() ? asked.stream().filter(c -> table.columns().contains(c.name())).toList() : List.of();
        if (there.isEmpty()) {
            return columns(0, Map.of(), Map.of(), Lease.FOREVER);
        }
        int k = there.size();
        Object[] arrays = new Object[k];
        BitSet[] nulls = new BitSet[k];
        for (int c = 0; c < k; c++) {
            nulls[c] = new BitSet();
            arrays[c] = switch (there.get(c).carrier()) {
                case NUMBER -> new double[1024];
                case INTEGER -> new long[1024];
                case FLAG -> new boolean[1024];
                default -> new String[1024];
            };
        }
        int[] n = {0};
        table.scan(new Scan(there.stream().map(ColumnSchema::name).toList(), Filter.ALL, 4_096), b -> {
            int at = n[0];
            int m = b.rows();
            for (int c = 0; c < k; c++) {
                String name = there.get(c).name();
                arrays[c] = grow(arrays[c], at + m);
                for (int i = 0; i < m; i++) {
                    if (b.isNull(name, i)) {
                        nulls[c].set(at + i);
                    }
                }
                switch (there.get(c).carrier()) {
                    case NUMBER -> {
                        double[] to = (double[]) arrays[c];
                        System.arraycopy(b.numbers(name), 0, to, at, m);
                        for (int i = nulls[c].nextSetBit(at); i >= 0; i = nulls[c].nextSetBit(i + 1)) {
                            to[i] = Double.NaN;
                        }
                    }
                    case INTEGER -> {
                        long[] to = (long[]) arrays[c];
                        System.arraycopy(b.integers(name), 0, to, at, m);
                        for (int i = nulls[c].nextSetBit(at); i >= 0; i = nulls[c].nextSetBit(i + 1)) {
                            to[i] = 0;
                        }
                    }
                    case FLAG -> {
                        boolean[] to = (boolean[]) arrays[c];
                        System.arraycopy(b.flags(name), 0, to, at, m);
                        for (int i = nulls[c].nextSetBit(at); i >= 0; i = nulls[c].nextSetBit(i + 1)) {
                            to[i] = false;
                        }
                    }
                    default -> {
                        String[] to = (String[]) arrays[c];
                        System.arraycopy(b.texts(name), 0, to, at, m);
                        for (int i = nulls[c].nextSetBit(at); i >= 0; i = nulls[c].nextSetBit(i + 1)) {
                            to[i] = null;
                        }
                    }
                }
            }
            n[0] = at + m;
        });
        Map<String, Object> held = new LinkedHashMap<>();
        Map<String, BitSet> nullRows = new LinkedHashMap<>();
        for (int c = 0; c < k; c++) {
            held.put(there.get(c).name(), trim(arrays[c], n[0]));
            nullRows.put(there.get(c).name(), nulls[c]);
        }
        return columns(n[0], held, nullRows, Lease.FOREVER);
    }

    private static Object grow(Object a, int need) {
        int have = java.lang.reflect.Array.getLength(a);
        if (need <= have) {
            return a;
        }
        int to = Math.max(need, have + (have >> 1));
        return switch (a) {
            case double[] d -> Arrays.copyOf(d, to);
            case long[] l -> Arrays.copyOf(l, to);
            case boolean[] f -> Arrays.copyOf(f, to);
            default -> Arrays.copyOf((String[]) a, to);
        };
    }

    private static Object trim(Object a, int n) {
        return java.lang.reflect.Array.getLength(a) == n ? a : switch (a) {
            case double[] d -> Arrays.copyOf(d, n);
            case long[] l -> Arrays.copyOf(l, n);
            case boolean[] f -> Arrays.copyOf(f, n);
            default -> Arrays.copyOf((String[]) a, n);
        };
    }

    /**
     * A read after the lease ended refuses in the words of {@code ENG-5024} (specification 18 rule 2: never a crash); unchecked, as a view's
     * accessors are; the host maps it to the answer's failure.
     */
    static void open(Lease lease) {
        if (!lease.open()) {
            throw new IllegalStateException("ENG-5024 the data of version " + lease.version() + " was unloaded while this answer was computed; "
                    + "ask again");
        }
    }
}

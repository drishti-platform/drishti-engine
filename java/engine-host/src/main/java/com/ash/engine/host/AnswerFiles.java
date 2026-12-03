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

import com.ash.engine.ColumnSchema;
import com.ash.engine.ColumnSchema.Carrier;
import com.ash.engine.Columns;
import com.ash.engine.EngineException;
import com.ash.engine.ImageWriter;
import com.ash.engine.Lease;
import com.ash.engine.Table;
import com.ash.engine.TableSchema;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.DoubleBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An answer's tables as one host-owned image file (specification 13 rule 6, 18): every column's buffers as Arrow lays them out
 * (little-endian, 64-byte aligned by {@link ImageFile}), and the tables read back in place from one whole mapping. A part is named
 * {@code t<i>.c<j>.<buffer>}, {@code i} the table's position in the answer and {@code j} the column's in the schema; a part of zero
 * bytes is not written and reads as empty. The file is the host's own and never read by another process or a later run, so the schema
 * is the heap object and the file needs no validation.
 */
public final class AnswerFiles {

    /** The most bytes of parts one table may write. */
    static final long TABLE_BYTES = 1L << 30;

    private static final String KIND = "answer";

    private AnswerFiles() {
    }

    /** Writes {@code tables} to {@code file} (not durable; moved into place whole). IOException in words when a table is over 1 GB. */
    public static void write(Path file, List<Table> tables) throws IOException {
        try {
            ImageFile.write(file, Map.of("kind", KIND), w -> {
                for (int i = 0; i < tables.size(); i++) {
                    writeTable(w, i, tables.get(i));
                }
            }, false);
        } catch (EngineException e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    /** Maps {@code file} once, whole, and returns one table reading it in place for each of {@code heap}: its schema, its rows. */
    public static List<Table> open(Path file, List<Table> heap, KeptImages.Mapper mapper) throws IOException {
        ImageFile.Mapped m = ImageFile.openWhole(file, mapper, h -> KIND.equals(h.get("kind")));
        if (m == null) {
            throw new IOException("the file " + file.getFileName() + " is not an answer image");
        }
        // never m.release(): the mapping goes when the last table that reads it is unreachable (the collector unmaps it)
        List<Table> out = new ArrayList<>(heap.size());
        for (int i = 0; i < heap.size(); i++) {
            Table t = heap.get(i);
            out.add(new MappedTable(t.schema(), t.rows(), file, m.size(), m, i));
        }
        return List.copyOf(out);
    }

    // ---- writing -------------------------------------------------------------------------------------------------------------------

    private static ByteBuffer le(long bytes) {
        return ByteBuffer.allocate(Math.toIntExact(bytes)).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void writeTable(ImageWriter w, int i, Table t) throws EngineException {
        int rows = t.rows();
        long[] total = {0};
        List<ColumnSchema> cols = t.schema().columns();
        for (int j = 0; j < cols.size(); j++) {
            ColumnSchema c = cols.get(j);
            String p = "t" + i + ".c" + j + ".";
            String name = c.name();
            boolean any = false;
            for (int r = 0; r < rows && !any; r++) {
                any = t.isNull(name, r);
            }
            if (any) {
                ByteBuffer bm = le((rows + 7L) / 8);
                for (int r = 0; r < rows; r++) {
                    if (!t.isNull(name, r)) {
                        bm.put(r >> 3, (byte) (bm.get(r >> 3) | (1 << (r & 7))));
                    }
                }
                part(w, total, p + "nulls", bm);
            }
            switch (c.carrier()) {
                case NUMBER -> {
                    double[] v = t.numbers(name);
                    ByteBuffer b = le(8L * rows);
                    for (int r = 0; r < rows; r++) {
                        b.putLong(Double.doubleToRawLongBits(v[r]));
                    }
                    part(w, total, p + "values", b);
                }
                case INTEGER -> {
                    long[] v = t.integers(name);
                    ByteBuffer b = le(8L * rows);
                    for (int r = 0; r < rows; r++) {
                        b.putLong(any && t.isNull(name, r) ? 0L : v[r]);
                    }
                    part(w, total, p + "values", b);
                }
                case FLAG -> {
                    boolean[] v = t.flags(name);
                    ByteBuffer b = le((rows + 7L) / 8);
                    for (int r = 0; r < rows; r++) {
                        if (v[r] && !(any && t.isNull(name, r))) {
                            b.put(r >> 3, (byte) (b.get(r >> 3) | (1 << (r & 7))));
                        }
                    }
                    part(w, total, p + "values", b);
                }
                case TEXT -> text(w, total, p, t.texts(name), t, name);
                case LIST -> list(w, total, p, t.lists(name), t, name, any);
            }
        }
    }

    private static void part(ImageWriter w, long[] total, String name, ByteBuffer b) throws EngineException {
        if (b.capacity() == 0) {
            return;
        }
        total[0] += b.capacity();
        if (total[0] > TABLE_BYTES) {
            throw new UncheckedIOException(new IOException("an answer table of more than 1 GB is not kept in a file (" + name + ")"));
        }
        b.clear();
        w.bytes(name, b);
    }

    private static void text(ImageWriter w, long[] total, String p, String[] s, Table t, String name) throws EngineException {
        int rows = s.length;
        boolean any = false;
        for (int r = 0; r < rows; r++) {
            any |= t.isNull(name, r);
        }
        Map<String, Integer> dict = null;
        if (rows >= 64) {
            int limit = Math.max(16, rows / 8);
            dict = new LinkedHashMap<>();
            for (int r = 0; r < rows && dict != null; r++) {
                if (!(any && t.isNull(name, r)) && s[r] != null && !dict.containsKey(s[r])) {
                    dict.put(s[r], dict.size());
                    if (dict.size() > limit) {
                        dict = null;
                    }
                }
            }
        }
        if (dict != null) {
            ByteBuffer codes = le(4L * rows);
            for (int r = 0; r < rows; r++) {
                codes.putInt(any && t.isNull(name, r) || s[r] == null ? -1 : dict.get(s[r]));
            }
            part(w, total, p + "codes", codes);
            offsetsAndData(w, total, p + "dict.", dict.keySet().toArray(new String[0]), null);
        } else {
            boolean[] nul = new boolean[rows];
            for (int r = 0; r < rows; r++) {
                nul[r] = s[r] == null || any && t.isNull(name, r);
            }
            offsetsAndData(w, total, p, s, nul);
        }
    }

    private static void offsetsAndData(ImageWriter w, long[] total, String p, String[] s, boolean[] nul) throws EngineException {
        byte[][] enc = new byte[s.length][];
        long n = 0;
        for (int r = 0; r < s.length; r++) {
            if (nul == null || !nul[r]) {
                enc[r] = s[r].getBytes(StandardCharsets.UTF_8);
                n += enc[r].length;
            }
        }
        if (n > Integer.MAX_VALUE - 64) {
            throw new UncheckedIOException(new IOException("an answer text column of more than 2 GB is not kept in a file"));
        }
        ByteBuffer off = le(4L * (s.length + 1L));
        ByteBuffer data = le(n);
        int at = 0;
        off.putInt(0);
        for (byte[] e : enc) {
            if (e != null) {
                data.put(e);
                at += e.length;
            }
            off.putInt(at);
        }
        part(w, total, p + "offsets", off);
        part(w, total, p + "data", data);
    }

    private static void list(ImageWriter w, long[] total, String p, double[][] l, Table t, String name, boolean any) throws EngineException {
        long n = 0;
        for (double[] row : l) {
            n += row == null ? 0 : row.length;
        }
        if (n > Integer.MAX_VALUE / 8 - 64) {
            throw new UncheckedIOException(new IOException("an answer list column of more than 2 GB is not kept in a file"));
        }
        ByteBuffer off = le(4L * (l.length + 1L));
        ByteBuffer data = le(8L * n);
        off.putInt(0);
        int at = 0;
        for (double[] row : l) {
            if (row != null) {
                for (double d : row) {
                    data.putLong(Double.doubleToRawLongBits(d));
                }
                at += row.length;
            }
            off.putInt(at);
        }
        part(w, total, p + "offsets", off);
        part(w, total, p + "data", data);
    }

    // ---- reading -------------------------------------------------------------------------------------------------------------------

    /** One column's buffers, read by absolute index only (so the table is read from many threads). */
    private static final class Col {
        final Carrier carrier;
        ByteBuffer nulls;            // validity bitmap, or null: no null cell
        DoubleBuffer numbers;
        LongBuffer integers;
        ByteBuffer bits;             // flags
        IntBuffer offsets;           // text and list
        ByteBuffer data;             // text bytes
        IntBuffer codes;             // dictionary text
        List<String> dictionary;
        DoubleBuffer items;          // list items

        Col(Carrier carrier) {
            this.carrier = carrier;
        }
    }

    /** A table whose cells are read from the mapped answer file: no array of the table's size on the heap. */
    static final class MappedTable implements Table {
        private final TableSchema schema;
        private final int rows;
        private final Path file;
        private final long fileBytes;
        private final Map<String, Col> cols = new HashMap<>();
        private final Columns columns;

        /** The heap the decoded dictionaries hold, weighed as a heap text is: 16 + (40 + length) a string; 0 without dictionary columns. */
        long heapBytes() {
            long b = 0;
            for (Col c : cols.values()) {
                if (c.dictionary != null) {
                    b += 16;
                    for (String d : c.dictionary) {
                        b += 40L + d.length();
                    }
                }
            }
            return b;
        }

        MappedTable(TableSchema schema, int rows, Path file, long fileBytes, ImageFile.Mapped m, int index) {
            this.schema = schema;
            this.rows = rows;
            this.file = file;
            this.fileBytes = fileBytes;
            List<ColumnSchema> cs = schema.columns();
            for (int j = 0; j < cs.size(); j++) {
                String p = "t" + index + ".c" + j + ".";
                Col c = new Col(cs.get(j).carrier());
                c.nulls = part(m, p + "nulls");
                switch (c.carrier) {
                    case NUMBER -> c.numbers = part(m, p + "values").asDoubleBuffer();
                    case INTEGER -> c.integers = part(m, p + "values").asLongBuffer();
                    case FLAG -> c.bits = part(m, p + "values");
                    case TEXT -> {
                        if (m.parts().containsKey(p + "codes")) {
                            c.codes = part(m, p + "codes").asIntBuffer();
                            IntBuffer o = part(m, p + "dict.offsets").asIntBuffer();
                            ByteBuffer d = part(m, p + "dict.data");
                            List<String> dict = new ArrayList<>();
                            for (int k = 0; k + 1 < o.capacity(); k++) {
                                dict.add(decode(d, o.get(k), o.get(k + 1)));
                            }
                            c.dictionary = List.copyOf(dict);
                        } else {
                            c.offsets = part(m, p + "offsets").asIntBuffer();
                            c.data = part(m, p + "data");
                        }
                    }
                    case LIST -> {
                        c.offsets = part(m, p + "offsets").asIntBuffer();
                        c.items = part(m, p + "data").asDoubleBuffer();
                    }
                }
                cols.put(cs.get(j).name(), c);
            }
            this.columns = new MappedColumns();
        }

        private static ByteBuffer part(ImageFile.Mapped m, String name) {
            return m.parts().containsKey(name) ? m.bytes(name) : ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN);
        }

        private static String decode(ByteBuffer d, int from, int to) {
            byte[] b = new byte[to - from];
            d.get(from, b);
            return new String(b, StandardCharsets.UTF_8);
        }

        /** The bytes of the file that backs this table. */
        long fileBytes() {
            return fileBytes;
        }

        Path file() {
            return file;
        }

        @Override public TableSchema schema() { return schema; }
        @Override public int rows() { return rows; }
        @Override public boolean inPlace() { return true; }
        @Override public Columns columns() { return columns; }

        private Col col(String name, Carrier want) {
            ColumnSchema s = schema.column(name);
            if (s == null) {
                throw new IllegalArgumentException(schema.name() + " has no column " + name);
            }
            if (want != null && s.carrier() != want) {
                throw new IllegalArgumentException(schema.name() + "." + name + " is of type " + s.type() + ", not read as "
                        + want.name().toLowerCase());
            }
            return cols.get(name);
        }

        private static boolean isNull(Col c, int row) {
            return c.nulls != null && c.nulls.capacity() > 0 && (c.nulls.get(row >> 3) & (1 << (row & 7))) == 0;
        }

        @Override public boolean isNull(String column, int row) {
            return isNull(col(column, null), row);
        }

        private static String text(Col c, int row) {
            if (c.codes != null) {
                int k = c.codes.get(row);
                return k < 0 ? null : c.dictionary.get(k);
            }
            if (isNull(c, row)) {
                return null;
            }
            return decode(c.data, c.offsets.get(row), c.offsets.get(row + 1));
        }

        private static boolean flag(Col c, int row) {
            return !isNull(c, row) && (c.bits.get(row >> 3) & (1 << (row & 7))) != 0;
        }

        private static double[] list(Col c, int row) {
            if (isNull(c, row)) {
                return null;
            }
            int from = c.offsets.get(row);
            double[] out = new double[c.offsets.get(row + 1) - from];
            c.items.get(from, out);
            return out;
        }

        @Override public Object value(String column, int row) {
            Col c = col(column, null);
            if (isNull(c, row)) {
                return null;
            }
            return switch (c.carrier) {
                case TEXT -> text(c, row);
                case INTEGER -> c.integers.get(row);
                case NUMBER -> c.numbers.get(row);
                case FLAG -> flag(c, row);
                case LIST -> list(c, row);
            };
        }

        @Override public String[] texts(String column) {
            Col c = col(column, Carrier.TEXT);
            String[] out = new String[rows];
            for (int r = 0; r < rows; r++) {
                out[r] = text(c, r);
            }
            return out;
        }

        @Override public long[] integers(String column) {
            Col c = col(column, Carrier.INTEGER);
            long[] out = new long[rows];
            c.integers.get(0, out);
            return out;
        }

        @Override public double[] numbers(String column) {
            Col c = col(column, Carrier.NUMBER);
            double[] out = new double[rows];
            c.numbers.get(0, out);
            return out;
        }

        @Override public boolean[] flags(String column) {
            Col c = col(column, Carrier.FLAG);
            boolean[] out = new boolean[rows];
            for (int r = 0; r < rows; r++) {
                out[r] = flag(c, r);
            }
            return out;
        }

        @Override public double[][] lists(String column) {
            Col c = col(column, Carrier.LIST);
            double[][] out = new double[rows][];
            for (int r = 0; r < rows; r++) {
                out[r] = list(c, r);
            }
            return out;
        }

        /** The columns over the same buffers: absolute reads only. */
        private final class MappedColumns implements Columns {
            private final List<String> names;

            MappedColumns() {
                List<String> n = new ArrayList<>();
                for (ColumnSchema c : schema.columns()) {
                    n.add(c.name());
                }
                names = List.copyOf(n);
            }

            @Override public int rows() { return rows; }
            @Override public List<String> names() { return names; }
            @Override public Lease lease() { return Lease.FOREVER; }
            @Override public Carrier carrier(String column) { return col(column, null).carrier; }

            @Override public DoubleBuffer numbers(String column) {
                return col(column, Carrier.NUMBER).numbers.duplicate().asReadOnlyBuffer();
            }

            @Override public LongBuffer integers(String column) {
                return col(column, Carrier.INTEGER).integers.duplicate().asReadOnlyBuffer();
            }

            @Override public String text(String column, int row) {
                return MappedTable.text(col(column, Carrier.TEXT), row);
            }

            @Override public boolean flag(String column, int row) {
                return MappedTable.flag(col(column, Carrier.FLAG), row);
            }

            @Override public boolean isNull(String column, int row) {
                return MappedTable.isNull(col(column, null), row);
            }

            @Override public DoubleBuffer list(String column, int row) {
                Col c = col(column, Carrier.LIST);
                if (MappedTable.isNull(c, row)) {
                    return null;
                }
                int from = c.offsets.get(row);
                DoubleBuffer d = c.items.duplicate();
                d.position(from).limit(c.offsets.get(row + 1));
                return d.slice().asReadOnlyBuffer();
            }

            @Override public IntBuffer codes(String column) {
                Col c = col(column, Carrier.TEXT);
                return c.codes == null ? null : c.codes.duplicate().asReadOnlyBuffer();
            }

            @Override public List<String> dictionary(String column) {
                return col(column, Carrier.TEXT).dictionary;
            }

            @Override public ByteBuffer validity(String column) {
                Col c = col(column, null);
                return c.nulls == null || c.nulls.capacity() == 0 ? null : c.nulls.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            }
        }
    }
}

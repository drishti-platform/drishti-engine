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

import com.ash.engine.ColumnSchema;
import com.ash.engine.ColumnSchema.Carrier;
import com.ash.engine.Control;
import com.ash.engine.EngineException;
import com.ash.engine.EngineException.Kind;
import com.ash.engine.Table;
import com.ash.engine.TableSchema;
import com.ash.engine.host.AnswerFiles;
import com.ash.engine.host.ImageFile;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.OutOfMemoryException;
import org.apache.arrow.vector.BaseIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.Float4Vector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.LargeVarCharVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.dictionary.Dictionary;
import org.apache.arrow.vector.ipc.ArrowStreamReader;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;

/**
 * Reads a table file as a table of a given schema, in place (engine API 0.1.3; {@link ArrowTableFiles}). The file is untrusted: the
 * official reader checks its framing and schema but not the contents of a buffer, so each loaded batch's declared columns go through Arrow's
 * own validation ({@code ValidateVectorVisitor}: buffer sizes; {@code ValidateVectorDataVisitor}: offsets in order and inside the data) before a cell is read; every failure is an
 * {@link EngineException} ({@code ENG-7009}), never a runtime exception. Arrow's bounds checks stay on (a host never sets
 * {@code arrow.enable_unsafe_memory_access}). One
 * record batch is live at a time under the call's allocator; each column's cells are appended to spill files of their own (beside the
 * file, removed at the end) and then written as the parts of one image file of the host's answer-image format ({@link AnswerFiles}), which
 * the returned table reads in place from a mapping. Nothing here grows with the rows on the heap: a batch is appended in slices of {@link #SLICE_ROWS} rows.
 */
final class TableFileReader {

    private TableFileReader() {
    }

    /** One declared column's spill files: the validity, a byte a row; the values; for text the offsets (an int a row, after a first 0) and data. */
    private static final class Spill {
        final ColumnSchema column;
        final Path nulls;
        final Path values;
        final Path data;
        final FileChannel nul;
        final FileChannel val;
        final FileChannel dat;
        boolean anyNull;
        long dataBytes;

        Spill(ColumnSchema column, Path dir, int j) throws IOException {
            this.column = column;
            this.nulls = dir.resolve("c" + j + ".nulls");
            this.values = dir.resolve("c" + j + ".values");
            this.data = dir.resolve("c" + j + ".data");
            this.nul = open(nulls);
            this.val = open(values);
            this.dat = column.carrier() == Carrier.TEXT ? open(data) : null;
            if (dat != null) {
                writeAll(val, ByteBuffer.allocate(4));                  // the offsets begin at 0
            }
        }

        private static FileChannel open(Path p) throws IOException {
            return FileChannel.open(p, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        }

        void close() {
            for (FileChannel c : new FileChannel[] {nul, val, dat}) {
                if (c != null) {
                    try {
                        c.close();
                    } catch (IOException e) {
                        // removed with the folder
                    }
                }
            }
        }
    }

    static Table read(ArrowTableFiles host, Path file, TableSchema schema, long maxRows, Control control) throws EngineException {
        String what = "table file " + (file == null ? "" : file.getFileName());
        if (schema == null) {
            throw ArrowTableFiles.refused(what, "no schema was given");
        }
        Path in = host.underWork(file, what);
        for (ColumnSchema c : schema.columns()) {
            if (c.carrier() == Carrier.LIST) {
                throw ArrowTableFiles.refused(what, "the column " + c.name() + " is a list; table files carry text, integer, number and flag columns in this release");
            }
        }
        if (!ArrowTableFiles.regular(in)) {
            throw bad(what, "there is no such file (or it is a link)");
        }
        long limit = ArrowTableFiles.limit(schema.columns().size());
        long n = host.nextRead();
        Path dir = in.resolveSibling(in.getFileName() + "." + n + ".spill");
        Path image = host.imageFor(in, n);
        host.sweep();
        host.takeImage(what);
        Table out = null;
        try (var held = host.budget().reserve(limit, what)) {
            try (BufferAllocator a = host.child(limit)) {
                int rows = spill(host, in, dir, schema, maxRows, control, a, what);
                out = image(host, dir, image, schema, rows, what);
                return out;
            } finally {
                remove(dir);
            }
        } catch (OutOfMemoryException e) {
            throw host.memory(what, e, limit, true);
        } finally {
            if (out == null) {
                host.untakeImage();                                     // no table, no mapping to count
            }
        }
    }

    private static EngineException bad(String what, String words) {
        return new EngineException("ENG-7009", Kind.FAILED, what + ": " + words);
    }

    /** Reads every batch, appends each declared column's cells to its spill files; the rows read. */
    private static int spill(ArrowTableFiles host, Path in, Path dir, TableSchema schema, long maxRows, Control control, BufferAllocator a, String what)
            throws EngineException {
        List<Spill> spills = new ArrayList<>();
        try (FileChannel ch = FileChannel.open(in, StandardOpenOption.READ);
                ArrowStreamReader reader = new ArrowStreamReader(ch, a)) {
            Files.createDirectories(dir);
            VectorSchemaRoot root = reader.getVectorSchemaRoot();
            Map<String, Field> fields = new HashMap<>();
            for (Field f : root.getSchema().getFields()) {
                fields.put(f.getName(), f);
            }
            for (ColumnSchema c : schema.columns()) {
                Field f = fields.get(c.name());
                if (f == null) {
                    throw bad(what, "the column " + c.name() + " is not in the file (it has " + fields.keySet().stream().sorted().toList() + ")");
                }
                String why = why(c, f, reader);
                if (why != null) {
                    throw bad(what, "the column " + c.name() + " is " + why);
                }
            }
            for (int j = 0; j < schema.columns().size(); j++) {
                spills.add(new Spill(schema.columns().get(j), dir, j));
            }
            long rows = 0;
            while (reader.loadNextBatch()) {
                ArrowTableFiles.check(control);
                int n = root.getRowCount();
                rows += n;
                if (rows > maxRows) {
                    throw ArrowTableFiles.tooMany(what, maxRows);
                }
                if (rows > Integer.MAX_VALUE - 8) {
                    throw ArrowTableFiles.tooMany(what, Integer.MAX_VALUE - 8);
                }
                for (Spill s : spills) {
                    validate(root.getVector(s.column.name()), what);
                }
                for (Spill s : spills) {
                    append(s, root.getVector(s.column.name()), reader, n, what);
                }
            }
            return (int) rows;
        } catch (OutOfMemoryException e) {
            throw host.memory(what, e, ArrowTableFiles.limit(schema.columns().size()), true);
        } catch (IOException | RuntimeException e) {
            if (e instanceof RuntimeException r && r.getCause() instanceof EngineException ee) {
                throw ee;
            }
            throw bad(what, "it is not a readable Arrow stream of the table (" + e.getClass().getSimpleName() + ": " + e.getMessage()
                    + "); the host reads uncompressed Arrow IPC streams");
        } finally {
            spills.forEach(Spill::close);
        }
    }

    /** Arrow's full validation of one loaded column: a file whose buffers do not describe the rows it claims is {@code ENG-7009}. */
    private static void validate(FieldVector v, String what) throws EngineException {
        try {
            v.accept(new org.apache.arrow.vector.validate.ValidateVectorVisitor(), null);          // buffer sizes against the row count
            v.accept(new org.apache.arrow.vector.validate.ValidateVectorDataVisitor(), null);      // the contents: offsets in order and inside the data
        } catch (RuntimeException e) {
            throw bad(what, "the column " + v.getName() + " does not hold what its batch says (" + e.getMessage() + ")");
        }
    }

    /** Null when the field can be read as {@code c}; else words. */
    private static String why(ColumnSchema c, Field f, ArrowStreamReader reader) throws IOException {
        ArrowType t = f.getType();
        if (f.getDictionary() != null) {
            Dictionary d = reader.getDictionaryVectors().get(f.getDictionary().getId());
            boolean text = c.carrier() == Carrier.TEXT && (d == null || d.getVector() instanceof VarCharVector);
            return text ? null : "dictionary-coded and cannot be read as " + c.type();
        }
        return switch (c.carrier()) {
            case TEXT -> t instanceof ArrowType.Utf8 || t instanceof ArrowType.LargeUtf8 ? null : "of type " + t + ", not text (utf8)";
            case INTEGER -> t instanceof ArrowType.Int i && (i.getIsSigned() ? i.getBitWidth() <= 64 : i.getBitWidth() <= 32) ? null
                    : "of type " + t + ", not an integer (a signed integer up to 64 bits)";
            case NUMBER -> t instanceof ArrowType.FloatingPoint p && p.getPrecision() != FloatingPointPrecision.HALF ? null
                    : "of type " + t + ", not a number (float32 or float64)";
            case FLAG -> t instanceof ArrowType.Bool ? null : "of type " + t + ", not a flag (bool)";
            case LIST -> "a list";
        };
    }

    /** The most rows one slice of a batch holds on the heap while it is appended: a batch of any size is read in slices of this many. */
    static final int SLICE_ROWS = 65_536;

    private static void append(Spill s, FieldVector v, ArrowStreamReader reader, int rows, String what) throws IOException, EngineException {
        Dictionary dict = v.getField().getDictionary() == null ? null : reader.getDictionaryVectors().get(v.getField().getDictionary().getId());
        for (int from = 0; from < rows; from += SLICE_ROWS) {
            slice(s, v, dict, from, Math.min(rows, from + SLICE_ROWS), what);
        }
    }

    private static void slice(Spill s, FieldVector v, Dictionary dict, int from, int to, String what) throws IOException, EngineException {
        int n = to - from;
        ByteBuffer nulls = ByteBuffer.allocate(n);
        ByteBuffer val = ByteBuffer.allocate(Math.toIntExact(Math.max(1, s.column.carrier() == Carrier.TEXT ? 4L * n : s.column.carrier() == Carrier.FLAG ? n : 8L * n)))
                .order(ByteOrder.LITTLE_ENDIAN);
        for (int i = from; i < to; i++) {
            boolean isNull = v.isNull(i);
            nulls.put((byte) (isNull ? 0 : 1));
            s.anyNull |= isNull;
            switch (s.column.carrier()) {
                case INTEGER -> val.putLong(isNull ? 0L : ((BaseIntVector) v).getValueAsLong(i));
                case NUMBER -> val.putDouble(isNull ? Double.NaN : v instanceof Float4Vector f ? f.get(i) : ((Float8Vector) v).get(i));
                case FLAG -> val.put((byte) (!isNull && ((BitVector) v).get(i) != 0 ? 1 : 0));
                default -> {
                    byte[] b = isNull ? null : text(v, dict, i);
                    if (b != null) {
                        s.dataBytes += b.length;
                        if (s.dataBytes > Integer.MAX_VALUE - 64) {
                            throw ArrowTableFiles.textTooLarge(what, s.column.name());
                        }
                        writeAll(s.dat, ByteBuffer.wrap(b));
                    }
                    val.putInt((int) s.dataBytes);                  // the end of this row's text
                }
            }
        }
        writeAll(s.nul, nulls.flip());
        writeAll(s.val, val.flip());
    }

    private static byte[] text(FieldVector v, Dictionary dict, int i) {
        if (dict != null) {
            long k = ((BaseIntVector) v).getValueAsLong(i);
            return ((VarCharVector) dict.getVector()).get(Math.toIntExact(k));
        }
        return v instanceof LargeVarCharVector l ? l.get(i) : ((VarCharVector) v).get(i);
    }

    private static void writeAll(FileChannel c, ByteBuffer b) throws IOException {
        while (b.hasRemaining()) {
            c.write(b);
        }
    }

    // ---- the image -------------------------------------------------------------------------------------------------------------------

    /**
     * Writes the spill files as the parts of one answer image by channel transfer (no spill file is ever mapped, so the request's folder is
     * removed whole on every platform) and opens the image in place; the image is deleted when the returned table is unreachable.
     */
    private static Table image(ArrowTableFiles host, Path dir, Path image, TableSchema schema, int rows, String what) throws EngineException {
        try {
            List<ImageFile.FilePart> parts = new ArrayList<>();
            for (int j = 0; j < schema.columns().size(); j++) {
                ColumnSchema c = schema.columns().get(j);
                String p = "t0.c" + j + ".";
                Path nulls = dir.resolve("c" + j + ".nulls");
                Path values = dir.resolve("c" + j + ".values");
                if (anyNull(nulls)) {
                    parts.add(new ImageFile.FilePart(p + "nulls", packed(nulls, dir.resolve("c" + j + ".nulls.bits"), rows)));
                }
                switch (c.carrier()) {
                    case NUMBER, INTEGER -> parts.add(new ImageFile.FilePart(p + "values", values));
                    case FLAG -> parts.add(new ImageFile.FilePart(p + "values", packed(values, dir.resolve("c" + j + ".values.bits"), rows)));
                    default -> {
                        parts.add(new ImageFile.FilePart(p + "offsets", values));
                        parts.add(new ImageFile.FilePart(p + "data", dir.resolve("c" + j + ".data")));
                    }
                }
            }
            ImageFile.writeFiles(image, Map.of("kind", "answer"), parts, false);
            Table t = AnswerFiles.open(image, List.of(new Stub(schema, rows)), host.mapper()).get(0);
            ArrowTableFiles.CLEANER.register(t, new Retire(image, host.pendingImages(), host.liveCounter()));
            return t;
        } catch (IOException | RuntimeException e) {
            ArrowTableFiles.retire(image, host.pendingImages());
            throw ArrowTableFiles.refused(what, "the table could not be kept in a file (" + e.getMessage() + ")");
        }
    }

    /** What the collector runs when a read table is unreachable (counts it out, deletes its image): holds the path, never the table. */
    private record Retire(Path image, java.util.Set<Path> pending, java.util.concurrent.atomic.AtomicInteger live) implements Runnable {
        @Override public void run() {
            live.decrementAndGet();
            ArrowTableFiles.retire(image, pending);
        }
    }

    private static boolean anyNull(Path nulls) throws IOException {
        try (FileChannel c = FileChannel.open(nulls, StandardOpenOption.READ)) {
            ByteBuffer b = ByteBuffer.allocate(1 << 16);
            while (c.read(b) > 0) {
                b.flip();
                while (b.hasRemaining()) {
                    if (b.get() == 0) {
                        return true;
                    }
                }
                b.clear();
            }
        }
        return false;
    }

    /** A byte a row (nulls: 1 = valid; flags: 1 = true) packed into Arrow's bitmap, in a file of its own written by channel (not mapped). */
    private static Path packed(Path bytes, Path bits, int rows) throws IOException {
        try (FileChannel in = FileChannel.open(bytes, StandardOpenOption.READ);
                FileChannel out = FileChannel.open(bits, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            ByteBuffer b = ByteBuffer.allocate(1 << 16);                // a multiple of 8 rows, so every chunk but the last ends on a byte
            byte[] packed = new byte[1 << 13];
            while (true) {
                b.clear();
                while (b.hasRemaining() && in.read(b) > 0) {
                    // fill the chunk
                }
                b.flip();
                int n = b.remaining();
                if (n == 0) {
                    return bits;
                }
                java.util.Arrays.fill(packed, (byte) 0);
                for (int k = 0; k < n; k++) {
                    if (b.get(k) != 0) {
                        packed[k >> 3] |= (byte) (1 << (k & 7));
                    }
                }
                writeAll(out, ByteBuffer.wrap(packed, 0, (n + 7) / 8));
            }
        }
    }

    private static void remove(Path dir) {
        try (var s = Files.walk(dir)) {
            for (Path p : s.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException | RuntimeException e) {
            // an engine's scratch folder is removed with the request
        }
    }

    /** The heap side {@link AnswerFiles#open} wants: a schema and a row count, nothing else. */
    private record Stub(TableSchema schema, int rows) implements Table {
        @Override public String[] texts(String column) { throw new UnsupportedOperationException(); }
        @Override public long[] integers(String column) { throw new UnsupportedOperationException(); }
        @Override public double[] numbers(String column) { throw new UnsupportedOperationException(); }
        @Override public boolean[] flags(String column) { throw new UnsupportedOperationException(); }
        @Override public double[][] lists(String column) { throw new UnsupportedOperationException(); }
        @Override public boolean isNull(String column, int row) { throw new UnsupportedOperationException(); }
    }
}

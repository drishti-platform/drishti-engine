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

import com.ash.engine.Batch;
import com.ash.engine.ColumnSchema;
import com.ash.engine.Control;
import com.ash.engine.EngineException;
import com.ash.engine.EngineException.Kind;
import com.ash.engine.Filter;
import com.ash.engine.InputTable;
import com.ash.engine.MemoryBudget;
import com.ash.engine.Scan;
import com.ash.engine.Table;
import com.ash.engine.TableFiles;
import com.ash.engine.TableSchema;
import com.ash.engine.host.KeptImages;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.OutOfMemoryException;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowStreamWriter;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;

/**
 * The host's {@link TableFiles} over the official Arrow Java IPC writer and reader (engine API 0.1.3; specification 5.4). A thin wrapper:
 * the format is Arrow's own stream, uncompressed, one record batch of at most {@link #BATCH_ROWS} rows; TEXT utf8, INTEGER int64, NUMBER
 * float64, FLAG bool, every field nullable. Each call takes a child allocator named {@code engine-<id>-tablefile} from the host's one
 * capped parent ({@link Root}), limited to {@link #limit} and held as a reservation of that size on the budget the host names for table files (direct memory, not the heap) for the length
 * of the call; an allocator that is over its cap is {@code ENG-7007} (busy, ask again), never a larger limit. A file is read and written
 * only under the instance's work folder. Codes: {@code ENG-7006} none here ({@link TableFiles#NONE}), {@code ENG-7007} memory busy,
 * {@code ENG-7008} more rows than asked, {@code ENG-7009} a file that cannot be read as the table, {@code ENG-7010} a table that cannot
 * be written or a file outside the work folder. Reads are in {@link TableFileReader}.
 */
public final class ArrowTableFiles implements TableFiles {

    /** The most rows of one record batch. */
    public static final int BATCH_ROWS = 65_536;

    /** Runs the deletes (and the count) of read tables the collector found unreachable. */
    static final java.lang.ref.Cleaner CLEANER = java.lang.ref.Cleaner.create();

    /** The host's allocators: one child per call, all under one parent (the host's, or {@link Root}). */
    @FunctionalInterface
    public interface Allocators {
        BufferAllocator child(String name, long limitBytes);
    }

    /** One capped parent (Arrow's {@link RootAllocator}) for a host that has none: every child is a child of it. Closes with 0 bytes out. */
    public static final class Root implements Allocators, AutoCloseable {
        private final RootAllocator root;

        public Root(long capBytes) {
            this.root = new RootAllocator(capBytes);
        }

        @Override
        public BufferAllocator child(String name, long limitBytes) {
            return root.newChildAllocator(name, 0, limitBytes);
        }

        /** Bytes allocated under the parent now. */
        public long allocated() {
            return root.getAllocatedMemory();
        }

        @Override
        public void close() {
            root.close();
        }
    }

    private final MemoryBudget budget;
    private final Path workDir;
    private final String name;
    private final Allocators allocators;
    private final KeptImages.Mapper mapper;
    /** The most read tables alive at once on one instance, unless the host sets another: each holds one mapping until the collector runs. */
    public static final int MAX_LIVE_IMAGES = 4_096;

    private final java.util.concurrent.atomic.AtomicInteger liveImages = new java.util.concurrent.atomic.AtomicInteger();
    private volatile int maximumLiveImages = MAX_LIVE_IMAGES;
    private final Path imageDir;
    private final Set<Path> pendingImages = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.AtomicLong reads = new java.util.concurrent.atomic.AtomicLong();

    /**
     * @param budget the budget the host names for table files: each call holds its allocator limit on it. The bytes are Arrow's direct
     *        memory, outside the heap: a host whose instance budgets are heap gives a budget of its direct memory, not the heap slice
     * @param workDir the instance's work folder: the only place a file is written or read
     * @param instanceId the instance's id, in the allocator's name
     */
    public ArrowTableFiles(MemoryBudget budget, Path workDir, String instanceId, Allocators allocators) {
        this(budget, workDir, instanceId, allocators, KeptImages.Mapper.JDK);
    }

    /** As above, with the host's mapper for the image a read returns ({@link KeptImages.Mapper}). */
    public ArrowTableFiles(MemoryBudget budget, Path workDir, String instanceId, Allocators allocators, KeptImages.Mapper mapper) {
        this.budget = budget;
        this.workDir = workDir.toAbsolutePath().normalize();
        this.imageDir = this.workDir.resolve("table-images");
        this.name = "engine-" + instanceId + "-tablefile";
        this.allocators = allocators;
        this.mapper = mapper;
    }

    /** The allocator limit and budget reservation of one call over {@code columns} columns: {@code max(16 MB, 65,536 x columns x 64)}. */
    public static long limit(int columns) {
        return Math.max(16L << 20, (long) BATCH_ROWS * columns * 64);
    }

    // ---- shared with the reader ------------------------------------------------------------------------------------------------------

    Path underWork(Path file, String what) throws EngineException {
        if (file == null) {
            throw refused(what, "no file was named");
        }
        Path p = (file.isAbsolute() ? file : workDir.resolve(file)).toAbsolutePath().normalize();
        if (!p.startsWith(workDir) || p.equals(workDir)) {
            throw refused(what, "the file " + file.getFileName() + " is not under the engine's work folder, the only place a table file lives");
        }
        return p;
    }

    static EngineException refused(String what, String words) {
        return new EngineException("ENG-7010", Kind.FAILED, what + ": " + words);
    }

    /** A number for one read: the names of its spill folder and image, so two reads of one file never share them. */
    long nextRead() {
        return reads.incrementAndGet();
    }

    /**
     * The image a read returns lives in the host's own folder {@code table-images} under the work folder, never in the request's: the
     * request's folder holds nothing that is mapped and is removed whole, on every platform. The image is deleted when its table is
     * unreachable ({@link #retire}); a delete that fails (Windows, while mapped) is retried by {@link #sweep} on the next read.
     */
    Path imageFor(Path in, long n) {
        return imageDir.resolve(in.getFileName() + "." + n + ".image");
    }

    /** The read tables alive now (made, and not yet found unreachable by the collector). */
    public int liveImages() {
        return liveImages.get();
    }

    /** The bound on {@link #liveImages}: a read over it is {@code ENG-7007} in words until the collector has freed earlier results. */
    public void maximumLiveImages(int maximum) {
        this.maximumLiveImages = Math.max(1, maximum);
    }

    /** Counts one more read table, or refuses in words when the bound is reached. */
    void takeImage(String what) throws EngineException {
        if (liveImages.incrementAndGet() > maximumLiveImages) {
            liveImages.decrementAndGet();
            throw new EngineException("ENG-7007", Kind.UNAVAILABLE, what + ": " + maximumLiveImages + " tables read from table files are alive "
                    + "(each holds one mapping until it is released); ask again when earlier results are released", Map.of("retry-after-seconds", "1"), null);
        }
    }

    void untakeImage() {
        liveImages.decrementAndGet();
    }

    java.util.concurrent.atomic.AtomicInteger liveCounter() {
        return liveImages;
    }

    /** Deletes an image file now, or leaves it to {@link #sweep}. */
    static void retire(Path image, Set<Path> pending) {
        try {
            Files.deleteIfExists(image);
            pending.remove(image);
        } catch (IOException | RuntimeException e) {
            pending.add(image);
        }
    }

    Set<Path> pendingImages() {
        return pendingImages;
    }

    /** Retries the image deletes that failed. */
    void sweep() {
        for (Path p : new ArrayList<>(pendingImages)) {
            retire(p, pendingImages);
        }
    }

    /**
     * The words for an allocator that said no. When the call's own limit was what failed, no waiting helps: LIMIT, in words;
     * when the host's one parent was full, UNAVAILABLE: ask again.
     */
    EngineException memory(String what, OutOfMemoryException e, long limit, boolean reading) {
        if (ownLimit(e)) {
            return new EngineException("ENG-7008", Kind.LIMIT, what + ": a record batch needs more than " + (limit >> 20)
                    + " MB, the most one call may hold for this table; " + (reading ? "write the file in batches of at most 65,536 rows with fewer bytes each"
                            : "one row needs more than that"));
        }
        return busy(what, e);
    }

    private boolean ownLimit(OutOfMemoryException e) {
        return e.getOutcomeDetails().map(d -> d.getFailedAllocator()).map(f -> f != null && name.equals(f.getName())).orElse(false);
    }

    static EngineException busy(String what, OutOfMemoryException e) {
        return new EngineException("ENG-7007", Kind.UNAVAILABLE, what + ": the host's table-file memory is full or this table needs more than "
                + "its share (" + e.getMessage() + "); ask again", Map.of("retry-after-seconds", "1"), e);
    }

    /** One text column of a table file holds more bytes than a mapped part can (about 2 GB): its own words, not a row count. */
    static EngineException textTooLarge(String what, String column) {
        return new EngineException("ENG-7008", Kind.LIMIT, what + ": the text of the column " + column + " is over " + (Integer.MAX_VALUE - 64)
                + " bytes, the most one column of a table file holds; split the table into files of fewer rows");
    }

    static EngineException tooMany(String what, long maxRows) {
        return new EngineException("ENG-7008", Kind.LIMIT, what + ": more than " + maxRows + " rows; ask for fewer, or raise the engine's row limit");
    }

    static void check(Control control) throws EngineException {
        if (control != null) {
            control.check();
        }
    }

    BufferAllocator child(long limit) {
        return allocators.child(name, limit);
    }

    MemoryBudget budget() {
        return budget;
    }

    KeptImages.Mapper mapper() {
        return mapper;
    }

    // ---- write -----------------------------------------------------------------------------------------------------------------------

    @Override
    public Written write(InputTable table, List<ColumnSchema> columns, Path file, long maxRows, Control control) throws EngineException {
        String what = "table file " + (file == null ? "" : file.getFileName()) + " (" + (table == null ? "no table" : table.name()) + ")";
        if (table == null || columns == null) {
            throw refused(what, "no table or no columns were given");
        }
        Path out = underWork(file, what);
        List<Field> fields = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (ColumnSchema c : columns) {
            if (!seen.add(c.name())) {
                throw refused(what, "the column " + c.name() + " is named twice");
            }
            fields.add(new Field(c.name(), FieldType.nullable(arrowType(c, what)), null));
        }
        if (!table.present()) {
            throw refused(what, "the table is not there for this snapshot");
        }
        long known = table.rows();
        if (known >= 0 && known > maxRows) {
            throw tooMany(what, maxRows);
        }
        try (MemoryBudget.Reservation held = budget.reserve(limit(columns.size()), what)) {
            try (BufferAllocator a = child(limit(columns.size()))) {
                return writeTo(table, columns, new Schema(fields), out, maxRows, control, a, what);
            }
        }
    }

    private static ArrowType arrowType(ColumnSchema c, String what) throws EngineException {
        return switch (c.carrier()) {
            case TEXT -> ArrowType.Utf8.INSTANCE;
            case INTEGER -> new ArrowType.Int(64, true);
            case NUMBER -> new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE);
            case FLAG -> ArrowType.Bool.INSTANCE;
            case LIST -> throw refused(what, "the column " + c.name() + " is a list; table files carry text, integer, number and flag columns in this release");
        };
    }

    private Written writeTo(InputTable table, List<ColumnSchema> columns, Schema schema, Path out, long maxRows, Control control,
            BufferAllocator a, String what) throws EngineException {
        long[] rows = {0};
        boolean ok = false;
        try (VectorSchemaRoot root = VectorSchemaRoot.create(schema, a);
                FileChannel ch = FileChannel.open(out, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
                ArrowStreamWriter w = new ArrowStreamWriter(root, null, ch)) {
            w.start();
            List<String> names = columns.stream().map(ColumnSchema::name).toList();
            table.scan(new Scan(names, Filter.ALL, BATCH_ROWS), batch -> {
                check(control);
                int step = BATCH_ROWS;
                for (int from = 0; from < batch.rows();) {
                    int n = Math.min(step, batch.rows() - from);
                    if (rows[0] + n > maxRows) {
                        throw tooMany(what, maxRows);
                    }
                    try {
                        fill(root, columns, batch, from, n);
                        w.writeBatch();
                    } catch (IOException e) {
                        throw refused(what, "the file could not be written (" + e.getMessage() + ")");
                    } catch (OutOfMemoryException e) {
                        if (!ownLimit(e)) {
                            throw e;
                        }
                        if (n == 1) {
                            throw memory(what, e, limit(columns.size()), false);
                        }
                        root.clear();                                      // a smaller batch: the format allows fewer than 65,536 rows
                        step = Math.max(1, n / 2);
                        continue;
                    }
                    rows[0] += n;
                    from += n;
                    check(control);
                }
            });
            w.end();
            ok = true;
        } catch (OutOfMemoryException e) {
            throw memory(what, e, limit(columns.size()), false);
        } catch (IOException e) {
            throw refused(what, "the file could not be written (" + e.getMessage() + ")");
        } finally {
            if (!ok) {
                try {
                    Files.deleteIfExists(out);
                } catch (IOException e) {
                    // the engine's scratch folder removes it
                }
            }
        }
        try {
            return new Written(rows[0], Files.size(out));
        } catch (IOException e) {
            throw refused(what, "the file could not be read back for its size (" + e.getMessage() + ")");
        }
    }

    private static void fill(VectorSchemaRoot root, List<ColumnSchema> columns, Batch batch, int from, int n) {
        for (int j = 0; j < columns.size(); j++) {
            ColumnSchema c = columns.get(j);
            String col = c.name();
            FieldVector v = root.getVector(j);
            v.reset();
            switch (c.carrier()) {
                case INTEGER -> {
                    BigIntVector x = (BigIntVector) v;
                    x.allocateNew(n);
                    long[] a = batch.integers(col);
                    for (int i = 0; i < n; i++) {
                        if (batch.isNull(col, from + i)) {
                            x.setNull(i);
                        } else {
                            x.set(i, a[from + i]);
                        }
                    }
                }
                case NUMBER -> {
                    Float8Vector x = (Float8Vector) v;
                    x.allocateNew(n);
                    double[] a = batch.numbers(col);
                    for (int i = 0; i < n; i++) {
                        if (batch.isNull(col, from + i)) {
                            x.setNull(i);
                        } else {
                            x.set(i, a[from + i]);
                        }
                    }
                }
                case FLAG -> {
                    BitVector x = (BitVector) v;
                    x.allocateNew(n);
                    boolean[] a = batch.flags(col);
                    for (int i = 0; i < n; i++) {
                        if (batch.isNull(col, from + i)) {
                            x.setNull(i);
                        } else {
                            x.set(i, a[from + i] ? 1 : 0);
                        }
                    }
                }
                default -> {
                    VarCharVector x = (VarCharVector) v;
                    x.allocateNew(n);
                    String[] a = batch.texts(col);
                    for (int i = 0; i < n; i++) {
                        if (a[from + i] == null || batch.isNull(col, from + i)) {
                            x.setNull(i);
                        } else {
                            x.setSafe(i, a[from + i].getBytes(StandardCharsets.UTF_8));
                        }
                    }
                }
            }
            v.setValueCount(n);
        }
        root.setRowCount(n);
    }

    // ---- read ------------------------------------------------------------------------------------------------------------------------

    @Override
    public Table read(Path file, TableSchema schema, long maxRows, Control control) throws EngineException {
        return TableFileReader.read(this, file, schema, maxRows, control);
    }

    /** True when a regular file (no link) is there: used by the reader. */
    static boolean regular(Path p) {
        return Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS);
    }
}

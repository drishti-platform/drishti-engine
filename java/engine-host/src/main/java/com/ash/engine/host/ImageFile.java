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

import com.ash.engine.DoubleVectors;
import com.ash.engine.EngineException;
import com.ash.engine.FloatVectors;
import com.ash.engine.ImageWriter;
import com.ash.engine.Kept;
import com.ash.engine.Lease;
import com.ash.engine.VectorViews;
import com.ash.engine.text.Canonical;
import com.ash.engine.text.StrictYaml;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The one file format of host-owned images (specification 18 rule 8): an engine's kept images ({@link KeptImages}) and the host's input
 * vectors. Laid out as Arrow lays out buffers: little-endian, each part 64-byte aligned, a part of float32 or float64 rows one row-major
 * buffer; a header after the parts (canonical JSON: the caller's fields and {@code parts}, each part's name, kind, rows, width, offset and
 * length), found through the first 24 bytes (magic, header offset, header length).
 *
 * <ul>
 *   <li><b>Written whole.</b> By plain I/O to a part file beside the file, through one buffer of at most 4 MB, forced, then moved into
 *       place atomically; a builder that fails leaves neither file.</li>
 *   <li><b>Mapped in pieces.</b> A vector part is mapped in pieces of at most {@link #PIECE_BYTES}, each a run of whole rows (a row is
 *       never across two), and read as one view ({@link VectorViews#doubles(List, int, java.nio.IntBuffer, Lease)}): no part is limited
 *       to the 2 GB of one mapping. A bytes part is mapped whole.</li>
 * </ul>
 */
public final class ImageFile {

    /** The most bytes one mapping of a vector part holds. */
    public static final long PIECE_BYTES = 1L << 30;

    private static final String MAGIC = "DRKEPT01";
    private static final int ALIGN = 64;
    private static final int BUFFER = 4 << 20;

    private ImageFile() {
    }

    /** A part as the header names it. */
    public record Part(String name, String kind, int rows, int width, long offset, long length) {}

    /**
     * Writes an image: {@code header}'s fields and the parts {@code builder} writes, to a part file moved into place whole (replacing a
     * file of the same name). IOException for the disk; the builder's own EngineException as thrown.
     */
    public static void write(Path file, Map<String, Object> header, Kept.ImageBuilder builder) throws IOException, EngineException {
        write(file, header, builder, true);
    }

    /**
     * As {@link #write(Path, Map, Kept.ImageBuilder)}; {@code durable} false skips the final {@code force}: for a file a run owns and
     * no later run reads (the answers folder), where a crash loses nothing that is not rebuilt.
     */
    public static void write(Path file, Map<String, Object> header, Kept.ImageBuilder builder, boolean durable)
            throws IOException, EngineException {
        Path part = file.resolveSibling(file.getFileName() + ".part");
        try {
            Files.createDirectories(file.getParent());
            try (FileChannel ch = FileChannel.open(part, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                Writer w = new Writer(ch);
                ch.write(ByteBuffer.allocate(ALIGN), 0);                // the magic and the header's place, written last
                w.at = ALIGN;
                try {
                    builder.write(w);
                } catch (UncheckedIOException e) {
                    throw e.getCause();
                }
                Map<String, Object> h = new LinkedHashMap<>(header);
                h.put("parts", w.parts);
                byte[] hb = Canonical.json(h).getBytes(StandardCharsets.UTF_8);
                long at = w.at;
                write(ch, ByteBuffer.wrap(hb), at);
                ByteBuffer head = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
                head.put(MAGIC.getBytes(StandardCharsets.US_ASCII)).putLong(at).putLong(hb.length).flip();
                write(ch, head, 0);
                if (durable) {
                    ch.force(true);
                }
            }
            Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            try {
                Files.deleteIfExists(part);
            } catch (IOException e) {
                // removed with the folder
            }
        }
    }

    /** A bytes part whose content is the whole of a file ({@link #writeFiles}). */
    public record FilePart(String name, Path source) {}

    /**
     * Writes an image whose parts are bytes parts copied from files by channel transfer, in the order given (a file of no bytes is not a
     * part). Nothing is mapped: a source file can be deleted at once, on every platform. {@code durable} as in
     * {@link #write(Path, Map, Kept.ImageBuilder, boolean)}.
     */
    public static void writeFiles(Path file, Map<String, Object> header, List<FilePart> parts, boolean durable) throws IOException {
        try {
            write(file, header, w -> {
                for (FilePart p : parts) {
                    try {
                        ((Writer) w).file(p.name(), p.source());
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
            }, durable);
        } catch (EngineException e) {
            throw new IOException(e.getMessage(), e);                  // the builder throws none of its own
        }
    }

    /**
     * Maps the image in {@code file} when it is of this form and {@code accept} takes its header (read before anything is mapped); null
     * otherwise. Each region through {@code mapper}; {@link Mapped#release()} releases them.
     */
    public static Mapped open(Path file, KeptImages.Mapper mapper, Predicate<Map<String, Object>> accept) throws IOException {
        return open(file, mapper, accept, PIECE_BYTES);
    }

    /**
     * Maps the whole file once (one region; the file is under 2 GB, else an IOException in words) when it is an image {@code accept}
     * takes; null otherwise. Each part is a read-only little-endian slice of that region. Only bytes parts are offered: a vector part is
     * an IOException. The caller decides when the region is released; a caller that leaves it to the garbage collector never calls
     * {@link Mapped#release()}.
     */
    public static Mapped openWhole(Path file, KeptImages.Mapper mapper, Predicate<Map<String, Object>> accept) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            if (size >= Integer.MAX_VALUE) {
                throw new IOException("the image " + file.getFileName() + " holds " + size + " bytes: a whole mapping is under 2 GB");
            }
            Head head = header(ch, size, accept);
            if (head == null) {
                return null;
            }
            Map<String, Object> header = head.header();
            KeptImages.Region r = mapper.map(ch, 0, size);
            List<KeptImages.Region> regions = List.of(r);
            try {
                ByteBuffer whole = r.buffer().order(ByteOrder.LITTLE_ENDIAN);
                Map<String, Part> parts = new LinkedHashMap<>();
                Map<String, List<ByteBuffer>> pieces = new LinkedHashMap<>();
                for (Object o : (List<?>) header.get("parts")) {
                    Part p = part((Map<?, ?>) o, size, head.at());
                    if (!"bytes".equals(p.kind())) {
                        throw new IOException("the part " + p.name() + " is " + p.kind() + ": a whole mapping offers bytes parts only");
                    }
                    parts.put(p.name(), p);
                    ByteBuffer slice = whole.duplicate().position((int) p.offset()).limit((int) (p.offset() + p.length())).slice();
                    pieces.put(p.name(), p.length() == 0 ? List.of() : List.of(slice.order(ByteOrder.LITTLE_ENDIAN)));
                }
                return new Mapped(file, size, Collections.unmodifiableMap(header), Collections.unmodifiableMap(parts), pieces, regions);
            } catch (IOException | RuntimeException e) {
                r.release().run();
                throw e;
            }
        }
    }

    static Mapped open(Path file, KeptImages.Mapper mapper, Predicate<Map<String, Object>> accept, long pieceBytes) throws IOException {
        List<KeptImages.Region> regions = new ArrayList<>();
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = ch.size();
            Head head = header(ch, size, accept);
            if (head == null) {
                return null;
            }
            Map<String, Object> header = head.header();
            Map<String, Part> parts = new LinkedHashMap<>();
            Map<String, List<ByteBuffer>> pieces = new LinkedHashMap<>();
            for (Object o : (List<?>) header.get("parts")) {
                Part p = part((Map<?, ?>) o, size, head.at());
                parts.put(p.name(), p);
                pieces.put(p.name(), map(ch, mapper, p, pieceBytes, regions));
            }
            return new Mapped(file, size, Collections.unmodifiableMap(header), Collections.unmodifiableMap(parts), pieces, regions);
        } catch (IOException | RuntimeException e) {
            regions.forEach(r -> r.release().run());
            throw e;
        }
    }

    /** The header of the image in {@code ch} when it is of this form and {@code accept} takes it; null otherwise. */
    private record Head(Map<String, Object> header, long at) {
    }

    private static Head header(FileChannel ch, long size, Predicate<Map<String, Object>> accept) throws IOException {
        if (size < 24) {
            return null;
        }
        ByteBuffer head = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        ch.read(head, 0);
        head.flip();
        byte[] magic = new byte[MAGIC.length()];
        head.get(magic);
        if (!MAGIC.equals(new String(magic, StandardCharsets.US_ASCII))) {
            return null;                                                // not an image of this form
        }
        long at = head.getLong();
        long len = head.getLong();
        if (at < ALIGN || len <= 0 || len > Integer.MAX_VALUE || at + len > size) {
            return null;
        }
        ByteBuffer hb = ByteBuffer.allocate((int) len);
        while (hb.hasRemaining() && ch.read(hb, at + hb.position()) > 0) {
            // read the whole header
        }
        Map<String, Object> header = StrictYaml.readMap(new String(hb.array(), StandardCharsets.UTF_8));
        return accept.test(header) ? new Head(header, at) : null;
    }

    private static Part part(Map<?, ?> m, long size, long at) throws IOException {
        Part p = new Part(String.valueOf(m.get("name")), String.valueOf(m.get("kind")), ((Number) m.get("rows")).intValue(),
                ((Number) m.get("width")).intValue(), ((Number) m.get("offset")).longValue(), ((Number) m.get("length")).longValue());
        if (p.offset() < ALIGN || p.length() < 0 || p.offset() + p.length() > at) {
            throw new IOException("the part " + p.name() + " lies outside the file");
        }
        return p;
    }

    /** One part's pieces: whole rows each, at most {@code pieceBytes} (one row at least); a bytes part whole. */
    private static List<ByteBuffer> map(FileChannel ch, KeptImages.Mapper mapper, Part p, long pieceBytes, List<KeptImages.Region> regions)
            throws IOException {
        if (p.length() == 0) {
            return List.of();
        }
        int unit = switch (p.kind()) {
            case "floats" -> 4;
            case "doubles" -> 8;
            default -> 0;
        };
        long rowBytes = (long) unit * p.width();
        if (unit == 0 || rowBytes == 0) {
            if (p.length() > Integer.MAX_VALUE) {
                throw new IOException("the bytes part " + p.name() + " holds " + p.length() + " bytes: a bytes part is at most 2 GB");
            }
            return List.of(region(ch, mapper, p.offset(), p.length(), regions));
        }
        if (p.length() != rowBytes * p.rows()) {
            throw new IOException("the part " + p.name() + " holds " + p.length() + " bytes, not " + p.rows() + " rows of " + rowBytes);
        }
        long perPiece = Math.max(1, Math.min(pieceBytes, Integer.MAX_VALUE) / rowBytes);
        List<ByteBuffer> out = new ArrayList<>();
        for (long r = 0; r < p.rows(); r += perPiece) {
            long n = Math.min(perPiece, p.rows() - r);
            out.add(region(ch, mapper, p.offset() + r * rowBytes, n * rowBytes, regions));
        }
        return List.copyOf(out);
    }

    private static ByteBuffer region(FileChannel ch, KeptImages.Mapper mapper, long offset, long length, List<KeptImages.Region> regions)
            throws IOException {
        KeptImages.Region r = mapper.map(ch, offset, length);
        regions.add(r);
        return r.buffer().order(ByteOrder.LITTLE_ENDIAN);
    }

    /** A mapped image: its header, its parts as views, and the regions to release (never read after). */
    public static final class Mapped {
        private final Path file;
        private final long size;
        private final Map<String, Object> header;
        private final Map<String, Part> parts;
        private final Map<String, List<ByteBuffer>> pieces;
        private final List<KeptImages.Region> regions;

        Mapped(Path file, long size, Map<String, Object> header, Map<String, Part> parts, Map<String, List<ByteBuffer>> pieces,
                List<KeptImages.Region> regions) {
            this.file = file;
            this.size = size;
            this.header = header;
            this.parts = parts;
            this.pieces = pieces;
            this.regions = List.copyOf(regions);
        }

        public Path file() {
            return file;
        }

        /** The file's bytes. */
        public long size() {
            return size;
        }

        public Map<String, Object> header() {
            return header;
        }

        /** The parts, in the order written. */
        public Map<String, Part> parts() {
            return parts;
        }

        /** A float64 part as one view over its pieces; {@code lengths}: a bytes part of int32 row lengths, or null (every row full). */
        public DoubleVectors doubles(String part, String lengths, Lease lease) {
            Part p = part(part, "doubles");
            List<DoubleBuffer> b = pieces.get(part).stream().map(x -> x.duplicate().order(ByteOrder.LITTLE_ENDIAN).asDoubleBuffer()).toList();
            return VectorViews.doubles(b, p.width(), lengths == null ? null : bytes(lengths).asIntBuffer(), lease);
        }

        /** A float32 part as one view over its pieces; as {@link #doubles}. */
        public FloatVectors floats(String part, String lengths, Lease lease) {
            Part p = part(part, "floats");
            List<FloatBuffer> b = pieces.get(part).stream().map(x -> x.duplicate().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()).toList();
            return VectorViews.floats(b, p.width(), lengths == null ? null : bytes(lengths).asIntBuffer(), lease);
        }

        /** A bytes part, read-only, little-endian. */
        public ByteBuffer bytes(String part) {
            part(part, "bytes");
            List<ByteBuffer> b = pieces.get(part);
            return b.isEmpty() ? ByteBuffer.allocate(0).asReadOnlyBuffer() : b.get(0).asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);
        }

        private Part part(String name, String kind) {
            Part p = parts.get(name);
            if (p == null || !p.kind().equals(kind)) {
                throw new IllegalArgumentException("the image has no " + kind + " part " + name);
            }
            return p;
        }

        /** Releases every mapped region; nothing is read after. */
        public void release() {
            regions.forEach(r -> r.release().run());
        }
    }

    private static void write(FileChannel ch, ByteBuffer b, long at) throws IOException {
        long to = at;
        while (b.hasRemaining()) {
            to += ch.write(b, to);
        }
    }

    /** An image's parts written in order, each 64-byte aligned, through one buffer of at most 4 MB. */
    private static final class Writer implements ImageWriter {
        final FileChannel ch;
        final List<Map<String, Object>> parts = new ArrayList<>();
        final Set<String> names = new HashSet<>();
        long at;

        Writer(FileChannel ch) {
            this.ch = ch;
        }

        private long begin(String part) {
            if (!names.add(part)) {
                throw new IllegalArgumentException("the image has a part " + part + " already");
            }
            at = (at + ALIGN - 1) / ALIGN * ALIGN;
            return at;
        }

        private void end(String part, String kind, int rows, int width, long from) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("name", part);
            p.put("kind", kind);
            p.put("rows", rows);
            p.put("width", width);
            p.put("offset", from);
            p.put("length", at - from);
            parts.add(p);
        }

        private ByteBuffer buffer(int rows, long rowBytes) {
            long rowsIn = Math.max(1, BUFFER / Math.max(1, rowBytes));
            long bytes = Math.max(8, Math.min(rowsIn, Math.max(1, rows)) * rowBytes);
            return ByteBuffer.allocate(Math.toIntExact(bytes)).order(ByteOrder.LITTLE_ENDIAN);
        }

        private void flush(ByteBuffer b) {
            b.flip();
            try {
                long to = at;
                while (b.hasRemaining()) {
                    to += ch.write(b, to);
                }
                at = to;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            b.clear();
        }

        @Override
        public void floats(String part, int rows, int width, FloatRows source) throws EngineException {
            long from = begin(part);
            float[] row = new float[width];
            long rowBytes = 4L * width;
            ByteBuffer b = buffer(rows, rowBytes);
            for (int i = 0; i < rows; i++) {
                source.row(i, row);
                if (b.remaining() < rowBytes) {
                    flush(b);
                }
                b.asFloatBuffer().put(row);
                b.position(b.position() + (int) rowBytes);
            }
            flush(b);
            end(part, "floats", rows, width, from);
        }

        @Override
        public void doubles(String part, int rows, int width, DoubleRows source) throws EngineException {
            long from = begin(part);
            double[] row = new double[width];
            long rowBytes = 8L * width;
            ByteBuffer b = buffer(rows, rowBytes);
            for (int i = 0; i < rows; i++) {
                source.row(i, row);
                if (b.remaining() < rowBytes) {
                    flush(b);
                }
                b.asDoubleBuffer().put(row);
                b.position(b.position() + (int) rowBytes);
            }
            flush(b);
            end(part, "doubles", rows, width, from);
        }

        /** A bytes part copied from {@code source} by channel transfer; nothing when the file is empty. */
        void file(String part, Path source) throws IOException {
            try (FileChannel in = FileChannel.open(source, StandardOpenOption.READ)) {
                long size = in.size();
                if (size == 0) {
                    return;
                }
                long from = begin(part);
                long done = 0;
                while (done < size) {
                    long n = ch.transferFrom(in, from + done, size - done);
                    if (n <= 0) {
                        throw new IOException("the file " + source.getFileName() + " ended after " + done + " of " + size + " bytes");
                    }
                    done += n;
                }
                at = from + size;
                end(part, "bytes", 0, 0, from);
            }
        }

        @Override
        public void bytes(String part, ByteBuffer data) {
            long from = begin(part);
            ByteBuffer b = data.duplicate();
            try {
                while (b.hasRemaining()) {
                    at += ch.write(b, at);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            end(part, "bytes", 0, 0, from);
        }
    }
}

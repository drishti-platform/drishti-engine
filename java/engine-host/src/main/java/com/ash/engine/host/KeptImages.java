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
import com.ash.engine.EngineException.Kind;
import com.ash.engine.FloatVectors;
import com.ash.engine.Image;
import com.ash.engine.ImageWriter;
import com.ash.engine.Kept;
import com.ash.engine.Lease;
import com.ash.engine.Session;
import com.ash.engine.VectorViews;
import com.ash.engine.text.Canonical;
import com.ash.engine.text.StrictYaml;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * The host's kept images of one engine instance (specification 18 rule 8; {@link Kept}): files under {@code root}
 * ({@code <root>/<snapshot>/<name>-<digest>.kept}), written once through an {@link ImageWriter} by plain I/O to a part file, moved into
 * place whole, then mapped read-only part by part through the host's {@link Mapper} and leased to the sessions that read them.
 *
 * <ul>
 *   <li><b>Keyed by the host.</b> The digest is the SHA-384 of the engine, its version, descriptor and options hashes, the session's
 *       snapshot, the stamps of its inputs, the visibility and the name ({@link Keyed}). The engine supplies only the name.</li>
 *   <li><b>Built once.</b> One builder per key on this server; other callers wait for it and map its file. A file found (a restart, a
 *       second session, another node on the same storage) is mapped, never rebuilt; its header must name the same key.</li>
 *   <li><b>Leased.</b> Each session that found or built an image leases it; {@link #release} ends a closed session's leases. An image no
 *       session leases is unmapped and its file deleted once a newer image of the same snapshot and name exists (its key is no longer
 *       current) or the folder is over its byte limit. A view read after its lease ended refuses ({@code ENG-5024}).</li>
 *   <li><b>Framed as Arrow lays buffers out.</b> Little-endian, each part 64-byte aligned: a part of float32 or float64 rows is one
 *       contiguous row-major buffer (a fixed-size list's child buffer); a header after the parts names each part's kind, rows, width,
 *       offset and length.</li>
 * </ul>
 */
public final class KeptImages implements Kept, AutoCloseable {

    /** How a region of a file is mapped and released (a host plugs its own: Drishti's FileMaps). */
    public interface Mapper {

        /** The JDK's own mapping: released when the buffer is collected. */
        Mapper JDK = (ch, offset, length) -> new Region(ch.map(FileChannel.MapMode.READ_ONLY, offset, length), () -> { });

        Region map(FileChannel channel, long offset, long length) throws IOException;
    }

    /** A mapped region and how to release it (never read after). */
    public record Region(ByteBuffer buffer, Runnable release) {}

    /** The parts of a key the host knows of a session: its snapshot, the stamps of its inputs and the visibility ({@code all}: shared). */
    public record Keyed(String snapshot, SortedMap<String, String> inputStamps, String visibility) {}

    /** One kept image as Admin lists it. */
    public record Listed(String snapshot, String name, String digest, long bytes, int leases, boolean current) {}

    private static final String MAGIC = "DRKEPT01";
    private static final int ALIGN = 64;

    private final Path root;
    private final Map<String, Object> engine;
    private final Function<Session, Keyed> keyOf;
    private final Mapper mapper;
    private final long limitBytes;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final Map<String, Object> building = new ConcurrentHashMap<>();
    private volatile boolean closed;

    /**
     * @param root the instance's folder of images (under the host's data folder)
     * @param engineId the engine's id; {@code version}, {@code descriptorHash}, {@code optionsHash}: the rest of the instance's part of a key
     * @param keyOf the host's key parts of a session it opened
     * @param limitBytes the most bytes the folder keeps of images no session leases (0: no limit)
     */
    public KeptImages(Path root, String engineId, String version, String descriptorHash, String optionsHash, Function<Session, Keyed> keyOf,
            Mapper mapper, long limitBytes) {
        this.root = root;
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("engine", engineId);
        e.put("version", version);
        e.put("descriptor", descriptorHash);
        e.put("options", optionsHash);
        this.engine = Collections.unmodifiableMap(e);
        this.keyOf = keyOf;
        this.mapper = mapper;
        this.limitBytes = limitBytes;
    }

    /** One mapped image and the sessions that lease it. */
    private final class Entry implements Lease {
        final String digest;
        final String group;
        final Path file;
        final long size;
        final Map<String, Part> parts;
        final List<Region> regions;
        final Set<Session> readers = ConcurrentHashMap.newKeySet();
        volatile boolean released;
        volatile boolean superseded;

        Entry(String digest, String group, Path file, long size, Map<String, Part> parts, List<Region> regions) {
            this.digest = digest;
            this.group = group;
            this.file = file;
            this.size = size;
            this.parts = parts;
            this.regions = regions;
        }

        @Override
        public String version() {
            return digest.substring(0, 16);
        }

        @Override
        public boolean open() {
            return !released;
        }
    }

    /** A part as the header names it, and its mapped buffer. */
    private record Part(String kind, int rows, int width, long offset, long length, ByteBuffer buffer) {}

    @Override
    public Optional<Image> find(Session session, String name) throws EngineException {
        Keyed k = keyed(session);
        String digest = digest(k, name);
        Entry e = entries.get(digest);
        if (e == null) {
            e = openFile(k, name, digest);
        }
        return e == null ? Optional.empty() : Optional.of(lease(e, session, name));
    }

    @Override
    public Image build(Session session, String name, ImageBuilder builder) throws EngineException {
        Keyed k = keyed(session);
        String digest = digest(k, name);
        Object lock = building.computeIfAbsent(digest, d -> new Object());
        synchronized (lock) {                                           // one builder per key; the others wait, then map its file
            try {
                Entry e = entries.get(digest);
                if (e == null) {
                    e = openFile(k, name, digest);
                }
                if (e == null) {
                    write(k, name, digest, builder);
                    e = openFile(k, name, digest);
                    if (e == null) {
                        throw new EngineException("ENG-9000", Kind.FAILED, "the kept image " + name + " was written but cannot be read back");
                    }
                }
                return lease(e, session, name);
            } finally {
                building.remove(digest, lock);
            }
        }
    }

    /** Ends a closed session's leases; images no longer leased and no longer current are released and deleted. */
    public void release(Session session) {
        for (Entry e : entries.values()) {
            e.readers.remove(session);
        }
        sweep();
    }

    /** The images kept now (Admin, Caches: {@code engines.kept}). */
    public List<Listed> list() {
        List<Listed> out = new ArrayList<>();
        for (Entry e : entries.values()) {
            int slash = e.group.indexOf('/');
            out.add(new Listed(e.group.substring(0, slash), e.group.substring(slash + 1), e.digest, e.size, e.readers.size(), !e.superseded));
        }
        return out;
    }

    /** Bytes of the images mapped now. */
    public long bytes() {
        return entries.values().stream().mapToLong(e -> e.size).sum();
    }

    /** Releases and deletes every image no session leases (Admin's purge); returns how many. */
    public int purge() {
        int n = 0;
        for (Entry e : List.copyOf(entries.values())) {
            if (e.readers.isEmpty() && drop(e, true)) {
                n++;
            }
        }
        return n;
    }

    private Keyed keyed(Session session) throws EngineException {
        if (closed) {
            throw new EngineException("ENG-5020", Kind.REFUSED, "the engine's kept images are closed");
        }
        Keyed k = keyOf.apply(session);
        if (k == null) {
            throw new EngineException("ENG-5020", Kind.REFUSED, "kept images are asked for a session this host did not open");
        }
        return k;
    }

    private String digest(Keyed k, String name) {
        Map<String, Object> key = new LinkedHashMap<>(engine);
        key.put("snapshot", k.snapshot());
        key.put("inputs", new TreeMap<>(k.inputStamps()));
        key.put("visibility", k.visibility());
        key.put("name", name);
        return Canonical.sha384(Canonical.json(key));
    }

    private Path fileOf(Keyed k, String name, String digest) {
        return root.resolve(safe(k.snapshot())).resolve(safe(name) + "-" + digest.substring(0, 32) + ".kept");
    }

    /** A file-name-safe form of a name (at most 80 characters). */
    public static String safe(String s) {
        String t = s.replaceAll("[^A-Za-z0-9._=-]", "_");
        return t.length() > 80 ? t.substring(0, 80) : t;
    }

    private Image lease(Entry e, Session session, String name) {
        e.readers.add(session);
        return new Image() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public Lease lease() {
                return e;
            }

            @Override
            public Set<String> parts() {
                return e.parts.keySet();
            }

            @Override
            public FloatVectors floats(String part) {
                Part p = part(e, part, "floats");
                return VectorViews.floats(p.buffer().duplicate().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer(), p.width(), e);
            }

            @Override
            public DoubleVectors doubles(String part) {
                Part p = part(e, part, "doubles");
                return VectorViews.doubles(p.buffer().duplicate().order(ByteOrder.LITTLE_ENDIAN).asDoubleBuffer(), p.width(), e);
            }

            @Override
            public ByteBuffer bytes(String part) {
                Part p = part(e, part, "bytes");
                if (e.released) {
                    throw new IllegalStateException("ENG-5024 the image " + name + " was released; ask again");
                }
                return p.buffer().asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);
            }

            @Override
            public long bytes() {
                return e.size;
            }
        };
    }

    private static Part part(Entry e, String name, String kind) {
        Part p = e.parts.get(name);
        if (p == null || !p.kind().equals(kind)) {
            throw new IllegalArgumentException("the image has no " + kind + " part " + name);
        }
        return p;
    }

    /** Maps the image's file when it is there and its header names this key; null when there is none. */
    private Entry openFile(Keyed k, String name, String digest) throws EngineException {
        Path file = fileOf(k, name, digest);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        synchronized (entries) {
            Entry have = entries.get(digest);
            if (have != null) {
                return have;
            }
            List<Region> regions = new ArrayList<>();
            try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
                long size = ch.size();
                ByteBuffer head = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
                ch.read(head, 0);
                head.flip();
                byte[] magic = new byte[MAGIC.length()];
                head.get(magic);
                if (!MAGIC.equals(new String(magic, StandardCharsets.US_ASCII))) {
                    return null;                                        // not an image of this form: built again
                }
                long at = head.getLong();
                int len = (int) head.getLong();
                ByteBuffer hb = ByteBuffer.allocate(len);
                ch.read(hb, at);
                Map<String, Object> header = StrictYaml.readMap(new String(hb.array(), StandardCharsets.UTF_8));
                if (!digest.equals(String.valueOf(header.get("digest")))) {
                    return null;
                }
                Map<String, Part> parts = new LinkedHashMap<>();
                for (Object o : (List<?>) header.get("parts")) {
                    Map<?, ?> p = (Map<?, ?>) o;
                    long off = ((Number) p.get("offset")).longValue();
                    long n = ((Number) p.get("length")).longValue();
                    Region r = n == 0 ? new Region(ByteBuffer.allocate(0), () -> { }) : mapper.map(ch, off, n);
                    regions.add(r);
                    parts.put(String.valueOf(p.get("name")), new Part(String.valueOf(p.get("kind")), ((Number) p.get("rows")).intValue(),
                            ((Number) p.get("width")).intValue(), off, n, r.buffer().order(ByteOrder.LITTLE_ENDIAN)));
                }
                Entry e = new Entry(digest, k.snapshot() + "/" + name, file, size, Collections.unmodifiableMap(parts), regions);
                for (Entry other : entries.values()) {
                    if (other.group.equals(e.group)) {
                        other.superseded = true;                        // a newer image of the same snapshot and name: the older is not current
                    }
                }
                entries.put(digest, e);
                return e;
            } catch (IOException | RuntimeException x) {
                regions.forEach(r -> r.release().run());
                throw new EngineException("ENG-2010", Kind.UNAVAILABLE, "the kept image " + name + " cannot be read: " + x.getMessage(), Map.of(), x);
            } finally {
                sweep();
            }
        }
    }

    /** Writes the image to a part file by plain I/O, then moves it into place whole. */
    private void write(Keyed k, String name, String digest, ImageBuilder builder) throws EngineException {
        Path file = fileOf(k, name, digest);
        Path part = file.resolveSibling(file.getFileName() + ".part");
        try {
            Files.createDirectories(file.getParent());
            try (FileChannel ch = FileChannel.open(part, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                FileWriter w = new FileWriter(ch);
                ch.write(ByteBuffer.allocate(ALIGN), 0);                // the magic and the header's place, written last
                w.at = ALIGN;
                builder.write(w);
                Map<String, Object> header = new LinkedHashMap<>(engine);
                header.put("digest", digest);
                header.put("snapshot", k.snapshot());
                header.put("name", name);
                header.put("parts", w.parts);
                byte[] hb = Canonical.json(header).getBytes(StandardCharsets.UTF_8);
                long at = w.at;
                ch.write(ByteBuffer.wrap(hb), at);
                ByteBuffer head = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
                head.put(MAGIC.getBytes(StandardCharsets.US_ASCII)).putLong(at).putLong(hb.length).flip();
                ch.write(head, 0);
                ch.force(true);
            }
            Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new EngineException("ENG-2010", Kind.UNAVAILABLE, "the kept image " + name + " cannot be written: " + e.getMessage(), Map.of(), e);
        } catch (UncheckedIOException e) {
            throw new EngineException("ENG-2010", Kind.UNAVAILABLE, "the kept image " + name + " cannot be written: " + e.getMessage(), Map.of(), e);
        } finally {
            try {
                Files.deleteIfExists(part);
            } catch (IOException e) {
                // removed with the folder
            }
        }
    }

    /** An image's parts written in order, each 64-byte aligned, through one row buffer. */
    private static final class FileWriter implements ImageWriter {
        final FileChannel ch;
        final List<Map<String, Object>> parts = new ArrayList<>();
        final Set<String> names = new java.util.HashSet<>();
        long at;

        FileWriter(FileChannel ch) {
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

        @Override
        public void floats(String part, int rows, int width, FloatRows source) throws EngineException {
            long from = begin(part);
            float[] row = new float[width];
            ByteBuffer b = ByteBuffer.allocate(Math.max(4, Math.multiplyExact(4, width))).order(ByteOrder.LITTLE_ENDIAN);
            try {
                for (int i = 0; i < rows; i++) {
                    source.row(i, row);
                    b.clear();
                    b.asFloatBuffer().put(row);
                    b.limit(4 * width);
                    while (b.hasRemaining()) {
                        at += ch.write(b, at);
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            end(part, "floats", rows, width, from);
        }

        @Override
        public void doubles(String part, int rows, int width, DoubleRows source) throws EngineException {
            long from = begin(part);
            double[] row = new double[width];
            ByteBuffer b = ByteBuffer.allocate(Math.max(8, Math.multiplyExact(8, width))).order(ByteOrder.LITTLE_ENDIAN);
            try {
                for (int i = 0; i < rows; i++) {
                    source.row(i, row);
                    b.clear();
                    b.asDoubleBuffer().put(row);
                    b.limit(8 * width);
                    while (b.hasRemaining()) {
                        at += ch.write(b, at);
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            end(part, "doubles", rows, width, from);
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

    /** Drops what no session leases and is no longer current, then the oldest unleased while over the limit. */
    private void sweep() {
        for (Entry e : List.copyOf(entries.values())) {
            if (e.superseded && e.readers.isEmpty()) {
                drop(e, true);
            }
        }
        if (limitBytes > 0) {
            long total = bytes();
            for (Entry e : List.copyOf(entries.values())) {
                if (total <= limitBytes) {
                    break;
                }
                if (e.readers.isEmpty() && drop(e, true)) {
                    total -= e.size;
                }
            }
        }
    }

    private boolean drop(Entry e, boolean delete) {
        if (!entries.remove(e.digest, e)) {
            return false;
        }
        e.released = true;                                              // views refuse from here (ENG-5024), then the pages go
        e.regions.forEach(r -> r.release().run());
        if (delete) {
            try {
                Files.deleteIfExists(e.file);
            } catch (IOException x) {
                // removed with the folder
            }
        }
        return true;
    }

    /** Unmaps every image (the files stay: the next start finds them). */
    @Override
    public void close() {
        closed = true;
        for (Entry e : List.copyOf(entries.values())) {
            drop(e, false);
        }
    }
}

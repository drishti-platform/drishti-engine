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
import com.ash.engine.text.Canonical;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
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
 *   <li><b>One format.</b> {@link ImageFile}: little-endian, each part 64-byte aligned, a part of float32 or float64 rows one contiguous
 *       row-major buffer (a fixed-size list's child buffer), a header after the parts; a vector part mapped in pieces of whole rows.</li>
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
        final ImageFile.Mapped mapped;
        final Set<Session> readers = ConcurrentHashMap.newKeySet();
        volatile boolean released;
        volatile boolean superseded;

        Entry(String digest, String group, Path file, ImageFile.Mapped mapped) {
            this.digest = digest;
            this.group = group;
            this.file = file;
            this.size = mapped.size();
            this.mapped = mapped;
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
                return e.mapped.parts().keySet();
            }

            @Override
            public FloatVectors floats(String part) {
                return e.mapped.floats(part, null, e);
            }

            @Override
            public DoubleVectors doubles(String part) {
                return e.mapped.doubles(part, null, e);
            }

            @Override
            public ByteBuffer bytes(String part) {
                ByteBuffer b = e.mapped.bytes(part);
                if (e.released) {
                    throw new IllegalStateException("ENG-5024 the image " + name + " was released; ask again");
                }
                return b;
            }

            @Override
            public long bytes() {
                return e.size;
            }
        };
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
            try {
                ImageFile.Mapped m = ImageFile.open(file, mapper, h -> digest.equals(String.valueOf(h.get("digest"))));
                if (m == null) {
                    return null;                                        // not an image of this form or this key: built again
                }
                Entry e = new Entry(digest, k.snapshot() + "/" + name, file, m);
                for (Entry other : entries.values()) {
                    if (other.group.equals(e.group)) {
                        other.superseded = true;                        // a newer image of the same snapshot and name: the older is not current
                    }
                }
                entries.put(digest, e);
                return e;
            } catch (IOException | RuntimeException x) {
                throw new EngineException("ENG-2010", Kind.UNAVAILABLE, "the kept image " + name + " cannot be read: " + x.getMessage(), Map.of(), x);
            } finally {
                sweep();
            }
        }
    }

    /** Writes the image to a part file by plain I/O, then moves it into place whole (the one format: {@link ImageFile}). */
    private void write(Keyed k, String name, String digest, ImageBuilder builder) throws EngineException {
        Map<String, Object> header = new LinkedHashMap<>(engine);
        header.put("digest", digest);
        header.put("snapshot", k.snapshot());
        header.put("name", name);
        try {
            ImageFile.write(fileOf(k, name, digest), header, builder);
        } catch (IOException | UncheckedIOException e) {
            throw new EngineException("ENG-2010", Kind.UNAVAILABLE, "the kept image " + name + " cannot be written: " + e.getMessage(), Map.of(), e);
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
        e.mapped.release();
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

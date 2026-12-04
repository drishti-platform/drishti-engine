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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ash.engine.DoubleVectors;
import com.ash.engine.EngineException;
import com.ash.engine.FloatVectors;
import com.ash.engine.Lease;
import com.ash.engine.RowSet;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The one image file format (specification 18 rule 8), shared by kept images and the host's input vectors: parts 64-byte aligned, the
 * header after them, written whole; a vector part mapped in pieces of at most a piece's bytes, a row never across two.
 */
class ImageFileTest {

    /** The JDK's mapping, counting the regions mapped and released. */
    static final class Counting implements KeptImages.Mapper {
        final AtomicInteger mapped = new AtomicInteger();
        final AtomicInteger released = new AtomicInteger();

        @Override
        public KeptImages.Region map(FileChannel channel, long offset, long length) throws java.io.IOException {
            mapped.incrementAndGet();
            return new KeptImages.Region(channel.map(FileChannel.MapMode.READ_ONLY, offset, length), released::incrementAndGet);
        }
    }

    private static Path written(Path dir) throws Exception {
        Path f = dir.resolve("a/x.kept");
        ByteBuffer lengths = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
        lengths.asIntBuffer().put(new int[] {3, 3, 2, -1, 3});
        ImageFile.write(f, Map.of("digest", "d1", "name", "x"), w -> {
            w.doubles("rows", 5, 3, (i, into) -> {
                for (int j = 0; j < 3; j++) {
                    into[j] = i == 3 || i == 2 && j == 2 ? 0 : 10 * i + j;
                }
            });
            w.floats("f", 4, 2, (i, into) -> {
                into[0] = i;
                into[1] = -i;
            });
            w.bytes("length", lengths);
            w.bytes("skeleton", ByteBuffer.wrap("ids".getBytes(StandardCharsets.UTF_8)));
        });
        return f;
    }

    @Test
    void aVectorPartIsMappedInPiecesBehindOneViewWithARowNeverAcrossTwo(@TempDir Path dir) throws Exception {
        Path f = written(dir);
        assertThat(Files.list(f.getParent()).map(p -> p.getFileName().toString())).containsExactly("x.kept");   // no part file left
        Counting c = new Counting();
        ImageFile.Mapped m = ImageFile.open(f, c, h -> "d1".equals(h.get("digest")), 50);    // 50 bytes: two rows of 24 a piece
        assertThat(m).isNotNull();
        assertThat(m.header()).containsEntry("name", "x");
        assertThat(m.parts().keySet()).containsExactly("rows", "f", "length", "skeleton");
        assertThat(m.parts().get("rows").offset() % 64).isZero();
        assertThat(c.mapped.get()).isEqualTo(3 + 1 + 1 + 1);                                   // rows in three pieces; f (32 bytes) in one
        DoubleVectors v = m.doubles("rows", "length", Lease.FOREVER);
        assertThat(v.rows()).isEqualTo(5);
        for (int i = 0; i < 5; i++) {
            assertThat(v.row(i).remaining()).isEqualTo(3);
        }
        assertThat(v.value(4, 2)).isEqualTo(42);
        assertThat(v.length(2)).isEqualTo(2);
        assertThat(v.length(3)).isEqualTo(-1);
        double[] acc = new double[3];
        v.addInto(acc, RowSet.all(5));
        assertThat(acc).containsExactly(0 + 10 + 20 + 0 + 40, 1 + 11 + 21 + 0 + 41, 2 + 12 + 0 + 0 + 42);
        FloatVectors fv = m.floats("f", null, Lease.FOREVER);
        assertThat(fv.rows()).isEqualTo(4);
        assertThat(fv.value(3, 1)).isEqualTo(-3f);
        assertThat(StandardCharsets.UTF_8.decode(m.bytes("skeleton")).toString()).isEqualTo("ids");
        assertThatThrownBy(() -> m.doubles("f", null, Lease.FOREVER)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("doubles part f");
        m.release();
        assertThat(c.released.get()).isEqualTo(c.mapped.get());
    }

    @Test
    void theDefaultPieceHoldsASmallPartWhole(@TempDir Path dir) throws Exception {
        Counting c = new Counting();
        ImageFile.Mapped m = ImageFile.open(written(dir), c, h -> true);
        assertThat(c.mapped.get()).isEqualTo(4);
        assertThat(m.doubles("rows", null, Lease.FOREVER).value(1, 1)).isEqualTo(11);
        assertThat(m.size()).isEqualTo(Files.size(dir.resolve("a/x.kept")));
        m.release();
    }

    @Test
    void aFileOfAnotherFormOrAnotherKeyIsNotMapped(@TempDir Path dir) throws Exception {
        Path f = written(dir);
        Counting c = new Counting();
        assertThat(ImageFile.open(f, c, h -> "other".equals(h.get("digest")))).isNull();
        Path junk = dir.resolve("junk.kept");
        Files.write(junk, new byte[100]);
        assertThat(ImageFile.open(junk, c, h -> true)).isNull();
        assertThat(c.mapped.get()).isZero();
    }

    @Test
    void aBuilderThatFailsLeavesNoFile(@TempDir Path dir) {
        Path f = dir.resolve("b/y.kept");
        assertThatThrownBy(() -> ImageFile.write(f, Map.of(), w -> {
            w.bytes("a", ByteBuffer.allocate(4));
            throw new EngineException("ENG-9000", EngineException.Kind.FAILED, "stop");
        })).isInstanceOf(EngineException.class);
        assertThat(Files.exists(f)).isFalse();
        assertThat(Files.exists(f.resolveSibling("y.kept.part"))).isFalse();
    }

    @Test
    void aNonDurableWriteLeavesAReadableImage(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("n/x.ans");
        ImageFile.write(f, Map.of("kind", "answer"), w -> w.bytes("p", ByteBuffer.wrap(new byte[] {1, 2, 3})), false);
        ImageFile.Mapped m = ImageFile.open(f, KeptImages.Mapper.JDK, h -> true);
        assertThat(m.bytes("p").remaining()).isEqualTo(3);
    }

    @Test
    void openWholeMapsOneRegionAndPartsAreSlicesOfIt(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("w.ans");
        byte[] a = new byte[100];
        byte[] b = new byte[7];
        new java.util.Random(3).nextBytes(a);
        new java.util.Random(4).nextBytes(b);
        ImageFile.write(f, Map.of("kind", "answer"), w -> {
            w.bytes("a", ByteBuffer.wrap(a));
            w.bytes("empty", ByteBuffer.allocate(0));
            w.bytes("b", ByteBuffer.wrap(b));
        }, false);
        Counting count = new Counting();
        ImageFile.Mapped m = ImageFile.openWhole(f, count, h -> "answer".equals(h.get("kind")));
        assertThat(count.mapped.get()).isEqualTo(1);
        ByteBuffer pa = m.bytes("a");
        ByteBuffer pb = m.bytes("b");
        byte[] ra = new byte[100];
        byte[] rb = new byte[7];
        pa.get(ra);
        pb.get(rb);
        assertThat(ra).isEqualTo(a);
        assertThat(rb).isEqualTo(b);
        assertThat(pa.isReadOnly()).isTrue();
        assertThat(m.bytes("empty").remaining()).isZero();
        assertThat(ImageFile.openWhole(f, count, h -> false)).isNull();
        assertThat(count.mapped.get()).as("a refused header maps nothing").isEqualTo(1);
    }

    @Test
    void aFileOfTwoGigabytesOrMoreIsRefusedWithWords(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("huge.ans");
        try (java.io.RandomAccessFile r = new java.io.RandomAccessFile(f.toFile(), "rw")) {
            r.setLength(Integer.MAX_VALUE + 1L);                        // sparse
        }
        assertThatThrownBy(() -> ImageFile.openWhole(f, KeptImages.Mapper.JDK, h -> true)).isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("2 GB");
    }

    /** A part that ends inside the header is a part outside the data: refused by the kept images and the whole mappings alike. */
    @Test
    void aPartReachingIntoTheHeaderIsRefusedByBothOpeners(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("p.ans");
        ImageFile.write(f, Map.of("kind", "answer"), w -> w.bytes("a", ByteBuffer.wrap(new byte[100])), false);
        byte[] all = java.nio.file.Files.readAllBytes(f);
        ByteBuffer head = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN);
        long at = head.getLong(8);
        String text = new String(all, (int) at, all.length - (int) at, StandardCharsets.UTF_8);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(length\"?\\s*:\\s*)(\\d+)").matcher(text);
        assertThat(m.find()).isTrue();
        String patched = m.replaceFirst("$1" + (at - 64 + 4));            // ends 4 bytes into the header, still inside the file
        byte[] hb = patched.getBytes(StandardCharsets.UTF_8);
        ByteBuffer out = ByteBuffer.allocate((int) at + hb.length).order(ByteOrder.LITTLE_ENDIAN);
        out.put(all, 0, (int) at).put(hb);
        out.putLong(16, hb.length);
        java.nio.file.Files.write(f, out.array());
        assertThatThrownBy(() -> ImageFile.openWhole(f, KeptImages.Mapper.JDK, h -> true)).isInstanceOf(java.io.IOException.class);
        assertThatThrownBy(() -> ImageFile.open(f, KeptImages.Mapper.JDK, h -> true, ImageFile.PIECE_BYTES))
                .isInstanceOf(java.io.IOException.class);
    }

    /** E-L1: parts copied from files by channel transfer read back exactly, and the sources can be deleted at once (nothing was mapped). */
    @Test
    void writeFilesCopiesPartsByTransferAndTheSourcesAreFreeAtOnce(@TempDir Path dir) throws Exception {
        Path a = dir.resolve("a.bin");
        Path b = dir.resolve("b.bin");
        Path empty = dir.resolve("e.bin");
        byte[] big = new byte[300_000];
        new java.util.Random(7).nextBytes(big);
        Files.write(a, "hello".getBytes(StandardCharsets.UTF_8));
        Files.write(b, big);
        Files.write(empty, new byte[0]);
        Path image = dir.resolve("img/x.image");
        ImageFile.writeFiles(image, Map.of("kind", "answer"),
                java.util.List.of(new ImageFile.FilePart("p.a", a), new ImageFile.FilePart("p.empty", empty), new ImageFile.FilePart("p.b", b)), false);
        Files.delete(a);
        Files.delete(b);
        Files.delete(empty);
        ImageFile.Mapped m = ImageFile.openWhole(image, KeptImages.Mapper.JDK, h -> true);
        try {
            ByteBuffer pa = m.bytes("p.a");
            byte[] got = new byte[pa.remaining()];
            pa.get(got);
            assertThat(new String(got, StandardCharsets.UTF_8)).isEqualTo("hello");
            ByteBuffer pb = m.bytes("p.b");
            byte[] gotB = new byte[pb.remaining()];
            pb.get(gotB);
            assertThat(gotB).isEqualTo(big);
            assertThatThrownBy(() -> m.bytes("p.empty")).isInstanceOf(IllegalArgumentException.class);   // an empty file is not a part
        } finally {
            m.release();
        }
    }
}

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

import com.ash.engine.Answer;
import com.ash.engine.Control;
import com.ash.engine.FloatVectors;
import com.ash.engine.Image;
import com.ash.engine.Request;
import com.ash.engine.Session;
import com.ash.engine.Snapshot;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The host's kept images (specification 18 rule 8): built once under many callers, mapped, refused after release, found after a restart. */
class KeptImagesTest {

    /** A session object the host keys by identity. */
    private static Session session() {
        return new Session() {
            @Override public Snapshot snapshot() { return null; }
            @Override public Answer ask(Request request, Control control) { return null; }
            @Override public long memoryBytes() { return 0; }
            @Override public void close() { }
        };
    }

    private static KeptImages images(Path root, Map<Session, String> stamps) {
        return new KeptImages(root, "e", "1.0.0", "d", "o", s -> stamps.containsKey(s)
                ? new KeptImages.Keyed("date=2026-09-30", new TreeMap<>(Map.of("rows", stamps.get(s))), "all") : null, KeptImages.Mapper.JDK, 0);
    }

    @Test
    void builtOnceUnderSixteenCallersMappedRefusedAfterReleaseAndFoundAfterARestart(@TempDir Path root) throws Exception {
        Session a = session();
        Map<Session, String> stamps = new java.util.concurrent.ConcurrentHashMap<>(Map.of(a, "v1"));
        KeptImages k = images(root, stamps);
        assertThat(k.find(a, "book")).isEmpty();
        AtomicInteger builds = new AtomicInteger();
        ExecutorService ex = Executors.newFixedThreadPool(16);
        List<Future<Image>> got = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            got.add(ex.submit(() -> k.build(a, "book", w -> {
                builds.incrementAndGet();
                w.floats("rows", 3, 2, (r, into) -> {
                    into[0] = r;
                    into[1] = r + 0.5f;
                });
                w.doubles("sums", 1, 2, (r, into) -> {
                    into[0] = 3.0;
                    into[1] = 4.5;
                });
                w.bytes("ids", ByteBuffer.wrap("x,y,z".getBytes(StandardCharsets.UTF_8)));
            })));
        }
        for (Future<Image> f : got) {
            Image img = f.get();
            assertThat(img.floats("rows").value(2, 1)).isEqualTo(2.5f);
            assertThat(img.doubles("sums").value(0, 1)).isEqualTo(4.5);
        }
        ex.shutdown();
        assertThat(builds.get()).as("one builder per key").isEqualTo(1);
        Image img = k.find(a, "book").orElseThrow();
        assertThat(StandardCharsets.UTF_8.decode(img.bytes("ids")).toString()).isEqualTo("x,y,z");
        assertThat(img.parts()).containsExactlyInAnyOrder("rows", "sums", "ids");
        try (var files = Files.walk(root)) {
            assertThat(files.filter(p -> p.toString().endsWith(".kept")).count()).isEqualTo(1);
        }

        // a new data version: a new key, built again; the older image, once no session leases it, is released and its views refuse
        Session b = session();
        stamps.put(b, "v2");
        FloatVectors old = img.floats("rows");
        k.build(b, "book", w -> w.floats("rows", 1, 1, (r, into) -> into[0] = 9f));
        assertThat(old.value(0, 0)).as("still leased by session a").isEqualTo(0f);
        k.release(a);
        assertThat(img.lease().open()).isFalse();
        assertThatThrownBy(() -> old.value(0, 0)).hasMessageContaining("ENG-5024");
        assertThat(k.list()).singleElement().satisfies(l -> assertThat(l.current()).isTrue());

        // a restart: the image of the current key is found, not built
        k.close();
        KeptImages again = images(root, stamps);
        Image found = again.find(b, "book").orElseThrow();
        assertThat(found.floats("rows").value(0, 0)).isEqualTo(9f);
        assertThat(again.find(a, "book")).as("the superseded image was deleted").isEmpty();
        again.close();
    }
}

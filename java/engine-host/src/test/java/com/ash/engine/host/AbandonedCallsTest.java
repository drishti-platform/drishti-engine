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
import com.ash.engine.Descriptor;
import com.ash.engine.Engine;
import com.ash.engine.EngineContext;
import com.ash.engine.EngineException;
import com.ash.engine.FloatVectors;
import com.ash.engine.Image;
import com.ash.engine.Inputs;
import com.ash.engine.Request;
import com.ash.engine.Session;
import com.ash.engine.Snapshot;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Review D1 (owner Q1): a mapping a live call holds is never unmapped. Closing the sessions (a switch-off), evicting them, or a quarantine
 * while a call reads a kept image abandons the held session: it closes, and its image is unmapped, only when the call ends; meanwhile
 * the image's bytes are pinned. Each test reads the mapped view on another thread throughout, so a premature unmap is a refusal (or, on a
 * host whose mapper unmaps at once, a fault of the process).
 */
class AbandonedCallsTest {

    /** An engine whose sessions count themselves; an open waits on {@code gate} when one is set. */
    static final class Counting implements Engine {
        final AtomicInteger opened = new AtomicInteger();
        final AtomicInteger closed = new AtomicInteger();
        volatile CountDownLatch gate;

        @Override public Descriptor descriptor() { return null; }
        @Override public void init(EngineContext context) { }
        @Override public void start() { }
        @Override public void suspend() { }
        @Override public void resume() { }
        @Override public Session session(Snapshot snapshot, Inputs inputs, Control control) throws EngineException {
            CountDownLatch g = gate;
            if (g != null) {
                try {
                    g.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            opened.incrementAndGet();
            return new Session() {
                @Override public Snapshot snapshot() { return snapshot; }
                @Override public long memoryBytes() { return 1; }
                @Override public Answer ask(Request request, Control c) { return null; }
                @Override public void close() { closed.incrementAndGet(); }
            };
        }
        @Override public com.ash.engine.Health health() { return com.ash.engine.Health.up(java.time.Instant.EPOCH); }
        @Override public com.ash.engine.EngineStats stats() { return com.ash.engine.EngineStats.empty(java.time.Instant.EPOCH); }
        @Override public void shutdown() { }
    }

    /** The JDK's mapping, each release counted. */
    static final class CountingMapper implements KeptImages.Mapper {
        final AtomicInteger released = new AtomicInteger();

        @Override
        public KeptImages.Region map(java.nio.channels.FileChannel ch, long offset, long length) throws java.io.IOException {
            KeptImages.Region r = KeptImages.Mapper.JDK.map(ch, offset, length);
            return new KeptImages.Region(r.buffer(), () -> {
                released.incrementAndGet();
                r.release().run();
            });
        }
    }

    /** A call reading a mapped view in a loop until told to stop; any refusal or error is kept. */
    static final class Reader implements Runnable {
        final FloatVectors view;
        final AtomicBoolean stop = new AtomicBoolean();
        final AtomicLong reads = new AtomicLong();
        volatile Throwable failed;
        final Thread thread;

        Reader(FloatVectors view) {
            this.view = view;
            this.thread = Thread.ofPlatform().name("abandoned-calls-reader").start(this);
        }

        @Override
        public void run() {
            try {
                while (!stop.get()) {
                    if (view.value(2, 1) != 2.5f) {
                        throw new AssertionError("read a wrong value");
                    }
                    reads.incrementAndGet();
                }
            } catch (Throwable t) {
                failed = t;
            }
        }

        void end() throws InterruptedException {
            stop.set(true);
            thread.join(5_000);
            assertThat(failed).as("the call read its mapped view throughout").isNull();
            assertThat(reads.get()).isPositive();
        }
    }

    private static KeptImages kept(Path root, KeptImages.Mapper mapper) {
        return new KeptImages(root, "e", "1.0.0", "d", "o", s -> s.snapshot() == null ? null
                : new KeptImages.Keyed(s.snapshot().text(), new TreeMap<>(Map.of("rows", "v1")), "all"), mapper, 0);
    }

    private static Image book(KeptImages k, Session s) throws EngineException {
        return k.build(s, "book", w -> w.floats("rows", 3, 2, (r, into) -> {
            into[0] = r;
            into[1] = r + 0.5f;
        }));
    }

    private static Sessions.Key key(String date) {
        return new Sessions.Key(Snapshot.of(Map.of("date", date)), null);
    }

    /** The hold-and-switch-off case at the library: sessions closed and images closed while a call reads one; nothing unmapped until it ends. */
    @Test
    void aSwitchOffDuringACallAbandonsItsSessionAndPinsItsImageUntilTheCallEnds(@TempDir Path root) throws Exception {
        Counting c = new Counting();
        EngineInstance inst = new EngineInstance("hold", c, getClass().getClassLoader());
        inst.boot(null);
        CountingMapper mapper = new CountingMapper();
        KeptImages k = kept(root, mapper);
        Sessions s = new Sessions(inst, 2, x -> null);
        s.onClose(k::release);
        Sessions.Lease call = s.lease(key("2026-09-30"), HostControl.open());
        Sessions.Lease idle = s.lease(key("2026-09-29"), HostControl.open());
        idle.close();
        Image img = book(k, call.session());
        Reader reader = new Reader(img.floats("rows"));

        assertThat(s.drain(Duration.ofMillis(50))).as("a call holds a session: the bounded wait ends with it still held").isFalse();
        assertThat(s.inUse()).isEqualTo(1);
        s.close();                                                     // the switch-off: sessions first, then the images
        k.close();
        assertThat(c.closed.get()).as("the idle session closed at once; the held one is abandoned").isEqualTo(1);
        assertThat(s.abandoned()).isEqualTo(1);
        assertThat(mapper.released.get()).as("nothing a live call holds is unmapped").isZero();
        assertThat(k.pinnedBytes()).isEqualTo(img.bytes()).isPositive();
        assertThat(img.lease().open()).isTrue();
        assertThatThrownBy(() -> s.lease(key("2026-09-30"), HostControl.open())).hasMessageContaining("closed");
        Thread.sleep(50);                                              // the call goes on reading after the switch-off

        reader.end();
        call.close();                                                  // the last holder ends: closed, then unmapped
        assertThat(c.closed.get()).isEqualTo(2);
        assertThat(s.abandoned()).isZero();
        assertThat(mapper.released.get()).isPositive();
        assertThat(k.pinnedBytes()).isZero();
        assertThat(img.lease().open()).isFalse();
        assertThatThrownBy(() -> img.floats("rows").value(0, 0)).hasMessageContaining("ENG-5024");
    }

    /** Eviction during a call: the held snapshot is not closed (nor its image released) while the call runs; it leaves after. */
    @Test
    void anEvictionDuringACallWaitsForTheCall(@TempDir Path root) throws Exception {
        Counting c = new Counting();
        EngineInstance inst = new EngineInstance("evict", c, getClass().getClassLoader());
        inst.boot(null);
        CountingMapper mapper = new CountingMapper();
        KeptImages k = kept(root, mapper);
        try (Sessions s = new Sessions(inst, 1, x -> null)) {
            s.grace(java.time.Duration.ZERO);
            s.onClose(k::release);
            Sessions.Lease call = s.lease(key("2026-09-28"), HostControl.open());
            Image img = book(k, call.session());
            Reader reader = new Reader(img.floats("rows"));
            s.lease(key("2026-09-29"), HostControl.open()).close();   // over hot: the 28th would leave, but a call holds it
            s.lease(key("2026-09-30"), HostControl.open()).close();
            assertThat(s.keys()).contains(key("2026-09-28"));
            assertThat(k.list()).singleElement().satisfies(l -> assertThat(l.leases()).isEqualTo(1));
            Thread.sleep(50);
            reader.end();
            assertThat(mapper.released.get()).isZero();
            call.close();
            s.lease(key("2026-09-30"), HostControl.open()).close();   // the next use evicts it: no call holds it now
            assertThat(s.keys()).doesNotContain(key("2026-09-28"));
            assertThat(k.list()).singleElement().satisfies(l -> assertThat(l.leases()).isZero());
        }
        k.close();
        assertThat(mapper.released.get()).as("unleased at close: unmapped").isPositive();
    }

    /** Quarantine during a call: the host's hook abandons every session; the image another call reads stays mapped until that call ends. */
    @Test
    void aQuarantineDuringACallAbandonsTheSessionsWithoutUnmappingAHeldImage(@TempDir Path root) throws Exception {
        Counting c = new Counting();
        EngineInstance inst = new EngineInstance("oom", c, getClass().getClassLoader());
        inst.boot(null);
        CountingMapper mapper = new CountingMapper();
        KeptImages k = kept(root, mapper);
        Sessions s = new Sessions(inst, 4, x -> null);
        s.onClose(k::release);
        AtomicInteger hooked = new AtomicInteger();
        inst.onQuarantine(() -> {
            hooked.incrementAndGet();
            s.abandon();
        });
        Sessions.Lease reading = s.lease(key("2026-09-30"), HostControl.open());
        Image img = book(k, reading.session());
        Reader reader = new Reader(img.floats("rows"));
        try (Sessions.Lease failing = s.lease(key("2026-09-29"), HostControl.open())) {
            assertThatThrownBy(() -> inst.request(() -> {
                throw new OutOfMemoryError("met in a call (test)");
            })).isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.code()).isEqualTo("ENG-5027"));
            assertThat(failing.session()).isNotNull();
        }
        assertThat(inst.quarantined()).isTrue();
        assertThat(hooked.get()).isEqualTo(1);
        assertThat(c.closed.get()).as("the failing call's session closed when its call ended; the reading one is held").isEqualTo(1);
        assertThat(mapper.released.get()).isZero();
        assertThatThrownBy(() -> s.lease(key("2026-09-30"), HostControl.open())).isInstanceOf(EngineException.class);
        Thread.sleep(50);
        reader.end();
        reading.close();
        assertThat(c.closed.get()).isEqualTo(2);
        k.close();
        assertThat(mapper.released.get()).isPositive();
        assertThat(k.pinnedBytes()).isZero();
    }

    /** A session still opening when the pool is closed is closed by the pool once its open ends (never left open, never served). */
    @Test
    void aSessionOpeningAtTheSwitchOffIsClosedWhenItsOpenEnds() throws Exception {
        Counting c = new Counting();
        c.gate = new CountDownLatch(1);
        EngineInstance inst = new EngineInstance("slow", c, getClass().getClassLoader());
        inst.boot(null);
        Sessions s = new Sessions(inst, 2, x -> null);
        assertThatThrownBy(() -> s.lease(key("2026-09-30"), HostControl.open(), Duration.ZERO))
                .isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.code()).isEqualTo("ENG-5025"));
        assertThat(s.drain(Duration.ofMillis(50))).as("an open in progress is in flight").isFalse();
        s.close();
        assertThat(s.abandoned()).isEqualTo(1);
        c.gate.countDown();
        long until = System.nanoTime() + 5_000_000_000L;
        while (c.closed.get() == 0 && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        assertThat(c.opened.get()).isEqualTo(1);
        assertThat(c.closed.get()).isEqualTo(1);
        assertThat(s.abandoned()).isZero();
        assertThat(s.drain(Duration.ofMillis(50))).isTrue();
    }
}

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

import com.ash.engine.Control;
import com.ash.engine.EngineException;
import com.ash.engine.Inputs;
import com.ash.engine.Session;
import com.ash.engine.Snapshot;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * The sessions of one engine instance (specification 7.2): at most one per session key (the snapshot, and the visibility signature when
 * every input is read as the caller), opened once however many callers ask at the same time, never closed while a call holds it. {@code hot}
 * counts snapshots (business dates), not keys: the sessions of the {@code hot} snapshots used most recently stay open, every viewer's of
 * them (two viewers of one date never evict each other), up to {@code viewers} keys per snapshot (the least recently used viewer's leaves
 * first); a snapshot beyond {@code hot} closes whole, least recently used first.
 *
 * <ul>
 *   <li><b>Opening</b> runs on a host thread of its own; a caller waits for it at most its open wait, then is told {@code ENG-5025}
 *       "preparing" with the stage the engine last named (7.2 rule 5) while the open goes on; the next ask finds it opening or ready.</li>
 *   <li><b>Stale</b> (an input moved): the session keeps answering new requests, each lease saying so ({@link Lease#note}), while its
 *       successor opens; when the successor is ready the host swaps and closes the stale one after its last call (7.2 rule 4).</li>
 *   <li><b>Abandoned</b> (a switch-off, a quarantine: {@link #abandon}): no new lease; a session no call holds closes at once; a session a
 *       call holds (or one still opening) is abandoned: it closes when its last call ends (or its open ends), never under the call, so the
 *       images it leases stay mapped (pinned) until then (review D1, owner Q1). {@link #drain} waits a bounded time for the calls first.</li>
 *   <li><b>By bytes</b> (design section 4, owner O5): the shared sessions of the {@link #pin pinned} snapshots (the newest and previous
 *       dates, set by the host and moved when the newest date moves) stay while any other session exists; every other session is warm:
 *       kept while there is room, least recently used first out. {@code hot} and {@code viewers} stay upper limits; below them the bytes
 *       decide: the open sessions weigh at most the {@link #target}, and a reservation that does not fit asks this pool for room
 *       ({@link #asYield}: warm sessions, then {@code Session.trim}, then pinned ones, previous before newest). A session a call
 *       holds is never closed.</li>
 * </ul>
 */
public final class Sessions implements AutoCloseable {

    /** A session key: the snapshot, and the visibility signature for a per-viewer session (null for a shared one). */
    public record Key(Snapshot snapshot, String signature) {}

    /** One use of a session; closing it returns the session to the pool. */
    public interface Lease extends AutoCloseable {

        Session session();

        /** Words the answer carries when the session is stale and its successor is being prepared; null otherwise. */
        default String note() {
            return null;
        }

        @Override
        void close();
    }

    /** One session as Admin's engine card lists it: its key, {@code opening}, {@code ready} or {@code stale}, the stage, since when. */
    public record State(Key key, String state, String stage, Instant since) {}

    /** The longest a successor is held for a preparation that never ends it. */
    static final Duration HOLD_LIMIT = Duration.ofMinutes(10);

    private final EngineInstance instance;
    private final int hot;
    private final int viewers;
    private final Function<Key, Inputs> inputs;
    private final java.util.function.Consumer<Key> closed;
    private final Map<Key, Entry> open = new LinkedHashMap<>(16, 0.75f, true);
    private final List<Entry> retiring = new ArrayList<>();
    private boolean shut;
    private volatile java.util.function.Consumer<Session> onClose = s -> { };
    private volatile List<Snapshot> pinned = List.of();
    private volatile long target;
    private volatile Duration grace = DEFAULT_GRACE;
    /** The clock of the grace (nanoseconds); a test replaces it. */
    volatile java.util.function.LongSupplier clock = System::nanoTime;

    private static final class Entry {
        final Key key;
        final CompletableFuture<Session> opened = new CompletableFuture<>();
        final HostControl control = HostControl.open();
        final Instant since = Instant.now();
        volatile Session session;
        volatile Inputs inputs;
        int inUse;
        /** When a call last leased or released it (the grace's clock, nanoseconds). */
        volatile long usedAt;
        boolean stale;
        Entry successor;
        /** A preparation runs (or is due) on this successor: it is swapped in only when the preparation ends (its answers cached). */
        boolean held;
        /** Stale, and a preparation of its snapshot is due: the successor, whoever opens it, is held for it. */
        boolean holdNext;
        /** When the hold began: a hold no preparation ends lapses after {@link #HOLD_LIMIT}. */
        Instant heldAt;

        Entry(Key key) {
            this.key = key;
        }

        boolean ready() {
            return session != null;
        }
    }

    /** Sessions of {@code instance}; {@code hot}: how many are kept open; {@code inputs}: the host's inputs for a key. */
    public Sessions(EngineInstance instance, int hot, Function<Key, Inputs> inputs) {
        this(instance, hot, inputs, k -> { });
    }

    /**
     * As {@link #Sessions(EngineInstance, int, Function)}; {@code closed} is told each session's key once it is closed (evicted, retired
     * after going stale, or with every session), so the host releases what it holds for it (its inputs, the answers it kept).
     */
    public Sessions(EngineInstance instance, int hot, Function<Key, Inputs> inputs, java.util.function.Consumer<Key> closed) {
        this(instance, hot, DEFAULT_VIEWERS, inputs, closed);
    }

    /**
     * How long a snapshot just used is kept past {@code hot} when the file names no {@code snapshot.grace-seconds}: two people on two dates
     * with {@code hot: 1} do not close each other's session at every ask. Memory always wins (see {@link #grace}).
     */
    public static final Duration DEFAULT_GRACE = Duration.ofSeconds(120);

    /**
     * The grace: a snapshot used within it is not evicted for {@code hot} (the rule of the host's open dates); it leaves at the first use
     * after the grace. The bytes ({@link #target}, {@link #yieldWarm}, {@link #yieldPinned}) ignore it: memory always wins. Zero: none.
     */
    public void grace(Duration g) {
        grace = g == null || g.isNegative() ? Duration.ZERO : g;
        evict();
    }

    public Duration grace() {
        return grace;
    }

    /** Keys of one snapshot kept open when the file names no {@code snapshot.viewers}. */
    public static final int DEFAULT_VIEWERS = 8;

    /**
     * As {@link #Sessions(EngineInstance, int, Function, java.util.function.Consumer)}; {@code hot}: snapshots kept open; {@code viewers}:
     * keys (one per visibility signature) kept open per snapshot.
     */
    public Sessions(EngineInstance instance, int hot, int viewers, Function<Key, Inputs> inputs, java.util.function.Consumer<Key> closed) {
        this.instance = instance;
        this.hot = Math.max(1, hot);
        this.viewers = Math.max(1, viewers);
        this.inputs = inputs;
        this.closed = closed;
    }

    /** The session of {@code key}, waiting for its open as long as it takes (a host's own preparation, a test). */
    public Lease lease(Key key, Control control) throws EngineException {
        return lease(key, control, null);
    }

    /**
     * The session of {@code key}, opened when there is none (on a host thread); the caller waits for an open at most {@code openWait}
     * (null: until it ends), then gets {@code ENG-5025} with the stage and since when. A stale session answers until its successor is
     * ready. The caller closes the lease when its call ends.
     */
    public Lease lease(Key key, Control control, Duration openWait) throws EngineException {
        return lease(key, control, openWait, false);
    }

    /**
     * As {@link #lease(Key, Control, Duration)}; {@code preparing}: the caller prepares the snapshot (9.3 rule 4), so a stale session's
     * successor is its session (it waits for its open) and is held back from the other callers, who keep the stale session's answers
     * (noted), until {@link #prepared} says the preparation ended: nobody builds what the preparation builds.
     */
    public Lease lease(Key key, Control control, Duration openWait, boolean preparing) throws EngineException {
        instance.admit();                                                  // suspended: ENG-5023, even for a session already open
        Entry e;
        boolean staleServing = false;
        synchronized (this) {
            if (shut) {
                throw new EngineException("ENG-5020", EngineException.Kind.REFUSED, "the engine's sessions are closed");
            }
            e = open.get(key);
            if (e != null && e.stale) {
                if (e.successor == null) {
                    e.successor = new Entry(key);
                    e.successor.held = preparing || e.holdNext;
                    e.successor.heldAt = Instant.now();
                    start(e.successor, e);
                } else if (preparing) {
                    e.successor.held = true;
                }
                if (e.successor.held && Instant.now().isAfter(e.successor.heldAt.plus(HOLD_LIMIT))) {
                    e.successor.held = false;                           // no preparation came: the next version is everyone's
                }
                if (preparing) {
                    e = e.successor;                                    // the preparation builds the new version
                } else if (e.successor.ready() && !e.successor.held) {
                    swap(e, e.successor);
                    e = e.successor;
                } else if (e.ready()) {
                    staleServing = true;                               // the previous version answers, said so, until its successor is ready
                } else {
                    e = e.successor;
                }
            }
            if (e == null) {
                e = new Entry(key);
                open.put(key, e);
                start(e, null);
            }
            e.inUse++;
        }
        if (!e.ready()) {
            try {
                if (openWait == null) {
                    e.opened.get();
                } else {
                    e.opened.get(Math.max(0, openWait.toMillis()), TimeUnit.MILLISECONDS);
                }
            } catch (TimeoutException t) {
                release(e);
                String stage = e.control.words();
                throw new EngineException("ENG-5025", EngineException.Kind.UNAVAILABLE, "preparing " + key.snapshot().text() + " since " + e.since
                        + (stage == null ? "" : ": " + stage) + "; ask again in a few seconds", Map.of("snapshot", key.snapshot().text(),
                        "since", e.since.toString(), "stage", stage == null ? "opening" : stage, "retry-after-seconds", "2"), null);
            } catch (ExecutionException x) {
                release(e);
                Throwable c = x.getCause();
                if (c instanceof EngineException ee) {
                    throw ee;
                }
                throw c instanceof RuntimeException re ? re : new IllegalStateException(c);
            } catch (InterruptedException x) {
                release(e);
                Thread.currentThread().interrupt();
                throw new EngineException("ENG-5010", EngineException.Kind.CANCELLED, "interrupted while the session opened");
            }
        }
        Entry held = e;
        held.usedAt = clock.getAsLong();
        String note = staleServing ? "a newer version of " + key.snapshot().text() + " is being prepared; this answer is of the version before"
                : null;
        evict();
        return new Lease() {
            private boolean done;

            @Override
            public Session session() {
                return held.session;
            }

            @Override
            public String note() {
                return note;
            }

            @Override
            public void close() {
                synchronized (Sessions.this) {
                    if (done) {
                        return;
                    }
                    done = true;
                }
                release(held);
            }
        };
    }

    /** Opens {@code e} on a host thread of its own; when it is the successor of {@code before}, swaps it in once ready. */
    private void start(Entry e, Entry before) {
        Runnable opening = () -> {
            try {
                e.inputs = inputs.apply(e.key);
                Session s = instance.session(e.key.snapshot(), e.inputs, e.control);
                e.session = s;
                e.opened.complete(s);
                synchronized (this) {
                    if (before != null && open.get(e.key) == before && before.successor == e && !e.held) {
                        swap(before, e);
                    }
                    notifyAll();                                        // an open in flight ended (drain)
                }
                sweep();                                                // abandoned while it opened: closed now unless a call holds it
            } catch (EngineException | RuntimeException x) {
                synchronized (this) {
                    open.remove(e.key, e);
                    retiring.remove(e);
                    if (before != null && before.successor == e) {
                        before.successor = null;                         // the next ask tries again
                    }
                    notifyAll();
                }
                e.opened.completeExceptionally(x);
            }
        };
        java.util.concurrent.ExecutorService pool = instance.openExecutor();
        if (pool == null) {
            Thread.ofVirtual().name("engine-session-open").start(opening);
            return;
        }
        try {
            pool.execute(opening);
        } catch (java.util.concurrent.RejectedExecutionException x) {          // every open thread is busy: this open fails, the next ask tries again
            synchronized (this) {
                open.remove(e.key, e);
                retiring.remove(e);
                if (before != null && before.successor == e) {
                    before.successor = null;
                }
                notifyAll();
            }
            e.opened.completeExceptionally(new EngineException("ENG-5001", EngineException.Kind.LIMIT,
                    instance.id() + " is opening as many sessions as it has threads; ask again"));
        }
    }

    /** The stale entry out (closed after its last call), its successor in. */
    private void swap(Entry stale, Entry successor) {
        retire(stale);
        open.put(successor.key, successor);
    }

    private void release(Entry e) {
        synchronized (this) {
            e.inUse--;
            e.usedAt = clock.getAsLong();
            notifyAll();                                                // a call ended (drain)
        }
        sweep();
        evict();
    }

    /** The preparation of {@code snapshot} ended: each held successor of it is swapped in (its answers are cached). */
    public void prepared(Snapshot snapshot) {
        synchronized (this) {
            for (Entry e : List.copyOf(open.values())) {
                if (e.key.snapshot().equals(snapshot)) {
                    e.holdNext = false;
                }
                if (e.key.snapshot().equals(snapshot) && e.successor != null && e.successor.held) {
                    e.successor.held = false;
                    if (e.successor.ready()) {
                        swap(e, e.successor);
                    }
                }
            }
        }
        sweep();
    }

    /**
     * Takes {@code session} out of service at once (the host found it cannot answer its version any more: a read it made was refused
     * because the input moved): it answers no new lease, stale or not, and is closed after its last call; a successor already opening or
     * prepared takes its place (callers wait for it as "preparing"), else the next ask opens a new session. A successor discarded is
     * dropped and closed likewise. Returns true when it was this pool's.
     */
    public boolean discard(Session session) {
        Entry gone = null;
        synchronized (this) {
            for (Entry e : List.copyOf(open.values())) {
                if (e.session == session) {
                    retire(e);
                    Entry next = e.successor;
                    e.successor = null;
                    if (next != null) {
                        next.held = false;
                        open.put(next.key, next);
                    }
                    gone = e;
                    break;
                }
                if (e.successor != null && e.successor.session == session) {
                    gone = e.successor;
                    e.successor = null;
                    retiring.add(gone);
                    break;
                }
            }
        }
        sweep();
        return gone != null;
    }

    /** True when the session of {@code key} is stale and answers (noted) while its successor opens or is prepared. */
    public synchronized boolean servesStale(Key key) {
        Entry e = open.get(key);
        return e != null && e.stale && e.ready();
    }

    /** Marks every session of {@code snapshot} stale: each answers until its successor (opened at the next ask) is ready. */
    public synchronized void stale(Snapshot snapshot) {
        stale(snapshot, false);
    }

    /**
     * As {@link #stale(Snapshot)}; {@code preparationDue}: the host will prepare the snapshot (a prepare trigger), so its successor is held
     * for the preparation whoever opens it, and the stale session answers until the preparation ends ({@link #prepared}).
     */
    public synchronized void stale(Snapshot snapshot, boolean preparationDue) {
        open.values().stream().filter(x -> x.key.snapshot().equals(snapshot)).forEach(x -> {
            x.stale = true;
            x.holdNext |= preparationDue;
        });
    }

    /** Called after each session is closed (the host ends what it leased to it: its kept images). */
    public void onClose(java.util.function.Consumer<Session> then) {
        this.onClose = then == null ? s -> { } : then;
    }

    /** The key a session this pool opened was opened under, or null (closed, or not this pool's). */
    public synchronized Key keyOf(Session session) {
        for (Entry e : open.values()) {
            if (e.session == session) {
                return e.key;
            }
            if (e.successor != null && e.successor.session == session) {
                return e.key;
            }
        }
        for (Entry e : retiring) {
            if (e.session == session) {
                return e.key;
            }
        }
        return null;
    }

    /**
     * The inputs a session this pool opened reads (a stale session and its successor have the same key and their own inputs: an answer is
     * stamped with its own session's), or null.
     */
    public synchronized Inputs inputsOf(Session session) {
        for (Entry e : open.values()) {
            if (e.session == session) {
                return e.inputs;
            }
            if (e.successor != null && e.successor.session == session) {
                return e.successor.inputs;
            }
        }
        for (Entry e : retiring) {
            if (e.session == session) {
                return e.inputs;
            }
        }
        return null;
    }

    /** The inputs the ready session of {@code key} reads (not a stale one's successor), or null. */
    public synchronized Inputs inputsOf(Key key) {
        Entry e = open.get(key);
        return e == null || !e.ready() ? null : e.inputs;
    }

    /** True when the session of {@code key} is marked stale already. */
    public synchronized boolean isStale(Key key) {
        Entry e = open.get(key);
        return e != null && e.stale;
    }

    /** Bytes held by every open session. */
    public synchronized long memoryBytes() {
        long n = 0;
        for (Entry e : open.values()) {
            if (e.session != null) {
                n += e.session.memoryBytes();
            }
            if (e.successor != null && e.successor.session != null) {
                n += e.successor.session.memoryBytes();
            }
        }
        return n;
    }

    /** The keys of the sessions open or opening now, least recently used first. */
    public synchronized List<Key> keys() {
        return List.copyOf(open.keySet());
    }

    /** Each session as the engine card shows it: opening (with the stage the engine named), ready, or stale (its successor opening). */
    public synchronized List<State> states() {
        List<State> out = new ArrayList<>();
        for (Entry e : open.values()) {
            out.add(state(e));
            if (e.successor != null && !e.successor.ready()) {
                out.add(state(e.successor));
            }
        }
        return out;
    }

    private static State state(Entry e) {
        String st = !e.ready() ? "opening" : e.stale ? "stale" : "ready";
        return new State(e.key, st, e.control.words(), e.since);
    }

    private void retire(Entry e) {
        open.remove(e.key, e);
        retiring.add(e);
    }

    private void sweep() {
        List<Entry> close = new ArrayList<>();
        synchronized (this) {
            retiring.removeIf(e -> {
                if (e.inUse == 0 && e.session != null) {
                    close.add(e);
                    return true;
                }
                return false;
            });
        }
        close.forEach(this::quietClose);
    }

    private void evict() {
        List<Entry> close = new ArrayList<>();
        synchronized (this) {
            // the snapshots in order of their most recent use (the access order of the keys, least recent first)
            java.util.LinkedHashMap<Snapshot, List<Entry>> bySnapshot = new java.util.LinkedHashMap<>();
            for (Entry e : open.values()) {
                List<Entry> of = bySnapshot.remove(e.key.snapshot());
                of = of == null ? new ArrayList<>() : of;
                of.add(e);
                bySnapshot.put(e.key.snapshot(), of);                     // re-inserted: its position is its most recent key's
            }
            long graceNanos = grace.toNanos();
            long now = clock.getAsLong();
            int over = bySnapshot.size() - hot;
            for (int pass = 0; pass < 2 && over > 0; pass++) {          // warm snapshots first; hot bounds pinned ones too, from above
                for (Snapshot snap : new ArrayList<>(bySnapshot.keySet())) {
                    List<Entry> of = bySnapshot.get(snap);
                    if (over > 0 && (pass == 1 || of.stream().noneMatch(this::pinned)) && of.stream().allMatch(Sessions::closable)
                            && of.stream().noneMatch(e -> graceNanos > 0 && now - e.usedAt < graceNanos)) {
                        of.forEach(e -> remove(e, close));              // a snapshot leaves whole, or not at all while a call holds it
                        bySnapshot.remove(snap);
                        over--;
                    }
                }
            }
            for (List<Entry> of : bySnapshot.values()) {
                int extra = of.size() - viewers;                        // within a hot snapshot: its least recently used viewers beyond the bound
                for (int i = 0; i < of.size() && extra > 0; i++) {
                    if (!pinned(of.get(i)) && closable(of.get(i))) {
                        remove(of.get(i), close);
                        extra--;
                    }
                }
            }
            long t = target;
            if (t > 0) {                                                // below the bounds the bytes decide: warm ones out, least recent first
                long total = 0;
                for (Entry e : open.values()) {
                    total += weight(e);
                }
                for (Entry e : new ArrayList<>(open.values())) {
                    if (total <= t) {
                        break;
                    }
                    if (!pinned(e) && closable(e)) {
                        total -= weight(e);
                        remove(e, close);
                    }
                }
            }
        }
        close.forEach(this::quietClose);
    }

    /** True when {@code e} is the shared session of a pinned snapshot (a viewer's session of a pinned date is warm). */
    private boolean pinned(Entry e) {
        return e.key.signature() == null && pinned.contains(e.key.snapshot());
    }

    /** A session's weight: {@code Session.memoryBytes()} of it and of its successor (heap; mapped bytes are the host's RAM column). */
    private static long weight(Entry e) {
        long n = 0;
        Session s = e.session;
        if (s != null) {
            n += s.memoryBytes();
        }
        if (e.successor != null && e.successor.session != null) {
            n += e.successor.session.memoryBytes();
        }
        return n;
    }

    /**
     * The pinned snapshots, newest first (the host's {@code snapshot.pinned}: the newest and previous dates), set at start and whenever
     * the newest date moves; a snapshot that leaves the list is warm from then on. Their shared sessions stay while any warm one exists.
     */
    public void pin(List<Snapshot> newestFirst) {
        pinned = List.copyOf(newestFirst == null ? List.of() : newestFirst);
        evict();
    }

    /** The pinned snapshots, newest first. */
    public List<Snapshot> pinned() {
        return pinned;
    }

    /** The most the open sessions may weigh (0: no byte target; {@code hot} and {@code viewers} alone bound them). */
    public void target(long bytes) {
        target = Math.max(0, bytes);
        evict();
    }

    public long target() {
        return target;
    }

    /** This pool as the budget's {@link Budget.Yield} ({@code budget.yielding(sessions.asYield())}): the host wires them at start. */
    public Budget.Yield asYield() {
        return new Budget.Yield() {
            @Override
            public long yieldWarm(long bytes) {
                return Sessions.this.yieldWarm(bytes);
            }

            @Override
            public long trim(long bytes) {
                return Sessions.this.trim(bytes);
            }

            @Override
            public long yieldPinned(long bytes) {
                return Sessions.this.yieldPinned(bytes);
            }

            @Override
            public String held() {
                return Sessions.this.held();
            }
        };
    }

    /** (1) Closes warm sessions no call holds, least recently used first, until about {@code bytes} are released (their weights). */
    public long yieldWarm(long bytes) {
        List<Entry> close = new ArrayList<>();
        long freed = 0;
        synchronized (this) {
            for (Entry e : new ArrayList<>(open.values())) {
                if (freed >= bytes) {
                    break;
                }
                if (!pinned(e) && closable(e)) {
                    freed += weight(e);
                    remove(e, close);
                }
            }
        }
        close.forEach(this::quietClose);
        return freed;
    }

    /**
     * (2) Asks the ready sessions for their warm state ({@code Session.trim}), warm ones least recently used first, then pinned ones,
     * previous before newest, until about {@code bytes} are released. Runs outside the pool's lock, beside the calls (a running ask keeps
     * what it reads); an engine that throws gives nothing.
     */
    public long trim(long bytes) {
        List<Session> order = new ArrayList<>();
        List<Entry> pins = new ArrayList<>();
        synchronized (this) {
            for (Entry e : open.values()) {
                if (e.ready()) {
                    if (pinned(e)) {
                        pins.add(e);
                    } else {
                        order.add(e.session);
                    }
                }
            }
        }
        pins.sort(java.util.Comparator.comparingInt((Entry e) -> pinned.indexOf(e.key.snapshot())).reversed());
        pins.forEach(e -> order.add(e.session));
        long freed = 0;
        for (Session s : order) {
            if (freed >= bytes) {
                break;
            }
            long ask = bytes - freed;
            try {
                Long gave = instance.within(() -> s.trim(ask));
                freed += gave == null ? 0 : Math.max(0, gave);
            } catch (EngineException e) {
                // a session that cannot trim gives nothing; the next is asked
            }
        }
        return freed;
    }

    /** (4) Closes pinned sessions no call holds, previous before newest, until about {@code bytes} are released. */
    public long yieldPinned(long bytes) {
        List<Entry> close = new ArrayList<>();
        long freed = 0;
        synchronized (this) {
            List<Entry> pins = new ArrayList<>();
            for (Entry e : open.values()) {
                if (pinned(e) && closable(e)) {
                    pins.add(e);
                }
            }
            pins.sort(java.util.Comparator.comparingInt((Entry e) -> pinned.indexOf(e.key.snapshot())).reversed());
            for (Entry e : pins) {
                if (freed >= bytes) {
                    break;
                }
                freed += weight(e);
                remove(e, close);
            }
        }
        close.forEach(this::quietClose);
        return freed;
    }

    /** What running calls hold now, in words: each snapshot and its calls ("held by running calls: date=2026-01-13 (2 calls)"). */
    public synchronized String held() {
        List<String> h = new ArrayList<>();
        List<Entry> all = new ArrayList<>(open.values());
        all.addAll(retiring);
        for (Entry e : all) {
            if (e.ready() && e.inUse > 0) {
                h.add(e.key.snapshot().text() + (e.key.signature() == null ? "" : " (a viewer's)") + " (" + e.inUse
                        + (e.inUse == 1 ? " call)" : " calls)"));
            }
        }
        return h.isEmpty() ? "" : "held by running calls: " + String.join(", ", h);
    }

    private static boolean closable(Entry e) {
        return e.inUse == 0 && e.ready() && (e.successor == null || e.successor.ready());
    }

    private void remove(Entry e, List<Entry> close) {
        open.remove(e.key, e);
        close.add(e);
        if (e.successor != null) {
            close.add(e.successor);
        }
    }

    private void quietClose(Entry e) {
        Session s = e.session;
        try {
            instance.within(() -> {
                s.close();
                return null;
            });
        } catch (EngineException x) {
            // a session that fails to close is gone from the pool either way
        }
        onClose.accept(s);
        closed.accept(e.key);
    }

    /**
     * Calls holding a session now, and opens in progress (each is engine code that may read what the host maps for the session).
     */
    public synchronized int inUse() {
        int n = 0;
        for (Entry e : open.values()) {
            n += busy(e);
            if (e.successor != null) {
                n += busy(e.successor);
            }
        }
        for (Entry e : retiring) {
            n += busy(e);
        }
        return n;
    }

    private static int busy(Entry e) {
        return e.inUse + (e.ready() ? 0 : 1);
    }

    /**
     * Waits at most {@code bound} until no call holds a session and no open is in progress; true when none does (the sessions may then
     * close at once), false when the bound passed first (they are abandoned by {@link #abandon}, never closed under a call).
     */
    public boolean drain(Duration bound) {
        long end = System.nanoTime() + Math.max(0, bound == null ? 0 : bound.toNanos());
        synchronized (this) {
            while (inUse() > 0) {
                long left = end - System.nanoTime();
                if (left <= 0) {
                    return false;
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(this, Math.min(left, 50_000_000L));
                } catch (InterruptedException x) {
                    Thread.currentThread().interrupt();
                    return inUse() == 0;
                }
            }
            return true;
        }
    }

    /**
     * Stops the pool (no new lease, {@code ENG-5020}) and closes every session no call holds; a session a call holds, or one still opening,
     * is abandoned: it closes when its last call (or its open) ends, never under a call, so what it leases stays mapped until then (review
     * D1, owner Q1). The switch-off, a quarantine and the end of the host all come here. Returns how many sessions wait to close.
     */
    public int abandon() {
        synchronized (this) {
            shut = true;
            for (Entry e : open.values()) {
                retiring.add(e);
                if (e.successor != null) {
                    retiring.add(e.successor);
                    e.successor = null;
                }
            }
            open.clear();
        }
        sweep();
        return abandoned();
    }

    /** Sessions abandoned by {@link #abandon} and not closed yet: each a call (or an open) still holds. Zero before the pool is shut. */
    public synchronized int abandoned() {
        return shut ? retiring.size() : 0;
    }

    /** As {@link #abandon}: closes every session no call holds; one a call holds closes when the call ends. */
    @Override
    public void close() {
        abandon();
    }
}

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

import com.ash.engine.Descriptor;
import com.ash.engine.EngineException;
import com.ash.engine.text.StrictYaml;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * A host's engine file (specification section 9): {@code config/engines/<id>.yaml}, the value of {@code drishti.engines.<id>}. It names no
 * JAR and no class. Read strictly: an unknown key or a value of the wrong type is {@code ENG-1010} with the key. {@link #check} then holds
 * it against the installed descriptor (names of inputs, outputs, asks, ports; options through {@link Params#options}).
 */
public record EngineFile(String id, boolean enabled, Map<String, Object> changed, Pin pin, SnapshotPolicy snapshot, Map<String, Binding> inputs,
        Map<String, Object> options, List<Trigger> triggers, Map<String, NamedAsk> asks, Map<String, OutputUse> outputs,
        Map<String, PortUse> uses, Access access, Limits limits, Map<String, Object> placement) {

    /** {@code engine:}: an exact version and the JAR's SHA-384 (both required under trust {@code pinned}); how it runs. */
    public record Pin(String version, String sha384, String run) {}

    /**
     * Snapshots kept open ({@code hot}: business dates, every viewer's session of them), the sessions kept per snapshot ({@code viewers}: one
     * per visibility signature, least recently used leaving first; {@code graceSeconds}: a snapshot used within it is not evicted for {@code hot}, default 120), closed when idle ({@code idle-close}), pinned snapshots.
     */
    public record SnapshotPolicy(int hot, String idleClose, Map<String, Object> pinned, int viewers, int graceSeconds) {

        /** The words {@code snapshot.pinned.<dimension>} may list: the newest value and the one before it. */
        public static final List<String> PINNED_WORDS = List.of("latest", "previous");

        public SnapshotPolicy(int hot, String idleClose, Map<String, Object> pinned) {
            this(hot, idleClose, pinned, Sessions.DEFAULT_VIEWERS);
        }

        public SnapshotPolicy(int hot, String idleClose, Map<String, Object> pinned, int viewers) {
            this(hot, idleClose, pinned, viewers, (int) Sessions.DEFAULT_GRACE.toSeconds());
        }

        /**
         * The pinned values of {@code dimension} ({@code snapshot.pinned: { date: [latest, previous] }}, design section 4): the host
         * resolves them to snapshots ({@link Sessions#pin}) at start and whenever the newest moves. Empty when none.
         */
        public List<String> pinnedOf(String dimension) {
            Object v = pinned == null ? null : pinned.get(dimension);
            if (!(v instanceof List<?> l)) {
                return List.of();
            }
            return l.stream().map(String::valueOf).toList();
        }
    }

    /** What binding by contract leaves open: kinds or a table, a column map (contract column to table column), a row filter in Rachana-EL. */
    public record Binding(List<String> kinds, String table, Map<String, String> columns, String where, String asOf, String field) {

        /** How a dated read finds a date's rows: {@code date} (that date's rows only) or {@code on-or-before} (each record's latest version on or before it). */
        public static final List<String> AS_OF = List.of("date", "on-or-before");

        public Binding {
            asOf = asOf == null ? "date" : asOf;
        }

        /** A binding read on its date, its records whole. */
        public Binding(List<String> kinds, String table, Map<String, String> columns, String where) {
            this(kinds, table, columns, where, "date", null);
        }

        /** True when each record's latest version on or before the date is read (a reference kind loaded once, not every day). */
        public boolean onOrBefore() {
            return "on-or-before".equals(asOf);
        }
    }

    /** One trigger: {@code request}, {@code schedule}, {@code data-version}, {@code changes} or {@code after}, with its keys. */
    public record Trigger(String on, String cron, String zone, String every, String input, List<String> inputs, String from, String engine,
            String output, String ask, String quiet, String maxWait, List<String> asks) {

        /** {@code asks}: the named asks it runs, in order ({@code ask:} a name or a list of names); {@code ask}: the first of them. */
        public Trigger {
            asks = asks == null ? (ask == null ? List.of() : List.of(ask)) : List.copyOf(asks);
            ask = asks.isEmpty() ? null : asks.get(0);
        }

        /** A trigger that runs one named ask (or none). */
        public Trigger(String on, String cron, String zone, String every, String input, List<String> inputs, String from, String engine,
                String output, String ask, String quiet, String maxWait) {
            this(on, cron, zone, every, input, inputs, from, engine, output, ask, quiet, maxWait, null);
        }
    }

    /**
     * A named request a trigger runs: outputs, parameters, snapshot, the identity it runs as; {@code prepare}: it opens the session, builds
     * or maps its kept images and fills the answer cache, published nowhere (specification 9.1).
     */
    public record NamedAsk(List<String> outputs, Map<String, Object> params, Map<String, Object> snapshot, String as, boolean prepare) {

        /** A named ask that publishes (not a preparation). */
        public NamedAsk(List<String> outputs, Map<String, Object> params, Map<String, Object> snapshot, String as) {
            this(outputs, params, snapshot, as, false);
        }
    }

    /** What the host does with one output: switched, served, live, stored, who may ask. */
    public record OutputUse(boolean enabled, List<String> serve, boolean live, Store store, Map<String, Object> access) {}

    /** Where a stored output goes: a lake, a table, {@code by-snapshot} or {@code append}. */
    public record Store(String lake, String table, String mode) {}

    /** A {@code uses} port bound to another engine's output. */
    public record PortUse(String engine, String output) {}

    /** Who may open the engine, the host rule that makes a visibility, and the isolation ({@code per-viewer}, {@code shared}, or null: decided by the certificate). */
    public record Access(List<String> opens, String visibility, String isolation) {}

    /**
     * Limits the host enforces; 0 means the host's default. {@code startTimeoutSeconds}: the bound of each lifecycle call (create, init,
     * start; suspend, resume, shutdown) on the engine's own thread (review D2; 0: {@link #START_TIMEOUT_SECONDS}). {@code memoryShare}:
     * the engine's slice as a fraction of the heap, a floor with a loan from the engines pool (design section 4, owner O2; 0: none);
     * with it {@code memoryMb} is a ceiling, alone it is the slice (an i9a site's file). {@code stuckRequests}: how many requests that did
     * not stop at once quarantine the instance (min 1; {@link #STUCK_REQUESTS}).
     */
    public record Limits(long memoryMb, int threads, int requestSeconds, int diskGb, int refusalTtlSeconds, Map<String, Integer> concurrent,
            int openWaitSeconds, int startTimeoutSeconds, double memoryShare, int stuckRequests) {

        /** The most an interactive request waits for a session that is opening before ENG-5025 "preparing" (7.2 rule 5). */
        public static final int OPEN_WAIT_SECONDS = 2;

        /** The bound of a lifecycle call when the file names none: one setting for create, init and start together. */
        public static final int START_TIMEOUT_SECONDS = 60;

        /** Requests stuck at once (past deadline, cancel and interrupt) that quarantine the instance ({@code ENG-5026}) when the file names none. */
        public static final int STUCK_REQUESTS = 2;

        public Limits(long memoryMb, int threads, int requestSeconds, int diskGb, int refusalTtlSeconds, Map<String, Integer> concurrent) {
            this(memoryMb, threads, requestSeconds, diskGb, refusalTtlSeconds, concurrent, OPEN_WAIT_SECONDS);
        }

        public Limits(long memoryMb, int threads, int requestSeconds, int diskGb, int refusalTtlSeconds, Map<String, Integer> concurrent,
                int openWaitSeconds) {
            this(memoryMb, threads, requestSeconds, diskGb, refusalTtlSeconds, concurrent, openWaitSeconds, START_TIMEOUT_SECONDS);
        }

        public Limits(long memoryMb, int threads, int requestSeconds, int diskGb, int refusalTtlSeconds, Map<String, Integer> concurrent,
                int openWaitSeconds, int startTimeoutSeconds) {
            this(memoryMb, threads, requestSeconds, diskGb, refusalTtlSeconds, concurrent, openWaitSeconds, startTimeoutSeconds, 0);
        }

        public Limits(long memoryMb, int threads, int requestSeconds, int diskGb, int refusalTtlSeconds, Map<String, Integer> concurrent,
                int openWaitSeconds, int startTimeoutSeconds, double memoryShare) {
            this(memoryMb, threads, requestSeconds, diskGb, refusalTtlSeconds, concurrent, openWaitSeconds, startTimeoutSeconds, memoryShare,
                    STUCK_REQUESTS);
        }

        /** The bound of each lifecycle call ({@code limits.start-timeout}). */
        public java.time.Duration startTimeout() {
            return java.time.Duration.ofSeconds(startTimeoutSeconds > 0 ? startTimeoutSeconds : START_TIMEOUT_SECONDS);
        }
    }

    private static final Set<String> TRIGGERS = Set.of("request", "schedule", "data-version", "changes", "after", "start");

    /** Reads the file's text: either the whole file ({@code drishti: engines: <id>: …}) or the value alone. */
    @SuppressWarnings("unchecked")
    public static EngineFile read(String id, String yaml) throws EngineException {
        Map<String, Object> doc;
        try {
            doc = StrictYaml.readMap(yaml);
        } catch (IllegalArgumentException e) {
            throw bad(id, "", e.getMessage());
        }
        Object v = doc;
        if (doc.containsKey("drishti")) {
            Object engines = map(id, "drishti", doc.get("drishti")).get("engines");
            Object mine = engines == null ? null : map(id, "drishti.engines", engines).get(id);
            if (mine == null) {
                throw bad(id, "drishti.engines." + id, "the file holds no drishti.engines." + id);
            }
            v = mine;
        }
        return of(id, map(id, "", v));
    }

    /** The engine file from its value as plain data. */
    public static EngineFile of(String id, Map<String, Object> m) throws EngineException {
        keys(id, "", m, Set.of("enabled", "changed", "engine", "snapshot", "inputs", "options", "triggers", "asks", "outputs", "uses", "access",
                "limits", "placement"), "enabled", "access");
        Pin pin = null;
        if (m.get("engine") != null) {
            Map<String, Object> e = map(id, "engine", m.get("engine"));
            keys(id, "engine", e, Set.of("version", "sha384", "run", "artifact", "allow-uncertified"));
            if (e.containsKey("artifact") || e.containsKey("allow-uncertified")) {
                throw bad(id, "engine", "engine.artifact and engine.allow-uncertified are deleted: the JAR is found in the engine lib folder; a certificate is needed only under trust pinned");
            }
            String sha = text(id, "engine.sha384", e.get("sha384"));
            if (sha != null && !sha.matches("[0-9a-f]{96}")) {
                throw bad(id, "engine.sha384", "96 lower-case hex digits");
            }
            String run = text(id, "engine.run", e.get("run"));
            if (run != null && !Set.of("in-process", "process").contains(run)) {
                throw bad(id, "engine.run", "in-process or process");
            }
            pin = new Pin(text(id, "engine.version", e.get("version")), sha, run == null ? "in-process" : run);
        }
        SnapshotPolicy snap = new SnapshotPolicy(5, null, Map.of());
        if (m.get("snapshot") != null) {
            Map<String, Object> s = map(id, "snapshot", m.get("snapshot"));
            keys(id, "snapshot", s, Set.of("hot", "idle-close", "pinned", "viewers", "grace-seconds"));
            Map<String, Object> pins = s.get("pinned") == null ? Map.of() : map(id, "snapshot.pinned", s.get("pinned"));
            for (Map.Entry<String, Object> p : pins.entrySet()) {
                for (String w : texts(id, "snapshot.pinned." + p.getKey(), p.getValue())) {
                    if (!SnapshotPolicy.PINNED_WORDS.contains(w)) {
                        throw bad(id, "snapshot.pinned." + p.getKey(), "a list of latest and previous, not " + w);
                    }
                }
            }
            snap = new SnapshotPolicy(s.get("hot") == null ? 5 : (int) whole(id, "snapshot.hot", s.get("hot"), 1), text(id, "snapshot.idle-close", s.get("idle-close")),
                    pins,
                    s.get("viewers") == null ? Sessions.DEFAULT_VIEWERS : (int) whole(id, "snapshot.viewers", s.get("viewers"), 1),
                    s.get("grace-seconds") == null ? (int) Sessions.DEFAULT_GRACE.toSeconds()
                            : (int) whole(id, "snapshot.grace-seconds", s.get("grace-seconds"), 0));
        }
        Map<String, Binding> inputs = new LinkedHashMap<>();
        if (m.get("inputs") != null) {
            for (Map.Entry<String, Object> e : map(id, "inputs", m.get("inputs")).entrySet()) {
                String w = "inputs." + e.getKey();
                Map<String, Object> b = map(id, w, e.getValue());
                keys(id, w, b, Set.of("kinds", "table", "columns", "where", "as-of", "field"));
                if (b.containsKey("kinds") && b.containsKey("table")) {
                    throw bad(id, w, "kinds or table, not both");
                }
                Map<String, String> cols = new LinkedHashMap<>();
                if (b.get("columns") != null) {
                    map(id, w + ".columns", b.get("columns")).forEach((k, x) -> cols.put(k, String.valueOf(x)));
                }
                String asOf = text(id, w + ".as-of", b.get("as-of"));
                if (asOf != null && !Binding.AS_OF.contains(asOf)) {
                    throw bad(id, w + ".as-of", "date or on-or-before");
                }
                inputs.put(e.getKey(), new Binding(texts(id, w + ".kinds", b.get("kinds")), text(id, w + ".table", b.get("table")),
                        Collections.unmodifiableMap(cols), text(id, w + ".where", b.get("where")), asOf, text(id, w + ".field", b.get("field"))));
            }
        }
        List<Trigger> triggers = new ArrayList<>();
        if (m.get("triggers") == null) {
            triggers.add(new Trigger("request", null, null, null, null, List.of(), null, null, null, null, null, null));
        } else {
            int i = 0;
            for (Object o : list(id, "triggers", m.get("triggers"))) {
                String w = "triggers[" + i++ + "]";
                Map<String, Object> t = map(id, w, o);
                keys(id, w, t, Set.of("on", "cron", "zone", "every", "input", "inputs", "from", "engine", "output", "ask", "quiet", "max-wait"), "on");
                String on = text(id, w + ".on", t.get("on"));
                if (!TRIGGERS.contains(on)) {
                    throw bad(id, w + ".on", "one of request, schedule, data-version, changes, after, start");
                }
                if ("schedule".equals(on) && t.get("cron") == null && t.get("every") == null) {
                    throw bad(id, w, "a schedule needs cron (with zone) or every");
                }
                if (("schedule".equals(on) || "start".equals(on)) && t.get("ask") == null) {
                    throw bad(id, w, "a " + on + " trigger runs a named ask");
                }
                if ("changes".equals(on) && t.get("input") == null) {
                    throw bad(id, w, "changes needs the input they apply to");
                }
                if ("after".equals(on) && (t.get("engine") == null || t.get("output") == null)) {
                    throw bad(id, w, "after needs engine and output");
                }
                triggers.add(new Trigger(on, text(id, w + ".cron", t.get("cron")), text(id, w + ".zone", t.get("zone")), text(id, w + ".every", t.get("every")),
                        text(id, w + ".input", t.get("input")), texts(id, w + ".inputs", t.get("inputs")), text(id, w + ".from", t.get("from")),
                        text(id, w + ".engine", t.get("engine")), text(id, w + ".output", t.get("output")), null,
                        text(id, w + ".quiet", t.get("quiet")), text(id, w + ".max-wait", t.get("max-wait")),
                        t.get("ask") instanceof List<?> ? texts(id, w + ".ask", t.get("ask")) : t.get("ask") == null ? List.of()
                                : List.of(text(id, w + ".ask", t.get("ask")))));
            }
        }
        Map<String, NamedAsk> asks = new LinkedHashMap<>();
        if (m.get("asks") != null) {
            for (Map.Entry<String, Object> e : map(id, "asks", m.get("asks")).entrySet()) {
                String w = "asks." + e.getKey();
                Map<String, Object> a = map(id, w, e.getValue());
                keys(id, w, a, Set.of("outputs", "params", "snapshot", "as", "prepare"), "outputs");
                Object prep = a.get("prepare");
                if (prep != null && !(prep instanceof Boolean)) {
                    throw bad(id, w + ".prepare", "true or false");
                }
                asks.put(e.getKey(), new NamedAsk(texts(id, w + ".outputs", a.get("outputs")),
                        a.get("params") == null ? Map.of() : map(id, w + ".params", a.get("params")),
                        a.get("snapshot") == null ? Map.of() : map(id, w + ".snapshot", a.get("snapshot")), text(id, w + ".as", a.get("as")),
                        Boolean.TRUE.equals(prep)));
            }
        }
        Map<String, OutputUse> outputs = new LinkedHashMap<>();
        if (m.get("outputs") != null) {
            for (Map.Entry<String, Object> e : map(id, "outputs", m.get("outputs")).entrySet()) {
                String w = "outputs." + e.getKey();
                Map<String, Object> o = map(id, w, e.getValue());
                keys(id, w, o, Set.of("enabled", "serve", "live", "store", "access"));
                List<String> serve = texts(id, w + ".serve", o.get("serve"));
                for (String x : serve) {
                    if (!Set.of("protocol", "flight").contains(x)) {
                        throw bad(id, w + ".serve", "protocol or flight, not " + x);
                    }
                }
                Store store = null;
                if (o.get("store") != null) {
                    Map<String, Object> s = map(id, w + ".store", o.get("store"));
                    keys(id, w + ".store", s, Set.of("lake", "table", "mode"), "lake", "table", "mode");
                    String mode = text(id, w + ".store.mode", s.get("mode"));
                    if (!Set.of("by-snapshot", "append").contains(mode)) {
                        throw bad(id, w + ".store.mode", "by-snapshot or append");
                    }
                    store = new Store(text(id, w + ".store.lake", s.get("lake")), text(id, w + ".store.table", s.get("table")), mode);
                }
                outputs.put(e.getKey(), new OutputUse(flag(id, w + ".enabled", o.get("enabled"), true), serve, flag(id, w + ".live", o.get("live"), false), store,
                        o.get("access") == null ? Map.of() : map(id, w + ".access", o.get("access"))));
            }
        }
        Map<String, PortUse> uses = new LinkedHashMap<>();
        if (m.get("uses") != null) {
            for (Map.Entry<String, Object> e : map(id, "uses", m.get("uses")).entrySet()) {
                Map<String, Object> u = map(id, "uses." + e.getKey(), e.getValue());
                keys(id, "uses." + e.getKey(), u, Set.of("engine", "output"), "engine", "output");
                uses.put(e.getKey(), new PortUse(text(id, "uses.engine", u.get("engine")), text(id, "uses.output", u.get("output"))));
            }
        }
        Map<String, Object> ac = map(id, "access", m.get("access"));
        keys(id, "access", ac, Set.of("opens", "visibility", "isolation"), "visibility");
        String isolation = text(id, "access.isolation", ac.get("isolation"));
        if (isolation != null && !Set.of("per-viewer", "shared").contains(isolation)) {
            throw bad(id, "access.isolation", "per-viewer or shared");
        }
        Access access = new Access(texts(id, "access.opens", ac.get("opens")), text(id, "access.visibility", ac.get("visibility")), isolation);
        Limits limits = new Limits(0, 0, 30, 0, 0, Map.of());
        if (m.get("limits") != null) {
            Map<String, Object> l = map(id, "limits", m.get("limits"));
            keys(id, "limits", l, Set.of("memory-mb", "threads", "request-seconds", "concurrent", "disk-gb", "refusal-ttl-seconds",
                    "open-wait-seconds", "start-timeout", "memory-share", "stuck-requests"));
            Map<String, Integer> conc = new TreeMap<>();
            if (l.get("concurrent") != null) {
                for (Map.Entry<String, Object> e : map(id, "limits.concurrent", l.get("concurrent")).entrySet()) {
                    if (!Set.of("interactive", "event", "batch").contains(e.getKey())) {
                        throw bad(id, "limits.concurrent." + e.getKey(), "interactive, event or batch");
                    }
                    conc.put(e.getKey(), (int) whole(id, "limits.concurrent." + e.getKey(), e.getValue(), 1));
                }
            }
            limits = new Limits(whole(id, "limits.memory-mb", l.getOrDefault("memory-mb", 0L), 0), (int) whole(id, "limits.threads", l.getOrDefault("threads", 0L), 0),
                    (int) whole(id, "limits.request-seconds", l.getOrDefault("request-seconds", 30L), 1), (int) whole(id, "limits.disk-gb", l.getOrDefault("disk-gb", 0L), 0),
                    (int) whole(id, "limits.refusal-ttl-seconds", l.getOrDefault("refusal-ttl-seconds", 0L), 0), Collections.unmodifiableMap(conc),
                    (int) whole(id, "limits.open-wait-seconds", l.getOrDefault("open-wait-seconds", (long) Limits.OPEN_WAIT_SECONDS), 0),
                    seconds(id, "limits.start-timeout", l.get("start-timeout"), Limits.START_TIMEOUT_SECONDS),
                    share(id, "limits.memory-share", l.get("memory-share")),
                    (int) whole(id, "limits.stuck-requests", l.getOrDefault("stuck-requests", (long) Limits.STUCK_REQUESTS), 1));
        }
        return new EngineFile(id, enabled(id, m.get("enabled")), m.get("changed") == null ? Map.of() : map(id, "changed", m.get("changed")), pin, snap,
                Collections.unmodifiableMap(inputs), m.get("options") == null ? Map.of() : map(id, "options", m.get("options")), List.copyOf(triggers),
                Collections.unmodifiableMap(asks), Collections.unmodifiableMap(outputs), Collections.unmodifiableMap(uses), access, limits,
                m.get("placement") == null ? Map.of() : map(id, "placement", m.get("placement")));
    }

    /**
     * The file held against the installed descriptor: every input, output, ask output, port and trigger input it names is declared, and
     * the options are valid ({@code ENG-1013}). Each finding is a problem with the key in its words.
     */
    public List<Problem> check(Descriptor d) {
        List<Problem> out = new ArrayList<>();
        inputs.keySet().stream().filter(n -> !d.inputs().containsKey(n))
                .forEach(n -> out.add(new Problem("ENG-1010", id + ": inputs." + n + " is not an input of " + d.id() + " " + d.version() + "; its inputs are " + d.inputs().keySet())));
        outputs.keySet().stream().filter(n -> !d.outputs().containsKey(n))
                .forEach(n -> out.add(new Problem("ENG-1010", id + ": outputs." + n + " is not an output of " + d.id() + " " + d.version() + "; its outputs are " + d.outputs().keySet())));
        asks.forEach((n, a) -> a.outputs().stream().filter(o -> !d.outputs().containsKey(o))
                .forEach(o -> out.add(new Problem("ENG-1010", id + ": asks." + n + " asks " + o + ", which " + d.id() + " does not answer"))));
        uses.keySet().stream().filter(p -> !d.uses().containsKey(p))
                .forEach(p -> out.add(new Problem("ENG-1010", id + ": uses." + p + " is not a port of " + d.id())));
        for (Trigger t : triggers) {
            for (String a : t.asks()) {
                if (!asks.containsKey(a)) {
                    out.add(new Problem("ENG-1010", id + ": a " + t.on() + " trigger runs the ask " + a + ", which asks does not name"));
                }
            }
            List<String> named = new ArrayList<>(t.inputs());
            if (t.input() != null) {
                named.add(t.input());
            }
            named.stream().filter(n -> !d.inputs().containsKey(n))
                    .forEach(n -> out.add(new Problem("ENG-1010", id + ": a " + t.on() + " trigger names the input " + n + ", which " + d.id() + " does not declare")));
            if ("changes".equals(t.on()) && t.input() != null && d.inputs().containsKey(t.input()) && !"rows".equals(d.inputs().get(t.input()).changes())) {
                out.add(new Problem("ENG-1010", id + ": a changes trigger on " + t.input() + ", which does not take changes (changes: rows)"));
            }
        }
        try {
            Params.options(d, options);
        } catch (EngineException e) {
            out.add(new Problem(e.code(), id + ": options: " + e.getMessage()));
        }
        return out;
    }

    private static EngineException bad(String id, String key, String words) {
        return new EngineException("ENG-1010", EngineException.Kind.REFUSED, "config/engines/" + id + ".yaml is not valid"
                + (key.isEmpty() ? "" : " at " + key) + ": " + words);
    }

    private static boolean enabled(String id, Object v) throws EngineException {
        if (v instanceof Boolean b) {
            return b;
        }
        String s = String.valueOf(v).strip();
        if (s.startsWith("${") && s.endsWith("}") && s.contains(":")) {
            s = s.substring(s.indexOf(':') + 1, s.length() - 1);          // the host resolves placeholders; the reference reads the default
        }
        if (!Set.of("true", "false").contains(s)) {
            throw bad(id, "enabled", "true or false");
        }
        return Boolean.parseBoolean(s);
    }

    private static void keys(String id, String w, Map<String, Object> m, Set<String> allowed, String... required) throws EngineException {
        for (String k : m.keySet()) {
            if (!allowed.contains(k)) {
                throw bad(id, w.isEmpty() ? k : w + "." + k, "unknown key " + k);
            }
        }
        for (String r : required) {
            if (m.get(r) == null) {
                throw bad(id, w.isEmpty() ? r : w + "." + r, "the key " + r + " is required");
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(String id, String w, Object v) throws EngineException {
        if (!(v instanceof Map<?, ?>)) {
            throw bad(id, w, "a mapping is expected");
        }
        return (Map<String, Object>) v;
    }

    private static List<?> list(String id, String w, Object v) throws EngineException {
        if (!(v instanceof List<?> l)) {
            throw bad(id, w, "a list is expected");
        }
        return l;
    }

    private static String text(String id, String w, Object v) throws EngineException {
        if (v == null) {
            return null;
        }
        if (v instanceof Map<?, ?> || v instanceof List<?>) {
            throw bad(id, w, "a text is expected");
        }
        return v.toString();
    }

    private static List<String> texts(String id, String w, Object v) throws EngineException {
        if (v == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object o : list(id, w, v)) {
            out.add(text(id, w, o));
        }
        return List.copyOf(out);
    }

    private static boolean flag(String id, String w, Object v, boolean dflt) throws EngineException {
        if (v == null) {
            return dflt;
        }
        if (!(v instanceof Boolean b)) {
            throw bad(id, w, "true or false");
        }
        return b;
    }

    /** A fraction of the heap in (0, 1]; 0 when absent. */
    private static double share(String id, String w, Object v) throws EngineException {
        if (v == null) {
            return 0;
        }
        double d = v instanceof Double dd ? dd : v instanceof Long ll ? ll : -1;
        if (!(d > 0 && d <= 1)) {
            throw bad(id, w, "a fraction of the heap above 0 and at most 1 (0.10 for a tenth)");
        }
        return d;
    }

    /** Whole seconds, 1 or more: a number ({@code 90}) or a duration ({@code 90s}, {@code 2m}); {@code dflt} when absent. */
    private static int seconds(String id, String w, Object v, int dflt) throws EngineException {
        if (v == null) {
            return dflt;
        }
        long n;
        if (v instanceof Long l) {
            n = l;
        } else if (v instanceof String t) {
            try {
                n = Coalescer.duration(t, java.time.Duration.ZERO).toSeconds();
            } catch (IllegalArgumentException e) {
                throw bad(id, w, "seconds (90) or a duration (90s, 2m), 1 s or more");
            }
        } else {
            throw bad(id, w, "seconds (90) or a duration (90s, 2m), 1 s or more");
        }
        if (n < 1 || n > Integer.MAX_VALUE) {
            throw bad(id, w, "seconds (90) or a duration (90s, 2m), 1 s or more");
        }
        return (int) n;
    }

    private static long whole(String id, String w, Object v, long min) throws EngineException {
        if (!(v instanceof Long l) || l < min) {
            throw bad(id, w, "a whole number, " + min + " or more");
        }
        return l;
    }
}

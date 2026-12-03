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
package com.ash.engine.tck;

import com.ash.engine.host.ClassFiles;
import com.ash.engine.Descriptor;
import com.ash.engine.EngineApi;
import com.ash.engine.host.EngineJar;
import com.ash.engine.host.Platform;
import com.ash.engine.host.Problem;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * The delivery group (section 6.1, specification 17.1 to 17.3 and 17.5 rule 1) and the static scan (8.4, 8.1 rule 3), on the JAR as it
 * will be copied to a host. The scan is a lint, not a sandbox.
 */
public final class Delivery {

    /** Class prefixes an engine never names: a host's (Drishti, Spring, servlets) and the kit's own host packages. */
    static final List<String> HOSTS = List.of("com/ash/drishti/", "org/springframework/", "jakarta/servlet/", "javax/servlet/",
            "com/ash/engine/host/", "com/ash/engine/tck/");

    /** Member references the static scan refuses, as {@code owner name} (name {@code *}: every member), with the rule's words. */
    static final Map<String, String> FORBIDDEN = new TreeMap<>(Map.ofEntries(
            Map.entry("java/net/Socket *", "opens a network connection"), Map.entry("java/net/ServerSocket *", "opens a network connection"),
            Map.entry("java/net/DatagramSocket *", "opens a network connection"), Map.entry("java/net/URL openConnection", "opens a network connection"),
            Map.entry("java/net/URL openStream", "opens a network connection"), Map.entry("java/net/http/HttpClient *", "opens a network connection"),
            Map.entry("java/nio/channels/SocketChannel *", "opens a network connection"),
            Map.entry("java/lang/ProcessBuilder *", "starts a process"), Map.entry("java/lang/Runtime exec", "starts a process"),
            Map.entry("java/lang/System exit", "exits the JVM"), Map.entry("java/lang/Runtime exit", "exits the JVM"), Map.entry("java/lang/Runtime halt", "exits the JVM"),
            Map.entry("java/lang/Thread <init>", "creates a thread"), Map.entry("java/lang/Thread start", "creates a thread"),
            Map.entry("java/lang/Thread ofPlatform", "creates a thread"), Map.entry("java/lang/Thread ofVirtual", "creates a thread"),
            Map.entry("java/lang/Thread startVirtualThread", "creates a thread"), Map.entry("java/util/concurrent/Executors *", "creates an executor"),
            Map.entry("java/util/concurrent/ThreadPoolExecutor <init>", "creates an executor"), Map.entry("java/util/concurrent/ForkJoinPool <init>", "creates an executor"),
            Map.entry("java/util/concurrent/ForkJoinPool commonPool", "uses threads that are not the host's"), Map.entry("java/util/Timer <init>", "creates a thread"),
            Map.entry("java/util/concurrent/CompletableFuture supplyAsync", "uses threads that are not the host's"),
            Map.entry("java/util/concurrent/CompletableFuture runAsync", "uses threads that are not the host's"),
            Map.entry("java/util/Collection parallelStream", "uses threads that are not the host's"),
            Map.entry("java/util/stream/Stream parallel", "uses threads that are not the host's"),
            Map.entry("java/lang/System currentTimeMillis", "reads a clock other than the context's"),
            Map.entry("java/lang/System nanoTime", "reads a clock other than the context's"), Map.entry("java/time/Instant now", "reads a clock other than the context's"),
            Map.entry("java/time/LocalDate now", "reads a clock other than the context's"), Map.entry("java/time/LocalDateTime now", "reads a clock other than the context's"),
            Map.entry("java/time/ZonedDateTime now", "reads a clock other than the context's"), Map.entry("java/time/Clock systemUTC", "reads a clock other than the context's"),
            Map.entry("java/time/Clock systemDefaultZone", "reads a clock other than the context's"),
            Map.entry("java/lang/System getenv", "reads the environment for behaviour"), Map.entry("java/lang/System getProperty", "reads a system property for behaviour"),
            Map.entry("java/lang/Boolean getBoolean", "reads a system property for behaviour"), Map.entry("java/lang/Integer getInteger", "reads a system property for behaviour"),
            Map.entry("java/lang/Long getLong", "reads a system property for behaviour"),
            Map.entry("java/lang/Runtime maxMemory", "sizes itself from the host's heap; use the context's memory budget"),
            Map.entry("java/lang/Runtime totalMemory", "sizes itself from the host's heap; use the context's memory budget"),
            Map.entry("java/lang/Runtime freeMemory", "sizes itself from the host's heap; use the context's memory budget"),
            Map.entry("java/io/File createTempFile", "makes a temporary file outside the host's work folder; use the context's work folder"),
            Map.entry("java/nio/file/Files createTempFile", "makes a temporary file outside the host's work folder; use the context's work folder"),
            Map.entry("java/nio/file/Files createTempDirectory", "makes a temporary folder outside the host's work folder; use the context's work folder"),
            Map.entry("java/lang/Math random", "draws random numbers not seeded by the request"),
            Map.entry("java/util/concurrent/ThreadLocalRandom current", "draws random numbers not seeded by the request"),
            Map.entry("java/lang/Class forName", "reaches classes by name (reflection)"),
            Map.entry("java/lang/reflect/AccessibleObject setAccessible", "reaches into other classes by reflection")));

    /** Concrete mutable types a static final field may not hold. */
    static final Set<String> MUTABLE = Set.of("Ljava/util/ArrayList;", "Ljava/util/HashMap;", "Ljava/util/HashSet;", "Ljava/util/LinkedList;",
            "Ljava/util/TreeMap;", "Ljava/util/TreeSet;", "Ljava/util/LinkedHashMap;", "Ljava/util/LinkedHashSet;",
            "Ljava/util/concurrent/ConcurrentHashMap;", "Ljava/lang/StringBuilder;", "Ljava/util/Random;");

    private Delivery() {
    }

    /** The delivery and scan lines of one JAR, for the engine {@code d} the run certifies. */
    public static List<Result> check(EngineJar jar, Descriptor d, ClassLoader host) throws IOException {
        List<Result> out = new ArrayList<>();
        String file = jar.path().getFileName().toString();
        List<Problem> jarProblems = new ArrayList<>(jar.problems());
        jar.engines().forEach(r -> jarProblems.addAll(r.problems()));
        out.add(Result.of("delivery", file, "loads", jarProblems.isEmpty() ? null : String.join("; ", jarProblems.stream().map(Problem::toString).toList()), null));
        out.add(Result.of("delivery", file, "registrations", jar.engines().size() == jar.services().size() ? null
                : jar.services().size() + " registered classes and " + jar.engines().size() + " engines found", null));
        out.add(Result.of("delivery", file, "no platform class", jar.bundledPlatformClasses().isEmpty() ? null
                : jar.bundledPlatformClasses().size() + " platform classes bundled, the first " + jar.bundledPlatformClasses().get(0), null));
        Map<String, ClassFiles.Info> infos = new TreeMap<>();
        try (JarFile jf = new JarFile(jar.path().toFile())) {
            for (JarEntry e : java.util.Collections.list(jf.entries())) {
                if (e.getName().endsWith(".class") && !e.getName().startsWith("META-INF/") && !e.getName().endsWith("module-info.class")) {
                    try (InputStream in = jf.getInputStream(e)) {
                        ClassFiles.Info info = ClassFiles.read(in.readAllBytes());
                        infos.put(info.name(), info);
                    }
                }
            }
            String manifestApi = jf.getManifest() == null ? null : jf.getManifest().getMainAttributes().getValue("Engine-Api");
            out.add(Result.of("delivery", file, "built against", builtAgainst(d, manifestApi, infos), null));
        }
        out.add(Result.of("delivery", file, "links closed", links(infos, host), null));
        out.add(Result.of("delivery", file, "names no host", hosts(infos), null));
        out.addAll(scan(file, infos, exemptionsOf(jar.path())));
        return out;
    }

    private static String builtAgainst(Descriptor d, String manifestApi, Map<String, ClassFiles.Info> infos) {
        List<String> p = new ArrayList<>();
        if (manifestApi != null && !manifestApi.equals(d.api())) {
            p.add("the manifest says Engine-Api " + manifestApi + ", the descriptor " + d.api());
        }
        if (!com.ash.engine.host.Versions.compatible(EngineApi.VERSION, d.api())) {
            p.add("built for engine API " + d.api() + "; this kit is for " + EngineApi.VERSION);
        }
        String[] floor = apiFloor(infos);
        if (floor != null && !com.ash.engine.host.Versions.compatible(d.api(), floor[0])) {
            p.add("the classes " + floor[1] + " (engine API " + floor[0] + ") but the descriptor says api " + d.api() + ": say api \"" + floor[0] + "\"");
        }
        Set<String> used = new TreeSet<>();
        infos.values().forEach(i -> i.classes().forEach(c -> {
            String lib = Platform.library(c.replace('/', '.'));
            if (lib != null && !"api".equals(lib)) {
                used.add(lib);
            }
        }));
        for (String lib : used) {
            if (!d.platform().containsKey(lib)) {
                p.add("the JAR references " + lib + " but the descriptor's platform does not state the version it was built against");
            }
        }
        for (String lib : d.platform().keySet()) {
            if (!used.contains(lib)) {
                p.add("the descriptor's platform states " + lib + ", which no class references");
            }
        }
        return p.isEmpty() ? null : String.join("; ", p);
    }

    /** The table {@code api-since.txt}: {@code type version} or {@code type member version}. */
    private static List<String[]> since() {
        List<String[]> out = new ArrayList<>();
        try (InputStream in = EngineApi.class.getResourceAsStream("/META-INF/drishti-engine/api-since.txt")) {
            if (in != null) {
                for (String l : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).split("\\R")) {
                    String t = l.strip();
                    if (!t.isEmpty() && !t.startsWith("#")) {
                        out.add(t.split("\\s+"));
                    }
                }
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return out;
    }

    /** The highest engine API version any type or member the JAR's classes reference was added in, with the words; null when none. */
    static String[] apiFloor(Map<String, ClassFiles.Info> infos) {
        String[] floor = null;
        for (String[] e : since()) {
            String v = e[e.length - 1];
            String type = e[0].replace('.', '/');
            boolean used = false;
            for (ClassFiles.Info i : infos.values()) {
                if (e.length == 2 ? i.classes().contains(type) && !i.name().equals(type)
                        : i.refs().stream().anyMatch(r -> r.owner().equals(type) && r.name().equals(e[1]))) {
                    used = true;
                    break;
                }
            }
            if (used && (floor == null || com.ash.engine.host.Versions.compatible(v, floor[0]) && !v.equals(floor[0]))) {
                floor = new String[] {v, e.length == 2 ? "use " + e[0] : "use " + e[0] + "." + e[1]};
            }
        }
        return floor;
    }

    private static String links(Map<String, ClassFiles.Info> infos, ClassLoader host) {
        Map<String, String> unresolved = new TreeMap<>();
        Map<String, Boolean> cache = new HashMap<>();
        for (ClassFiles.Info i : infos.values()) {
            for (String c : i.classes()) {
                if (infos.containsKey(c) || c.length() == 1) {
                    continue;
                }
                boolean ok = cache.computeIfAbsent(c, k -> resolves(k.replace('/', '.'), host));
                if (!ok) {
                    unresolved.putIfAbsent(c, i.name());
                }
            }
        }
        if (unresolved.isEmpty()) {
            return null;
        }
        Map.Entry<String, String> first = unresolved.entrySet().iterator().next();
        if (first.getKey().startsWith("org/apache/arrow/")) {
            return unresolved.size() + " class reference(s) resolve nowhere; the first: " + first.getKey().replace('/', '.') + " from "
                    + first.getValue().replace('/', '.') + ". Arrow is the host's, not an engine's: write and read table files through "
                    + "EngineContext.tableFiles() (engine API 0.1.3), and bundle no Arrow class";
        }
        return unresolved.size() + " class reference(s) resolve nowhere (not in the JAR, the platform packages or the JDK); the first: "
                + first.getKey().replace('/', '.') + " from " + first.getValue().replace('/', '.');
    }

    private static boolean resolves(String dotted, ClassLoader host) {
        try {
            if (Platform.isPlatform(dotted)) {
                if (!Platform.isShared(dotted)) {
                    return false;
                }
                Class.forName(dotted, false, host);
            } else {
                Class.forName(dotted, false, ClassLoader.getPlatformClassLoader());
            }
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    private static String hosts(Map<String, ClassFiles.Info> infos) {
        for (ClassFiles.Info i : infos.values()) {
            for (String c : i.classes()) {
                for (String h : HOSTS) {
                    if (c.startsWith(h)) {
                        return i.name().replace('/', '.') + " names the host type " + c.replace('/', '.');
                    }
                }
            }
        }
        return null;
    }

    /** The reasons that make a finding a containment finding: the engine reaches outside its call. Never exempted. */
    private static final Set<String> CONTAINED = Set.of("opens a network connection", "starts a process", "exits the JVM", "creates a thread",
            "creates an executor", "uses threads that are not the host's");

    /** The name of the exemption file inside a JAR (or a classes folder): {@code class member : reason}, one per line; the list may only shrink. */
    private static final String EXEMPTIONS = "META-INF/drishti-engine/scan-exemptions.txt";

    /**
     * The static scan of every class in the JAR, in three results: {@code contained} (process, thread, executor, exit, socket: gates, no
     * exemption), {@code deterministic} (clock, property, environment, random, reflection: gates unless exempted) and {@code static state}
     * (non-final statics, mutable static finals and arrays: gates unless exempted). {@code exemptions} are the lines of the JAR's exemption
     * file: an exemption names {@code class member} (the member a call reaches, or the field) and says why; one that matches no finding is
     * itself a failure, so the list only shrinks.
     */
    static List<Result> scan(String file, Map<String, ClassFiles.Info> infos, List<String> exemptions) {
        List<String> contained = new ArrayList<>();
        Map<String, String> deterministic = new TreeMap<>();
        Map<String, String> state = new TreeMap<>();
        for (ClassFiles.Info i : infos.values()) {
            String cls = i.name().replace('/', '.');
            for (ClassFiles.Ref r : i.refs()) {
                String why = FORBIDDEN.getOrDefault(r.owner() + " " + r.name(), FORBIDDEN.get(r.owner() + " *"));
                String member = r.owner().replace('/', '.') + "." + r.name();
                if (why != null && !(r.name().equals("<init>") && "java/util/Random".equals(r.owner()))) {
                    if (CONTAINED.contains(why)) {
                        contained.add(cls + " " + why + " (" + member + ")");
                    } else {
                        deterministic.put(cls + " " + member, why);
                    }
                }
                if ("java/util/Random".equals(r.owner()) && "<init>".equals(r.name()) && "()V".equals(r.descriptor())) {
                    deterministic.put(cls + " java.util.Random.<init>", "draws random numbers not seeded by the request (new Random())");
                }
            }
            for (ClassFiles.Field f : i.fields()) {
                if (!f.isStatic() || f.isSynthetic()) {
                    continue;
                }
                if (!f.isFinal()) {
                    state.put(cls + " " + f.name(), "is mutable static state (static, not final)");
                } else if (f.descriptor().startsWith("[") || MUTABLE.contains(f.descriptor())) {
                    state.put(cls + " " + f.name(), "is mutable static state (a static final " + f.descriptor() + ")");
                }
            }
        }
        Map<String, String> allowed = new TreeMap<>();
        List<String> bad = new ArrayList<>();
        for (String line : exemptions) {
            String t = line.strip();
            if (t.isEmpty() || t.startsWith("#")) {
                continue;
            }
            int colon = t.indexOf(" : ");
            String key = colon < 0 ? t : t.substring(0, colon).strip().replaceAll("\\s+", " ");
            String reason = colon < 0 ? "" : t.substring(colon + 3).strip();
            if (reason.isEmpty()) {
                bad.add("exemption '" + key + "' has no reason");
            } else {
                allowed.put(key, reason);
            }
        }
        Set<String> used = new TreeSet<>();
        List<String> det = new ArrayList<>();
        deterministic.forEach((k, why) -> {
            if (allowed.containsKey(k)) {
                used.add(k);
            } else {
                det.add(k.replace(" ", " " + why + " (") + ")");
            }
        });
        List<String> st = new ArrayList<>();
        state.forEach((k, why) -> {
            if (allowed.containsKey(k)) {
                used.add(k);
            } else {
                int sp = k.indexOf(' ');
                st.add(k.substring(0, sp) + "." + k.substring(sp + 1) + " " + why);
            }
        });
        for (String k : allowed.keySet()) {
            if (!used.contains(k)) {
                bad.add("exemption '" + k + "' matches no finding (a contained finding takes none): remove it");
            }
        }
        List<Result> out = new ArrayList<>();
        out.add(Result.of("scan", file, "contained", report(contained), null));
        out.add(Result.of("scan", file, "deterministic", report(det), null));
        out.add(Result.of("scan", file, "static state", report(st), null));
        List<String> shown = new ArrayList<>();
        used.forEach(k -> shown.add(k + " : " + allowed.get(k)));
        out.add(bad.isEmpty() ? Result.ok("scan", file, "exemptions", used.size() + " exempted" + (shown.isEmpty() ? "" : ": " + String.join("; ", shown)))
                : Result.fail("scan", file, "exemptions", String.join("; ", bad)));
        return out;
    }

    private static String report(List<String> findings) {
        return findings.isEmpty() ? null : findings.size() + " finding(s): " + String.join("; ", findings);
    }

    private static List<String> exemptionsOf(Path jar) throws IOException {
        try (JarFile jf = new JarFile(jar.toFile())) {
            JarEntry e = jf.getJarEntry(EXEMPTIONS);
            if (e == null) {
                return List.of();
            }
            try (InputStream in = jf.getInputStream(e)) {
                return List.of(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).split("\\R"));
            }
        }
    }

    /** The scan of classes found on a class path (the harness, before a JAR exists): {@code path} is a classes folder. */
    /** The {@code links closed} finding for a folder of classes against {@code host} (null: closed); for the kit's own tests. */
    static String linksOfFolder(Path classes, ClassLoader host) throws IOException {
        Map<String, ClassFiles.Info> infos = new TreeMap<>();
        try (var s = java.nio.file.Files.walk(classes)) {
            for (Path p : s.filter(x -> x.toString().endsWith(".class")).toList()) {
                ClassFiles.Info info = ClassFiles.read(java.nio.file.Files.readAllBytes(p));
                infos.put(info.name(), info);
            }
        }
        return links(infos, host);
    }

    public static List<Result> scanFolder(Path classes) throws IOException {
        Map<String, ClassFiles.Info> infos = new TreeMap<>();
        try (var s = java.nio.file.Files.walk(classes)) {
            for (Path p : s.filter(x -> x.toString().endsWith(".class")).toList()) {
                ClassFiles.Info info = ClassFiles.read(java.nio.file.Files.readAllBytes(p));
                infos.put(info.name(), info);
            }
        }
        List<String> ex = new ArrayList<>();
        Path f = classes.resolve(EXEMPTIONS);
        if (java.nio.file.Files.isRegularFile(f)) {
            ex.addAll(java.nio.file.Files.readAllLines(f));
        }
        return scan(classes.getFileName().toString(), infos, ex);
    }
}

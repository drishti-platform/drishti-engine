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

import com.ash.engine.Assembling;
import com.ash.engine.Descriptor;
import com.ash.engine.Descriptors;
import com.ash.engine.Engine;
import com.ash.engine.text.Canonical;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * One engine JAR as a host meets it (sections 17.2, 17.3, 17.4 rule 2, 17.5): its registrations, descriptors and classes read as files,
 * each registration matched to its descriptor file, each descriptor checked against what the host provides. Discovery loads no class of
 * the JAR and so runs none of its code (no static initialiser, no constructor, no {@code descriptor()}): a registered class is matched to
 * the descriptor whose id its class file names as a string constant (an engine names it for {@link Descriptors#of}), or, when one class
 * and one descriptor are left, to that one. The checks that need the class ({@code descriptor()} equals the file: {@code ENG-1003}; the
 * capability {@code partition} and {@code Assembling}: {@code ENG-1004}) are made where the engine is first created ({@link #create}).
 * The findings are words with codes; nothing here throws for a bad JAR.
 */
public final class EngineJar implements AutoCloseable {

    /** The services file that registers engine classes. */
    public static final String SERVICES = "META-INF/services/com.ash.engine.Engine";

    /** One engine the JAR registers. {@code problems}: why it is blocked (empty: it may start). Its class is loaded only when asked for. */
    public static final class Registered {

        private final String id;
        private final String version;
        private final String publisher;
        private final String className;
        private final Descriptor descriptor;
        private final List<Problem> problems;
        private final ClassLoader loader;
        private volatile Class<? extends Engine> type;

        Registered(String id, String version, String publisher, String className, Descriptor descriptor, List<Problem> problems,
                ClassLoader loader) {
            this.id = id;
            this.version = version;
            this.publisher = publisher;
            this.className = className;
            this.descriptor = descriptor;
            this.problems = List.copyOf(problems);
            this.loader = loader;
        }

        /** The descriptor id ({@code ?} when the registration could not be matched). */
        public String id() {
            return id;
        }

        public String version() {
            return version;
        }

        public String publisher() {
            return publisher;
        }

        /** The registered class's name, as the services file gives it (null when no class is registered for the descriptor). */
        public String className() {
            return className;
        }

        /** The descriptor file's content (null when none matched). */
        public Descriptor descriptor() {
            return descriptor;
        }

        public List<Problem> problems() {
            return problems;
        }

        /** True when no check failed. */
        public boolean ok() {
            return problems.isEmpty();
        }

        /**
         * The registered class, loaded by the JAR's loader on the first call and not initialised (no static initialiser runs); null when
         * it cannot be loaded. Discovery never calls it: a host asks only where it creates or inspects the engine.
         */
        public Class<? extends Engine> type() {
            Class<? extends Engine> t = type;
            if (t == null && className != null && loader != null) {
                try {
                    t = Class.forName(className, false, loader).asSubclass(Engine.class);
                    type = t;
                } catch (ClassNotFoundException | LinkageError | ClassCastException e) {
                    return null;
                }
            }
            return t;
        }

        @Override
        public String toString() {
            return id + " " + version + " (" + className + ")" + (problems.isEmpty() ? "" : " " + problems);
        }
    }

    /** Why an engine was not created: the code ({@code ENG-1003}, {@code ENG-1004}) and one sentence. */
    public static final class Refused extends ReflectiveOperationException {

        private final transient Problem problem;

        Refused(Problem problem, Throwable cause) {
            super(problem.toString(), cause);
            this.problem = problem;
        }

        public String code() {
            return problem.code();
        }

        public Problem problem() {
            return problem;
        }
    }

    private final Path path;
    private final String sha384;
    private final EngineJarLoader loader;
    private final List<String> classes;
    private final List<String> bundled;
    private final List<String> services;
    private final Map<String, String> descriptorFiles;
    private final List<Registered> engines;
    private final List<Problem> problems;

    private EngineJar(Path path, String sha384, EngineJarLoader loader, List<String> classes, List<String> bundled, List<String> services,
            Map<String, String> descriptorFiles, List<Registered> engines, List<Problem> problems) {
        this.path = path;
        this.sha384 = sha384;
        this.loader = loader;
        this.classes = classes;
        this.bundled = bundled;
        this.services = services;
        this.descriptorFiles = descriptorFiles;
        this.engines = engines;
        this.problems = problems;
    }

    /**
     * Opens {@code jar} with platform classes from {@code host}, against what the host provides; reads files only. A JAR that cannot be
     * read gives an EngineJar with no engines and an {@code ENG-1007} problem.
     */
    public static EngineJar open(Path jar, ClassLoader host, Provided provided) {
        String file = jar.getFileName().toString();
        List<String> classes = new ArrayList<>();
        List<String> bundled = new ArrayList<>();
        List<String> services = new ArrayList<>();
        Map<String, String> descriptors = new TreeMap<>();
        Map<String, Set<String>> literals = new LinkedHashMap<>();
        List<Problem> problems = new ArrayList<>();
        List<String> exits = new ArrayList<>();
        String sha;
        try {
            sha = Canonical.sha384(Files.readAllBytes(jar));
            try (JarFile jf = new JarFile(jar.toFile())) {
                Enumeration<JarEntry> en = jf.entries();
                while (en.hasMoreElements()) {
                    JarEntry e = en.nextElement();
                    String n = e.getName();
                    if (n.endsWith(".class") && !n.endsWith("module-info.class") && !n.startsWith("META-INF/")) {
                        String cn = n.substring(0, n.length() - 6).replace('/', '.');
                        classes.add(cn);
                        exitsOf(jf, e, cn, exits);
                        if (Platform.isPlatform(cn)) {
                            bundled.add(cn);
                        }
                    } else if (n.startsWith(Descriptors.FOLDER) && n.endsWith(".engine.yaml")) {
                        try (InputStream in = jf.getInputStream(e)) {
                            descriptors.put(n, new String(in.readAllBytes(), StandardCharsets.UTF_8));
                        }
                    } else if (n.equals(SERVICES)) {
                        try (InputStream in = jf.getInputStream(e)) {
                            new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().map(l -> l.replaceAll("#.*", "").strip())
                                    .filter(l -> !l.isEmpty()).forEach(services::add);
                        }
                    }
                }
                for (String cn : services) {
                    JarEntry e = jf.getJarEntry(cn.replace('.', '/') + ".class");
                    if (e != null) {
                        try (InputStream in = jf.getInputStream(e)) {
                            literals.put(cn, ClassConstants.strings(in.readAllBytes()));
                        }
                    }
                }
            }
        } catch (IOException | SecurityException e) {
            problems.add(new Problem("ENG-1007", file + " is not readable as an engine JAR: " + e.getClass().getSimpleName()));
            return new EngineJar(jar, null, null, List.of(), List.of(), List.of(), Map.of(), List.of(), problems);
        }
        Collections.sort(classes);
        if (!exits.isEmpty()) {
            Collections.sort(exits);
            problems.add(new Problem("ENG-1018", file + " can end the server's process: " + String.join(", ", exits.subList(0, Math.min(3, exits.size())))
                    + (exits.size() > 3 ? " and " + (exits.size() - 3) + " more" : "") + " reference System.exit, Runtime.exit or Runtime.halt; "
                    + "an engine ends its own work by returning or by an engine error, never the host's process"));
        }
        if (descriptors.isEmpty() && services.isEmpty()) {
            problems.add(new Problem("ENG-1007", file + " holds no engine: no " + SERVICES + " and no " + Descriptors.FOLDER + "<id>.engine.yaml"));
        }
        Map<String, Descriptor> byId = new LinkedHashMap<>();
        for (Map.Entry<String, String> d : descriptors.entrySet()) {
            try {
                Descriptor desc = Descriptors.parse(d.getValue());
                String expected = Descriptors.FOLDER + desc.id() + ".engine.yaml";
                if (!expected.equals(d.getKey())) {
                    problems.add(new Problem("ENG-1007", file + ": " + d.getKey() + " declares the id " + desc.id() + "; its file must be " + expected));
                }
                byId.put(desc.id(), desc);
            } catch (IllegalArgumentException e) {
                problems.add(new Problem("ENG-1001", file + ": " + d.getKey() + ": " + e.getMessage().replaceFirst("^ENG-1001 ", "")));
            }
        }
        EngineJarLoader loader = new EngineJarLoader(jar, host);
        Map<String, String> pairs = pair(services, literals, byId);
        List<Registered> engines = new ArrayList<>();
        for (String cn : services) {
            String id = pairs.get(cn);
            if (!literals.containsKey(cn)) {
                engines.add(new Registered("?", "?", "?", cn, null, List.of(new Problem("ENG-1003", file + ": " + cn + " is registered in "
                        + SERVICES + " but the JAR holds no such class")), loader));
            } else if (id == null) {
                engines.add(new Registered("?", "?", "?", cn, null, List.of(new Problem("ENG-1003", file + ": " + cn
                        + " cannot be matched to one descriptor of the JAR without running it: its class file must name its id (Descriptors.of)")),
                        loader));
            } else {
                Descriptor d = byId.get(id);
                engines.add(new Registered(d.id(), d.version(), d.publisher().name(), cn, d, compatibility(file, d, provided), loader));
            }
        }
        Set<String> paired = new HashSet<>(pairs.values());
        byId.forEach((id, d) -> {
            if (d.worker() == null && !paired.contains(id)) {
                problems.add(new Problem("ENG-1007", file + ": the descriptor " + id + " has no registered class in " + SERVICES));
            }
        });
        return new EngineJar(jar, sha, loader, List.copyOf(classes), List.copyOf(bundled), List.copyOf(services), descriptors,
                List.copyOf(engines), problems);
    }

    /** Adds {@code cn} to {@code exits} when its class file references System.exit, Runtime.exit or Runtime.halt (an unreadable class is not this check's finding). */
    private static void exitsOf(JarFile jf, JarEntry e, String cn, List<String> exits) {
        try (InputStream in = jf.getInputStream(e)) {
            for (ClassFiles.Ref r : ClassFiles.read(in.readAllBytes()).refs()) {
                if (("java/lang/System".equals(r.owner()) && "exit".equals(r.name()))
                        || ("java/lang/Runtime".equals(r.owner()) && ("exit".equals(r.name()) || "halt".equals(r.name())))) {
                    exits.add(cn);
                    return;
                }
            }
        } catch (IOException | RuntimeException unreadable) {
            // not a class file we can read: the kit's own scan says so
        }
    }

    /**
     * Each registered class to the one descriptor id (of the descriptors without {@code worker}) its class file names as a string
     * constant; a class that names several is decided once the others are; one class and one id left over go together. Unmatched
     * classes are absent from the answer.
     */
    static Map<String, String> pair(List<String> services, Map<String, Set<String>> literals, Map<String, Descriptor> byId) {
        Set<String> open = new TreeSet<>();
        byId.forEach((id, d) -> {
            if (d.worker() == null) {
                open.add(id);
            }
        });
        Map<String, String> out = new LinkedHashMap<>();
        List<String> left = new ArrayList<>(services.stream().filter(literals::containsKey).distinct().toList());
        boolean moved = true;
        while (moved) {
            moved = false;
            for (String cn : List.copyOf(left)) {
                List<String> named = open.stream().filter(literals.get(cn)::contains).toList();
                if (named.size() == 1) {
                    out.put(cn, named.get(0));
                    open.remove(named.get(0));
                    left.remove(cn);
                    moved = true;
                }
            }
        }
        if (left.size() == 1 && open.size() == 1) {
            out.put(left.get(0), open.iterator().next());
        }
        return out;
    }

    /** The API and platform checks of section 17.5, each failure one sentence naming both versions and what to do. */
    public static List<Problem> compatibility(String file, Descriptor d, Provided provided) {
        List<Problem> out = new ArrayList<>();
        if (!Versions.compatible(provided.api(), d.api())) {
            out.add(new Problem("ENG-1002", d.id() + " " + d.version() + " (" + file + ") was built for engine API " + d.api() + "; this host provides "
                    + Versions.compared(provided.api()) + ". Install a host release that provides " + d.api()
                    + " or later, or the engine build for " + Versions.compared(provided.api()) + ". Nothing else is affected."));
        }
        d.platform().forEach((lib, built) -> {
            String have = provided.of(lib);
            String name = switch (lib) {
                case "tools" -> "drishti-tools";
                case "lake" -> "Drishti Lake";
                default -> "Rachana";
            };
            if (have == null) {
                out.add(new Problem("ENG-1005", d.id() + " " + d.version() + " (" + file + ") needs " + name + " " + built
                        + "; this host provides none. Install a host release that provides it. Nothing else is affected."));
            } else if (!Versions.compatible(have, built)) {
                out.add(new Problem("ENG-1005", d.id() + " " + d.version() + " (" + file + ") needs " + name + " " + built + "; this host provides "
                        + Versions.majorMinor(have) + ". Install a host release that provides " + name + " " + built
                        + " or later, or the engine build for " + Versions.majorMinor(have) + ". Nothing else is affected."));
            }
        });
        return out;
    }

    private static String rootWords(Throwable e) {
        Throwable c = e;
        while (c.getCause() != null) {
            c = c.getCause();
        }
        return c.getClass().getSimpleName() + (c.getMessage() == null ? "" : ": " + c.getMessage());
    }

    public Path path() {
        return path;
    }

    /** SHA-384 of the file, lower-case hex; null when it could not be read. */
    public String sha384() {
        return sha384;
    }

    /** The JAR's loader (null when the JAR could not be read). */
    public EngineJarLoader loader() {
        return loader;
    }

    /** Every class in the JAR, dotted, sorted. */
    public List<String> classes() {
        return classes;
    }

    /** Classes of a platform package inside the JAR: never used; the kit refuses the JAR, a host notes it. */
    public List<String> bundledPlatformClasses() {
        return bundled;
    }

    /** The class names the services file registers. */
    public List<String> services() {
        return services;
    }

    /** The descriptor files, path to text. */
    public Map<String, String> descriptorFiles() {
        return descriptorFiles;
    }

    /** The engines it registers, with what blocks each. */
    public List<Registered> engines() {
        return engines;
    }

    /** Findings about the JAR as a whole. */
    public List<Problem> problems() {
        return problems;
    }

    /**
     * Creates an engine of a registered class, with the JAR's loader as the thread's context loader: the first time any code of the class
     * runs. Its {@code descriptor()} must equal the file ({@code ENG-1003}) and it implements {@code Assembling} exactly when the descriptor
     * lists {@code partition} ({@code ENG-1004}); otherwise the new object is shut down and {@link Refused} says why.
     */
    public Engine create(Registered r) throws ReflectiveOperationException {
        String file = path.getFileName().toString();
        if (r.className() == null || r.descriptor() == null) {
            throw new Refused(new Problem("ENG-1003", file + ": " + r.id() + " has no registered class matched to its descriptor"), null);
        }
        Thread t = Thread.currentThread();
        ClassLoader before = t.getContextClassLoader();
        t.setContextClassLoader(loader);
        try {
            Engine e;
            try {
                e = Class.forName(r.className(), true, loader).asSubclass(Engine.class).getConstructor().newInstance();
            } catch (ReflectiveOperationException | LinkageError | RuntimeException x) {
                throw new Refused(new Problem("ENG-1003", file + ": " + r.className() + " cannot be loaded or created: " + rootWords(x)), x);
            }
            Problem wrong;
            try {
                Descriptor said = e.descriptor();
                String where = Descriptors.FOLDER + r.id() + ".engine.yaml";
                wrong = r.descriptor().equals(said) ? null
                        : new Problem("ENG-1003", file + ": " + r.id() + ": descriptor() differs from " + where);
            } catch (RuntimeException | LinkageError x) {
                wrong = new Problem("ENG-1003", file + ": " + r.className() + " does not give its descriptor: " + rootWords(x));
            }
            boolean assembling = e instanceof Assembling;
            if (wrong == null && assembling != r.descriptor().has("partition")) {
                wrong = new Problem("ENG-1004", file + ": " + r.id() + (assembling ? " implements Assembling without the capability partition"
                        : " lists the capability partition but its engine class does not implement Assembling"));
            }
            if (wrong != null) {
                try {
                    e.shutdown();
                } catch (RuntimeException | LinkageError x) {
                    // the refused object holds nothing yet: shutdown is a courtesy
                }
                throw new Refused(wrong, null);
            }
            return e;
        } finally {
            t.setContextClassLoader(before);
        }
    }

    @Override
    public void close() {
        if (loader != null) {
            try {
                loader.close();
            } catch (IOException e) {
                // the file handle is the operating system's to drop; nothing is left to undo
            }
        }
    }
}

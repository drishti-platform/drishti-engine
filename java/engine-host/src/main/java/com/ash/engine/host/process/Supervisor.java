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
package com.ash.engine.host.process;

import com.ash.engine.EngineException;
import com.ash.engine.EngineException.Kind;
import com.ash.engine.Worker;
import com.ash.engine.WorkerSpec;
import com.ash.engine.Workers;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.CodeSource;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * The one supervisor of a host (review D7 and D8, owner Q2 and Q9): the only place a process is started. Engines reach it only through
 * {@link #workersFor} ({@link Workers}, engine API 0.1.1); the kernel calls {@link #job} for its one-shot processes. It owns the
 * commands (the host's Python interpreter and the JDK, arguments only), the framed channel and its wire version, the ready wait, the
 * exit watch, kills by exact process handle, restarts with back-off, the breaker, the fair queue, min and max, idle stop and recycle,
 * the PID records and the start sweep, and the sandbox entry ({@code guard.py}, beside {@code boot.py} and {@code channel.py}, extracted
 * under {@code <root>/workers-lib/python}). One housekeeping thread ({@code drishti-workers-tend}, made with the first worker set) and two
 * reader threads per process.
 *
 * <p>The host names the operating system ({@link Os}) and the interpreter it resolved; the supervisor checks the interpreter once, by
 * its name and its file's time, and offers only what that system has (strict: Linux; fork: Linux and macOS).
 */
public final class Supervisor implements AutoCloseable {

    /** The oldest Python the supervisor starts: the one constant of the floor (owner O4; Python 3.13 is the version tested on Windows). */
    public static final String PYTHON_FLOOR = "3.10";

    /** The operating systems a host names. */
    public enum Os {
        LINUX, MAC, WINDOWS;

        /** The system of an {@code os.name} value; anything else is treated as Linux (POSIX). */
        public static Os of(String osName) {
            String n = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
            return n.startsWith("windows") ? WINDOWS : n.startsWith("mac") || n.contains("darwin") ? MAC : LINUX;
        }

        /** The system this JVM runs on (a host reads it once and hands it over; an engine never reads it). */
        public static Os current() {
            return of(System.getProperty("os.name"));
        }
    }

    private static final List<String> PYTHON_LIB = List.of("boot.py", "channel.py", "guard.py");

    private final Path root;
    private final Os os;
    private final String python;
    private final Map<String, List<WorkerSet>> sets = new ConcurrentHashMap<>();
    private final Map<String, Instant> jobs = new ConcurrentHashMap<>();
    private ScheduledExecutorService tend;
    private final Object probeLock = new Object();
    private String probedFor;
    private String verdict;
    private volatile Path pythonLib;
    private volatile boolean closed;

    /**
     * @param root the host's engine folder ({@code <data>/engines}): PID records under {@code <root>/<engine>/workers/}
     * @param os the operating system, as the host names it
     * @param python the interpreter the host resolved (its one rule), or null when it has none: Python workers are then refused in words
     */
    public Supervisor(Path root, Os os, String python) {
        this.root = root.toAbsolutePath().normalize();
        this.os = os == null ? Os.current() : os;
        this.python = python == null || python.isBlank() ? null : python.strip();
    }

    /** The housekeeping thread, made with the first worker set (a host whose engines start no worker has no thread of the supervisor). */
    private synchronized void tending() {
        if (tend == null && !closed) {
            tend = Executors.newSingleThreadScheduledExecutor(r -> Thread.ofPlatform().daemon().name("drishti-workers-tend").unstarted(r));
            tend.scheduleWithFixedDelay(this::tendAll, 1, 1, TimeUnit.SECONDS);
        }
    }

    public Os os() {
        return os;
    }

    /** The interpreter the host named, or null. */
    public String python() {
        return python;
    }

    /**
     * Null when the host's interpreter can run workers, else the words of why not: none named, a {@code Scripts} or {@code WindowsApps}
     * path, not a Python, not found, older than {@link #PYTHON_FLOOR}. Asked once (bounded to 20 s) and kept for the interpreter's name and
     * file time; a changed file is asked again.
     */
    public String pythonVerdict() {
        String refused = Launch.refuse(python, os);
        if (refused != null) {
            return refused;
        }
        String key = python + "@" + fileTime(python);
        synchronized (probeLock) {
            if (!key.equals(probedFor)) {
                Path home = folder(root.resolve("workers-lib"));
                verdict = Launch.probe(python, Launch.environment(os, home, folder(home.resolve("tmp"))), home);
                probedFor = key;
            }
            return verdict;
        }
    }

    private static String fileTime(String python) {
        if (python.indexOf('/') < 0 && python.indexOf('\\') < 0) {
            return "on the path";
        }
        try {
            return Files.getLastModifiedTime(Path.of(python)).toString();
        } catch (IOException | RuntimeException e) {
            return "absent";
        }
    }

    /** What this host offers an engine, in the words of {@link Workers}. */
    public Set<String> offers() {
        Set<String> o = new LinkedHashSet<>(List.of(Workers.JAVA, Workers.WARM, Workers.STANDARD));
        if (python != null && Launch.refuse(python, os) == null) {
            o.add(Workers.PYTHON);
        }
        if (os != Os.WINDOWS) {
            o.add(Workers.FORK);
        }
        if (os == Os.LINUX) {
            o.add(Workers.STRICT);
        }
        return Set.copyOf(o);
    }

    /**
     * The worker seam of one engine ({@code EngineContext.workers()}): its sets live under {@code workDir} (each set's home and temporary
     * folder at {@code workDir/workers/<name>}), its PID records under {@code <root>/<engineId>/workers/}.
     */
    public Workers workersFor(String engineId, Path workDir) {
        Path work = workDir.toAbsolutePath().normalize();
        return new Workers() {
            @Override
            public Worker start(WorkerSpec spec) throws EngineException {
                return Supervisor.this.start(engineId, work, spec);
            }

            @Override
            public Set<String> offers() {
                return Supervisor.this.offers();
            }
        };
    }

    private Worker start(String engineId, Path work, WorkerSpec spec) throws EngineException {
        if (closed) {
            throw new EngineException("ENG-7001", Kind.UNAVAILABLE, "the host is stopping: worker " + spec.name() + " is not started");
        }
        if (spec.isolation().equals("strict") && os != Os.LINUX) {
            throw new EngineException("ENG-7004", Kind.UNAVAILABLE, "the strict sandbox (no network, files held by the kernel) is Linux only: worker "
                    + engineId + "/" + spec.name() + " is off on this node; its standard pools run on");
        }
        if (spec.isolation().equals("strict") && spec.kind() == WorkerSpec.Kind.JAVA) {
            throw new EngineException("ENG-7004", Kind.UNAVAILABLE, "the strict sandbox for Java workers comes with phase 2: worker "
                    + engineId + "/" + spec.name() + " is off");
        }
        if (spec.mode().equals("fork") && os == Os.WINDOWS) {
            throw new EngineException("ENG-7004", Kind.UNAVAILABLE, "fork mode is not offered on Windows: worker " + engineId + "/" + spec.name()
                    + " needs mode auto or warm");
        }
        if (spec.kind() == WorkerSpec.Kind.PYTHON) {
            String why = pythonVerdict();
            if (why != null) {
                throw new EngineException("ENG-7001", Kind.UNAVAILABLE, "worker " + engineId + "/" + spec.name() + " cannot start: " + why);
            }
        }
        List<Path> code = new ArrayList<>();
        for (String p : spec.codePath()) {
            Path x = work.resolve(p).normalize();
            if (!x.startsWith(work)) {
                throw new EngineException("ENG-1013", Kind.REFUSED, "worker " + spec.name() + ": the code path " + p + " is not under the work folder");
            }
            code.add(x);
        }
        List<WorkerSet> mine = sets.computeIfAbsent(engineId, k -> new CopyOnWriteArrayList<>());
        if (mine.stream().anyMatch(s -> !s.closed() && s.spec().name().equals(spec.name()))) {
            throw new EngineException("ENG-5020", Kind.REFUSED, "worker " + engineId + "/" + spec.name() + " is running already: close it first");
        }
        Path home = folder(work.resolve("workers").resolve(spec.name()));
        Map<String, String> env = Launch.environment(os, home, folder(home.resolve("tmp")));
        String mode = spec.mode().equals("auto") ? (os == Os.WINDOWS ? "warm" : "fork") : spec.mode();
        List<String> command;
        if (spec.kind() == WorkerSpec.Kind.PYTHON) {
            Path lib = pythonLib();
            command = Launch.python(python, lib.resolve("boot.py"), spec.entry(), spec.args());
            env.put("DRISHTI_WORKER_PATH", String.join(File.pathSeparator, code.stream().map(Path::toString).toList()));
            env.put("DRISHTI_WORKER_MODE", mode);
            env.put("DRISHTI_WORKER_ISOLATION", spec.isolation());
            env.put("DRISHTI_WORKER_MEMORY", Long.toString(spec.memoryBytes()));
            env.put("DRISHTI_WORKER_CPU_SECONDS", Integer.toString(spec.cpuSeconds()));
        } else {
            List<Path> cp = new ArrayList<>(code);
            cp.addAll(hostClassPath());
            command = Launch.java(spec.memoryBytes(), Path.of(env.get("TMPDIR")), cp, spec.entry(), spec.args());
        }
        env.put("DRISHTI_WORKER_NAME", engineId + "/" + spec.name());
        env.put("DRISHTI_WORKER_WIRE", Integer.toString(Channel.WIRE));
        WorkerSet set = new WorkerSet(engineId, spec, command, env, home, root.resolve(engineId).resolve("workers"));
        mine.removeIf(WorkerSet::closed);
        mine.add(set);
        tending();
        return set;
    }

    /** The folders of the engine API and of this module: what a Java worker's {@link JavaWorker} needs on its class path. */
    static List<Path> hostClassPath() {
        List<Path> out = new ArrayList<>();
        for (Class<?> c : List.of(Supervisor.class, EngineException.class)) {
            CodeSource cs = c.getProtectionDomain().getCodeSource();
            if (cs != null && cs.getLocation() != null) {
                try {
                    Path p = Path.of(cs.getLocation().toURI());
                    if (!out.contains(p)) {
                        out.add(p);
                    }
                } catch (URISyntaxException | IllegalArgumentException e) {
                    // not a file location: such a host gives Java workers what their code path holds
                }
            }
        }
        return out;
    }

    /** The sandbox entry and the Python side of the channel, extracted once from this module's resources. */
    private Path pythonLib() throws EngineException {
        Path lib = pythonLib;
        if (lib != null) {
            return lib;
        }
        synchronized (probeLock) {
            if (pythonLib == null) {
                Path to = folder(root.resolve("workers-lib").resolve("python"));
                for (String f : PYTHON_LIB) {
                    try (InputStream in = Supervisor.class.getResourceAsStream(f)) {
                        if (in == null) {
                            throw new EngineException("ENG-7001", Kind.UNAVAILABLE, "the host's worker library lacks " + f + ": reinstall the host");
                        }
                        Files.copy(in, to.resolve(f), StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException e) {
                        throw new EngineException("ENG-7001", Kind.UNAVAILABLE, "the host's worker library could not be written: " + e.getMessage());
                    }
                }
                pythonLib = to;
            }
            return pythonLib;
        }
    }

    private static Path folder(Path p) {
        try {
            return Files.createDirectories(p);
        } catch (IOException e) {
            throw new IllegalStateException("the folder " + p + " could not be made: " + e.getMessage(), e);
        }
    }

    /** Each worker set of {@code engineId} by name, as its health and Admin show them. */
    public Map<String, Worker.Status> status(String engineId) {
        Map<String, Worker.Status> out = new LinkedHashMap<>();
        for (WorkerSet s : sets.getOrDefault(engineId, List.of())) {
            if (!s.closed()) {
                out.put(s.spec().name(), s.status());
            }
        }
        return out;
    }

    /** Closes every worker set of {@code engineId} (its shutdown or quarantine): calls in flight end {@code ENG-7001}. */
    public void stop(String engineId) {
        List<WorkerSet> mine = sets.remove(engineId);
        if (mine != null) {
            mine.forEach(WorkerSet::close);
        }
    }

    /** RAM the workers of {@code engineId} may hold outside the heap (each set's max processes times its memory): the ledger's RAM column. */
    public long ramBytes(String engineId) {
        return sets.getOrDefault(engineId, List.of()).stream().mapToLong(WorkerSet::ramBytes).sum();
    }

    /** RAM every engine's workers may hold outside the heap. */
    public long ramBytes() {
        return sets.keySet().stream().mapToLong(this::ramBytes).sum();
    }

    /**
     * The start sweep (review D9): kills each process recorded under the root whose live start instant equals its record (a worker of
     * this host's previous run, left by a crash), with what it started; removes every record. Never by name. Answers how many it killed.
     * A host calls it once at start, before any engine starts.
     */
    public int sweep() {
        return PidRecord.sweep(root);
    }

    /** True while a job of {@code lock} runs. */
    public boolean running(String lock) {
        return jobs.containsKey(lock);
    }

    /**
     * Runs a one-shot process to its end or its time bound (launchers 3, 4 and 6 of the fold): one at a time per lock (a second is
     * {@code ENG-5020} at once, with since when), output and errors appended to the log, the PID recorded for the sweep while it runs.
     */
    public JobResult job(JobSpec spec) throws EngineException {
        Instant since = jobs.putIfAbsent(spec.lock(), Instant.now());
        if (since != null) {
            throw new EngineException("ENG-5020", Kind.REFUSED, spec.lock() + " is running since " + since + "; ask again when it has ended");
        }
        Path record = null;
        Process p = null;
        long t0 = System.nanoTime();
        try {
            Path work = folder(spec.workDir().toAbsolutePath().normalize());
            Map<String, String> env = Launch.environment(os, work, folder(work.resolve("tmp")));
            List<String> command;
            if (spec.kind() == WorkerSpec.Kind.PYTHON) {
                String why = pythonVerdict();
                if (why != null) {
                    throw new EngineException("ENG-7001", Kind.UNAVAILABLE, "job " + spec.name() + " cannot start: " + why);
                }
                command = Launch.python(python, pythonLib().resolve("boot.py"), spec.entry(), spec.args());
                env.put("DRISHTI_WORKER_PATH", String.join(File.pathSeparator, spec.path().stream().map(Path::toString).toList()));
            } else {
                List<Path> cp = new ArrayList<>(spec.path());
                cp.addAll(hostClassPath());
                command = Launch.java(0, Path.of(env.get("TMPDIR")), cp, spec.entry(), spec.args());
            }
            env.put("DRISHTI_WORKER_NAME", "job/" + spec.name());
            Path log = spec.log().toAbsolutePath();
            folder(log.getParent());
            ProcessBuilder pb = new ProcessBuilder(command).directory(work.toFile()).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
            pb.environment().clear();
            pb.environment().putAll(env);
            p = pb.start();
            p.getOutputStream().close();                                // a job reads no input: it sees the end at once
            record = PidRecord.write(root.resolve("kernel-jobs").resolve("workers"), spec.name(), p.pid(),
                    p.toHandle().info().startInstant().orElse(null));
            boolean ended = p.waitFor(spec.timeout().toMillis(), TimeUnit.MILLISECONDS);
            if (!ended) {
                kill(p);
                p.waitFor(5, TimeUnit.SECONDS);
            }
            int code = p.isAlive() ? -1 : p.exitValue();
            return new JobResult(code, !ended, Duration.ofNanos(System.nanoTime() - t0), tail(log));
        } catch (IOException e) {
            throw new EngineException("ENG-7001", Kind.UNAVAILABLE, "job " + spec.name() + " could not be started: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (p != null) {
                kill(p);
            }
            throw new EngineException("ENG-5010", Kind.CANCELLED, "job " + spec.name() + " was interrupted and stopped");
        } finally {
            PidRecord.remove(record);
            jobs.remove(spec.lock());
        }
    }

    private static void kill(Process p) {
        p.descendants().forEach(ProcessHandle::destroyForcibly);
        p.destroyForcibly();
    }

    /** The last 20 lines of a log (read from its last 8 KB). */
    private static String tail(Path log) {
        try (RandomAccessFile f = new RandomAccessFile(log.toFile(), "r")) {
            long from = Math.max(0, f.length() - 8192);
            byte[] b = new byte[(int) (f.length() - from)];
            f.seek(from);
            f.readFully(b);
            List<String> lines = new String(b, StandardCharsets.UTF_8).lines().toList();
            return String.join("\n", lines.subList(Math.max(0, lines.size() - 20), lines.size()));
        } catch (IOException e) {
            return "";
        }
    }

    private void tendAll() {
        try {
            sets.values().stream().flatMap(List::stream).filter(s -> !s.closed()).forEach(WorkerSet::tend);
        } catch (RuntimeException e) {
            System.getLogger("com.ash.engine.host.process").log(System.Logger.Level.WARNING, "worker housekeeping: {0}", e.getMessage());
        }
    }

    /** Stops every worker of every engine and the housekeeping thread. Jobs running end by their own bound. */
    @Override
    public void close() {
        synchronized (this) {
            closed = true;
            if (tend != null) {
                tend.shutdownNow();
            }
        }
        List<String> ids = new ArrayList<>(sets.keySet());
        ids.forEach(this::stop);
    }

    /** The engines with worker sets now (for the host's health rows). */
    public List<String> engines() {
        return Stream.of(sets.keySet().toArray(String[]::new)).sorted().toList();
    }
}

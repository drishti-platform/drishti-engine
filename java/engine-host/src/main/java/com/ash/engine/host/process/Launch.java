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

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The command builders of the one supervisor (design sections 2 and 3): Python and Java, arguments only. The supervisor starts
 * {@code <python> -I -B <boot.py> <module> <args>} (the boot script puts the code path and the sandbox's folder on the module path, since
 * isolated mode reads no environment variable) or {@code <python> -I -B <script.py> <args>}, and {@code <the JDK's java> -cp .. <main>}.
 * Never {@code pip}, the {@code py} launcher, a console script or anything under a {@code Scripts} folder (a virtual environment) or
 * {@code WindowsApps} (the Store's alias): such an interpreter is refused in words with what to set. Nothing is ever installed.
 */
final class Launch {

    private static final Pattern PYTHON_NAME = Pattern.compile("python(3(\\.[0-9]+)?)?(\\.exe)?");
    private static final Pattern VERSION = Pattern.compile("Python ([0-9]+\\.[0-9]+(\\.[0-9]+)?)");

    private Launch() {
    }

    /**
     * Why {@code python} cannot be the interpreter, or null when it can: a name that is not {@code python}, {@code python3} or
     * {@code python3.N} (with {@code .exe} on Windows), or a path through a {@code Scripts} or {@code WindowsApps} folder. Both separators
     * are read whatever the host's own, so the words are the same on every node.
     */
    static String refuse(String python, Supervisor.Os os) {
        if (python == null || python.isBlank()) {
            return "no Python interpreter is set: set the host's Python interpreter to a Python " + Supervisor.PYTHON_FLOOR + " or later";
        }
        String[] parts = python.strip().split("[/\\\\]");
        String name = parts[parts.length - 1].toLowerCase(Locale.ROOT);
        for (int i = 0; i < parts.length - 1; i++) {
            if (parts[i].equalsIgnoreCase("Scripts")) {
                return python + " is under a Scripts folder (a virtual environment's launcher): set the host's Python interpreter to the "
                        + "python of an installation, " + Supervisor.PYTHON_FLOOR + " or later";
            }
            if (parts[i].equalsIgnoreCase("WindowsApps")) {
                return python + " is the Windows Store's alias (WindowsApps), which may open the Store instead of running: set the host's "
                        + "Python interpreter to the python of an installation, " + Supervisor.PYTHON_FLOOR + " or later";
            }
        }
        if (!PYTHON_NAME.matcher(name).matches()) {
            return python + " is not a Python interpreter (python, python3 or python3.N): set the host's Python interpreter to one, "
                    + Supervisor.PYTHON_FLOOR + " or later";
        }
        return null;
    }

    /** The command of a Python worker or job: a module through the boot script, or a script ({@code .py}) as itself. */
    static List<String> python(String interpreter, Path boot, String entry, List<String> args) {
        List<String> cmd = new ArrayList<>(List.of(interpreter, "-I", "-B"));
        if (entry.toLowerCase(Locale.ROOT).endsWith(".py")) {
            cmd.add(entry);
        } else {
            cmd.add(boot.toString());
            cmd.add(entry);
        }
        cmd.addAll(args);
        return cmd;
    }

    /** The JDK's own {@code java} (the host's runtime, never a launcher of ours). */
    static Path javaBin() {
        return Path.of(System.getProperty("java.home"), "bin", "java");
    }

    /** The command of a Java worker or job: the host's JDK, a heap limit when one is given, the worker's own temporary folder (the JDK ignores TMPDIR), the class path, the main class. */
    static List<String> java(long memoryBytes, Path tmp, List<Path> classPath, String entry, List<String> args) {
        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin().toString());
        if (memoryBytes > 0) {
            cmd.add("-Xmx" + Math.max(16, memoryBytes >> 20) + "m");
        }
        cmd.add("-XX:+UseSerialGC");
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-Djava.io.tmpdir=" + tmp);
        cmd.add("-cp");
        cmd.add(String.join(File.pathSeparator, classPath.stream().map(Path::toString).toList()));
        cmd.add(entry);
        cmd.addAll(args);
        return cmd;
    }

    /**
     * The whole environment of a worker or job: nothing inherited but the system's path and locale (no token, no credential, no
     * {@code CLASSPATH} or {@code JAVA_TOOL_OPTIONS}); temporary files and the home under the worker's own folder; one thread per maths
     * library (the supervisor, not the library, decides parallelism).
     */
    static Map<String, String> environment(Supervisor.Os os, Path home, Path tmp) {
        Map<String, String> env = new LinkedHashMap<>();
        for (String k : List.of("PATH", "SYSTEMROOT", "WINDIR", "LANG", "LC_ALL")) {
            String v = System.getenv(k);
            if (v != null) {
                env.put(k, v);
            }
        }
        env.put("PYTHONHASHSEED", "0");
        env.put("PYTHONDONTWRITEBYTECODE", "1");
        env.put("PYTHONIOENCODING", "utf-8");
        for (String k : List.of("OMP_NUM_THREADS", "OPENBLAS_NUM_THREADS", "MKL_NUM_THREADS", "NUMEXPR_NUM_THREADS", "POLARS_MAX_THREADS")) {
            env.put(k, "1");
        }
        env.put("ARROW_DEFAULT_MEMORY_POOL", "system");                 // no allocator threads in a parent that forks
        env.put("TMPDIR", tmp.toString());
        env.put("TEMP", tmp.toString());
        env.put("TMP", tmp.toString());
        env.put("HOME", home.toString());
        if (os == Supervisor.Os.WINDOWS) {
            env.put("USERPROFILE", home.toString());
        }
        return env;
    }

    /** The version in an interpreter's {@code -V} answer ({@code Python 3.13.1}), null when there is none. */
    static String version(String text) {
        Matcher m = VERSION.matcher(text == null ? "" : text);
        return m.find() ? m.group(1) : null;
    }

    /** True when {@code version} is {@code floor} or later, compared as numbers part by part (3.9 is before 3.10). */
    static boolean atLeast(String version, String floor) {
        String[] a = version.split("\\.");
        String[] b = floor.split("\\.");
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int x = i < a.length ? Integer.parseInt(a[i]) : 0;
            int y = i < b.length ? Integer.parseInt(b[i]) : 0;
            if (x != y) {
                return x > y;
            }
        }
        return true;
    }

    /**
     * Asks {@code python -I -V} for its version, bounded to 20 s: null when it is {@link Supervisor#PYTHON_FLOOR} or later, else the
     * words of why not (not found, no answer, too old). The command is an interpreter and arguments only.
     */
    static String probe(String python, Map<String, String> env, Path cwd) {
        ProcessBuilder pb = new ProcessBuilder(python, "-I", "-V").redirectErrorStream(true);
        pb.environment().clear();
        pb.environment().putAll(env);
        pb.directory(cwd.toFile());
        try {
            Process p = pb.start();
            if (!p.waitFor(20, TimeUnit.SECONDS)) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                return python + " did not answer its version within 20 s";
            }
            String v = version(new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            if (v == null) {
                return python + " did not say a Python version";
            }
            return atLeast(v, Supervisor.PYTHON_FLOOR) ? null : python + " is Python " + v + "; " + Supervisor.PYTHON_FLOOR + " or later is needed";
        } catch (IOException e) {
            return "Python was not found (" + python + "): set the host's Python interpreter to a Python " + Supervisor.PYTHON_FLOOR + " or later";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "interrupted while asking " + python + " for its version";
        }
    }
}

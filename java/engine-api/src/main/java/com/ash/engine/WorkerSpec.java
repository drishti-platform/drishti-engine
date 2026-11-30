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
package com.ash.engine;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;

/**
 * A set of worker processes as an engine asks for it (specification 5.4, engine API 0.1.1): a plain value. It holds no host object
 * and names no path outside the engine's work folder; the host's supervisor starts, watches, restarts and ends the processes, and
 * finds the interpreter. Refusals are {@link IllegalArgumentException}s in words, with the key.
 *
 * @param name the set's name in logs and Admin: lower case, digits and dashes, at most 40
 * @param kind what runs: a Python module or a Java main class
 * @param entry the module ({@code engine_python.worker}) or the main class: a dotted name, nothing else
 * @param args the entry's arguments, as given
 * @param codePath folders or files under {@link EngineContext#workDir()} (relative to it) put on the module or class path
 * @param min processes kept running when idle (0: started at the first call)
 * @param max processes at most; a call beyond them waits its turn, interactive before event before batch
 * @param mode {@code auto}, {@code fork} or {@code warm} (how a Python worker runs a call: a fork per call, or in the process)
 * @param isolation {@code standard} or {@code strict} (no network, files held by the kernel: Linux only)
 * @param memoryBytes each process's memory limit (0: none); counted by the host outside the heap
 * @param cpuSeconds CPU seconds a call may use (0: none)
 * @param recycleAfter calls after which a process is replaced (0: never)
 * @param idleStop how long a process beyond {@code min} may stay idle
 * @param startTimeout how long a process may take to say ready (a late one is not counted as an exit)
 * @param batchShare the share of {@code max} batch calls may hold at once, in (0, 1]
 */
public record WorkerSpec(String name, Kind kind, String entry, List<String> args, List<String> codePath, int min, int max, String mode,
        String isolation, long memoryBytes, int cpuSeconds, int recycleAfter, Duration idleStop, Duration startTimeout, double batchShare) {

    /** What a worker runs. {@code JAVA} is phase 2 of the microkernel (a second command builder of the same supervisor). */
    public enum Kind { PYTHON, JAVA }

    /** The modes a spec may name. */
    public static final Set<String> MODES = Set.of("auto", "fork", "warm");

    /** The isolations a spec may name. */
    public static final Set<String> ISOLATIONS = Set.of("standard", "strict");

    public WorkerSpec {
        if (name == null || !name.matches("[a-z0-9][a-z0-9-]{0,39}")) {
            throw new IllegalArgumentException("a worker's name is lower case, digits and dashes, at most 40: " + name);
        }
        if (kind == null) {
            throw new IllegalArgumentException("worker " + name + ": kind is PYTHON or JAVA");
        }
        if (entry == null || !entry.matches("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*")) {
            throw new IllegalArgumentException("worker " + name + ": the entry is a module or a main class (a dotted name): " + entry);
        }
        args = List.copyOf(args == null ? List.of() : args);
        codePath = List.copyOf(codePath == null ? List.of() : codePath);
        for (String p : codePath) {
            if (!inside(p)) {
                throw new IllegalArgumentException("worker " + name + ": the code path " + p + " is not under the engine's work folder");
            }
        }
        if (min < 0 || max < 1 || min > max) {
            throw new IllegalArgumentException("worker " + name + ": min " + min + " and max " + max + " need 0 <= min <= max and max >= 1");
        }
        mode = mode == null ? "auto" : mode;
        if (!MODES.contains(mode)) {
            throw new IllegalArgumentException("worker " + name + ": mode is auto, fork or warm, not " + mode);
        }
        isolation = isolation == null ? "standard" : isolation;
        if (!ISOLATIONS.contains(isolation)) {
            throw new IllegalArgumentException("worker " + name + ": isolation is standard or strict, not " + isolation);
        }
        if (memoryBytes < 0 || cpuSeconds < 0 || recycleAfter < 0) {
            throw new IllegalArgumentException("worker " + name + ": memory, cpu-seconds and recycle-after are 0 or more");
        }
        idleStop = idleStop == null ? Duration.ofMinutes(5) : idleStop;
        startTimeout = startTimeout == null ? Duration.ofSeconds(20) : startTimeout;
        if (idleStop.isNegative() || startTimeout.isNegative() || startTimeout.isZero()) {
            throw new IllegalArgumentException("worker " + name + ": idle-stop is 0 or more and the start time-out more than 0");
        }
        if (!(batchShare > 0 && batchShare <= 1)) {
            throw new IllegalArgumentException("worker " + name + ": batch-share is in (0, 1], not " + batchShare);
        }
    }

    /** A spec with the defaults: no arguments, no code path, 0 to 1 process, auto, standard, no limits, idle stop 5 min, start 20 s, half for batch. */
    public static WorkerSpec of(String name, Kind kind, String entry) {
        return new WorkerSpec(name, kind, entry, List.of(), List.of(), 0, 1, "auto", "standard", 0, 0, 0, Duration.ofMinutes(5),
                Duration.ofSeconds(20), 0.5);
    }

    /** True when {@code p} is a relative path that stays under the folder it is resolved against. */
    private static boolean inside(String p) {
        if (p == null || p.isBlank() || p.indexOf(':') >= 0 || p.startsWith("/") || p.startsWith("\\")) {
            return false;
        }
        try {
            Path x = Path.of(p.replace('\\', '/')).normalize();
            return !x.isAbsolute() && !x.startsWith("..");
        } catch (InvalidPathException e) {
            return false;
        }
    }
}

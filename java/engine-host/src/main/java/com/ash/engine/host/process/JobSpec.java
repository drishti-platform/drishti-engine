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

import com.ash.engine.WorkerSpec;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * A one-shot process the kernel runs through {@link Supervisor#job} (design section 3: a feed run, a library check, lake maintenance):
 * the host's interpreter or JDK with arguments only, its output and errors appended to {@code log}, bounded by {@code timeout}, one at a
 * time per {@code lock}. A kernel job is the host's own work, so its paths may be absolute.
 *
 * @param name the job's name in logs and refusals
 * @param kind PYTHON (a script {@code .py}, or a module found on {@code path}) or JAVA (a main class on {@code path})
 * @param entry the script, module or main class
 * @param args its arguments
 * @param workDir its working folder (its temporary files and home under it)
 * @param path the module path (Python) or class path (Java)
 * @param log the file its standard output and error are appended to
 * @param timeout the longest it may run; then it is killed, with what it started
 * @param lock the run lock: a second job of the same lock while one runs is refused at once ({@code ENG-5020})
 */
public record JobSpec(String name, WorkerSpec.Kind kind, String entry, List<String> args, Path workDir, List<Path> path, Path log,
        Duration timeout, String lock) {

    public JobSpec {
        if (name == null || name.isBlank() || kind == null || entry == null || entry.isBlank() || workDir == null || log == null) {
            throw new IllegalArgumentException("a job needs a name, a kind, an entry, a work folder and a log file");
        }
        args = List.copyOf(args == null ? List.of() : args);
        path = List.copyOf(path == null ? List.of() : path);
        timeout = timeout == null ? Duration.ofHours(1) : timeout;
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("job " + name + ": the time-out is more than 0");
        }
        lock = lock == null || lock.isBlank() ? name : lock;
    }
}

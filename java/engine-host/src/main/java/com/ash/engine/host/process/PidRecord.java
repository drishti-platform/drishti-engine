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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * The record of a worker process the supervisor started: {@code <root>/<engine>/workers/<set>-<pid>.pid}, holding the PID and the start
 * instant the operating system gave. After a crash of the host (Windows has no job object, review D9) the next start's {@link #sweep}
 * kills a recorded process only when a live process of that PID has exactly that start instant: never by name, never a PID reused by
 * another program. A record is removed when its process ends.
 */
final class PidRecord {

    private PidRecord() {
    }

    /** Writes the record of process {@code pid} started at {@code at} (none when the operating system gives no instant: never swept). */
    static Path write(Path folder, String set, long pid, Instant at) {
        if (at == null) {
            return null;
        }
        try {
            Files.createDirectories(folder);
            Path p = folder.resolve(set + "-" + pid + ".pid");
            Files.writeString(p, "pid=" + pid + "\nstart=" + at + "\n", StandardCharsets.UTF_8);
            return p;
        } catch (IOException e) {
            return null;                                                // the sweep is a safety net; a process runs without its record
        }
    }

    /** Removes a record (its process ended). */
    static void remove(Path record) {
        if (record != null) {
            try {
                Files.deleteIfExists(record);
            } catch (IOException e) {
                // the next sweep finds no live process of that start instant and removes it
            }
        }
    }

    /**
     * Kills each recorded process under {@code root}{@code /<engine>/workers/} that is alive with the recorded start instant, with what
     * it started; removes every record. Answers how many processes it killed.
     */
    static int sweep(Path root) {
        int killed = 0;
        if (!Files.isDirectory(root)) {
            return 0;
        }
        List<Path> records = new ArrayList<>();
        try (Stream<Path> engines = Files.list(root)) {
            for (Path e : engines.toList()) {
                Path w = e.resolve("workers");
                if (Files.isDirectory(w)) {
                    try (Stream<Path> s = Files.list(w)) {
                        s.filter(p -> p.getFileName().toString().endsWith(".pid")).forEach(records::add);
                    }
                }
            }
        } catch (IOException e) {
            return 0;
        }
        for (Path r : records) {
            try {
                long pid = -1;
                Instant at = null;
                for (String line : Files.readAllLines(r, StandardCharsets.UTF_8)) {
                    if (line.startsWith("pid=")) {
                        pid = Long.parseLong(line.substring(4).strip());
                    } else if (line.startsWith("start=")) {
                        at = Instant.parse(line.substring(6).strip());
                    }
                }
                if (pid > 0 && at != null) {
                    Optional<ProcessHandle> h = ProcessHandle.of(pid);
                    Instant live = h.flatMap(x -> x.info().startInstant()).orElse(null);
                    if (h.isPresent() && h.get().isAlive() && at.equals(live)) {
                        h.get().descendants().forEach(ProcessHandle::destroyForcibly);
                        h.get().destroyForcibly();
                        killed++;
                    }
                }
            } catch (IOException | NumberFormatException | DateTimeParseException e) {
                // a broken record names no process we can prove: removed below
            }
            remove(r);
        }
        return killed;
    }
}

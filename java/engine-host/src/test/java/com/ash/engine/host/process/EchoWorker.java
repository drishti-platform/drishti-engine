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
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.locks.LockSupport;

/**
 * The echo worker of the seam's tests (T-D7-1, T-D7-2): a child {@code java} started by the supervisor from the engine's work folder.
 * One class, no inner class, so {@link #install} copies one file. Its ops: {@code echo} answers the body; {@code sleep} sleeps the body's
 * milliseconds (a cancel interrupts it); {@code hang} ignores every interrupt; {@code progress} sends the body's number of PROGRESS frames; {@code pid} answers the process id; {@code exit} ends the
 * process mid-call. Arguments: {@code --no-ready} never says ready; {@code --wire=N} says another wire version; {@code --job [words]}
 * and {@code --job-sleep ms} run as a one-shot job (no channel).
 */
public final class EchoWorker {

    private EchoWorker() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("--job")) {
            System.out.println("job ran: " + String.join(" ", java.util.Arrays.asList(args).subList(1, args.length)));
            return;
        }
        if (args.length > 1 && args[0].equals("--job-sleep")) {
            Thread.sleep(Long.parseLong(args[1]));
            System.out.println("job slept");
            return;
        }
        if (args.length > 0 && args[0].equals("--no-ready")) {
            Thread.sleep(600_000);
            return;
        }
        int wire = Channel.WIRE;
        if (args.length > 0 && args[0].startsWith("--wire=")) {
            wire = Integer.parseInt(args[0].substring("--wire=".length()));
        }
        JavaWorker.serve((JavaWorker.Reporting) (op, body, deadline, reporter) -> switch (op) {
            case "echo" -> body;
            case "sleep" -> {
                Thread.sleep(Long.parseLong(new String(body, StandardCharsets.UTF_8)));
                yield body;
            }
            case "hang" -> {
                while (true) {
                    Thread.interrupted();                               // a cancel changes nothing: only a kill ends it
                    LockSupport.parkNanos(10_000_000L);
                }
            }
            case "progress" -> {                                        // body: the number of frames to send before answering
                int n = Integer.parseInt(new String(body, StandardCharsets.UTF_8));
                for (int i = 1; i <= n; i++) {
                    reporter.progress("step " + i + " of " + n, Integer.toString(i).getBytes(StandardCharsets.UTF_8));
                    Thread.sleep(i == n ? 150 : 30);
                }
                yield body;
            }
            case "pid" -> Long.toString(ProcessHandle.current().pid()).getBytes(StandardCharsets.UTF_8);
            case "exit" -> {
                Runtime.getRuntime().halt(3);
                yield body;
            }
            default -> throw new IllegalArgumentException("no op " + op);
        }, wire);
    }

    /** Copies this class under {@code work/code}, the engine's code path (a spec names no path outside the work folder). */
    static void install(Path work) throws IOException {
        try {
            Path from = Path.of(EchoWorker.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                    .resolve("com/ash/engine/host/process/EchoWorker.class");
            Path to = work.resolve("code/com/ash/engine/host/process/EchoWorker.class");
            Files.createDirectories(to.getParent());
            Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
        } catch (URISyntaxException e) {
            throw new IOException(e);
        }
    }
}

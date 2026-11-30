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

import java.util.Set;

/**
 * The host's worker seam (specification 5.4, engine API 0.1.1, review D7): the only way an engine has a process. The host implements
 * it with its one supervisor; an engine holds no {@code ProcessBuilder}, no thread and no interpreter path. A host without it gives
 * {@link #NONE}: an engine that needs a worker refuses its {@code init} in words and is off on that host; the host's start goes on.
 */
public interface Workers {

    /** Offered: Python workers (the host found an interpreter it accepts). */
    String PYTHON = "python";
    /** Offered: Java workers. */
    String JAVA = "java";
    /** Offered: a fork per call (Linux and macOS). */
    String FORK = "fork";
    /** Offered: calls in the worker process itself. */
    String WARM = "warm";
    /** Offered: the standard sandbox (an audit hook: no network, no process, writes under the call's scratch folder only). */
    String STANDARD = "standard";
    /** Offered: the strict sandbox (no network, files held by the kernel: Linux only). */
    String STRICT = "strict";

    /**
     * A supervised set of processes of {@code spec}. Refused in words: a kind, mode or isolation the host does not offer
     * ({@code ENG-7004} for a sandbox it lacks, {@code ENG-7001} for an interpreter it lacks), no seam at all ({@code ENG-7005}).
     */
    Worker start(WorkerSpec spec) throws EngineException;

    /**
     * What this host offers, in the words above: an engine resolves {@code auto} and its defaults from it, never from a system property.
     * Empty for {@link #NONE}.
     */
    default Set<String> offers() {
        return Set.of();
    }

    /** No worker seam: every start is {@code ENG-7005} "this host starts no worker processes". */
    Workers NONE = new Workers() {
        @Override
        public Worker start(WorkerSpec spec) throws EngineException {
            throw new EngineException("ENG-7005", EngineException.Kind.UNAVAILABLE, "this host starts no worker processes: "
                    + (spec == null ? "a worker" : "worker " + spec.name()) + " cannot run here, and an engine that needs it is off on this host");
        }
    };
}

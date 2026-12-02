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

import java.time.Duration;

/**
 * How a {@link JobSpec} ended: its exit code (-1 when it could not be read), whether the time bound killed it, how long it ran, and the
 * last lines of its log (for the words a caller shows; the whole log stays in its file).
 */
public record JobResult(int exitCode, boolean timedOut, Duration took, String tail) {

    /** True when it ran to the end and said so with exit code 0. */
    public boolean ok() {
        return exitCode == 0 && !timedOut;
    }
}

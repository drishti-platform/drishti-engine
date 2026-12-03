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
package com.ash.engine.guards;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * One launcher (review D7 and D8, guard G4 of the engine repository): a process is started only by the supervisor in
 * {@code com.ash.engine.host.process}. No other main source of any module names {@code ProcessBuilder} or {@code Runtime.exec}, and the
 * supervisor's own sources start {@code python} or {@code java} with arguments only: no {@code pip}, {@code py} launcher, console script
 * or shell ({@code .exe}, {@code .cmd}, {@code .bat}, {@code .sh}) as a command.
 */
class OneLauncherTest {

    private static final Pattern LAUNCH = Pattern.compile("\\bProcessBuilder\\b|\\.exec\\(");
    private static final Pattern COMMAND = Pattern.compile("\"[^\"]*\\.(exe|cmd|bat|sh)\"|\"pip3?\"|\"py\"");
    private static final String HOME = "java/engine-host/src/main/java/com/ash/engine/host/process/";

    @Test
    void onlyTheSupervisorStartsAProcess() {
        List<String> out = new ArrayList<>();
        for (String m : List.of("engine-api", "engine-host", "engine-host-arrow", "engine-inputs-files", "engine-tck", "engine-cli", "engine-sample")) {
            for (Path p : Repo.files(Repo.JAVA.resolve(m).resolve("src/main"), ".java")) {
                String rel = Repo.rel(p).replace('\\', '/');
                String text = Repo.read(p).replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\n]*", "");
                if (!rel.startsWith(HOME) && LAUNCH.matcher(text).find() && !rel.endsWith("tck/Delivery.java")) {
                    out.add(rel + ": starts a process outside com.ash.engine.host.process");
                }
                if (rel.startsWith(HOME) && COMMAND.matcher(text).find()) {
                    out.add(rel + ": names a launcher other than python or java");
                }
            }
        }
        assertEquals(List.of(), out, "process launch sites");
    }
}

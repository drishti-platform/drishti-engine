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

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The commands the supervisor builds (design section 3, Windows: no {@code .exe} of ours): {@code python} or {@code java} with arguments
 * only; an interpreter under a {@code Scripts} folder (a virtual environment) or {@code WindowsApps} (the Store alias), or one that is
 * not Python ({@code pip}, {@code py}), is refused in words with what to set; the Python floor is one constant.
 */
class LaunchTest {

    @Test
    void aModuleRunsThroughTheBootScriptInIsolatedMode() {
        Path boot = Path.of("lib", "python", "boot.py");
        assertThat(Launch.python("python3", boot, "engine_python.worker", List.of("--engines", "a:B")))
                .containsExactly("python3", "-I", "-B", boot.toString(), "engine_python.worker", "--engines", "a:B");
        assertThat(Launch.python("python", boot, Path.of("tools", "drishti.py").toString(), List.of("feed", "run")))
                .as("a script runs as itself").containsExactly("python", "-I", "-B", Path.of("tools", "drishti.py").toString(), "feed", "run");
    }

    @Test
    void aJavaWorkerIsTheJdksJavaWithArgumentsOnly() {
        List<String> cmd = Launch.java(64L << 20, Path.of("work", "tmp"), List.of(Path.of("a"), Path.of("b")), "x.Main", List.of("--k"));
        assertThat(Path.of(cmd.get(0)).getFileName().toString()).isEqualTo("java");
        assertThat(cmd).contains("-Xmx64m", "-Djava.io.tmpdir=" + Path.of("work", "tmp"), "x.Main", "--k");
        assertThat(String.join(" ", cmd)).doesNotContain(".exe", ".cmd", ".bat");
    }

    @Test
    void interpretersThatAreNotPlainPythonAreRefusedInWords() {
        assertThat(Launch.refuse("python3", Supervisor.Os.LINUX)).isNull();
        assertThat(Launch.refuse("/usr/bin/python3.13", Supervisor.Os.LINUX)).isNull();
        assertThat(Launch.refuse("C:\\Python313\\python.exe", Supervisor.Os.WINDOWS)).isNull();
        assertThat(Launch.refuse("C:\\work\\venv\\Scripts\\python.exe", Supervisor.Os.WINDOWS)).contains("Scripts").contains("interpreter");
        assertThat(Launch.refuse("C:\\Users\\a\\AppData\\Local\\Microsoft\\WindowsApps\\python.exe", Supervisor.Os.WINDOWS))
                .contains("WindowsApps");
        assertThat(Launch.refuse("pip", Supervisor.Os.LINUX)).contains("not a Python interpreter");
        assertThat(Launch.refuse("py", Supervisor.Os.WINDOWS)).contains("not a Python interpreter");
        assertThat(Launch.refuse("", Supervisor.Os.LINUX)).isNotNull();
    }

    @Test
    void thePythonFloorIsOneConstantAndVersionsCompareAsNumbers() {
        assertThat(Supervisor.PYTHON_FLOOR).isEqualTo("3.10");
        assertThat(Launch.atLeast("3.13.1", Supervisor.PYTHON_FLOOR)).isTrue();
        assertThat(Launch.atLeast("3.10.0", Supervisor.PYTHON_FLOOR)).isTrue();
        assertThat(Launch.atLeast("3.9.18", Supervisor.PYTHON_FLOOR)).as("3.9 < 3.10, not by text").isFalse();
        assertThat(Launch.version("Python 3.13.1\n")).isEqualTo("3.13.1");
        assertThat(Launch.version("command not found")).isNull();
    }

    @Test
    void theEnvironmentIsBuiltNotInherited() {
        Map<String, String> env = Launch.environment(Supervisor.Os.WINDOWS, Path.of("w"), Path.of("w", "tmp"));
        assertThat(env).containsEntry("TEMP", Path.of("w", "tmp").toString()).containsEntry("USERPROFILE", Path.of("w").toString())
                .containsEntry("PYTHONIOENCODING", "utf-8").doesNotContainKeys("PYTHONPATH", "JAVA_TOOL_OPTIONS", "CLASSPATH");
    }
}

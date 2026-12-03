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
package com.ash.sample.engines;

import static org.assertj.core.api.Assertions.assertThat;

import com.ash.sample.fixtures.KeyedEngine;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The kit's check {@code table files} (engine API 0.1.3): booted on a host without table files, the engine starts or refuses in words. */
class KitTableFilesTest extends KitFixture {

    @TempDir
    Path out;

    @Test
    void anEngineBuiltForAnEarlierApiIsNotAskedTheQuestion() throws Exception {
        var all = run("keyed", out);
        assertThat(all).noneMatch(r -> r.check().equals("no table files is words"));
        holds(all, "lifecycle", "no worker seam is words");
    }

    @Test
    void an013EngineThatNeverTouchesTableFilesPasses() throws Exception {
        KeyedEngine.api = "0.1.3";
        holds(run("keyed", out), "lifecycle", "no table files is words");
    }

    @Test
    void an013EngineThatRefusesInWordsWhenThereAreNoTableFilesPasses() throws Exception {
        KeyedEngine.api = "0.1.3";
        KeyedEngine.tableFiles = "words";
        holds(run("keyed", out), "lifecycle", "no table files is words");
    }

    @Test
    void an013EngineThatThrowsInsteadOfRefusingFails() throws Exception {
        KeyedEngine.api = "0.1.3";
        KeyedEngine.tableFiles = "throws";
        fails(run("keyed", out), "lifecycle", "no table files is words", "without a table files the engine threw instead of refusing in words");
    }
}

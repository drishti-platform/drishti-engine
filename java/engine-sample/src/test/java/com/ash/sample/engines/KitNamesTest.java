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

/** The workbook names its row by key (specification 8.3 rule 5): N1 to N6. */
class KitNamesTest extends KitFixture {

    @TempDir
    Path out;

    @Test
    void n1TheWorkbookNamesTheTotalRowByKey() throws Exception {
        var all = run("keyed", out);
        holds(all, "explain", "workbook");
        assertThat(line(all, "explain", "workbook").words()).contains("rows found by key");
        holds(all, "descriptor", "names");
    }

    @Test
    void n2AKeyThatSaysADoesNotNameTheTotalFigure() throws Exception {
        KeyedEngine.names = "wrong-row";
        fails(run("keyed", out), "explain", "workbook", "recalculates to");
    }

    @Test
    void n3ANoKeyNameIsRefused() throws Exception {
        KeyedEngine.names = "no-key";
        fails(run("keyed", out), "explain", "workbook", "no defined name KEY_LINES_COMPONENT");
    }

    @Test
    void n4AKeyTheAnswerLacksIsRefused() throws Exception {
        KeyedEngine.names = "bad-key";
        fails(run("keyed", out), "explain", "workbook", "which the answer does not have");
    }

    @Test
    void n5ARowWithoutAFigureIsRefusedWhileAnotherHasOne() throws Exception {
        KeyedEngine.names = "null-row";
        fails(run("keyed", out), "explain", "workbook", "has no figure");
    }

    @Test
    void n6TwoPairsThatGiveOneNameAreRefused() throws Exception {
        KeyedEngine.clash = "  a-b:\n    title: A-B\n    about: x\n    shape: row\n    columns:\n"
                + "      - { name: C, type: number, nullable: false, label: C, measure: true }\n"
                + "  a:\n    title: A\n    about: x\n    shape: row\n    columns:\n"
                + "      - { name: B_C, type: number, nullable: false, label: B_C, measure: true }";
        fails(run("keyed", out), "descriptor", "names", "OUT_A_B_C is the name of");
    }
}

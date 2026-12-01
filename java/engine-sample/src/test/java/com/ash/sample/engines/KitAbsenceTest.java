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

import com.ash.sample.fixtures.KeyedEngine;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** An output declares the inputs it reads when given (specification 6.2.2 optional, 12.4 absence): A1 to A6. */
class KitAbsenceTest extends KitFixture {

    @TempDir
    Path out;

    @Test
    void a1ADeclaredOptionalInputIsProvenByACase() throws Exception {
        var all = run("keyed", out);
        holds(all, "laws", "absence");
        holds(all, "gates", "coverage");
    }

    @Test
    void a2AnInputTheOutputDoesNotDeclareMustLeaveItUnchanged() throws Exception {
        KeyedEngine.optional = "";
        fails(run("keyed", out), "laws", "absence", "extras removed", "declares it");
    }

    @Test
    void a3AnOptionalOutputMustBeAnsweredWithoutTheInput() throws Exception {
        KeyedEngine.behaviour = "refuse-without";
        fails(run("keyed", out), "laws", "absence", "is not answered without it");
    }

    @Test
    void a4TheAnswerWithoutAnOptionalInputSaysSo() throws Exception {
        KeyedEngine.behaviour = "no-note";
        fails(run("keyed", out), "laws", "absence", "does not say so");
    }

    @Test
    void a5ADeclarationNoCaseShowsChangingTheOutputFailsTheCoverageGate() throws Exception {
        var all = run("keyed-zero", out);
        holds(all, "laws", "absence");
        fails(all, "gates", "coverage", "no case shows extras changing lines");
    }

    @Test
    void a6AnOptionalInputNoOutputNamesFails() throws Exception {
        KeyedEngine.spare = "  spare:\n    contract: sample/spare@1\n    about: Read by nothing.\n    required: false\n    mode: request\n    key: [ ID ]\n    columns: [ ID ]";
        fails(run("keyed", out), "descriptor", "optional inputs", "spare is not required and no output declares it");
    }
}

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
package com.ash.sample.fixtures;

import com.ash.engine.Control;
import com.ash.engine.Descriptors;
import com.ash.engine.EngineBase;
import com.ash.engine.Inputs;
import com.ash.engine.Session;
import com.ash.engine.Snapshot;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/**
 * A fixture of the kit's own tests: components by key (A, B, a row without a figure, TOTAL last) and one optional input, extras, that
 * adds to TOTAL. The test sets the faults before a run; the descriptor is the fixture file with the markers filled in.
 */
public final class KeyedEngine extends EngineBase {

    private static final String DECLARED = "    optional: [ extras ]";

    /** The descriptor's variants: what goes in place of each marker of fixtures/keyed.engine.yaml. */
    public static volatile String optional = DECLARED;
    public static volatile String spare = "";
    public static volatile String clash = "";
    /** normal, refuse-without (not answered without extras), no-note (answered without extras and says nothing). */
    public static volatile String behaviour = "normal";
    /** ok, wrong-row, no-key, bad-key, null-row: what the workbook says about its named row. */
    public static volatile String names = "ok";

    /** Back to the sound engine. */
    public static void reset() {
        optional = DECLARED;
        spare = "";
        clash = "";
        behaviour = "normal";
        names = "ok";
    }

    public KeyedEngine() {
        super(Descriptors.parse(yaml()));
    }

    private static String yaml() {
        try (InputStream in = KeyedEngine.class.getResourceAsStream("/fixtures/keyed.engine.yaml")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("#OPTIONAL#", optional).replace("#SPARE#", spare)
                    .replace("#CLASH#", clash);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public Session session(Snapshot snapshot, Inputs inputs, Control control) {
        return new KeyedSession(context(), meter(), descriptor(), snapshot, inputs);
    }
}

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

import com.ash.engine.tck.KitRun;
import com.ash.engine.tck.Result;
import com.ash.sample.fixtures.KeyedEngine;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

/** The shared run of the kit on the fixture engine {@link KeyedEngine}. */
abstract class KitFixture {

    @BeforeEach
    @AfterEach
    void sound() {
        KeyedEngine.reset();
    }

    /** The kit's lines for the fixture, with the cases of {@code cases} (a folder of src/test/resources/tck/cases). */
    static List<Result> run(String cases, Path out) throws Exception {
        Path dir = Path.of(KitFixture.class.getResource("/tck/cases/" + cases).toURI());
        Files.createDirectories(out);
        return KitRun.type(KeyedEngine.class, new KitRun.Settings(dir, out, null, null)).results();
    }

    static Result line(List<Result> all, String group, String check) {
        return all.stream().filter(r -> r.group().equals(group) && r.check().equals(check)).findFirst()
                .orElseThrow(() -> new AssertionError("no line " + group + " / " + check + " in " + all.stream().map(r -> r.group() + "/" + r.check()).toList()));
    }

    static void fails(List<Result> all, String group, String check, String... words) {
        Result r = line(all, group, check);
        assertThat(r.ok()).as(group + "/" + check + ": " + r.words()).isFalse();
        for (String w : words) {
            assertThat(r.words()).contains(w);
        }
    }

    static void holds(List<Result> all, String group, String check) {
        Result r = line(all, group, check);
        assertThat(r.ok()).as(group + "/" + check + ": " + r.words()).isTrue();
    }
}

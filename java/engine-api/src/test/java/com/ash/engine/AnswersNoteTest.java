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

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The note of an answer given without an optional input (specification 8.2 rule 5). */
class AnswersNoteTest {

    private static final String YAML = """
            engine: 1
            id: calc
            version: 1.0.0
            title: A calculator
            about: Adds.
            publisher: { id: org.example, name: Example }
            product: example-lab
            api: "0.1.1"
            inputs:
              base: { contract: x/base@1, about: b, key: [ ID ], columns: [ ID, V ] }
              extra: { contract: x/extra@1, about: e, required: false, key: [ ID ], columns: [ ID, V ] }
            outputs:
              sum:
                title: Sum
                about: s
                optional: [ extra ]
                shape: row
                columns:
                  - { name: SUM, type: number, nullable: false, label: Sum, measure: true }
              plain:
                title: Plain
                about: p
                shape: row
                columns:
                  - { name: SUM, type: number, nullable: false, label: Sum, measure: true }
            capabilities: [ explain, workbook ]
            """;

    @Test
    void theNoteIsExactAndSorted() {
        assertThat(Answers.withoutNote("fx-spot", List.of("zeta", "alpha"))).isEqualTo("answered without fx-spot: alpha, zeta");
    }

    @Test
    void onlyOutputsThatDeclareTheInputAreNamed() {
        Descriptor d = Descriptors.parse(YAML);
        assertThat(d.output("sum").optional()).containsExactly("extra");
        assertThat(Descriptors.problems(d)).isEmpty();
        Answer a = new Answer(Status.COMPLETE, List.of(Tables.of(d.schema("sum")).row(1.0).build(), Tables.of(d.schema("plain")).row(2.0).build()),
                List.of(), new Stamp("calc", "1.0.0", "", "", new java.util.TreeMap<>(), "", 0), List.of());
        assertThat(Answers.withoutOptional(a, d, List.of("extra")).notes()).containsExactly("answered without extra: sum");
    }

    @Test
    void noNoteWhenNothingIsAbsent() {
        Descriptor d = Descriptors.parse(YAML);
        Answer a = new Answer(Status.COMPLETE, List.of(Tables.of(d.schema("sum")).row(1.0).build()), List.of(),
                new Stamp("calc", "1.0.0", "", "", new java.util.TreeMap<>(), "", 0), List.of());
        assertThat(Answers.withoutOptional(a, d, List.of())).isSameAs(a);
    }
}

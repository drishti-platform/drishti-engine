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

import org.junit.jupiter.api.Test;

/** The one home of the workbook's defined names (specification 8.3 rule 5). */
class CellNamesTest {

    @Test
    void namesAreUpperCaseWithUnderscores() {
        assertThat(Cell.outName("frtb-sa", "CHARGE")).isEqualTo("OUT_FRTB_SA_CHARGE");
        assertThat(Cell.keyName("frtb-sa", "COMPONENT")).isEqualTo("KEY_FRTB_SA_COMPONENT");
    }

    @Test
    void aKeyValueIsTheTextAKeyCellHolds() {
        assertThat(Cell.keyText(2.0)).isEqualTo("2");
        assertThat(Cell.keyText("*")).isEqualTo("*");
        assertThat(Cell.keyText(2.5)).isEqualTo("2.5");
        assertThat(Cell.keyText(7L)).isEqualTo("7");
        assertThat(Cell.keyText(null)).isNull();
    }
}

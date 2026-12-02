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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ash.engine.ColumnSchema.Carrier;
import java.nio.DoubleBuffer;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@link Table#columns()} and {@link Table#inPlace()} (API 0.1.2): the default view of a heap table reads what the arrays hold. */
class TableColumnsTest {

    private static Table table() {
        TableSchema s = new TableSchema("t", List.of(ColumnSchema.of("id", "string", true), ColumnSchema.of("n", "integer", true),
                ColumnSchema.of("x", "number", true), ColumnSchema.of("ok", "boolean", true), ColumnSchema.of("l", "list", true)),
                List.of(), List.of());
        return Tables.of(s).columns(Map.of(
                "id", new String[] {"a", null, "c"},
                "n", new Long[] {1L, null, 3L},
                "x", new Double[] {1.5, 2.5, null},
                "ok", new Boolean[] {true, false, null},
                "l", new double[][] {{1, 2}, null, {}})).build();
    }

    @Test
    void readsTheSameCellsAsTheArrays() {
        Table t = table();
        Columns c = t.columns();
        assertThat(t.inPlace()).isFalse();
        assertThat(c.rows()).isEqualTo(3);
        assertThat(c.names()).containsExactly("id", "n", "x", "ok", "l");
        assertThat(c.lease()).isSameAs(Lease.FOREVER);
        assertThat(c.carrier("x")).isEqualTo(Carrier.NUMBER);
        for (int r = 0; r < 3; r++) {
            assertThat(c.isNull("id", r)).isEqualTo(t.isNull("id", r));
            assertThat(c.text("id", r)).isEqualTo(t.texts("id")[r]);
            assertThat(Double.doubleToRawLongBits(c.numbers("x").get(r))).isEqualTo(Double.doubleToRawLongBits(t.numbers("x")[r]));
            assertThat(c.integers("n").get(r)).isEqualTo(t.integers("n")[r]);
            assertThat(c.flag("ok", r)).isEqualTo(!t.isNull("ok", r) && t.flags("ok")[r]);
        }
        assertThat(c.isNull("x", 2)).isTrue();
        assertThat(c.numbers("x").isReadOnly()).isTrue();
        assertThat(c.integers("n").isReadOnly()).isTrue();
    }

    @Test
    void listsAreReadOnlyBuffersOfTheRowsLength() {
        Columns c = table().columns();
        DoubleBuffer a = c.list("l", 0);
        assertThat(a.isReadOnly()).isTrue();
        assertThat(a.remaining()).isEqualTo(2);
        assertThat(a.get(1)).isEqualTo(2.0);
        assertThat(c.list("l", 1)).isNull();
        assertThat(c.list("l", 2).remaining()).isZero();
    }

    @Test
    void aWrongCarrierOrAnAbsentColumnNamesBoth() {
        Columns c = table().columns();
        assertThatThrownBy(() -> c.numbers("id")).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("t.id").hasMessageContaining("number");
        assertThatThrownBy(() -> c.list("x", 0)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("t.x");
        assertThatThrownBy(() -> c.text("nope", 0)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("t has no column nope");
        assertThatThrownBy(() -> c.isNull("nope", 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theDefaultColumnsHaveNoListsUnlessOverridden() {
        Columns bare = new Columns() {
            public int rows() { return 0; }
            public List<String> names() { return List.of(); }
            public Carrier carrier(String column) { return null; }
            public Lease lease() { return Lease.FOREVER; }
            public DoubleBuffer numbers(String column) { return null; }
            public java.nio.LongBuffer integers(String column) { return null; }
            public String text(String column, int row) { return null; }
            public boolean flag(String column, int row) { return false; }
            public boolean isNull(String column, int row) { return false; }
        };
        assertThatThrownBy(() -> bare.list("l", 0)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not a list column");
    }
}

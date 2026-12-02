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

import com.ash.engine.ColumnSchema.Carrier;
import java.nio.DoubleBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** {@link Table#columns()} of a table held in arrays: read-only buffers over the arrays, one per column, taken once and kept. */
final class ArrayColumns implements Columns {

    private final Table table;
    private final List<String> names;
    private final Map<String, Object> held = new HashMap<>();

    ArrayColumns(Table table) {
        this.table = table;
        List<String> n = new ArrayList<>();
        for (ColumnSchema c : table.schema().columns()) {
            n.add(c.name());
        }
        this.names = List.copyOf(n);
    }

    @Override public int rows() { return table.rows(); }
    @Override public List<String> names() { return names; }
    @Override public Lease lease() { return Lease.FOREVER; }

    @Override public Carrier carrier(String column) {
        return column(column).carrier();
    }

    @Override public DoubleBuffer numbers(String column) {
        check(column, Carrier.NUMBER);
        return ((DoubleBuffer) held(column, () -> DoubleBuffer.wrap(table.numbers(column)).asReadOnlyBuffer())).duplicate();
    }

    @Override public LongBuffer integers(String column) {
        check(column, Carrier.INTEGER);
        return ((LongBuffer) held(column, () -> LongBuffer.wrap(table.integers(column)).asReadOnlyBuffer())).duplicate();
    }

    @Override public String text(String column, int row) {
        check(column, Carrier.TEXT);
        return ((String[]) held(column, () -> table.texts(column)))[row];
    }

    @Override public boolean flag(String column, int row) {
        check(column, Carrier.FLAG);
        return !isNull(column, row) && ((boolean[]) held(column, () -> table.flags(column)))[row];
    }

    @Override public DoubleBuffer list(String column, int row) {
        check(column, Carrier.LIST);
        double[] v = ((double[][]) held(column, () -> table.lists(column)))[row];
        return v == null ? null : DoubleBuffer.wrap(v).asReadOnlyBuffer();
    }

    @Override public boolean isNull(String column, int row) {
        column(column);
        return table.isNull(column, row);
    }

    private ColumnSchema column(String column) {
        ColumnSchema c = table.schema().column(column);
        if (c == null) {
            throw new IllegalArgumentException(table.schema().name() + " has no column " + column);
        }
        return c;
    }

    private void check(String column, Carrier want) {
        ColumnSchema c = column(column);
        if (c.carrier() != want) {
            throw new IllegalArgumentException(table.schema().name() + "." + column + " is of type " + c.type() + ", not read as "
                    + want.name().toLowerCase());
        }
    }

    private synchronized Object held(String column, java.util.function.Supplier<Object> make) {
        return held.computeIfAbsent(column, k -> make.get());
    }
}

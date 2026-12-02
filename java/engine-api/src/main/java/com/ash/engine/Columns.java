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
import java.nio.ByteBuffer;
import java.nio.DoubleBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.List;

/**
 * A piece of a table's scalar columns, read in place (specification 18.3; API 0.1.1): row {@code i} is the input's row {@code i} in
 * {@link InputTable#scan} order, the rows the session may see. Backed by the host's memory (its column arrays today, a mapped or Arrow
 * buffer later), never copied for the engine; read-only, and valid while its {@link #lease()} is open (a read after it refuses with
 * {@code ENG-5024}, never a crash). A column the caller may not see is absent from {@link #names()}.
 *
 * <p>Each column is held in its carrier ({@link ColumnSchema.Carrier}): numbers as a {@link DoubleBuffer} (a null cell reads NaN), integers
 * as a {@link LongBuffer} (a null cell reads 0), flags and texts a cell at a time. Ask {@link #isNull} for nulls. Reading a column through
 * another carrier's accessor, or a column that is absent, is an {@link IllegalArgumentException} that names both.
 */
public interface Columns {

    /** The rows. */
    int rows();

    /** The columns held, in the order asked. */
    List<String> names();

    /** The carrier column {@code column} is held in. */
    Carrier carrier(String column);

    /** The lease the columns are read under. */
    Lease lease();

    /** A {@link Carrier#NUMBER} column: {@link #rows()} values, read-only. */
    DoubleBuffer numbers(String column);

    /** An {@link Carrier#INTEGER} column: {@link #rows()} values, read-only. */
    LongBuffer integers(String column);

    /** A {@link Carrier#TEXT} cell; null when the cell is null. */
    String text(String column, int row);

    /** A {@link Carrier#FLAG} cell; false when the cell is null. */
    boolean flag(String column, int row);

    /**
     * API 0.1.2: a {@link Carrier#LIST} cell: the row's doubles, read-only, null when the cell is null. Another carrier's column is an
     * {@link IllegalArgumentException}.
     */
    default DoubleBuffer list(String column, int row) {
        throw new IllegalArgumentException(column + " is not a list column");
    }

    /** True when the cell holds no value. */
    boolean isNull(String column, int row);

    /**
     * A {@link Carrier#TEXT} column held dictionary-coded: one code a row into {@link #dictionary}, -1 for null; null when the column is not
     * held so (then read {@link #text}). Equal codes are equal texts.
     */
    default IntBuffer codes(String column) {
        return null;
    }

    /** The texts {@link #codes} index; null when the column is not dictionary-coded. */
    default List<String> dictionary(String column) {
        return null;
    }

    /**
     * The column's validity bitmap as Arrow lays it out (bit {@code i % 8} of byte {@code i / 8} set: row {@code i} holds a value); null
     * when the host does not hold one (then ask {@link #isNull}).
     */
    default ByteBuffer validity(String column) {
        return null;
    }
}

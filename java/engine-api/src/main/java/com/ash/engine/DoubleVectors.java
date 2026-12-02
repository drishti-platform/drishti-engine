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

import java.nio.DoubleBuffer;

/**
 * Fixed-width double rows, row-major, read-only (specification 18.3): a position's scenario P&L, a node's aggregate. Row {@code i} is the
 * input's row {@code i} in scan order. Backed by the host's memory (a heap chunk or a mapped file), never copied for the engine.
 */
public interface DoubleVectors {

    /** The rows. */
    int rows();

    /** Every row's length. */
    int width();

    /**
     * Row {@code i}'s own length (API 0.1.1): {@link #width()} for a full row, less for a shorter one (the values past it read as zero), -1
     * for a row that has no vector. A host that holds rows of one length keeps this default.
     */
    default int length(int i) {
        return width();
    }

    /** The lease the rows are read under. */
    Lease lease();

    /** Row {@code i}, a read-only slice of {@link #width()} values. */
    DoubleBuffer row(int i);

    /** Value {@code j} of row {@code i}. */
    double value(int i, int j);

    /**
     * Adds the rows of {@code rows} into {@code acc} (length at least {@link #width()}), each value widened to double, the rows in ascending
     * ordinal order: the reduction order of specification 19.4 inside one block.
     */
    default void addInto(double[] acc, RowSet rows) {
        int w = width();
        rows.forEachRun((from, to) -> {
            for (int i = from; i < to; i++) {
                DoubleBuffer r = row(i);
                for (int j = 0; j < w; j++) {
                    acc[j] += r.get(j);
                }
            }
        });
    }
}

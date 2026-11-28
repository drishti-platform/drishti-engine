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

import java.nio.ByteBuffer;

/** Writes the parts of one image, each once, in any order ({@link Kept#build}). The host seals the image when the builder returns. */
public interface ImageWriter {

    /** A part of {@code rows} float32 rows of {@code width} values; {@code rows} fills row {@code i} into the buffer it is handed. */
    void floats(String part, int rows, int width, FloatRows source) throws EngineException;

    /** A part of {@code rows} float64 rows of {@code width} values. */
    void doubles(String part, int rows, int width, DoubleRows source) throws EngineException;

    /** A part of bytes (a skeleton: ids, columns, nodes), copied from {@code data}'s position to its limit. */
    void bytes(String part, ByteBuffer data) throws EngineException;

    /** Fills float32 row {@code i} into {@code into} (its length is the width). */
    @FunctionalInterface
    interface FloatRows {
        void row(int i, float[] into) throws EngineException;
    }

    /** Fills float64 row {@code i} into {@code into}. */
    @FunctionalInterface
    interface DoubleRows {
        void row(int i, double[] into) throws EngineException;
    }
}

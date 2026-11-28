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
import java.util.Set;

/**
 * A sealed, read-only image ({@link Kept}): named parts of float32 rows, float64 rows and small byte blocks, each read in place
 * (little-endian, laid out as Arrow lays out buffers: every part starts on a 64-byte boundary). A part read after the image's lease
 * ended refuses ({@code ENG-5024}), never crashes.
 */
public interface Image {

    /** The name the engine gave it. */
    String name();

    /** The lease its parts are read under. */
    Lease lease();

    /** The parts' names. */
    Set<String> parts();

    /** A part of float32 rows; IllegalArgumentException when the part is not one. */
    FloatVectors floats(String part);

    /** A part of float64 rows; IllegalArgumentException when the part is not one. */
    DoubleVectors doubles(String part);

    /** A part of bytes, read-only, little-endian, positioned at 0; IllegalArgumentException when the part is not one. */
    ByteBuffer bytes(String part);

    /** The bytes the image takes (its file, or its heap). */
    long bytes();
}

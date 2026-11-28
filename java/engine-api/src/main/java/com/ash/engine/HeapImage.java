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
import java.nio.ByteOrder;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** An image on the heap ({@link Kept#NONE}): the parts as written, read through the same views; never kept by anyone. */
final class HeapImage implements Image {

    private final String name;
    private final Map<String, Object> parts;
    private final Map<String, Integer> widths;
    private final long bytes;

    private HeapImage(String name, Map<String, Object> parts, Map<String, Integer> widths, long bytes) {
        this.name = name;
        this.parts = parts;
        this.widths = widths;
        this.bytes = bytes;
    }

    static Image of(String name, Kept.ImageBuilder builder) throws EngineException {
        Map<String, Object> parts = new LinkedHashMap<>();
        Map<String, Integer> widths = new LinkedHashMap<>();
        long[] bytes = {0};
        builder.write(new ImageWriter() {
            @Override
            public void floats(String part, int rows, int width, FloatRows source) throws EngineException {
                FloatBuffer b = FloatBuffer.allocate(Math.multiplyExact(rows, width));
                float[] row = new float[width];
                for (int i = 0; i < rows; i++) {
                    source.row(i, row);
                    b.put(row);
                }
                put(part, b.flip(), width, 4L * rows * width);
            }

            @Override
            public void doubles(String part, int rows, int width, DoubleRows source) throws EngineException {
                DoubleBuffer b = DoubleBuffer.allocate(Math.multiplyExact(rows, width));
                double[] row = new double[width];
                for (int i = 0; i < rows; i++) {
                    source.row(i, row);
                    b.put(row);
                }
                put(part, b.flip(), width, 8L * rows * width);
            }

            @Override
            public void bytes(String part, ByteBuffer data) {
                ByteBuffer b = ByteBuffer.allocate(data.remaining()).order(ByteOrder.LITTLE_ENDIAN);
                b.put(data.duplicate()).flip();
                put(part, b, 0, b.remaining());
            }

            private void put(String part, Object buffer, int width, long n) {
                if (parts.putIfAbsent(part, buffer) != null) {
                    throw new IllegalArgumentException("the image " + name + " has a part " + part + " already");
                }
                widths.put(part, width);
                bytes[0] += n;
            }
        });
        return new HeapImage(name, Map.copyOf(parts), Map.copyOf(widths), bytes[0]);
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public Lease lease() {
        return Lease.FOREVER;
    }

    @Override
    public Set<String> parts() {
        return parts.keySet();
    }

    @Override
    public FloatVectors floats(String part) {
        if (!(parts.get(part) instanceof FloatBuffer b)) {
            throw new IllegalArgumentException(name + " has no float32 part " + part);
        }
        return VectorViews.floats(b, widths.get(part), Lease.FOREVER);
    }

    @Override
    public DoubleVectors doubles(String part) {
        if (!(parts.get(part) instanceof DoubleBuffer b)) {
            throw new IllegalArgumentException(name + " has no float64 part " + part);
        }
        return VectorViews.doubles(b, widths.get(part), Lease.FOREVER);
    }

    @Override
    public ByteBuffer bytes(String part) {
        if (!(parts.get(part) instanceof ByteBuffer b)) {
            throw new IllegalArgumentException(name + " has no byte part " + part);
        }
        return b.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);
    }

    @Override
    public long bytes() {
        return bytes;
    }
}

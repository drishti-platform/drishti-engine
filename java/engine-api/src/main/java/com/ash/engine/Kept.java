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

import java.util.Optional;

/**
 * Kept images (specification 18 rule 8): what an engine builds from its inputs and reads many times (a book's rows and aggregates) lives
 * once, in memory the host owns: a file the host writes, maps and leases. The engine names an image ({@code book|HS-509|250|USD}); the
 * host keys it by the engine, its version, descriptor and options, the session's snapshot and the stamps of its inputs, the visibility,
 * and the name, so an engine never reaches another key and never sees a path. An image found after a restart, an eviction or on another
 * node with the same storage is mapped, not built again.
 *
 * <p>Read in place under the session's lease; the host releases an image when no session leases it and its key is no longer current.
 */
public interface Kept {

    /** A host that keeps no images: nothing is found, and each build is an image of its own on the heap, released with the session. */
    Kept NONE = new Kept() {
        @Override
        public Optional<Image> find(Session session, String name) {
            return Optional.empty();
        }

        @Override
        public Image build(Session session, String name, ImageBuilder builder) throws EngineException {
            return HeapImage.of(name, builder);
        }
    };

    /** The image kept under {@code name} for the session's snapshot, input stamps and visibility, or empty. */
    Optional<Image> find(Session session, String name) throws EngineException;

    /**
     * The image under {@code name}: found, or built once by {@code builder} (one builder per key on the server; other callers wait for
     * it), sealed and returned. The builder writes through the {@link ImageWriter} only.
     */
    Image build(Session session, String name, ImageBuilder builder) throws EngineException;

    /** Writes an image's parts. */
    @FunctionalInterface
    interface ImageBuilder {
        void write(ImageWriter writer) throws EngineException;
    }
}

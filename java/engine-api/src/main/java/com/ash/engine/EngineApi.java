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

/** The version of the engine API this artifact is: what a descriptor's {@code api} names when an engine is compiled against it. */
public final class EngineApi {

    /**
     * The artefact's version without {@code -SNAPSHOT}: the engine API version is the version of this artefact (read from
     * {@code META-INF/drishti-engine/engine-api.properties}, filled at build time). {@code major.minor}, or {@code major.minor.patch} below
     * 1.0, where the minor counts as the major and the patch as the minor (section 17.5). 0.1.3 adds {@link TableFiles} ({@link EngineContext#tableFiles()}) and {@link Worker.Progress}. 0.1.2 adds {@link Table#columns()}, {@link Table#inPlace()} and {@link Columns#list} (answer tables a host reads in place). 0.1.1 adds {@code EngineBase}, {@code Health}'s
     * roll-up, {@link Columns}, {@code length} and the views of {@link VectorViews}, the worker seam ({@link EngineContext#workers()},
     * {@link Workers}, {@link Worker}, {@link WorkerSpec}) and {@link Session#trim} to 0.1; the kit proves from
     * {@code META-INF/drishti-engine/api-since.txt} that a descriptor's {@code api} is not lower than what its classes use. 0.2 removes
     * {@link Batch} and {@link VectorSink}.
     */
    public static final String VERSION = read();

    /** The descriptor format this API reads ({@code engine: 1}). */
    public static final int FORMAT = 1;

    private EngineApi() {
    }

    private static String read() {
        try (java.io.InputStream in = EngineApi.class.getResourceAsStream("/META-INF/drishti-engine/engine-api.properties")) {
            java.util.Properties p = new java.util.Properties();
            p.load(in);
            return p.getProperty("version").trim().split("-", 2)[0];
        } catch (java.io.IOException | RuntimeException e) {
            throw new IllegalStateException("the engine API version is not in the engine-api artefact: " + e, e);
        }
    }
}

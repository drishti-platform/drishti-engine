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
package com.ash.engine.tck;

import com.ash.engine.ColumnSchema;
import com.ash.engine.Control;
import com.ash.engine.EngineException;
import com.ash.engine.InputTable;
import com.ash.engine.MemoryBudget;
import com.ash.engine.Table;
import com.ash.engine.TableFiles;
import com.ash.engine.TableSchema;
import com.ash.engine.host.arrow.ArrowTableFiles;
import java.nio.file.Path;
import java.util.List;

/**
 * The kit's table files (API 0.1.3): {@link ArrowTableFiles} over one capped Arrow parent the kit's host shares (256 MB), made on the first
 * call so that a run that never asks for table files loads no Arrow class. A JVM that cannot start Arrow's memory (java.nio not opened to
 * it) answers {@code ENG-7006} in words that say how, never a {@link LinkageError} into the engine.
 */
final class KitTableFiles implements TableFiles {

    /** The parent's cap: the most the kit's table files hold at once, across every instance of one kit host. */
    static final long CAP = 256L << 20;

    /** The shared parent; made once. */
    static final class Parent {
        private ArrowTableFiles.Root root;
        private EngineException failed;

        synchronized ArrowTableFiles.Allocators get() throws EngineException {
            if (root == null && failed == null) {
                try {
                    root = new ArrowTableFiles.Root(CAP);
                } catch (Throwable t) {                                 // Arrow's memory module refuses to start without java.nio opened to it
                    failed = new EngineException("ENG-7006", EngineException.Kind.UNAVAILABLE, "the kit's host could not start Arrow's memory ("
                            + t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ": " + t.getMessage())
                            + "): run the kit's JVM with --add-opens java.base/java.nio=ALL-UNNAMED (the kit's own JAR carries it); an engine "
                            + "that needs table files is off on this host");
                }
            }
            if (failed != null) {
                throw failed;
            }
            return root;
        }
    }

    private final Parent parent;
    private final MemoryBudget budget;
    private final Path work;
    private final String id;
    private volatile ArrowTableFiles files;

    KitTableFiles(Parent parent, MemoryBudget budget, Path work, String id) {
        this.parent = parent;
        this.budget = budget;
        this.work = work;
        this.id = id;
    }

    private ArrowTableFiles files() throws EngineException {
        ArrowTableFiles f = files;
        if (f == null) {
            f = files = new ArrowTableFiles(budget, work, id, parent.get());
        }
        return f;
    }

    @Override
    public Written write(InputTable table, List<ColumnSchema> columns, Path file, long maxRows, Control control) throws EngineException {
        return files().write(table, columns, file, maxRows, control);
    }

    @Override
    public Table read(Path file, TableSchema schema, long maxRows, Control control) throws EngineException {
        return files().read(file, schema, maxRows, control);
    }
}

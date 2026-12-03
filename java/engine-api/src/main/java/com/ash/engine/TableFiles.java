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

import java.nio.file.Path;
import java.util.List;

/**
 * API 0.1.3. The host's table files: a table as one Arrow IPC stream file, written and read by the host with the official Arrow library
 * and its own memory. An engine never links an Arrow class. A host without them answers {@link #NONE}.
 *
 * <p>Format (specification 5.4): Arrow IPC <em>stream</em>, little-endian, uncompressed, one record batch of at most 65,536 rows; TEXT is
 * utf8, INTEGER int64, NUMBER float64, FLAG bool, every field nullable; LIST is refused in words. {@code file} lies under
 * {@link EngineContext#workDir()}, the only place an engine may write; it is the engine's to delete.
 */
public interface TableFiles {

    /**
     * Writes {@code columns} of {@code table} (rows in scan order, what the session may see) to {@code file}. More than {@code maxRows} rows
     * is refused ({@code Kind.LIMIT}), the partial file removed; {@code control.check()} runs per batch.
     */
    Written write(InputTable table, List<ColumnSchema> columns, Path file, long maxRows, Control control) throws EngineException;

    /**
     * Reads {@code file} (untrusted: a worker wrote it) as a table of {@code schema}; the cells are the host's memory, read in place
     * ({@link Table#inPlace()}). A bad file, a column missing or of another type, or more than {@code maxRows} rows is an
     * {@link EngineException}, never a runtime exception.
     */
    Table read(Path file, TableSchema schema, long maxRows, Control control) throws EngineException;

    /** What {@link #write} wrote. */
    record Written(long rows, long bytes) {
    }

    /** No table files: every call is {@code ENG-7006} "this host writes no table files". */
    TableFiles NONE = new TableFiles() {
        @Override
        public Written write(InputTable table, List<ColumnSchema> columns, Path file, long maxRows, Control control) throws EngineException {
            throw unavailable();
        }

        @Override
        public Table read(Path file, TableSchema schema, long maxRows, Control control) throws EngineException {
            throw unavailable();
        }

        private EngineException unavailable() {
            return new EngineException("ENG-7006", EngineException.Kind.UNAVAILABLE, "this host writes no table files: an engine that needs "
                    + "them is off on this host");
        }
    };
}

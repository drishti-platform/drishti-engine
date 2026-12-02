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
package com.ash.sample.engines;

import com.ash.engine.Answer;
import com.ash.engine.Assembling;
import com.ash.engine.ColumnSchema;
import com.ash.engine.Control;
import com.ash.engine.EngineBase;
import com.ash.engine.EngineContext;
import com.ash.engine.EngineException;
import com.ash.engine.EngineException.Kind;
import com.ash.engine.InputTable;
import com.ash.engine.Inputs;
import com.ash.engine.MemoryBudget;
import com.ash.engine.Partial;
import com.ash.engine.Request;
import com.ash.engine.Session;
import com.ash.engine.Snapshot;
import com.ash.engine.Stamp;
import com.ash.engine.Status;
import com.ash.engine.Table;
import com.ash.engine.TableSchema;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The weighted mean of a value by group (the specification's worked example, section 16). It shows the whole contract on a small
 * figure: a session over a snapshot, a fixed order of summation, the missing table as an answer, the visibility refused when absent,
 * changes applied atomically, partials and their assembly, a what-if table over the input, an interim answer, explanations whose
 * formulas recompute, and a formula workbook.
 */
public final class WmeanEngine extends EngineBase implements Assembling {

    static final String ID = "wmean";
    static final String INPUT = "observations";
    static final String OUTPUT = "mean-by-group";
    static final List<String> COLUMNS = List.of("ID", "GROUP", "VALUE", "WEIGHT");

    /** The observation columns as a view asks them, each in its carrier. */
    static final List<ColumnSchema> VIEW = List.of(ColumnSchema.of("ID", "string", true), ColumnSchema.of("GROUP", "string", true),
            ColumnSchema.of("VALUE", "number", true), ColumnSchema.of("WEIGHT", "number", true));

    private volatile TableSchema schema;

    public WmeanEngine() {
        super(ID);
    }

    @Override
    protected void onInit(EngineContext context) {
        this.schema = descriptor().schema(OUTPUT);
    }

    @Override
    public Session session(Snapshot snapshot, Inputs inputs, Control control) throws EngineException {
        InputTable t = inputs.table(INPUT);
        if (!t.present()) {
            return new WmeanSession(context(), meter(), schema, snapshot, null, List.of(), null);
        }
        List<String> lacking = COLUMNS.stream().filter(c -> !t.columns().contains(c)).toList();
        if (!lacking.isEmpty()) {
            return new WmeanSession(context(), meter(), schema, snapshot, null, lacking, null);
        }
        MemoryBudget.Reservation hold = context().memory().reserve(65_536 + 40L * Math.max(t.rows(), 0), INPUT);
        try {
            Observations.Builder rows = new Observations.Builder();
            control.check();
            rows.add(t.columns(VIEW));                                  // the columns read in place (API 0.1.1), the rows kept are copied
            control.check();
            return new WmeanSession(context(), meter(), schema, snapshot, rows.build(), List.of(), hold);
        } catch (EngineException | RuntimeException e) {
            hold.close();
            throw e;
        }
    }

    @Override
    public Answer assemble(Request request, List<Partial> partials, Control control) throws EngineException {
        if (partials.isEmpty()) {
            throw new EngineException("ENG-5021", Kind.REFUSED, "no partials to assemble");
        }
        Stamp first = partials.get(0).stamp();
        List<Table> tables = new ArrayList<>();
        for (Partial p : partials) {
            Stamp s = p.stamp();
            if (!Objects.equals(s.version(), first.version()) || !Objects.equals(s.options(), first.options())
                    || !Objects.equals(s.request(), first.request()) || s.seed() != first.seed()) {
                throw new EngineException("ENG-5021", Kind.REFUSED, "partials of another version, options, request or seed cannot be assembled together");
            }
            tables.addAll(p.aggregates());
        }
        control.check();
        Table out = Sums.merge(tables).table(schema);
        return new Answer(Status.COMPLETE, List.of(out), List.of(), first, List.of());
    }
}

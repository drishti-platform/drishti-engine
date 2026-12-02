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

import com.ash.engine.Control;
import com.ash.engine.EngineBase;
import com.ash.engine.Inputs;
import com.ash.engine.Session;
import com.ash.engine.Snapshot;

/**
 * Totals by group over an input read as the caller ({@code mode: request}): the query side of the model on a small figure. When the
 * host offers a grouped scan the source groups and sums; otherwise the engine scans and sums in ID order. Option
 * {@code force-fixed-order} never uses the grouped scan, so AMOUNT is the same bits wherever it runs (specification 8.1 rule 6).
 */
public final class GroupTotalsEngine extends EngineBase {

    static final String ID = "group-totals";

    public GroupTotalsEngine() {
        super(ID);
    }

    @Override
    public Session session(Snapshot snapshot, Inputs inputs, Control control) {
        return new GroupTotalsSession(context(), meter(), descriptor().schema("totals"), snapshot, inputs, context().options().flag("force-fixed-order"));
    }
}

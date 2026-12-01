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
package com.ash.sample.fixtures;

import com.ash.engine.Answer;
import com.ash.engine.Answers;
import com.ash.engine.Cell;
import com.ash.engine.Control;
import com.ash.engine.Descriptor;
import com.ash.engine.EngineContext;
import com.ash.engine.EngineException;
import com.ash.engine.EngineException.Kind;
import com.ash.engine.EngineMeter;
import com.ash.engine.Explaining;
import com.ash.engine.Explanation;
import com.ash.engine.Filter;
import com.ash.engine.InputTable;
import com.ash.engine.Inputs;
import com.ash.engine.Missing;
import com.ash.engine.Request;
import com.ash.engine.Scan;
import com.ash.engine.Session;
import com.ash.engine.Snapshot;
import com.ash.engine.Steps;
import com.ash.engine.Tables;
import com.ash.tools.xlsx.Sheet;
import com.ash.tools.xlsx.Workbook;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** The session of {@link KeyedEngine}: sums the lines by component, adds the extras to TOTAL, and says in a workbook which row it names. */
final class KeyedSession implements Session, Explaining {

    private record Line(String id, String component, double v) {}

    private final EngineContext context;
    private final EngineMeter meter;
    private final Descriptor descriptor;
    private final Snapshot snapshot;
    private final Inputs inputs;

    KeyedSession(EngineContext context, EngineMeter meter, Descriptor descriptor, Snapshot snapshot, Inputs inputs) {
        this.context = context;
        this.meter = meter;
        this.descriptor = descriptor;
        this.snapshot = snapshot;
        this.inputs = inputs;
        meter.sessionOpened();
    }

    @Override
    public Snapshot snapshot() {
        return snapshot;
    }

    @Override
    public long memoryBytes() {
        return 0;
    }

    @Override
    public void close() {
        meter.sessionClosed();
    }

    @Override
    public Answer ask(Request request, Control control) throws EngineException {
        return meter.measure(() -> compute(request, control), 0, 0);
    }

    private Answer compute(Request request, Control control) throws EngineException {
        InputTable lines = inputs.table("lines");
        if (!lines.present()) {
            return Answers.notFound(context, this, request, List.of(new Missing("lines", "sample/line@1", snapshot, List.of(), request.outputs())));
        }
        InputTable extras = inputs.table("extras");
        boolean given = extras.present();
        if (!given && "refuse-without".equals(KeyedEngine.behaviour)) {
            return Answers.notFound(context, this, request, List.of(new Missing("extras", "sample/extra@1", snapshot, List.of(), request.outputs())));
        }
        Map<String, Double> by = new TreeMap<>();
        double total = 0;
        for (Line l : lines(lines, see(request, "lines"), control)) {
            by.merge(l.component(), l.v(), Double::sum);
            total += l.v();
        }
        for (Line l : extras(extras, given, request, control)) {
            total += l.v();
        }
        Tables.Builder out = Tables.of(descriptor.schema("lines"));
        by.forEach((c, v) -> out.row(c, v));
        out.row("NONE", null);
        out.row("TOTAL", total);
        Answer answer = Answers.complete(context, this, request, List.of(out.build()));
        return given || "no-note".equals(KeyedEngine.behaviour) ? answer : Answers.withoutOptional(answer, descriptor, List.of("extras"));
    }

    private static Filter see(Request request, String input) throws EngineException {
        Filter f = request.visibility() == null ? null : request.visibility().rows().get(input);
        if (f == null) {
            throw new EngineException("ENG-4002", Kind.NOT_PERMITTED, "the request names no rows of " + input + " it may read");
        }
        return f;
    }

    private static List<Line> lines(InputTable t, Filter see, Control control) throws EngineException {
        List<Line> out = new ArrayList<>();
        t.scan(new Scan(List.of("ID", "COMPONENT", "V"), see, 4_096), b -> {
            control.check();
            String[] id = b.texts("ID");
            String[] c = b.texts("COMPONENT");
            double[] v = b.numbers("V");
            for (int i = 0; i < b.rows(); i++) {
                if (id[i] != null && c[i] != null && !b.isNull("V", i)) {
                    out.add(new Line(id[i], c[i], v[i]));
                }
            }
        });
        out.sort((x, y) -> x.id().compareTo(y.id()));
        return out;
    }

    private List<Line> extras(InputTable t, boolean given, Request request, Control control) throws EngineException {
        List<Line> out = new ArrayList<>();
        if (given) {
            t.scan(new Scan(List.of("ID", "V"), see(request, "extras"), 4_096), b -> {
                control.check();
                String[] id = b.texts("ID");
                double[] v = b.numbers("V");
                for (int i = 0; i < b.rows(); i++) {
                    if (id[i] != null && !b.isNull("V", i)) {
                        out.add(new Line(id[i], "(extra)", v[i]));
                    }
                }
            });
        }
        out.sort((x, y) -> x.id().compareTo(y.id()));
        return out;
    }

    @Override
    public Explanation explain(Request request, Cell cell, Control control) throws EngineException {
        String component = cell.key().get("COMPONENT");
        if (component == null || !"lines".equals(cell.output()) || !"AMOUNT".equals(cell.column()) || !inputs.table("lines").present()) {
            throw new EngineException("ENG-3005", Kind.REFUSED, "only AMOUNT of lines, for a component in the answer, is explained");
        }
        List<Line> all = new ArrayList<>(lines(inputs.table("lines"), see(request, "lines"), control));
        boolean total = "TOTAL".equals(component);
        if (total) {
            all.addAll(extras(inputs.table("extras"), inputs.table("extras").present(), request, control));
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        double sum = 0;
        for (Line l : all) {
            if (total || l.component().equals(component)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("ID", l.id());
                m.put("V", l.v());
                rows.add(m);
                sum += l.v();
            }
        }
        if (rows.isEmpty()) {
            throw new EngineException("ENG-3005", Kind.REFUSED, "the component " + component + " is not in this request's answer");
        }
        return new Explanation(cell, sum, List.of(Steps.of("total", "Sum of V over " + rows.size() + " lines", "sum($.rows, 'V')", Map.of("rows", rows), sum)));
    }

    @Override
    public void workbook(Request request, OutputStream out, Control control) throws EngineException, IOException {
        Answer answer = ask(request, control);
        List<Line> all = new ArrayList<>(lines(inputs.table("lines"), see(request, "lines"), control));
        all.addAll(extras(inputs.table("extras"), inputs.table("extras").present(), request, control));
        try (Workbook wb = Workbook.to(out)) {
            Sheet data = wb.sheet("Data");
            data.row(1).text(0, "ID", "header").text(1, "COMPONENT", "header").text(2, "V", "header");
            for (Line l : all) {
                data.next().text(0, l.id(), "normal").text(1, l.component(), "normal").number(2, l.v(), "decimal");
            }
            int last = Math.max(2, all.size() + 1);
            Sheet main = wb.sheet("Main");
            main.row(1).text(0, "COMPONENT", "header").text(1, "AMOUNT", "header").text(3, "Z", "normal");
            var table = answer.tables().get(0);
            int totalRow = 0;
            int firstRow = 2;
            int noneRow = 0;
            for (int i = 0; i < table.rows(); i++) {
                int r = i + 2;
                String c = table.texts("COMPONENT")[i];
                Sheet row = main.row(r).text(0, c, "normal");
                if (table.isNull("AMOUNT", i)) {
                    noneRow = r;
                } else if ("TOTAL".equals(c)) {
                    row.formula(1, "SUM(Data!$C$2:$C$" + last + ")", table.numbers("AMOUNT")[i], "decimal");
                    totalRow = r;
                } else {
                    row.formula(1, "SUMIF(Data!$B$2:$B$" + last + ",A" + r + ",Data!$C$2:$C$" + last + ")", table.numbers("AMOUNT")[i], "decimal");
                }
            }
            String keyCell = switch (KeyedEngine.names) {
                case "wrong-row" -> "$A$" + firstRow;
                case "null-row" -> "$A$" + noneRow;
                case "bad-key" -> "$D$1";
                default -> "$A$" + totalRow;
            };
            if (!"no-key".equals(KeyedEngine.names)) {
                wb.name(Cell.keyName("lines", "COMPONENT"), main.name(), keyCell);
            }
            wb.name(Cell.outName("lines", "AMOUNT"), main.name(), "$B$" + totalRow);
        }
    }
}

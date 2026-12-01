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

import java.util.Collections;
import java.util.Locale;
import java.util.SortedMap;
import java.util.TreeMap;

/** One measure cell: the output, the measure column, and the row's key values. */
public record Cell(String output, String column, SortedMap<String, String> key) {

    public Cell {
        key = Collections.unmodifiableSortedMap(new TreeMap<>(key == null ? new TreeMap<>() : key));
    }

    /** OUT_&lt;OUTPUT&gt;_&lt;COLUMN&gt;, upper case, '-' as '_': the workbook's defined name of a figure (specification 8.3 rule 5). */
    public static String outName(String output, String column) {
        return ("OUT_" + output + "_" + column).toUpperCase(Locale.ROOT).replace('-', '_');
    }

    /** KEY_&lt;OUTPUT&gt;_&lt;KEYCOLUMN&gt;: the defined name of the cell that holds the named row's value of a key column. */
    public static String keyName(String output, String keyColumn) {
        return ("KEY_" + output + "_" + keyColumn).toUpperCase(Locale.ROOT).replace('-', '_');
    }

    /** A key value as the text a Cell's key and a workbook's KEY_ cell hold: null as null, a whole double below 1e15 as its integer, else toString(). */
    public static String keyText(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Double d && d == Math.rint(d) && Math.abs(d) < 1e15) {
            return Long.toString((long) (double) d);
        }
        return value.toString();
    }
}

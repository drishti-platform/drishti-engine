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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ash.engine.ColumnSchema.Carrier;
import java.nio.DoubleBuffer;
import java.util.Arrays;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * {@link Columns} (specification 18.3, API 0.1.1): the default {@link InputTable#columns(List)} over {@link InputTable#scan} equals the
 * batches, nulls included, though the host reuses and poisons its arrays; and the view over arrays a host hands over wraps them read-only.
 */
class ColumnsDefaultTest {

    static final String[] ID = {"a", "b", null, "d", "e"};
    static final Long[] QTY = {1L, null, 3L, 4L, 5L};
    static final Double[] AMT = {1.5, 2.5, null, -0.0, 5.5};
    static final Boolean[] OK = {true, false, null, true, false};

    /** Rows delivered two at a time through one set of arrays the host poisons after each batch. */
    static final class Rows implements InputTable {
        final boolean present;
        int scans;

        Rows(boolean present) {
            this.present = present;
        }

        @Override public String name() { return "items"; }
        @Override public boolean present() { return present; }
        @Override public Set<String> columns() { return Set.of("ID", "QTY", "AMT", "OK"); }
        @Override public String stamp() { return "s1"; }
        @Override public long rows() { return present ? ID.length : 0; }
        @Override public boolean offers(GroupScan scan) { return false; }
        @Override public void groups(GroupScan scan, BatchSink sink) { throw new UnsupportedOperationException(); }
        @Override public void vectors(VectorScan scan, VectorSink sink) { throw new UnsupportedOperationException(); }

        @Override
        public void scan(Scan scan, BatchSink sink) throws EngineException {
            scans++;
            assertThat(columns()).containsAll(scan.columns());
            if (!present) {
                return;
            }
            String[] t = new String[2];
            long[] q = new long[2];
            double[] a = new double[2];
            boolean[] f = new boolean[2];
            for (int from = 0; from < ID.length; from += 2) {
                int n = Math.min(2, ID.length - from);
                int base = from;
                for (int i = 0; i < n; i++) {
                    t[i] = ID[base + i];
                    q[i] = QTY[base + i] == null ? 0 : QTY[base + i];
                    a[i] = AMT[base + i] == null ? Double.NaN : AMT[base + i];
                    f[i] = Boolean.TRUE.equals(OK[base + i]);
                }
                sink.batch(new Batch() {
                    @Override public int rows() { return n; }
                    @Override public String[] texts(String c) { return t; }
                    @Override public long[] integers(String c) { return q; }
                    @Override public double[] numbers(String c) { return a; }
                    @Override public boolean[] flags(String c) { return f; }

                    @Override
                    public boolean isNull(String c, int row) {
                        Object[] col = switch (c) {
                            case "ID" -> ID;
                            case "QTY" -> QTY;
                            case "AMT" -> AMT;
                            default -> OK;
                        };
                        return col[base + row] == null;
                    }
                });
                Arrays.fill(t, "\u0000poisoned");
                Arrays.fill(q, Long.MIN_VALUE);
                Arrays.fill(a, 99);
                Arrays.fill(f, true);
            }
        }
    }

    static final List<ColumnSchema> ASK = List.of(ColumnSchema.of("ID", "string", true), ColumnSchema.of("QTY", "integer", true),
            ColumnSchema.of("AMT", "number", true), ColumnSchema.of("OK", "boolean", true), ColumnSchema.of("MASKED", "string", true));

    @Test
    void theDefaultEqualsTheBatchesNullsIncluded() throws EngineException {
        Rows t = new Rows(true);
        Columns c = t.columns(ASK);
        assertThat(t.scans).isEqualTo(1);                                       // one pass over the source
        assertThat(c.rows()).isEqualTo(5);
        assertThat(c.names()).containsExactly("ID", "QTY", "AMT", "OK");      // a column the table does not have is absent
        assertThat(c.carrier("QTY")).isEqualTo(Carrier.INTEGER);
        assertThat(c.lease().open()).isTrue();
        DoubleBuffer amt = c.numbers("AMT");
        assertThat(amt.isReadOnly()).isTrue();
        assertThat(amt.limit()).isEqualTo(5);
        for (int i = 0; i < 5; i++) {
            assertThat(c.text("ID", i)).isEqualTo(ID[i]);
            assertThat(c.isNull("ID", i)).isEqualTo(ID[i] == null);
            assertThat(c.isNull("QTY", i)).isEqualTo(QTY[i] == null);
            assertThat(c.isNull("AMT", i)).isEqualTo(AMT[i] == null);
            assertThat(c.isNull("OK", i)).isEqualTo(OK[i] == null);
            assertThat(c.integers("QTY").get(i)).isEqualTo(QTY[i] == null ? 0 : QTY[i]);
            assertThat(Double.doubleToRawLongBits(amt.get(i))).isEqualTo(Double.doubleToRawLongBits(AMT[i] == null ? Double.NaN : AMT[i]));
            assertThat(c.flag("OK", i)).isEqualTo(Boolean.TRUE.equals(OK[i]));
        }
        assertThat(c.codes("ID")).isNull();                                      // text without a dictionary
        assertThat(c.dictionary("ID")).isNull();
        assertThat(c.validity("AMT")).isNull();
    }

    @Test
    void theWrongCarrierAnAbsentColumnAndAListAreRefusedInWords() throws EngineException {
        Columns c = new Rows(true).columns(ASK);
        assertThatThrownBy(() -> c.numbers("QTY")).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("QTY").hasMessageContaining("INTEGER");
        assertThatThrownBy(() -> c.text("MASKED", 0)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("MASKED");
        assertThatThrownBy(() -> new Rows(true).columns(List.of(ColumnSchema.of("ID", "list", true))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("vectorView");
    }

    @Test
    void anAbsentTableIsNoRows() throws EngineException {
        Columns c = new Rows(false).columns(ASK);
        assertThat(c.rows()).isZero();
        assertThat(c.names()).isEmpty();
    }

    @Test
    void aViewOverHandedArraysWrapsThemAndRefusesAfterItsLease() {
        double[] amt = {1, Double.NaN, 3};
        String[] id = {"x", null, "z"};
        long[] qty = {7, 0, 9};
        BitSet qtyNull = new BitSet();
        qtyNull.set(1);
        Map<String, Object> arrays = new LinkedHashMap<>();
        arrays.put("AMT", amt);
        arrays.put("ID", id);
        arrays.put("QTY", qty);
        VectorViewsTest.Closable lease = new VectorViewsTest.Closable();
        Columns c = VectorViews.columns(3, arrays, Map.of("QTY", qtyNull), lease);
        assertThat(c.names()).containsExactly("AMT", "ID", "QTY");
        amt[0] = 10;                                                             // no copy: the view reads the host's array
        assertThat(c.numbers("AMT").get(0)).isEqualTo(10);
        assertThat(c.isNull("AMT", 1)).isTrue();                                 // a number without a null set: NaN is null
        assertThat(c.isNull("ID", 1)).isTrue();
        assertThat(c.isNull("QTY", 1)).isTrue();
        assertThat(c.isNull("QTY", 0)).isFalse();
        assertThat(c.lease()).isSameAs(lease);
        assertThatThrownBy(() -> VectorViews.columns(4, arrays, Map.of(), lease)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("AMT");
        lease.open = false;
        assertThatThrownBy(() -> c.numbers("AMT")).hasMessageContaining("ENG-5024");
        assertThatThrownBy(() -> c.text("ID", 0)).hasMessageContaining("ENG-5024");
    }
}

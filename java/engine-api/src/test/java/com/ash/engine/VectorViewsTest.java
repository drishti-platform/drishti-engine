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

import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** API 0.1.1 additions to the vector views (specification 18.3): a row's length, an index over a base view, pieces behind one view. */
class VectorViewsTest {

    /** A lease the test closes. */
    static final class Closable implements Lease {
        volatile boolean open = true;

        @Override
        public String version() {
            return "v7";
        }

        @Override
        public boolean open() {
            return open;
        }
    }

    @Test
    void aRowsLengthIsTheWidthUnlessTheHostSaysOtherwise() {
        DoubleVectors full = VectorViews.doubles(DoubleBuffer.wrap(new double[] {1, 2, 3, 4}), 2, Lease.FOREVER);
        assertThat(full.length(0)).isEqualTo(2);
        FloatVectors f = VectorViews.floats(FloatBuffer.wrap(new float[] {1, 2}), 2, Lease.FOREVER);
        assertThat(f.length(0)).isEqualTo(2);
        DoubleVectors heap = VectorViews.heap(Arrays.asList(new double[] {1, 2, 3}, null, new double[] {5}), 3);
        assertThat(heap.length(0)).isEqualTo(3);
        assertThat(heap.length(1)).isEqualTo(-1);              // the row has no vector
        assertThat(heap.length(2)).isEqualTo(1);
        assertThat(heap.value(1, 2)).isZero();
        assertThat(heap.row(1).remaining()).isEqualTo(3);
        double[] acc = new double[3];
        heap.addInto(acc, RowSet.all(3));
        assertThat(acc).containsExactly(6, 2, 3);
    }

    @Test
    void anIndexedViewReadsTheBaseRowsWithoutACopy() {
        double[] backing = {1, 10, 2, 20, 3, 30, 4, 40};
        DoubleVectors base = VectorViews.doubles(DoubleBuffer.wrap(backing), 2, Lease.FOREVER);
        DoubleVectors v = VectorViews.indexed(base, new int[] {3, 1});
        assertThat(v.rows()).isEqualTo(2);
        assertThat(v.width()).isEqualTo(2);
        assertThat(v.lease()).isSameAs(base.lease());
        assertThat(v.value(0, 1)).isEqualTo(40);
        backing[2] = 7;                                         // the view reads the base's memory itself
        assertThat(v.row(1).get(0)).isEqualTo(7);
        assertThat(v.row(1).isReadOnly()).isTrue();
        double[] acc = new double[2];
        v.addInto(acc, RowSet.all(2));
        assertThat(acc).containsExactly(11, 60);
        assertThat(v.length(0)).isEqualTo(2);
        assertThatThrownBy(() -> VectorViews.indexed(base, new int[] {4})).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("4");

        FloatVectors fb = VectorViews.floats(FloatBuffer.wrap(new float[] {0.5f, 1.5f, 2.5f}), 1, Lease.FOREVER);
        FloatVectors fv = VectorViews.indexed(fb, new int[] {2, 2, 0});
        assertThat(fv.rows()).isEqualTo(3);
        double[] f = new double[1];
        fv.addInto(f, RowSet.of(0, 2));
        assertThat(f[0]).isEqualTo((double) 2.5f + (double) 0.5f);
        assertThat(fv.value(1, 0)).isEqualTo(2.5f);
    }

    @Test
    void piecesReadAsOneViewWithARowNeverAcrossTwo() {
        DoubleBuffer p0 = DoubleBuffer.wrap(new double[] {1, 2, 3, 4});        // rows 0, 1
        DoubleBuffer p1 = DoubleBuffer.wrap(new double[] {5, 6});              // row 2
        DoubleBuffer p2 = DoubleBuffer.wrap(new double[] {7, 0, 9, 10});       // rows 3, 4; row 3 is one value long
        IntBuffer lengths = IntBuffer.wrap(new int[] {2, 2, 2, 1, -1});
        Closable lease = new Closable();
        DoubleVectors v = VectorViews.doubles(List.of(p0, p1, p2), 2, lengths, lease);
        assertThat(v.rows()).isEqualTo(5);
        assertThat(v.value(2, 1)).isEqualTo(6);
        assertThat(v.row(3).get(0)).isEqualTo(7);
        assertThat(v.row(3).remaining()).isEqualTo(2);
        assertThat(v.length(3)).isEqualTo(1);
        assertThat(v.length(4)).isEqualTo(-1);
        double[] acc = new double[2];
        v.addInto(acc, RowSet.of(0, 2, 3));
        assertThat(acc).containsExactly(1 + 5 + 7, 2 + 6 + 0);
        lease.open = false;
        assertThatThrownBy(() -> v.value(0, 0)).hasMessageContaining("ENG-5024");
        assertThatThrownBy(() -> v.addInto(new double[2], RowSet.all(1))).hasMessageContaining("ENG-5024");

        assertThatThrownBy(() -> VectorViews.doubles(List.of(DoubleBuffer.wrap(new double[3])), 2, null, Lease.FOREVER))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("whole rows");
        assertThatThrownBy(() -> VectorViews.doubles(List.of(p0), 2, IntBuffer.wrap(new int[] {2}), Lease.FOREVER))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("lengths");

        FloatVectors fv = VectorViews.floats(List.of(FloatBuffer.wrap(new float[] {1, 2}), FloatBuffer.wrap(new float[] {3, 4, 5, 6})), 2, null,
                Lease.FOREVER);
        assertThat(fv.rows()).isEqualTo(3);
        assertThat(fv.value(2, 0)).isEqualTo(5f);
        assertThat(fv.length(1)).isEqualTo(2);
        double[] f = new double[2];
        fv.addInto(f, RowSet.all(3));
        assertThat(f).containsExactly(9, 12);
    }

    @Test
    void oneBufferIsOnePiece() {
        double[] backing = {1, 2, 3, 4, 5, 6};
        DoubleVectors one = VectorViews.doubles(DoubleBuffer.wrap(backing), 3, Lease.FOREVER);
        DoubleVectors many = VectorViews.doubles(List.of(DoubleBuffer.wrap(backing)), 3, null, Lease.FOREVER);
        for (int i = 0; i < 2; i++) {
            for (int j = 0; j < 3; j++) {
                assertThat(many.value(i, j)).isEqualTo(one.value(i, j));
            }
        }
        assertThat(many.rows()).isEqualTo(one.rows());
    }
}

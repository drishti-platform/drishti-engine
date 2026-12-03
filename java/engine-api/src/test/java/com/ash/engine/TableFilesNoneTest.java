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

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** API 0.1.3: a host without table files answers {@link TableFiles#NONE} in words ({@code ENG-7006}); the Worker progress overload falls back. */
class TableFilesNoneTest {

    @Test
    void writeAndReadRefuseInWords() {
        assertThatThrownBy(() -> TableFiles.NONE.write(null, List.of(), Path.of("x"), 10, null)).isInstanceOfSatisfying(EngineException.class, e -> {
            assertThat(e.code()).isEqualTo("ENG-7006");
            assertThat(e.kind()).isEqualTo(EngineException.Kind.UNAVAILABLE);
            assertThat(e.getMessage()).contains("writes no table files");
        });
        assertThatThrownBy(() -> TableFiles.NONE.read(Path.of("x"), null, 10, null))
                .isInstanceOfSatisfying(EngineException.class, e -> assertThat(e.code()).isEqualTo("ENG-7006"));
    }

    @Test
    void aContextThatSaysNothingGivesNone() {
        EngineContext ctx = (EngineContext) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {EngineContext.class},
                (p, m, a) -> m.isDefault() ? java.lang.invoke.MethodHandles.privateLookupIn(EngineContext.class, java.lang.invoke.MethodHandles.lookup())
                        .unreflectSpecial(m, EngineContext.class).bindTo(p).invokeWithArguments() : null);
        assertThat(ctx.tableFiles()).isSameAs(TableFiles.NONE);
    }

    @Test
    void theShorterWorkerCallIsWhatAHostWithoutTheRelayAnswers() throws EngineException {
        String[] seen = new String[1];
        Worker w = new Worker() {
            @Override public byte[] call(String id, String op, byte[] body, RequestClass c, Control control) { seen[0] = op; return new byte[] {1}; }
            @Override public void cancel(String requestId) { }
            @Override public void kill(String why) { }
            @Override public Status status() { return null; }
            @Override public void close() { }
        };
        boolean[] called = {false};
        assertThat(w.call("r", "go", null, RequestClass.INTERACTIVE, null, (words, body) -> called[0] = true)).containsExactly(1);
        assertThat(seen[0]).isEqualTo("go");
        assertThat(called[0]).isFalse();
    }

    @Test
    void theVersionIsTheArtefactsOwn() {
        assertThat(EngineApi.VERSION).isEqualTo("0.1.3");
    }
}

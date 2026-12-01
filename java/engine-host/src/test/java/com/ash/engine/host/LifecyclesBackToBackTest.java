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
package com.ash.engine.host;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;

/** A transition requested right after another completes is taken, never refused with ENG-5020 (the gate is free before the first waiter wakes). */
class LifecyclesBackToBackTest {

    @Test
    void sequentialCallsFromTwoThreadsNeverRefuse() throws Exception {
        try (Lifecycles gate = new Lifecycles("race")) {
            java.util.concurrent.SynchronousQueue<Boolean> go = new java.util.concurrent.SynchronousQueue<>();
            java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.atomic.AtomicInteger round = new java.util.concurrent.atomic.AtomicInteger();
            int rounds = 20000;
            Thread other = new Thread(() -> {
                try {
                    for (int i = 0; i < rounds; i++) {
                        go.take();                                      // spins on the hand-off: asks the instant the first call returned
                        gate.call("resume", Duration.ofSeconds(5), () -> 1, null);
                        round.incrementAndGet();
                    }
                } catch (Throwable x) {
                    failure.set(x);
                }
            });
            other.start();
            for (int i = 0; i < rounds && failure.get() == null; i++) {
                gate.call("suspend", Duration.ofSeconds(5), () -> 1, null);
                go.put(true);
                while (round.get() <= i && failure.get() == null) {
                    Thread.onSpinWait();
                }
            }
            other.join();
            assertThat(failure.get()).as("the second transition is taken, not refused").isNull();
        }
    }
}

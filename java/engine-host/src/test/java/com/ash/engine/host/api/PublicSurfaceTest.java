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
package com.ash.engine.host.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.ash.engine.Answer;
import com.ash.engine.Control;
import com.ash.engine.Descriptor;
import com.ash.engine.Engine;
import com.ash.engine.EngineContext;
import com.ash.engine.EngineStats;
import com.ash.engine.Health;
import com.ash.engine.Inputs;
import com.ash.engine.Session;
import com.ash.engine.Snapshot;
import com.ash.engine.host.AnswerCache;
import com.ash.engine.host.EngineInstance;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** What a host in another package (Drishti) asked for in 0.1.3: the quarantine code and the per-cache mapped-entries bound (E8a, E8b). */
class PublicSurfaceTest {

    private static final class Quiet implements Engine {
        @Override public Descriptor descriptor() { return null; }
        @Override public void init(EngineContext context) { }
        @Override public void start() { }
        @Override public void suspend() { }
        @Override public void resume() { }
        @Override public Session session(Snapshot snapshot, Inputs inputs, Control control) { return null; }
        @Override public Health health() { return Health.up(Instant.EPOCH); }
        @Override public EngineStats stats() { return EngineStats.empty(Instant.EPOCH); }
        @Override public void shutdown() { }
    }

    @Test
    void quarantineCodeIsNullUntilQuarantinedThenTheCode() throws Exception {
        EngineInstance i = new EngineInstance("q", new Quiet(), getClass().getClassLoader());
        i.boot(null);
        assertThat(i.quarantineCode()).isNull();
        i.quarantine("ENG-5026", "stuck");
        assertThat(i.quarantineCode()).isEqualTo("ENG-5026");
    }

    @Test
    void theMappedEntriesBoundIsSetPerCacheFromAnotherPackage() {
        AnswerCache c = new AnswerCache(1 << 20, 4);
        assertThat(c.maximumMappedEntries()).isEqualTo(4);
        assertThat(new AnswerCache(1 << 20).maximumMappedEntries()).isEqualTo(AnswerCache.MAX_MAPPED_ENTRIES);
        assertThat(new AnswerCache(1 << 20, 0).maximumMappedEntries()).as("at least one").isEqualTo(1);
        Answer none = null;
        assertThat(c.put(none, "e", "s")).isNull();
    }
}

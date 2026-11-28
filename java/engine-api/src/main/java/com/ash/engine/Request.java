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
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * One request. {@code id}: the correlation id. {@code outputs}: the outputs asked, in order. {@code params}: normalised (defaults filled,
 * types converted, sorted by name). {@code actor}: for the audit line only; an engine never keeps it nor varies an answer by it.
 * {@code hash}: the request's canonical hash for the snapshot it is asked of, when the host computed it already (it does, to look the
 * answer up in its cache): the stamp reuses it instead of hashing the request again (specification 13 rule 6); null: not computed.
 */
public record Request(String id, List<String> outputs, SortedMap<String, Object> params, Visibility visibility,
        String actor, long seed, RequestClass requestClass, Hash hash) {

    /** The request's canonical hash (SHA-384, as a stamp's {@code request}) for {@code snapshot}. */
    public record Hash(Snapshot snapshot, String sha384) {}

    public Request {
        outputs = List.copyOf(outputs);
        params = Collections.unmodifiableSortedMap(new TreeMap<>(params == null ? new TreeMap<>() : params));
    }

    /** A request whose hash is not computed yet. */
    public Request(String id, List<String> outputs, SortedMap<String, Object> params, Visibility visibility, String actor, long seed,
            RequestClass requestClass) {
        this(id, outputs, params, visibility, actor, seed, requestClass, null);
    }

    /** The same request carrying its hash for {@code snapshot}. */
    public Request withHash(Snapshot snapshot, String sha384) {
        return new Request(id, outputs, params, visibility, actor, seed, requestClass, new Hash(snapshot, sha384));
    }

    /** The hash carried for {@code snapshot}, or null when none is (or it was computed for another snapshot). */
    public String hashFor(Snapshot snapshot) {
        return hash != null && hash.snapshot().equals(snapshot) ? hash.sha384() : null;
    }

    /** A parameter's value, or null when the output was asked without it and it has no default. */
    public Object param(String name) {
        return params.get(name);
    }
}

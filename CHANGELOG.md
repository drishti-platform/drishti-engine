<!-- Copyright (c) 2026 Ashutosh Sinha <ajsinha@gmail.com>. All rights reserved. Drishti Engine. Proprietary: see LICENSE. -->
# Changelog

## 0.1.4 (unreleased)

Hardening that the 0.1.3 Fable gate listed as later (E-L1 to E-L6) and E8c. No engine author is affected; no engine API type changes
(the artefacts are 0.1.4-SNAPSHOT, so `EngineApi.VERSION` reads 0.1.4). Engines built for 0.1.1, 0.1.2.1 and 0.1.3 pass the 0.1.4 kit
unchanged (`engine-sample` jars of those tags, `tck run`: Passed, 9 cases each).

- E8c (`engine-host`): a light answer the cache evicts for bytes is demoted into the spill and stays askable (`AnswerCache.demoter`,
  `demotions()`, `AnswerSpill.demote`), with the 0.1.3 gate's fixes: only a removal that the byte bound asked for may demote (not the
  mapped-entries or mapped-bytes bounds); an answer that would weigh no less demoted than on the heap is left evicted (`demotedWeight`);
  what a demotion's own `put` evicts is not demoted in turn (no chain, no recursion); a `put` that lost to another caller is not counted
  and its file goes; a demotion after a purge of the cache (`removeIf`) is dropped (a purge counter read under the monitor).
- E-L4 detail: `ValidateVectorDataVisitor` runs as well as `ValidateVectorVisitor` (the buffer visitor does not check that offsets are in
  order); a lying offset is `ENG-7009` in words either way.

- E-L3 (`engine-host`): `Watchdog.settle()`; a task that ended (and a request skipped because its caller left) forgets its ticket, passes
  once through the watchdog's monitor and then clears its interrupt flag, so a tick that read "not ended" a moment earlier cannot leave an
  interrupt on a thread that went on to another request.
- E-L4 (`engine-host-arrow`): each loaded batch's declared columns go through Arrow's `ValidateVectorVisitor`; a buffer that lies about
  its rows is `ENG-7009` in words. The class comment said the reader validates contents; it checks framing only, now corrected. A test
  that `arrow.enable_unsafe_memory_access` is not set (Drishti adds the same guard on its side).
- E-L5 (`engine-host-arrow`): a record batch is appended to the spill files in slices of 65,536 rows (`TableFileReader.SLICE_ROWS`), so
  the heap a read holds no longer grows with the batch (a bool or small-dictionary batch can hold tens of millions of rows).
- E-L1 (`engine-host`, `engine-host-arrow`): a table-file read no longer maps its spill files (they are copied into the image by channel
  transfer: new `ImageFile.writeFiles` / `ImageFile.FilePart`; flag and validity bits are packed by channel, not through a mapping), so the
  request's scratch folder is removed whole and a second read of one path works on Windows. The image lives in the host's `table-images`
  folder under the work folder and is deleted when its table is unreachable; a delete that fails is retried by the next read's sweep.
  Windows QA (lane W2): add one table-file write + two reads of one path.
- E-L2 (`engine-host-arrow`): read tables alive at once are counted per `ArrowTableFiles` (a `Cleaner` counts one out when its table is
  unreachable) and bounded (`MAX_LIVE_IMAGES` 4,096; `maximumLiveImages(int)`; `liveImages()`): a read over the bound is `ENG-7007` in
  words, ask again; a read that fails counts nothing.
- E-L6 (small things, `engine-host-arrow`): a text column over the part limit is `ENG-7008` in its own words (it said "more than <row
  index> rows"); a guard test that the two poms name one `arrow.version`. The rest of E-L6 (a demotion that lost its `put`, a demotion
  after a purge) is part of E8c below. The write side fills from `Batch` arrays, not `Columns` views: correct and bounded per batch; the
  zero-copy wrap stays a follow-up, as does an automated compatibility proof (it needs a 0.1.2.1 engine JAR without a registry).

## 0.1.3 (2026-12-03)

Table files and worker progress (i9c, Fable plan i9c-engine-013-arrow). Additive; a 0.1.3 host runs engines built for 0.1.0, 0.1.1 and
0.1.2 unchanged (proved: `engine-sample` built at v0.1.2.1 passes the 0.1.3 kit, 0 failures, loaded through `EngineJarLoader`). Every
artefact is 0.1.3, `engine-api` included: the 0.1.2.1 / 0.1.2 split ends; import `engine-bom` 0.1.3 alone.
What changes for an engine author: the kit gains the check `table files`, only for an engine whose descriptor says `api` 0.1.3 or later,
and the Observability law boots its instance on the kit's sibling context; an engine that passed kit 0.1.2.1 passes kit 0.1.3. An engine
that wants Arrow files asks the host (`context.tableFiles()`); it never links Arrow.

- `engine-api`: `TableFiles` (`write`, `read`, `Written`, `NONE` = `ENG-7006`) and `EngineContext.tableFiles()` (default `NONE`);
  `Worker.call(requestId, op, body, class, control, Progress)` and `Worker.Progress` (default: the call without progress).
- `engine-host`: `Channel` keeps the latest PROGRESS frame of a call and `WorkerSet` hands it to the callback on the calling engine thread
  (the channel used to drop it); `JavaWorker.Reporting` / `Reporter` let a Java worker send PROGRESS; `HostContext.tableFiles(...)`.
- New module `engine-host-arrow` (`com.ash.engine.host.arrow`): `ArrowTableFiles`, a thin wrapper over the official Arrow Java IPC writer
  and reader (Arrow 19.0.0, Drishti's; one property in `engine-bom`). One child allocator a call under one capped parent
  (`ArrowTableFiles.Root`, or the host's own via `Allocators`), the limit held on the instance's budget; reads land in the 0.1.2 answer
  image format as in-place tables (spill files beside the file, removed at the end; nothing grows with the rows on the heap). New codes
  `ENG-7006` to `ENG-7010` (specification 11.2). `engine-host` stays JDK-only.
- Kit: every instance has table files over one 256 MB Arrow parent made on first use (a JVM without `--add-opens java.base/java.nio` answers
  `ENG-7006` in words; the CLI jar's manifest carries `Add-Opens`); the check `table files`; `links closed` says "Arrow is the host's ...
  `EngineContext.tableFiles()`" for an `org.apache.arrow.` reference; the Observability law uses `o.siblingContext()` (removes the
  PythonKitIT set-aside). Scan rules and `Platform.PREFIXES` are unchanged.
- Guards: only `engine-host-arrow` may name Arrow; its surface baseline; `api-since.txt` gains `TableFiles`, `EngineContext.tableFiles`,
  `Worker$Progress` at 0.1.3.
- Specification 5.4 rule 6, 5.5 (new), 11.2 (`ENG-7006` to `ENG-7010`), 17.5 rule 1.
- Compatibility, final build (by hand, 2026-12-03): `java -jar engine-tck-0.1.3-cli.jar tck run --engine engine-sample-0.1.2.1.jar --cases engine-sample/tck/cases --out <dir>`
  (the JAR built at v0.1.2.1) -> `Passed. 9 cases.`, 0 failed in every group and law.
- Gate fixes: two reads of one file at once no longer share a spill folder or image (a number in each name); a record batch (read) or one
  row (write) over a call's limit is `ENG-7008` LIMIT in words, not `ENG-7007` "ask again" (a write first halves its batch); the
  table-file reservation is documented as direct memory on the budget the host names (not a heap slice).
- Deferred to 0.1.4: E8c (demote small answers evicted for bytes into the spill) and the bounds Fable listed (E-L1 to E-L6).
- Not in this lane: compressed table files (refused in words), list columns; a read result is counted when an answer that carries it is
  kept; one that is not kept is not bounded (0.1.4).

## 0.1.2.1 (2026-12-03)

The ask pool and the watchdog (i9c MK-2, Fable plan i9c-kernel-specs 2.1). Additive; `engine-api` is unchanged. The artefacts are 0.1.2.1 except `engine-api`, which stays 0.1.2 (the engine API version); import `engine-bom` 0.1.2.1 or pin the two separately.
There is no separate v0.1.2 tag: 0.1.2.1 is the first release that carries the 0.1.2 content below.
What changes for an engine author: the kit gains the law `interrupt`, so an engine that passed kit 0.1.2 can fail kit 0.1.2.1.

- `engine-host`: `AskPool` (two executors an instance, platform daemon threads `drishti-engine-<id>-ask-N` and `-open-N`, no queue: a full
  pool is `ENG-5001`); `EngineInstance` takes a pool and `request(call, control, onEnd, onLate)`: the call runs on an ask thread, the count
  falls in the task's `finally`, `onEnd` runs once (on the ask thread before the caller returns, or on the caller's when the call never
  started), the caller leaves at the control's deadline (`ENG-5011`) or when interrupted (`ENG-5010`), a late answer reaches `onLate`; a
  request made on an ask thread of the same instance runs inline; without a pool the call runs on the caller's thread as before.
  `EngineInstance.quarantine(code, words)` is `contain`'s quarantine with a code; `admit` answers the stored code. `Watchdog` (no thread of
  its own; the host ticks it): interrupt once at the deadline plus the cancel latency, stuck at the larger of three latencies and 5 s (stack
  logged, instance DEGRADED), quarantine `ENG-5026` at `limits.stuck-requests` (default 2) stuck or one stuck for 60 s. `Sessions` opens on
  the instance's open threads when it has a pool. New file key `limits.stuck-requests`.
- Kit: the lifecycle law gives every instance it boots its own id (`<id>-<n>`) and its own context and worker seat, so an engine that names worker
  sets after its id (the Python engine on the supervisor) no longer gets `ENG-5020` for the second instance.
- Specification 5.3 (an interrupt is a cancellation), 11.2 (`ENG-5026`). Kit law `interrupt` (lifecycle group): an engine that swallows an
  interrupt fails with its own finding.

## 0.1.2 (2026-12-03; not tagged on its own, shipped inside 0.1.2.1)

Answers off the heap (i9c, Fable plan i9c-kernel-specs 1.4). Additive; a 0.1.2 host runs engines built for 0.1.1 and 0.1 unchanged.

- `engine-api`: `Table.inPlace()` (true when the host reads the table's cells from mapped memory; the five array accessors of such a table
  copy the column), `Table.columns()` (the table as `Columns`, a view over the arrays for a heap table), `Columns.list(column, row)` (a list
  cell as a read-only `DoubleBuffer`, null for a null cell).
- `engine-host`: `AnswerFiles` writes an answer's tables to one file in the image format and reads them back in place; `AnswerSpill` spills
  an answer whose heap weight passes a threshold and deletes the file when the cache lets the entry go (the mapping is left to the
  collector, never unmapped by a call); `AnswerCache` weighs an in-place table by its handles, bounds the mapped bytes and the mapped
  entries (`MAX_MAPPED_ENTRIES` 16,384), and reports every entry that leaves through `onEvict`; `ImageFile.openWhole` maps a file once and
  `ImageFile.write(..., durable)` can skip the final force.
- Specification 13 rule 6 and 18 rule 9.
- Hosts must give `AnswerSpill` `KeptImages.Mapper.JDK`, never `HostedEngine::map` (its shared arena is released only by `closeArena`, so no answer mapping would ever be unmapped); the mapper's region must be released by the garbage collector.

## 0.1.1 (2026-12-02)

The artefact version is the engine API version (`EngineApi.VERSION` is read from a filtered resource); engines declaring `api: "0.1.1"` need a 0.1.1 host.

Kit laws (2026-12-01, i9b, Fable plan kit-laws-0.1.1; what changes for an engine author):

- The workbook names its row by key. Besides `OUT_<OUTPUT>_<COLUMN>` per measure (now `Cell.outName(output, column)`, the one place that
  builds the string) it defines `KEY_<OUTPUT>_<KEYCOLUMN>` (`Cell.keyName`) per key column on a cell holding the named row's key value as text
  (`Cell.keyText`). The kit finds the answer row by that key and compares each `OUT_` name with it; there is no fallback to row 0, and a named
  row without a figure while another row has one is refused (specification 8.3 rules 5 and 6). An output without a key has one row and no
  `KEY_` name. The `descriptor` group gains `names` (two pairs that give one name fail).
- An output declares `optional: [ input, ... ]`: the inputs it reads when given and is answered without (`Descriptor.Output.optional`;
  specification 6.2.2, 6.4 rules 1, 10, 11). The absence law answers it (not missing), and the coverage gate requires a case that shows each
  declared input changing the output. The `descriptor` group gains `optional inputs` (an input that is not required and that no output names fails).
- An answer given without a declared optional input says so: `Answers.withoutNote` and `Answers.withoutOptional(answer, descriptor, absent)`
  add `answered without <input>: <output>, <output>` (specification 8.2 rule 5); the kit requires it.
- Migrating an engine: add the `KEY_` names to every workbook (call `Cell.outName` / `Cell.keyName`, no string literal); declare `optional`
  for each input that is not required and is not in `needs` / `needs-any`; wrap the session's answer in `Answers.withoutOptional`.
  Engine kit ITs are red until migrated, by design.

Session grace (2026-12-01, i9b P1): `Sessions` keeps a snapshot used within a grace (`snapshot.grace-seconds`, default 120, 0 none; `Sessions.grace`)
past `hot`: two people on two dates with `hot: 1` no longer close each other's session at every ask. The snapshot leaves at the first use
after the grace; the bytes (`target`, `yieldWarm`, `yieldPinned`, i.e. the memory budget) ignore the grace and close it at once.

Versions and the API floor (i9b M2, M3): `engine-api` 0.1.1, additive: `Session.trim(bytes)`, `EngineBase`, `Columns` and
`InputTable.columns`, `DoubleVectors`/`FloatVectors.length`, `VectorViews.indexed`, `Workers`/`Worker`/`WorkerSpec` and
`EngineContext.workers()`, `Health.with`/`livePaused`/`livePausedOnly`, `Health.State.severity`/`worst`. A descriptor admits
`major.minor.patch`; a 0.1 descriptor keeps loading, a 0.1.1 one is refused by a 0.1 host in words (`ENG-1002`).
`META-INF/drishti-engine/api-since.txt` names the version that added each type or member; the kit proves a descriptor's api is not
below what the JAR's classes use.

Scan and exemptions (i9b M7): the kit's scan is split into contained, deterministic and static state; an exemption file in the JAR
(`META-INF/drishti-engine/scan-exemptions.txt`: class member : reason) only shrinks, and a stale exemption fails. The static rules
(FORBIDDEN) now refuse `Runtime.maxMemory/totalMemory/freeMemory` and the temp-file creators (`File.createTempFile`,
`Files.createTemp*`): engines take their budgets and a work folder from the host.

Host: Java workers and jobs start with `-Djava.io.tmpdir=<their work tmp>`. A JAR that references `System.exit`, `Runtime.exit` or
`Runtime.halt` is refused at discovery (`ENG-1018`; nothing of it runs). Discovery reads services, descriptors and class-file string
constants only; no class is loaded before first creation (`ENG-1003`, `ENG-1004`). `Lifecycles` frees its gate before the waiter
wakes (a transition right after another completed was refused `ENG-5020`). `ENG-5002` says what happened and points to the budget
figures on the engine card. `Budget` is a floor with a loan inside an engines pool; `limits.memory-share`, `snapshot.pinned`,
`limits.start-timeout`; `ENG-1016` for explicit `memory-mb` slices that sum over the pool; `ENG-2010` for a kept image released
while leased or unreadable.

Breaking, host and kit surface (engines are not affected; hosts and kit users are): `EngineJar.Registered` is a class (it was a
record) and loads its engine class lazily; `com.ash.engine.tck.ClassFiles` moved to `engine-host` (one reader of class files);
`EngineInstance` lifecycle methods are no longer `synchronized`. The api-surface baselines are regenerated.

Rachana pin: 1.3.0 (`kit.provides.rachana` 1.3; `rachana-core` for the kit's EL oracle).

## 0.1.0 (2026-11-30)

i9a lane O (2026-11-29): `Platform.PREFIXES` gains `org.bytedeco.` (JavaCPP and OpenBLAS provided by the host, one copy per JVM, parent-first;
specification 17.1 rule 2, 17.2 rule 4); `EngineJarTest` covers it. The api-surface baseline is unchanged (the constant's type is).

R2 speed (2026-11-28, Drishti lane S2; R2 engine speed design steps 2, 7 and 9):

- `Tables.Builder` checks rows already in the schema's order in one pass and never sorts them (the order columns' arrays resolved once);
  `descriptor()` a constant at constant cost (specification 4.1).
- Kept images (specification 18 rule 8): `EngineContext.kept()`, `Kept`, `Image`, `ImageWriter` (`Kept.NONE`: an image of its own on the
  heap); `engine-host` `KeptImages` (files under the host's folder, written once by plain I/O, mapped part by part through the host's
  `Mapper`, keyed by the host, one builder per key, leased to sessions, released when superseded or over `limits.disk-gb`);
  `VectorViews.doubles`, views that refuse after their lease (`ENG-5024`); the kit's `image` law.
- Prepared dates (specification 7.2 rules 4 to 6, 9.1, 9.3 rules 4 and 5, 11.2): trigger `on: start`, `asks.<name>.prepare`,
  `limits.open-wait-seconds`; `Sessions` opens on a host thread, a caller waits at most its open wait then gets `ENG-5025` with the stage
  (`Control.progress` words, `HostControl.words`), a stale session answers with a note until its successor is ready, `Sessions.states`
  for a host's card.

R2 speed (2026-11-28, Drishti lane S2b):

- A parameter or option of type `int` or `number` may declare `words` (`words: { all: 0 }`): the host replaces a word by its value
  before normalising, so a word and its value are one request and one stamp (specification 3.2). `Descriptor.Typed.words`.
- A trigger's `ask` may be a list of named asks, run in order (`EngineFile.Trigger.asks`; 9.1, 9.3 rule 4): a prepare ask fills the cache
  only for the request it is, so a host prepares each request its pages make.
- An output may declare `needs-any`, optional inputs that supply the same thing two ways (`[ pnl-vector, scenario-pv ]`): the kit's
  `absence` law counts the output as needing an input when it is the last of its alternatives the case gives, and accepts a missing line
  that names any of them (6.2.2, 6.3 rule 1, 12.4). `Descriptor.Output.needsAny`. `descriptor.schema.json` carries both keys.
- An input's stamp names the version read (5.2 rule 8): one form read or not; every read of one version; a read that finds a newer
  version than the session's stamp makes it stale and is refused as `ENG-5025`. The data-version look runs for every running engine,
  trigger or not (9.3 rule 5). A preparation of a stale snapshot runs on its successor, held back from other callers (who keep the
  stale answers, noted) until it ends (7.2 rule 4; `Sessions.lease(.., preparing)`, `Sessions.prepared`).

The repository, milestone E0/E1 of combined i8 (ENGINE_INTEGRATION_DESIGN section 14), built on the accepted decisions EN-1 to EN-55
and the specification's draft 3 (`spec/1/SPEC.md`).

- `engine-api` 0.1, JDK only: `Engine`, `Session`, the capabilities, the host-side interfaces with the EN-46 additions
  (`Inputs.table(input, table)`, `InputTable.offers` and `groups`, `Control.interim`, `EngineContext.peer`), `Batch` as column arrays
  by reference, the values, `Table` and `Tables`, `EngineException`, the descriptor model and its strict YAML reader.
- `engine-host`: `EngineJarLoader`, `EngineJar`, `EngineLib` (lib folder states and words), the compatibility rule and its sentences,
  parameter normalisation, budget, control, context, stamps.
- `engine-tck`: cases, the kit's host, delivery and static scan, descriptor, contracts, sixteen laws, explain and workbook oracles
  (Rachana core, Apache POI), lifecycle, gates, results, report, certificate, `tck run` and `tck bench`, the JUnit harness, and the
  runnable `-cli` JAR.
- `engine-sample`: `wmean` and `group-totals` in one JAR with their cases; the kit and the drop-in tests on the packaged JAR.
- `engine-host` runtime parts (E3, the generic ones): the engine file and its start checks, the certificate, the instance lifecycle, the
  session pool, admission, the answer cache, coalescing, the engine-file template.
- `engine-inputs-files` (rows in memory as a host delivers them; JSONL folders) and `engine-cli` (`engine run`, E5); the kit's inputs
  moved there (one way).
- Rachana 1.0.0 (level 1.2) is the kit's EL oracle. Descriptors name their `product`; a host's `Licence` blocks an engine whose product
  it does not grant (`ENG-1014`, one sentence), beside the version check; the format of the licence file stays pluggable. The exact-path
  option is declared (`forces: exact-path`), and the kit's pushdown law reads the declaration. The specification copy here is amended.
- Engine lifecycle (owner requirement): `Engine` has `init`, `start`, `suspend`, `resume` and `shutdown` (replacing `open` and `close`);
  `LifecycleState` (`NEW`, `INITIALISED`, `RUNNING`, `SUSPENDED`, `FAILED`, `SHUTDOWN`); `EngineInstance` runs the sequence, gates requests
  and sessions to `RUNNING`, drains or cancels calls in flight at suspend (`ENG-5023` "suspended" for new ones), shutdown in any state;
  the kit's lifecycle law (`Lifecycle`) proves it; both sample engines implement it; specification 7.1 rewritten, `ENG-5023` added.
- Engine health and stats (owner requirement): `Engine.health()` (`Health`: `UP`, `DEGRADED`, `DOWN`, `SUSPENDED`, consistent with the lifecycle
  state, reasons in words, `checkedAt`) and `Engine.stats()` (`EngineStats`: requests asked, answered, refused, failed, cancelled; latency
  p50, p95, p99; rows and bytes in and out; cache hits and misses; sessions open; queue depth; last activity; since start and a five-minute
  window); `EngineMeter` records them lock-free; `EngineInstance.health()` and `stats()` correct and guard the engine's answers;
  `HealthBoard` polls, keeps the last answer, aggregates, and reports a pack DEGRADED while an engine it depends on is DOWN or SUSPENDED;
  the kit's observability law (agreement with the lifecycle, bounded time, monotonic counters equal to the kit's requests); both sample
  engines implement both; specification 7.4 to 7.6.
- Guards, launchers per the platform launcher standard, README, LICENSE.

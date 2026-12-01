<!-- Copyright (c) 2026 Ashutosh Sinha <ajsinha@gmail.com>. All rights reserved. Drishti Engine. Proprietary: see LICENSE. -->
# Changelog

## 0.1.1 (unreleased)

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

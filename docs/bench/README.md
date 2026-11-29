# Scheduler evidence stand

This directory documents the benchmark and soak harness that produces the evidence for region scheduler
changes. It exists because a scheduler claim needs numbers that can be reproduced, audited and rejected:
one built server jar, a fixed load program, randomized arm order, guardrails that invalidate a run, and
statistics computed from the artifacts rather than from a summary someone typed.

The stand is not part of the server or of CI's default build. It lives in `tuff-benchmarks/src/main/java`
and uses the JDK only: no external dependency, no mock, no hand written result file.

## What it compares

The product leaves exactly one scheduler choice open, and it lives in `config/paper-global.yml`:
`threaded-regions.scheduler`. The stand compares the two real arms and measures each of them twice.

| Arm | Configuration | Purpose |
| --- | --- | --- |
| `EDF` | `threaded-regions.scheduler: EDF` | baseline |
| `EDF2` | the same EDF configuration, measured again | A/A calibration of the stand's noise |
| `KAIROS` | `threaded-regions.scheduler: KAIROS`, elastic fund; floor `threaded-regions.threads`, ceiling `kairos.max-threads` | treatment |
| `KAIROS2` | the same Kairos configuration, measured again | A/A calibration of the treatment |

Arms differ by one factor: the scheduler class, plus the ceiling only Kairos reads. `config/tuff.yml` is
byte identical for every arm, so an arm cannot quietly get a different compute or thread configuration. A
"Kairos with the fund pinned to the floor" arm does not exist, because the product no longer has that
configuration: the fund is elastic by construction.

A run records the scheduler and both thread counts in its manifest. A label that cannot explain the
recorded configuration is rejected as `arm_not_reproducible`, and the old labels `A`, `A2`, `B` and `C`
are rejected as `unknown_arm`; they belonged to a comparison that no longer exists.

## Load profiles

Every profile is a deterministic program of console commands on a real server, not a simulated number.
The geometry defaults are four force-loaded areas of 9×9 chunks, 1000 chunks apart, on a flat world with
seed `1337`. Windows default to 600 s warm-up, 1800 s measurement and a 5 s sample.

| Profile | What it builds | What it loads | Periodic work |
| --- | --- | --- | --- |
| `farm` | 8 hopper → furnace → hopper → chest columns per area, stocked with raw iron and coal | block entities: hoppers moving items, furnaces smelting | refills every column every 20 s |
| `paths` | an invulnerable villager on a pillar plus 32 husks on a ring | entity AI and the pathfinder: the target stays valid, the path stays unreachable | none; the AI holds the load |
| `maps` | 12 filled maps in item frames and 2 chests of 27 filled maps per area | map block entities and container contents | one chest slot changes every 30 s |
| `tracking` | 32 armour-stand walkers per area | entity movement and section updates, every walker crossing chunk borders | teleports every walker every sample |
| `churn` | 48 mobs per area | chunk load/unload and entity lifecycle | areas and mobs drop and return every 10 s, one spare area cycles every 20 s |

The program is hashed before the server starts (`scenario_sha256`), written into `manifest.json`,
`env.json` and `plan.json`, and printed by the `plan` command together with the expectation and the
command list. A run whose measured window does not contain the load the profile promised is invalid with
`profile_load_absent`, not "a quiet world".

## Quick start

```bash
# build the server jar first
./gradlew :tuff-server:createPaperclipJar
./gradlew :tuff-benchmarks:jar

JAVA=<jdk-25>/bin/java
JAR=tuff-server/build/libs/tuff-paperclip-26.3.local-SNAPSHOT.jar
CP=tuff-benchmarks/build/libs/tuff-benchmarks-26.3.local-SNAPSHOT.jar

# read the scenario before spending a run on it
$JAVA -cp $CP kz.bejiihiu.tuff.bench.TuffBench plan --profile farm

# a smoke run: proves the stand works, proves nothing about performance
$JAVA -cp $CP kz.bejiihiu.tuff.bench.TuffBench run \
  --jar $JAR --profile farm --measure 60 --warmup 20 --sample 5000 --areas 2

# a block: ten runs per arm, randomized inside each block, then the analysis
$JAVA -cp $CP kz.bejiihiu.tuff.bench.TuffBench suite \
  --jar $JAR --profile farm --blocks 10 --warmup 600 --measure 1800 --areas 4

# recompute the report from the stored summaries
$JAVA -cp $CP kz.bejiihiu.tuff.bench.TuffBench analyze --dir run/bench/<bench-id>

# check the analyzer's pure parts without starting a server
$JAVA -cp $CP kz.bejiihiu.tuff.bench.TuffBench self-check
```

Artifacts go to `run/bench/<bench-id>/`, which is already outside version control. One block directory
contains `plan.json` (written before the first run), `env.json`, one directory per run, and the analysis.
A valid finished run is skipped on resume; `--force` redoes it.

## Artifacts per run

```text
runs/<arm>-<profile>-<nn>/
  manifest.json            git head, dirty state, patch hashes, jar hash, JDK, JVM flags, host, config hashes, windows, arm plan
  server.log               captured console output
  gc.log                   -Xlog:gc* with time, uptime, level and tags
  jfr/recording.jfr        JFR profile recording, dumped on exit
  ticks.csv                one row per executed tick, from the scheduler's JFR events
  samples.csv              per sample region aggregate: TPS, MSPT, lag share, entities, chunks
  fund.csv                 one row per supervisor pass, or the console samples when no event exists
  snapshots/               raw console blocks of the first, last and every tenth sample
  os/threads-*.txt         thread dumps taken by jcmd during the run
  summary.json             the run reduced to the numbers the analyzer compares
  analysis.md              the run report, generated by the tool
```

One block directory additionally contains `summary.csv`, `compare.csv`, `summary.json` and `analysis.md`.

## What the numbers mean

`hard miss` is the primary metric. Every scheduler arm produces the true per-tick value, read from
`tuff.scheduler.Tick`:

```text
hard miss (per tick) := lag >= one tick period (50 ms)  or  periodsAhead > 1
```

The event is written by the region handle for EDF, work stealing and Kairos alike, and carries the
deadline the body was measured against before the handle advanced the schedule. A run made with
`--no-tick-jfr` falls back to the sampled region aggregate, where a sample counts as a hard miss when
`min TPS < 19.5` or the worst tick of the window is at least 50 ms. The summary and every row of
`summary.csv` carry the source that produced the number (`jfr_per_tick` or
`sampled_region_aggregate_proxy`), and a pair of arms is never mixed across the two.
See [harness.md](harness.md) for the full list of what the stand does and does not observe.

Secondary metrics are the distribution of the per-sample average and peak MSPT, the lowest region TPS,
the lagging region share, fund size and churn, thread seconds, JVM CPU and GC facts read from the JFR
recording. The analyzer treats a run as one observation: bootstrap intervals are built over runs, never
over ticks.

## Validity

A run is invalid when any of these holds:

- the process did not exit with `0`;
- the log contains a watchdog dump, an asynchronous-catcher violation, a failed region tick, an
  uncaught or unexpected exception, an out-of-memory error, or a setup command the server rejected;
- fewer than two measurement samples arrived or the window is shorter than 95% of the requested one;
- no region was ticking;
- the profile's promised load is absent (regions, entities or chunks below the plan);
- the JFR recording is missing or unreadable.

Invalid runs stay on disk with their reasons and their guardrail evidence; they are excluded from the
statistics and listed in the report. The harness exit code is `3` when at least one invalid run exists,
so a CI job cannot mistake "ran" for "trustworthy".

## Gates

The analyzer evaluates two pre-registered gates on the block:

| Gate | Question | Failure means |
| --- | --- | --- |
| `G1_treatment_non_inferior` | is Kairos no worse than EDF on hard miss? | the treatment is not shown to be safe |
| `F1_treatment_worse_than_baseline` | is Kairos measurably worse than EDF? | stop: the treatment loses |

The baseline is fixed: `EDF` is the baseline and `KAIROS` the treatment. There is no flag to swap them,
because "analyse Kairos as the baseline" says nothing in a design with one open scheduler choice. The
noise band comes from every A/A pair whose source matches; a block without one marks every verdict
provisional.

## Further reading

- [harness.md](harness.md) - command line, configuration, metric definitions, statistics, artifact schema.
- [soak.md](soak.md) - soak and fault-injection tests for the scheduler lifecycle.

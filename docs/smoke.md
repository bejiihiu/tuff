# Runtime smoke

`./gradlew smokePaperclip` starts the built paperclip jar once, in a throwaway
directory, types a fixed list of console commands at it, and asserts what the log says. Everything
else in this repository is a compile-time or unit-level check; this is the only one that runs a
server, and it is what a wave gate should use before a jar is called shippable.

The run is hermetic: a fresh directory, a free port, `online-mode` off, no players, no bots, no
bstats (`bstats.plugin-id: 0`) and no updater traffic. One run does not depend on the previous one,
and the directory is deleted at the end unless `-PkeepSmoke` is set. The one thing that outlives a
run is the vanilla jar cache described below, and it is hash-checked on every use.

## What it proves

- the jar starts from nothing but `eula.txt`, `server.properties`, a minimal `config/tuff.yml` and a
  minimal `config/paper-global.yml`, and reaches `Done (`. A cold flat world is generated in the
  throwaway directory.
- both always-on subsystems are wired in before the world is up: `Tuff compute enabled:` and
  `Tuff thread management running:` are logged, and the engine survives the processor budget change
  that follows the region scheduler.
- the engine is alive while the server runs: `jcmd Thread.print` is taken before the stop and has to
  list at least one live `Tuff ...` thread. The dump is kept as `threads.txt`.
- the console pipeline answers every command in `tools/smoke/commands.txt`. Each command is followed
  by `say TUFF-SMOKE-MARK-NN`, so the marker coming back proves the console input loop was still
  moving after that command; the answer itself is matched against a regex declared next to it
  (`Tuff compute: running`, `Tuff thread layer: running`, ...).
- the Flight Recorder path works end to end: start and dump run on the engine's own thread and leave
  a non-empty `debug/tuff-compute-*.jfr` behind.
- the shutdown is clean: `Stopping the server`, `Tuff compute stopped in`, `Tuff thread management
  stopped`, exit code 0, and no `did not terminate` or `thread leak` line. A leaked non-daemon thread
  would keep the process alive and fail the exit assertion instead.
- nothing of ours broke noisily: no `Unknown (sub)command`, no `You do not have permission`, no
  `at kz.bejiihiu.tuff` stack frame, no exception line logged under `[Tuff/...]`, no `ERROR` line
  tagged `[Tuff/...]`.

## What it cannot prove

- **players, packets, chat, tab list, scoreboards.** Nobody connects. Anything that only happens for
  a real client is out of scope.
- **regions, chunk generation, load.** The world is flat, there is one tick thread, and nothing is
  force-loaded. `/tuff threads` can therefore report zero regions (the region lines only appear when
  a region exists) - that is not a failure. Load behaviour belongs to the bench harness and the soak
  stand in `docs/bench/`.
- **scheduler fairness, the Kairos fund, admission control under pressure.** One thread, no pressure,
  no A/B.
- **world integrity beyond the exit code.** The run proves the process wrote its files and left with
  0; it does not re-open the world.
- **performance.** Nothing here is timed except as a hint in the run log.

## How to run it

Gradle, the way CI does it:

```bash
./gradlew smokePaperclip
```

`createPaperclipJar` is a dependency, so the jar is always the one from the current tree. Options:

| Property | Effect |
| --- | --- |
| `-PkeepSmoke` | keep the throwaway server directory and print its path |
| `-PsmokeTimeoutSeconds=600` | raise the start-up budget (default 300 s) |

Directly, without Gradle (the same script the task runs):

```bash
java tools/smoke/TuffSmoke.java \
  --jar tuff-server/build/libs/tuff-paperclip-*.jar \
  --commands tools/smoke/commands.txt \
  --artifacts tuff-server/build/smoke
```

| Flag | Meaning |
| --- | --- |
| `--jar <file>` | paperclip jar to start (required) |
| `--commands <file>` | command script, default `tools/smoke/commands.txt` |
| `--artifacts <dir>` | `server.log`, `threads.txt`, `run.txt`, `generated/`; default `tuff-server/build/smoke` |
| `--work <dir>` | parent of the throwaway server dir, default the system temp dir |
| `--cache-dir <dir>` | persistent paperclip cache, default `tuff-server/build/smoke-cache`; see below |
| `--seed-cache <dir\|file>` | copy a local vanilla server jar into an empty cache (sha256 checked) |
| `--java <file>` | java executable, default the one running the script |
| `--timeout-seconds <n>` | start-up budget, default 300 |
| `--command-timeout-seconds <n>` | budget for one command answer, default 60 |
| `--exit-timeout-seconds <n>` | shutdown budget, default 120 |
| `--settle-seconds <n>` | pause between `Done (` and the first command, default 3 |
| `--keep` | keep the throwaway server dir |

Exit codes: `0` everything held, `1` an assertion failed, `2` the harness could not do the work
(bad arguments, missing jar). A failure always ends with the last 100 lines of the server log and
the path of the full log, never with a bare timeout.

## The vanilla jar cache

Paperclip does not carry the vanilla server jar. On the first start in a fresh directory it downloads
`mojang_<version>.jar` (~62 MB) from `piston-data.mojang.com`, and it keeps that jar, the libraries it
unpacked and the patched server under its base directory. The harness sets that base directory
(`-DbundlerRepoDir`) to `--cache-dir`, which is outside the throwaway server directory, so a repeat run
starts without any network access:

| Path under `--cache-dir` | What it holds |
| --- | --- |
| `cache/mojang_<version>.jar` | the vanilla server jar, ~62 MB: the only download |
| `libraries/**` | the libraries unpacked from the paperclip jar |
| `versions/**` | the unpacked and patched server jar |

A cold cache (directory missing or empty) prints `cache: ... (miss)`, downloads once, and takes the
usual start-up time. Every later run prints `cache: ... (hit)`, fetches nothing, and is faster by
roughly the download. The harness does not take the hit on trust: it records the size and mtime of the
cached jar before the start and fails with `the cache was a hit, but ...: it was downloaded again` if
either changed during the run.

Invalidation is paperclip's own and it is hash based, not time based. The jar names the file, its url
and its sha256 in `META-INF/download-context`; every file under the cache directory is hashed against
the jar's own lists before it is used (`cache/mojang_<version>.jar` against the download context,
`libraries/**` and `versions/**` against `libraries.list` and `versions.list`). A file with the wrong
hash is deleted and fetched or extracted again, so a stale, truncated or swapped jar can never be
served, and an old cache directory never has to be cleaned by hand. A minecraft or paper bump changes
the file name and the hash, so the first run after the bump is a miss and pays one download.

The default location is under `tuff-server/build/`, so `clean` removes it as well: the run after a
`clean` is a cold one. That is the only way it goes cold on its own.

CI caches exactly that directory with `actions/cache`, keyed by the sha256 from the download context of
the jar that was just built:

```bash
unzip -p tuff-server/build/libs/tuff-paperclip-*.jar META-INF/download-context | cut -f1
```

A minecraft or paper bump produces a different hash, so the run lands on a fresh key and pays one
download instead of restoring a jar the build no longer wants. The workflow step is in
`.github/workflows/build.yml` (`Restore the vanilla server jar`).

Nothing else is shared between runs: the world, `server.properties`, the config files and the log stay
in the throwaway directory, one per run, and the cache directory holds no state of the server.

On a machine that cannot reach Mojang, `--seed-cache <dir|file>` copies a local jar into the cache
before the start and refuses it unless its sha256 matches the download context. It is only consulted
when the cache has no valid jar; a warm cache ignores it and says so.

## Artifacts

`tuff-server/build/smoke/` is recreated at the start of every run:

```text
server.log            the whole console, exactly what the server wrote
threads.txt           jcmd Thread.print taken before the stop
run.txt               the harness transcript: commands, answer times, assertion results
generated/            the server.properties and config files this run was given
```

CI uploads that directory as the `smoke-run` artifact even when the job fails.

## The command script

`tools/smoke/commands.txt` owns the commands and the expectations, so a reviewer reads one text file
instead of a shell string. Directives:

```text
# expect-start: <regex>   must be in the log before the first command is sent
# expect-stop:  <regex>   must be in the log by the time the process exits
# forbid:       <regex>   must not match any log line
# expect-file:  <glob>    at least one non-empty file must match, relative to the server dir
```

A command line is one console command, optionally followed by `=> <regex>` - the answer to that
command has to match it. The leading `/` is there for the reader; the console receives the bare
command, because that is how console input works. `=> exit` marks the last line: the harness waits
for the process to leave instead of for a marker.

To add a command, add one line:

```text
/tuff compute tasks => Tuff compute tasks:
```

and nothing else. The harness sends it, sends the marker, and fails with the log tail if either the
marker or the regex does not show up within `--command-timeout-seconds`. Add a `# forbid:` or
`# expect-file:` line only when the new command needs it.

## Known stand noise

These lines are expected and are deliberately not failures:

- `[ERROR]: No key layers in MapLike[{}]` - vanilla parsing of the flat generator settings on the
  first world creation, one line, before the Tuff hooks run. This is why the smoke does not ban
  every `ERROR` line: it bans `ERROR]: [Tuff/...` and any `at kz.bejiihiu.tuff` stack frame instead.
- `oshi ... Pdh call failed`, `SERVER IS RUNNING IN OFFLINE/INSECURE MODE`, `Advanced terminal
  features are not available` - environment warnings of a headless `online-mode=false` stand.

Two facts about the artifact:

- the paperclip jar downloads the vanilla server jar (~62 MB) from Mojang the first time it starts
  against an empty cache directory; every other library is already inside the jar. The cache and its
  invalidation are described above.
- `_version: 31` in the generated `config/paper-global.yml` is the schema version of the paper build
  this repository pins. It has to move together with an upstream schema bump, otherwise paper runs
  its migration transformations over a file that does not contain the keys they expect.

## Cost

Measured on the developer machine (Windows 11, 16 cores, Temurin 25), two runs of the same tree:

| Phase | Cold (empty cache) | Warm (cache hit) |
| --- | --- | --- |
| start-up, including the download when cold | 49.9 s | 33.5 s |
| eight commands | 3.3 s | 3.4 s |
| thread dump | ~0.2 s | ~0.2 s |
| `stop` and exit | 0.5 s | 1.0 s |
| **whole run** | **56.2 s** | **40.0 s** |

The download is the ~12 s difference; the rest of start-up is paperclip unpacking the jar, applying the
patch and generating a flat world, and that part stays. Both numbers were taken with another build on
the same box, which is why start-up wanders between 33 and 50 s across runs - it is what
`--timeout-seconds` exists for. On a 4 core CI runner expect a minute or a bit more for the first run
on a new download context and the warm cost after that; the step has a 25 minute slot, and the harness
itself fails at 300 s of start-up instead of hanging.

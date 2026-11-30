# Tuff

[![Build](https://img.shields.io/github/actions/workflow/status/bejiihiu/tuff/build.yml?branch=ver/26.3.x&label=build)](https://github.com/bejiihiu/tuff/actions)
[![License: GPL v3](https://img.shields.io/badge/license-GPLv3-blue.svg)](./PATCHES-LICENSE)

<div align=center>
    <p><b>Tuff</b> is a fork of <a href="https://github.com/PaperMC/Folia">Folia</a>, which itself is a fork of
    <a href="https://github.com/PaperMC/Paper">Paper</a>. Folia adds regionised multithreading to the dedicated server; Tuff keeps
    all of that machinery untouched and builds its own stuff on top of it.</p>
</div>

## What Tuff changes

Tuff is a **branding + feature** layer over Folia. Upstream Folia (and therefore Paper) is merged regularly, so everything
inside `io.papermc.paper.threadedregions.*`, the `folia-supported` plugin flag, the `folia:*` ticket ids and the rest of the
Folia internals are exactly the same as upstream. No renames, no "hidden" Folia.

On top of that, Tuff ships:

- its own server identity (`Brand-Name: Tuff`, `Brand-Id: kz.bejiihiu:tuff`, `tuff-bundler` / `tuff-paperclip` jars);
- an update checker that asks [our GitHub releases](https://github.com/bejiihiu/tuff/releases) instead of PaperMC's fill API.
  This is egress, so it is opt-out: `-Dtuff.disableVersionCheck=true` stops every request, and Paper's own
  `update-checker.enabled` still gates the startup line - see [`docs/update-checker.md`](docs/update-checker.md);
- bStats reporting pointed at Tuff's own service id, never another server's page. It is egress too, and the
  shipped `bstats.plugin-id` is `0`, which means no request, no thread and no folder. Set the id in
  `config/tuff.yml` to send data - see [`docs/bstats.md`](docs/bstats.md);
- a home for new systems in the `kz.bejiihiu.tuff` package. That code lives in `tuff-server/src/main/java`, outside of the patch stack,
  so it never gets in the way of upstream updates.

## Building

You need Git and a JDK. Gradle picks up JDK 25 through the toolchain resolver, so a local JDK 21 install is fine.

```bash
git clone https://github.com/bejiihiu/tuff.git
cd tuff
./gradlew applyAllPatches                     # decompiles Minecraft and applies the patch stack
./gradlew build                               # compiles and tests every module
./gradlew :tuff-server:createPaperclipJar     # the runnable tuff-paperclip-<version>.jar
```

Windows: use `gradlew.bat` (or the helper scripts `patch.bat` / `rb.bat`). Make sure `git config --global core.autocrlf false`
is set before the first build, otherwise checkstyle fails on CRLF in the generated sources.

Downloads for people who just want to run a server are on the
[releases page](https://github.com/bejiihiu/tuff/releases).

## Maintenance

Tuff merges [Folia](https://github.com/PaperMC/Folia) directly; Paper arrives through the `paperRef` that
Folia pins, so there is one upstream and one merge. The fork keeps Folia's patch stack intact and appends
its own patches at the end, which is what makes the update mechanical.

Merging a new upstream state, rebuilding the patch stack and verifying the result (build, tests, paperclip
jar, smoke run, rollback) is documented in [`docs/upstream.md`](docs/upstream.md).

## Using the API

`tuff-api` is published to GitHub Packages, but only from a release. The version on Packages is the release
build number: `26.3.build.<N>-stable`, where `<N>` matches the release tag `v26.3.build.<N>`. There is no
`-SNAPSHOT` coordinate on Packages.

```kotlin
repositories {
    maven("https://maven.pkg.github.com/bejiihiu/tuff") {
        credentials {
            username = "your-github-name"
            password = System.getenv("GITHUB_TOKEN") // needs read:packages
        }
    }
}

dependencies {
    compileOnly("kz.bejiihiu.tuff:tuff-api:26.3.build.<N>-stable")
}
```

`tuff-api` depends on `tuff-compute` through `api`, so that one coordinate pulls the engine in too.

For local plugin development, skip Packages entirely:

```bash
./gradlew publishToMavenLocal
```

That publishes the working tree into `~/.m2` as `26.3.local-SNAPSHOT`; point `mavenLocal()` at it and use the
same coordinates. That version comes from `BUILD_NUMBER` being unset, which is the local default — the release
workflow always sets it, so a `-SNAPSHOT` build only exists on your machine unless you push it somewhere.

Publishing from CI happens in `.github/workflows/release.yml` and uses the `tuffUsername` / `tuffPassword`
Gradle properties (`GITHUB_TOKEN` under the hood).

## Tuff compute

Tuff has a shared compute scheduler for CPU-bound work: priorities with aging, per-consumer quotas and
fair-share weights, a bounded queue, a virtual-thread lane for blocking work, metrics and JFR.
Plugins reach it through `TuffCompute` and hand results back to the owning region with `ComputeHandoff`; the
configuration lives in `config/tuff.yml`. The engine is not a switch: it starts with the server and every
key in its section is a limit. Chunk generation uses it too: the body of a parallel-capable generation
stage rents a compute worker, while area-dependent stages and all ordering stay on Moonrise — see
[the rental](docs/compute/chunk-generation.md) and [the boundary](docs/compute/chunk-system.md). Start with
[`docs/compute/`](docs/compute/README.md) and the server presets in [`tuning.md`](docs/compute/tuning.md).

## Thread management (UTMI)

Tuff also has a unified thread layer: one registry of every execution pool, one CPU budget ledger, a
central thread factory and one metrics view over the threads the server already runs. It manages the
region pool and the compute pool and observes the rest: Folia's tick threads keep their class and their
scheduling, the compute engine keeps its queue and priorities, and each tick body is accounted by the
factory while the thread stays Folia's. The `/tuff threads` command lists the registered pools
with their coverage level and the reason a pool is not managed; the limits are the
`thread-management` section of `config/tuff.yml`. Start with
[`docs/utmi/`](docs/utmi/README.md): [architecture](docs/utmi/architecture.md),
[configuration](docs/utmi/configuration.md), [coverage](docs/utmi/coverage.md),
[observability](docs/utmi/observability.md), [tuning](docs/utmi/tuning.md).

## Info bars

Players can put a live indicator of the server on their own screen: heap, the tick rate and tick time of
the region they stand in, the online count and their world. `/tuff bar <ram|tps|mspt|players|world>` or
`/rambar`, `/tpsbar`, `/msptbar`, `/playersbar`, `/worldbar`; one bar per player, and the choice survives a
relogin. The bars are display preferences rather than features - every bar is always available and the
default is nothing shown - and the cadences and colour bands are the `bars` section of `config/tuff.yml`.
See [`docs/bars.md`](docs/bars.md).

## Region threading (the Folia part)

Folia groups nearby loaded chunks into an "independent region". See
[the PaperMC documentation](https://docs.papermc.io/folia/reference/region-logic) for the exact grouping rules.
Each independent region has its own tick loop, ticked at the regular Minecraft tickrate (20 TPS). The tick loops run on a
thread pool in parallel. There is no main thread anymore: each region effectively has its own "main thread" that executes
the entire tick loop.

For a server with many spread out players, this creates many spread out regions and ticks them all in parallel on a
configurable sized threadpool, so it scales well for skyblock/SMP style servers with a sizeable player count. Ideally you
want at least 16 _cores_ (not threads).

### Configuration starting point

Pre-generate your world first, then allocate threads roughly like this (based on a ~330 player peak test, tune from there):

- netty IO: ~4 per 200-300 players
- chunk system io threads: ~3 per 200-300 players
- chunk system workers (pre-generated): ~2 per 200-300 players
- leave ~20% of the cores free for GC and anything plugins spawn
- the rest goes to tick threads (`threaded-regions.threads` in the global config)

## Plugin compatibility

There is no main thread. Expect every plugin to need at least some changes to run on Folia-style threading, and plugins that
share mutable state between regions will race. Only plugins explicitly marked with `folia-supported: true` in their
`plugin.yml` are loaded at all. That flag is unchanged in Tuff, so existing Folia plugins work as-is.

Folia's own API additions (unchanged in Tuff):

- `RegionScheduler`, `AsyncScheduler`, `GlobalRegionScheduler` and `EntityScheduler` replace `BukkitScheduler`.
- `Bukkit#isOwnedByCurrentRegion` tests whether the current region owns a position or entity.
- `Entity#getScheduler` follows the entity across teleports.

Known broken upstream API (same as Folia): portals/respawn/login bits, all scoreboard API, world loading/unloading,
and `Entity#teleport` (use `teleportAsync`).

## Credits and license

Tuff would not exist without [Paper](https://github.com/PaperMC/Paper) and [Folia](https://github.com/PaperMC/Folia).
Their code, patch stack and documentation are reused under their licenses; all upstream copyright headers are kept intact.

The patch stack (`tuff-api/paper-patches`, `tuff-server/paper-patches`, `tuff-server/minecraft-patches`) is licensed under the
GNU General Public License v3, see [`PATCHES-LICENSE`](./PATCHES-LICENSE). If you distribute a Tuff build, you must also make
the corresponding source available.

Paper, Folia and their logos are property of PaperMC. Tuff is not affiliated with or endorsed by PaperMC.

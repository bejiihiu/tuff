# bStats

Tuff can send anonymous usage statistics to [bStats](https://bstats.org), the same service most
plugins use. Nothing leaves the machine until you put a service id in the
configuration: the shipped id is `0`, which means no egress of any kind.

This page describes what is sent, how to enable it, how to get an id and how to stop it for
good.

## Configuration

The switch lives in `config/tuff.yml`:

```yaml
bstats:
  plugin-id: 0
```

- `0` (the default) means no reporting at all: no request, no timer, no thread, and no
  `plugins/bStats` folder is created.
- A positive number is the bStats service id of the Tuff page you want the data to land on.
- Anything else - a negative number, a word, a decimal - is rejected with one line in the log and
  treated as `0`.

The key is read once at startup, right after `config/tuff.yml` is loaded, so changing it needs a
restart.

Tuff also honours the opt-out every bStats service shares:

```yaml
# plugins/bStats/config.yml
enabled: false
```

With that file set to `false`, Tuff sends nothing even when an id is configured. The same file holds
the anonymous `serverUuid` bStats uses to tell one server from another; Tuff creates it on first use
and never puts anything else in it.

## Getting an id

1. Register the server software on bStats (the "add plugin" flow at <https://bstats.org/add-plugin>).
2. Copy the numeric id from <https://bstats.org/what-is-my-plugin-id>.
3. Put it into `bstats.plugin-id` and restart the server.

bStats routes a submission by that id, so a wrong number sends Tuff data to somebody else's page.
Check it before you restart.

## What is sent

One JSON body, gzipped, `POST`ed to `https://bstats.org/api/v2/data/bukkit`:

| Field | Content |
| --- | --- |
| `service.id` | the id from `bstats.plugin-id` |
| `service.pluginVersion` | the Tuff build, e.g. `26.3.build.42` |
| `bukkitName` | `Tuff` |
| `bukkitVersion` | the full server version string |
| `playerAmount` | players online at submission time |
| `onlineMode` | whether the server authenticates against Mojang |
| `javaVersion`, `osName`, `osArch`, `osVersion`, `coreCount` | the runtime and the machine |
| `serverUUID` | the anonymous id from `plugins/bStats/config.yml` |
| `metricsVersion` | `Tuff/1` |
| `service.customCharts` | `minecraft_version`, `tuff_version`, `online_mode`, `java_version`, `players` |

Never sent: player names or uuids, IP addresses, chat, world names, plugin lists, seeds, file paths.

## Timing and failures

- The first submission is 3-6 minutes after startup, then one every 30 minutes. The jitter and the
  cadence are what bStats asks every implementation for, so they are not configurable.
- The timer runs on one daemon thread, the request is bounded by a 10 second timeout, and the
  response body is read to a fixed cap. Starting reporting never delays the boot, and the daemon
  thread cannot hold up the shutdown.
- Server stop closes the reporter once: the wait between submissions is interrupted and nothing is
  sent afterwards. The timer is not reused, so the in-process `/restart` path builds a fresh one and
  one process never ends up with two reporting threads.
- If the network is down, DNS is broken or bStats answers with an error, the submission is dropped
  and (when `logFailedRequests: true` is set in `plugins/bStats/config.yml`) logged once. No
  exception reaches the server, and nothing is retried before the next window.

## Disabling it completely

Set `bstats.plugin-id: 0` and restart. That is the whole procedure - Tuff does not create the bStats
folder, does not start a thread and does not open a connection. If you already have an id set, you
can additionally set `enabled: false` in `plugins/bStats/config.yml` to silence bStats for every
service on the server.

## Tests

The consent rules, the payload and the failure paths are covered without a network: temp
configuration files and a fake transport.

```bash
./gradlew :tuff-server:test
```

The whole server test task has to run because this build only compiles `*TestSuite` entry points and
Gradle cannot narrow those with `--tests` - the filter matches ordinary test classes, not JUnit
Platform suites.

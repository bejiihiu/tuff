# Info bars

Tuff can show a small live indicator of the server's health on a player's screen: heap, the tick rate of
the region they stand in, the region's tick time, how many players are online and what their world is
doing. A player turns one on with a command; it is a display preference of that player, not a server
feature, so every bar is always available and the default is nothing shown.

## Commands and permissions

| Command | What it does | Permission |
| --- | --- | --- |
| `/tuff bar <ram\|tps\|mspt\|players\|world>` | Toggles your own bar | `tuff.command.bar` (everyone by default) |
| `/tuff bar <bar> <player>` | Toggles another player's bar | `tuff.command.bar.others` (operators by default) |
| `/rambar`, `/tpsbar`, `/msptbar`, `/playersbar`, `/worldbar` | The same forms as aliases | the same two |

- One bar per player: turning on a second one replaces the first.
- A choice survives a relogin. It is stored in `config/tuff-bars.json`, keyed by player uuid; delete that
  file to reset everyone to "nothing shown".
- `ram`, `tps` and `mspt` draw a bossbar with a fill and a colour; `players` and `world` draw an actionbar
  line.

## What each bar shows

| Bar | Line | Filled by |
| --- | --- | --- |
| `ram` | heap used / max in GiB and a percentage | the heap fraction |
| `tps` | tick rate with the chunk the player stands in and the window | tps over twenty |
| `mspt` | milliseconds per tick | the tick time over fifty |
| `players` | online / slots | the occupancy |
| `world` | world, in-game clock, coordinates and weather | the share of the world's day |

The tps and mspt bars are about the **region** the player stands in, not the whole server. Folia keeps one
tick report per region, so two players in different regions can legitimately see different numbers; the
chunk pair in the tps line is what tells them apart. When no region owns the chunk - during a split, or
for an unloaded spot - the bar shows a dash instead of inventing a number.

The mspt bar prints the region's own tick report when the region has one. If that report is not available
yet, it prints a number derived from the region tps with a tilde: a tick is `1000 / tps` milliseconds, so
twenty tps is the fifty millisecond budget. A tilde therefore means "at least this" - the tps window
cannot tell a two millisecond tick from a fifty millisecond one.

## Configuration

The `bars` section of `config/tuff.yml` carries cadences, the two edges of each colour band and the unit
the mspt bar prints. There are no switches in it.

```yaml
bars:
  reconcile-ticks: 40
  ram:
    interval-ticks: 20
    good-percent: 60.0
    medium-percent: 80.0
  tps:
    interval-ticks: 20
    window: 1m            # 5s, 15s, 1m, 5m or 15m
    good: 18.0
    medium: 15.0
  mspt:
    interval-ticks: 20
    badge: ms
    good-millis: 40.0
    medium-millis: 50.0
  players:
    interval-ticks: 40
  world:
    interval-ticks: 40
```

A value that cannot be used falls back to its default with one line in the log; a swapped threshold pair
is put back in order. The section is read once at startup, so a change needs a restart.

## How it stays inside the Folia rules

Every read of a player's state and every packet happens on that player's own task queue, the only thread
that may touch them: the location for the region tps, the world for the clock, and the bossbar itself. The
heap is the only sampled value, and it is sampled once for everybody on the shared async scheduler; region
threads only read the snapshot. A lightweight reconcile runs on the global region scheduler and only
compares the online player list with the running tasks, which is what starts a bar for a player who just
joined and stops it for one who left. Nothing in this subsystem creates a thread.

## Porting and attribution

The design and a large part of this implementation were ported from the owner's ServerCore plugin,
[github.com/bejiihiu/servercore](https://github.com/bejiihiu/servercore): its `bars` package and the
`EntityScheduler` repeat pattern. The network bar, the PlaceholderAPI export and the theme/locale layer of
that project are intentionally not part of this build.

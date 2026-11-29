# Update checker

Tuff tells operators when a newer Tuff build exists, both in the startup log and in `/version`. This
page describes where the information comes from, how a build is compared with a release, and what
happens when the answer is not there.

## Source

Tuff releases live in this repository, so the check asks the GitHub releases API and nothing else:

```
GET https://api.github.com/repos/bejiihiu/tuff/releases/latest
Accept: application/vnd.github+json
```

PaperMC's fill API and the Folia build pages are not used. `/releases/latest` returns the newest
published release that is neither a draft nor marked as a pre-release, which is exactly the build a
stable server should be pointed at.

The release workflow tags `v26.3.build.<N>` and the jar carries the gradle version
`26.3.build.<N>-stable`, so the tag and the jar describe the same build.

## What is compared

The check has two sides:

- **Local build** — `Build-Number` from the jar manifest, plus `Specification-Version`
  (`26.3.build.<N>-stable`, or `26.3.local-SNAPSHOT` for a jar built without `BUILD_NUMBER`).
- **Remote release** — the `tag_name` from the API, parsed into `<minecraft line>.build.<N>[-<channel>]`.

Rules, in order:

| Situation | Result |
| --- | --- |
| No `Build-Number` (a jar someone built locally, `26.3.local-SNAPSHOT`) | no comparison at all, no request is made |
| The release is on another Minecraft line (`26.4.build.5` against `26.3.build.42`) | "no update information" |
| Release build number is lower than the local one | up to date |
| The same build number on the same or a lower channel | up to date |
| The same build number on a higher channel (`42-beta` → `42-stable`) | update available |
| A higher build number on a pre-release channel, local build is stable | reported as a pre-release, not pushed as an update |
| A higher build number on a pre-release channel, local build is also a pre-release | update available |
| A higher build number on a final channel | update available |

Channel ranking is deliberately blunt: `stable`, `release` and `final` are final; `beta`, `rc`,
`pre`, and everything else are pre-releases; a tag without a suffix is neither. A stable build
outranks the beta of the same number, and a pre-release is never suggested to a stable build. A
release is also treated as a pre-release when GitHub says so, even if the tag has no suffix.

A build that cannot be ordered is never compared: an unversioned jar and the `local-SNAPSHOT` version
produce "running a locally built Tuff" instead of a claim about updates.

## Failures and the 404 case

| Answer | Meaning | Message |
| --- | --- | --- |
| HTTP 200 with a Tuff tag | a release exists | compared per the table above |
| HTTP 404 | the repository has no published final release yet (or is gone) | "no update information" |
| HTTP 403/429 | GitHub rate limit | one log line, then "no update information" |
| other status, timeout, connection failure, malformed json | the answer is not usable | one log line, then "no update information" |

No failure path can produce "a newer build is available". Each distinct failure is logged once per
process; the same broken request is not repeated in the log and, thanks to the cache, not repeated
against the network right away.

## Timing

- The startup check runs on the server's async executor; the boot sequence never waits for it.
- The request is bounded: 5 s to connect, 10 s for the whole exchange.
- A successful lookup is cached for 10 minutes; a failed one for 1 minute. `/version` and the startup
  check share the cache.
- `/version` asks for its own message at most every 10 minutes too (the upstream cache window).

## Turning it off

The update check is outbound traffic, so it has an explicit switch:

```bash
java -Dtuff.disableVersionCheck=true -jar tuff-paperclip-<version>.jar
```

With that property set, Tuff never contacts GitHub: the startup line says the check is disabled and
`/version` says the same without a request.

Two upstream gates still apply to the startup line only, exactly as before:
`-Dpaper.disableStartupVersionCheck` and `update-checker.enabled` in the Paper global configuration.
They do not silence `/version`; `tuff.disableVersionCheck` does.

## Tests

The decision table and the HTTP handling are covered without a network: a fake transport returns
scripted 200/403/404 answers, timeouts and garbage json. The classes live in the server test source set
and are selected by its suite classes.

```bash
./gradlew :tuff-server:test
```

There is no working way to filter a single suite from the command line here: the test task
registers only `**/**TestSuite.class`, and Gradle's `--tests` pattern does not select a JUnit Platform
Suite, so it reports "no tests found" even with a fully qualified name. Run the module, or narrow the
classes with a temporary init script.

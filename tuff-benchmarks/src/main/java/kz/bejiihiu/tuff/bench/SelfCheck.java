package kz.bejiihiu.tuff.bench;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Checks the pure parts of the harness without starting a server.
 *
 * <p>Parsing, statistics, guardrails and configuration decide what a report says, so a defect there
 * would be invisible in a successful run: the numbers would simply be wrong. This command exercises
 * them with known inputs and fixed expectations, and is the cheapest check to run after a change to
 * the analyzer.
 *
 * <p>It also holds the two rules that keep the stand honest. A generated {@code tuff.yml} is validated
 * against the shipped schema, so a key the product deleted cannot come back; and an arm is rebuilt from
 * what a run recorded about itself, so a run that was not the experiment it names is refused instead of
 * being pooled. Both checks fail the build through the {@code benchSelfCheck} task.
 *
 * <p>It is a plain Java check on purpose: this module has no test source set (docs/bench/README.md
 * explains why a plain JUnit class would never run here), so the checks live in the harness itself and
 * are reachable both from the command line and from Gradle.
 */
final class SelfCheck {

    private SelfCheck() {
    }

    /**
     * Runs every check.
     *
     * @return {@code 0} when every check passed, {@code 2} otherwise
     */
    static int run() {
        int failures = 0;
        failures += check("json round trip", SelfCheck::jsonRoundTrip);
        failures += check("json rejects garbage", SelfCheck::jsonRejectsGarbage);
        failures += check("statistics", SelfCheck::statistics);
        failures += check("bootstrap is deterministic", SelfCheck::bootstrapDeterministic);
        failures += check("guardrails", SelfCheck::guardrails);
        failures += check("sample parser", SelfCheck::sampleParser);
        failures += check("jfr per tick events", SelfCheck::jfrEvents);
        failures += check("arm design", SelfCheck::armDesign);
        failures += check("generated tuff.yml against the schema", SelfCheck::configSchema);
        failures += check("paper-global scheduler edit", SelfCheck::paperGlobal);
        failures += check("scenario is deterministic", SelfCheck::scenarioDeterminism);
        failures += check("profile load is enforced", SelfCheck::profileLoad);
        failures += check("map carrier drives updates", SelfCheck::mapCarrier);
        failures += check("manifest reproduces the arm", SelfCheck::armReproducible);
        failures += check("analysis with the new arms", SelfCheck::analysisWithNewArms);
        if (failures == 0) {
            System.out.println("self-check: ok");
            return 0;
        }
        System.err.println("self-check: " + failures + " check(s) failed");
        return 2;
    }

    private interface Check {

        void run() throws Exception;
    }

    private static int check(final String name, final Check check) {
        try {
            check.run();
            System.out.println("ok   " + name);
            return 0;
        } catch (final AssertionError failure) {
            System.err.println("FAIL " + name + ": " + failure.getMessage());
            return 1;
        } catch (final Exception failure) {
            System.err.println("FAIL " + name + ": " + failure);
            return 1;
        }
    }

    private static void jsonRoundTrip() throws IOException {
        final Map<String, Object> source = new LinkedHashMap<>();
        source.put("text", "quote \" backslash \\ newline \n tab \t");
        source.put("number", 42);
        source.put("fraction", 0.125d);
        source.put("unknown", Double.NaN);
        source.put("flag", true);
        source.put("list", List.of("a", 1, false));
        source.put("nested", Map.of("k", "v"));
        final Path file = Files.createTempFile("tuff-bench-json", ".json");
        try {
            Json.write(file, source);
            @SuppressWarnings("unchecked")
            final Map<String, Object> back = (Map<String, Object>) Json.read(file);
            require(source.get("text").equals(back.get("text")), "string changed: " + back.get("text"));
            require(Json.integer(back, "number", -1L) == 42L, "integer changed");
            require(Json.number(back, "fraction", -1.0d) == 0.125d, "fraction changed");
            require(Double.isNaN(Json.number(back, "unknown", Double.NaN)), "NaN must come back as NaN");
            require(Json.bool(back, "flag", false), "boolean changed");
            require(back.get("list") instanceof List<?> list && list.size() == 3, "list changed");
            require(back.get("nested") instanceof Map<?, ?> nested && "v".equals(nested.get("k")), "map changed");
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static void jsonRejectsGarbage() {
        for (final String broken : List.of("{", "{\"a\":}", "[1,]", "nul", "{\"a\":1}x")) {
            try {
                Json.parse(broken);
                throw new AssertionError("accepted malformed document: " + broken);
            } catch (final IllegalArgumentException expected) {
                // the only acceptable answer
            }
        }
    }

    private static void statistics() {
        final double[] values = {1.0d, 2.0d, 3.0d, 4.0d};
        require(Stats.mean(values) == 2.5d, "mean");
        require(Stats.median(values) == 2.5d, "median");
        require(Math.abs(Stats.median(new double[] {5.0d, 1.0d, 3.0d}) - 3.0d) < 1e-9, "odd median");
        require(Math.abs(Stats.percentile(values, 0.5d) - 2.0d) < 1e-9, "p50 nearest rank");
        require(Stats.percentile(values, 1.0d) == 4.0d, "max percentile");
        require(Math.abs(Stats.standardDeviation(values) - 1.290_994_448_735_763_8d) < 1e-9, "sample sd");
        require(Double.isNaN(Stats.mean(new double[0])), "empty mean must be NaN");
    }

    private static void bootstrapDeterministic() {
        final double[] left = {1.0d, 2.0d, 3.0d, 4.0d, 5.0d};
        final double[] right = {0.5d, 1.0d, 1.5d, 2.0d, 2.5d};
        final Stats.Interval first = Stats.bootstrapDifference(left, right, 2_000, 7L);
        final Stats.Interval second = Stats.bootstrapDifference(left, right, 2_000, 7L);
        require(first.equals(second), "same seed must produce the same interval");
        require(first.finite() && first.low() > 0.0d, "a clear positive difference must exclude zero");
        require(Math.abs(first.mean() - 1.5d) < 1e-9, "point estimate");
    }

    private static void guardrails() throws IOException {
        final Path clean = Files.createTempFile("tuff-bench-clean", ".log");
        final Path dirty = Files.createTempFile("tuff-bench-dirty", ".log");
        final Path rejected = Files.createTempFile("tuff-bench-rejected", ".log");
        try {
            Files.writeString(clean, """
                [12:00:00 INFO]: Done (3.1s)! For help, type "help"
                [12:00:01 INFO]: [Tuff/Kairos] Kairos: elastic fund min 2, max 4
                """, StandardCharsets.UTF_8);
            Files.writeString(dirty, """
                [12:00:00 INFO]: Done (3.1s)! For help, type "help"
                [12:00:10 ERROR]: [FoliaWatchdogThread] Global region has not responded in 5.2008377s
                """, StandardCharsets.UTF_8);
            Files.writeString(rejected, """
                [12:00:00 INFO]: Done (3.1s)! For help, type "help"
                [12:00:05 ERROR]: Unknown or incomplete command, see below for error
                """, StandardCharsets.UTF_8);
            require(Guardrails.inspect(clean, 0).clean(), "a clean log must be clean");
            final Guardrails.Result dirtyResult = Guardrails.inspect(dirty, 0);
            require(dirtyResult.reasons().contains("watchdog_dump"), "a watchdog line must be a dump");
            require(dirtyResult.evidence().get("watchdog_dump").contains("has not responded"), "evidence line");
            require(Guardrails.inspect(clean, 1).reasons().contains("exit_code=1"), "non-zero exit is a failure");
            require(
                Guardrails.inspect(rejected, 0).reasons().contains("command_rejected"),
                "a setup command the server rejects must invalidate the run: the load was never built"
            );
        } finally {
            Files.deleteIfExists(clean);
            Files.deleteIfExists(dirty);
            Files.deleteIfExists(rejected);
        }
    }

    private static void sampleParser() throws IOException {
        final Path log = Files.createTempFile("tuff-bench-samples", ".log");
        try {
            Files.writeString(log, """
                [12:00:00 INFO]: [Server] BENCH-SAMPLE 0 warmup
                [12:00:00 INFO]: [Server] regions 2 / avg MSPT 1.2 ms / min TPS 19.8 / lag 0% (0 of 2)
                [12:00:00 INFO]: [Server] ticks: 5s max 4.1 ms, 15s avg 1.0 ms max 6.0 ms; entities 60 / players 0 / chunks 338
                [12:00:00 INFO]: [Server] fund: min 2, live 3, target 3, max 4; elasticity on, ceiling source: test
                [12:00:00 INFO]: [Server] queue: 0 queued, 2 awaiting, 1 executing; tick wait avg 0.0 ms, max 0.0 ms; overdue 0 (threshold 100 ms)
                [12:00:01 INFO]: [Server] BENCH-SAMPLE 1 measure
                [12:00:01 INFO]: [Server] regions 2 / avg MSPT unknown / min TPS unknown / lag 0% (0 of 2)
                """, StandardCharsets.UTF_8);
            final List<SampleParser.SampleMark> marks = List.of(
                new SampleParser.SampleMark(0L, "warmup", 1_000L, 0L),
                new SampleParser.SampleMark(1L, "measure", 2_000L, 1_000L)
            );
            final List<Sample> samples = SampleParser.parse(log, marks).samples();
            require(samples.size() == 2, "two marks must yield two samples");
            final Sample first = samples.getFirst();
            require(first.region().regions() == 2, "region count");
            require(Math.abs(first.region().averageMspt5s() - 1.2d) < 1e-9, "average mspt");
            require(Math.abs(first.region().maximumMspt5s() - 4.1d) < 1e-9, "worst tick");
            require(first.region().entities() == 60L, "entities");
            require(first.fund().present() && first.fund().live() == 3, "fund live");
            require(first.fund().executing() == 1, "fund executing");
            require(Double.isNaN(samples.get(1).region().averageMspt5s()), "unknown must stay NaN");
        } finally {
            Files.deleteIfExists(log);
        }
    }

    private static void jfrEvents() throws IOException {
        final String document = """
            {
              "recording": {
                "events": [{
                  "type": "tuff.scheduler.Tick",
                  "values": {
                    "startTime": "2026-01-01T00:00:02+00:00",
                    "regionId": 7,
                    "tickId": 11,
                    "origin": "EDF",
                    "scheduledStartNanos": 50000000,
                    "startNanos": 50400000,
                    "endNanos": 51000000,
                    "missedPeriods": 1,
                    "catchUpTicks": 0,
                    "skipped": 0,
                    "executedNanos": 600000
                  }
                }, {
                  "type": "tuff.scheduler.Tick",
                  "values": {
                    "startTime": "2026-01-01T00:00:02+00:00",
                    "regionId": 8,
                    "tickId": 12,
                    "origin": "EDF",
                    "scheduledStartNanos": 100000000,
                    "startNanos": 150500000,
                    "endNanos": 151000000,
                    "missedPeriods": 2,
                    "catchUpTicks": 0,
                    "skipped": 1,
                    "executedNanos": 500000
                  }
                }, {
                  "type": "tuff.scheduler.Tick",
                  "values": {
                    "startTime": "2026-01-01T00:00:00+00:00",
                    "regionId": 1,
                    "tickId": 1,
                    "scheduledStartNanos": 0,
                    "startNanos": 1000,
                    "endNanos": 2000,
                    "missedPeriods": 0,
                    "catchUpTicks": 0,
                    "skipped": 0,
                    "executedNanos": 1000
                  }
                }, {
                  "type": "tuff.scheduler.Fund",
                  "values": {
                    "startTime": "2026-01-01T00:00:02+00:00",
                    "minThreads": 2,
                    "liveThreads": 3,
                    "targetThreads": 3,
                    "maxThreads": 4,
                    "queuedTicks": 1,
                    "awaitingTicks": 2,
                    "executingTicks": 1,
                    "overdueTicks": 0,
                    "spawned": 1,
                    "retired": 0
                  }
                }]
              }
            }
            """;
        final long from = java.time.OffsetDateTime.parse("2026-01-01T00:00:01+00:00")
            .toInstant()
            .toEpochMilli();
        final long to = java.time.OffsetDateTime.parse("2026-01-01T00:00:03+00:00")
            .toInstant()
            .toEpochMilli();
        final JfrTicks.Result result = JfrTicks.parseJson(document, from, to);
        require(result.ticks().size() == 2, "only the ticks inside the window must be kept");
        require(result.fund().size() == 1, "the fund pass inside the window must be kept");
        final JfrTicks.Tick onTime = result.ticks().get(0);
        require(onTime.regionId() == 7L, "region id");
        require(onTime.origin().equals("EDF"), "origin is read from the event");
        require(onTime.lagExact(), "the event carries the pre-advance deadline, so every lag is exact");
        require(onTime.lagNanos() == 400_000L, "lag is start minus the pre-advance deadline");
        require(!onTime.hardMiss(JfrTicks.TICK_PERIOD_NANOS), "an on-time tick is not a hard miss");
        final JfrTicks.Tick behind = result.ticks().get(1);
        require(behind.missedPeriods() == 2L, "periods ahead are kept");
        require(behind.lagNanos() == 50_500_000L, "a body that started after its deadline has a positive lag");
        require(behind.hardMiss(JfrTicks.TICK_PERIOD_NANOS), "more than one period behind is a hard miss");
        require(behind.skipped() == 1L, "skipped periods");
        final JfrTicks.Fund pass = result.fund().getFirst();
        require(pass.live() == 3 && pass.queued() == 1, "fund counters");
        require(pass.spawned() == 1L, "fund spawn counter");
    }

    private static void armDesign() {
        final List<Arm> arms = Arm.suite();
        require(arms.size() == 4, "the design has two schedulers and one repeat each");
        require(Arm.baseline() == Arm.EDF, "the baseline is EDF");
        require(Arm.treatment() == Arm.KAIROS, "the treatment is Kairos");
        int baselines = 0;
        int treatments = 0;
        int repeats = 0;
        for (final Arm arm : arms) {
            switch (arm.role()) {
                case BASELINE -> ++baselines;
                case TREATMENT -> ++treatments;
                case REPEAT -> ++repeats;
            }
            if (arm.fundHasCeiling()) {
                final Arm.Plan plan = arm.plan(2, 6, true);
                require(plan.ceiling() == 6, "a Kairos arm always has headroom: " + arm.label());
                require(plan.floor() == 2, "the floor comes from the thread count: " + arm.label());
            }
        }
        require(baselines == 1 && treatments == 1 && repeats == 2, "one baseline, one treatment, two repeats");
        require(Arm.EDF2.calibrationOf().orElseThrow() == Arm.EDF, "EDF2 repeats EDF");
        require(Arm.KAIROS2.calibrationOf().orElseThrow() == Arm.KAIROS, "KAIROS2 repeats KAIROS");
        require(Arm.EDF.calibrationOf().isEmpty(), "the baseline is not a repeat");
        final Arm.Plan baseline = Arm.EDF.plan(2, 6, true);
        final Arm.Plan repeated = Arm.EDF2.plan(2, 6, true);
        require(baseline.scheduler().equals(repeated.scheduler())
                && baseline.floor() == repeated.floor()
                && baseline.ceiling() == repeated.ceiling()
                && baseline.tickJfr() == repeated.tickJfr(),
            "a repeat must be the same configuration as the arm it calibrates");
        for (final String legacy : List.of("A", "A2", "B", "C")) {
            try {
                Arm.parse(legacy);
                throw new AssertionError("the fixed-fund arm label must be gone, but '" + legacy + "' parsed");
            } catch (final IllegalArgumentException expected) {
                // the retired design cannot be requested any more
            }
        }
        require(Arm.parse("kairos") == Arm.KAIROS, "arm labels are case insensitive");
    }

    private static void configSchema() throws IOException {
        final Path schemaFile = ConfigSchema.locate();
        final Set<String> schema = ConfigSchema.leaves(Files.readString(schemaFile, StandardCharsets.UTF_8));
        require(!schema.isEmpty(), "the shipped schema must have keys");
        require(
            schema.contains("thread-management.region-execution.metrics.jfr"),
            "the schema must still carry the per-tick switch"
        );
        for (final int threads : List.of(2, 4)) {
            for (final boolean tickJfr : List.of(true, false)) {
                final String yaml = ServerConfig.tuffYml(threads, threads + 4, tickJfr);
                final List<String> problems = ConfigSchema.violations(yaml, schema);
                require(problems.isEmpty(), "generated config violates the shipped schema: " + problems);
                require(!yaml.contains("scheduler:"), "the scheduler must not appear in tuff.yml at all");
                require(yaml.contains("threads: " + threads), "the thread count must be written");
                require(yaml.contains("max-threads: " + (threads + 4)), "the ceiling must be written");
            }
        }
        for (final String removed : ConfigSchema.REMOVED) {
            require(!schema.contains(removed), "the shipped schema still has a removed key: " + removed);
        }
        final String legacy = """
            thread-management:
              region-execution:
                kairos:
                  elastic: false
            async-compute:
              enabled: false
              consumers:
                my-plugin:
                  enabled: false
            """;
        final List<String> found = ConfigSchema.violations(legacy, schema);
        require(found.size() == 3, "every removed key must be reported, got " + found);
        require(found.get(0).contains("removed key: thread-management.region-execution.kairos.elastic"), found.get(0));
        require(found.get(1).contains("removed key: async-compute.enabled"), found.get(1));
        require(found.get(2).contains("removed key: async-compute.consumers.my-plugin.enabled"), found.get(2));
    }

    private static void paperGlobal() throws IOException {
        final List<String> source = List.of(
            "threaded-regions:",
            "  threads: 2",
            "  grid-exponent: 4",
            "  scheduler: EDF",
            "  regionizing-tick-rate: 1",
            "",
            "misc:",
            "  scheduler: untouched"
        );
        final List<String> patched = ServerConfig.patchPaperGlobalLines(source, Arm.KAIROS.scheduler(), 6, 5);
        require(patched.get(1).equals("  threads: 6"), "threads: " + patched.get(1));
        require(patched.get(2).equals("  grid-exponent: 5"), "grid: " + patched.get(2));
        require(patched.get(3).equals("  scheduler: KAIROS"), "scheduler: " + patched.get(3));
        require(patched.get(4).equals("  regionizing-tick-rate: 1"), "an unrelated key must not be edited");
        require(patched.get(7).equals("  scheduler: untouched"), "a later block must not be edited");
        try {
            ServerConfig.patchPaperGlobalLines(List.of("threaded-regions:", "  threads: 2"), "EDF", 2, 4);
            throw new AssertionError("a half written threaded-regions block must be refused");
        } catch (final IOException expected) {
            require(expected.getMessage().contains("threaded-regions"), "the refusal must name the block");
        }
    }

    private static void scenarioDeterminism() {
        final LoadSpec spec = new LoadSpec(2, 9, 1_000, 3, 4, 2, 1, 4, 4, 4, "villager");
        final String first = Scenario.fingerprint(spec, LoadProfile.FARM, 10, 20, 1_000);
        require(
            first.equals(Scenario.fingerprint(spec, LoadProfile.FARM, 10, 20, 1_000)),
            "the same options must produce the same program"
        );
        final java.util.Set<String> programs = new java.util.HashSet<>();
        for (final LoadProfile profile : LoadProfile.values()) {
            programs.add(Scenario.fingerprint(spec, profile, 10, 20, 1_000));
            final List<String> setup = profile.setup(spec);
            require(!setup.isEmpty(), profile.cli() + " must build something");
            require(setup.equals(profile.setup(spec)), profile.cli() + " setup must be stable");
            require(
                profile.periodic(spec, 3, 1_000).equals(profile.periodic(spec, 3, 1_000)),
                profile.cli() + " periodic commands must be stable"
            );
            require(
                !Scenario.program(spec, profile, 2, 2, 1_000).isEmpty(),
                profile.cli() + " must have a program"
            );
            require(
                profile.expectation(spec).minRegions() >= 1,
                profile.cli() + " must expect at least one region"
            );
        }
        require(
            programs.size() == LoadProfile.values().length,
            "each profile must be its own program, got " + programs.size() + " distinct programs"
        );
        final LoadSpec more = new LoadSpec(2, 9, 1_000, 4, 4, 2, 1, 4, 4, 4, "villager");
        require(
            !first.equals(Scenario.fingerprint(more, LoadProfile.FARM, 10, 20, 1_000)),
            "a count change must change the program"
        );
        require(Scenario.samplesIn(10, 3_000) == 4, "the sample budget rounds up");
        require(Scenario.samplesIn(0, 3_000) == 0, "a zero window has no samples");
        require(LoadProfile.steps(20, 5_000) == 4, "a beat is counted in samples, not wall clock seconds");
    }

    private static void profileLoad() {
        final LoadSpec spec = new LoadSpec(2, 9, 1_000, 3, 4, 2, 1, 4, 4, 4, "villager");
        require(LoadProfile.FARM.verify(spec, 0.0d, 0.0d, 0.0d, 0.0d).size() >= 2, "an empty world must not pass");
        require(
            LoadProfile.FARM.verify(spec, 2.0d, 0.0d, 200.0d, 0.0d).isEmpty(),
            "the planned farm must pass: " + LoadProfile.FARM.verify(spec, 2.0d, 0.0d, 200.0d, 0.0d)
        );
        require(
            LoadProfile.TRACKING
                .verify(spec, 2.0d, spec.trackEntities() * spec.areas(), 200.0d, 0.0d)
                .isEmpty(),
            "the planned walkers must pass"
        );
        require(
            LoadProfile.TRACKING.verify(spec, 2.0d, 0.0d, 200.0d, 0.0d).size() == 1,
            "missing walkers must be one reason"
        );
        require(
            LoadProfile.CHURN
                .verify(spec, 2.0d, spec.churnEntities() * spec.areas() * 3, 200.0d, 0.0d)
                .size() == 1,
            "churn must refuse more mobs than it ever summons"
        );
        require(
            LoadProfile.CHURN.verify(spec, 2.0d, spec.churnEntities() * spec.areas(), 200.0d, 0.0d).isEmpty(),
            "churn must accept its own mob count"
        );
        require(
            !LoadProfile.PATHS.verify(spec, Double.NaN, Double.NaN, Double.NaN, Double.NaN).isEmpty(),
            "an unreadable sample must not pass as load"
        );
    }

    /**
     * Proves the maps profile drives {@code MapItem.update} on its own program.
     *
     * <p>Frames and chests are the load the wave-0 profile had, and they never reach the band: a frame
     * refresh is decorations only and a chest is not ticked at all. The check therefore refuses a
     * program without a main-hand map, and counts what the accepted program must cost.
     */
    private static void mapCarrier() {
        final LoadSpec framesOnly = new LoadSpec(2, 9, 1_000, 3, 4, 2, 1, 0, 4, 4, "villager");
        require(framesOnly.mapFrames() > 0, "the refused shape still has frames, otherwise it proves nothing");
        try {
            LoadProfile.MAPS.setup(framesOnly);
            throw new AssertionError("maps without carriers must be refused: frames never tick a map");
        } catch (final IllegalArgumentException expected) {
            require(expected.getMessage().contains("carrier"), "the refusal must name the carrier");
        }

        final LoadSpec carriers = new LoadSpec(2, 9, 1_000, 3, 4, 2, 1, 4, 4, 4, "villager");
        final List<String> setup = LoadProfile.MAPS.setup(carriers);
        require(
            setup.stream().anyMatch(command -> command.contains("weapon.mainhand")),
            "setup must put a map in a main hand: " + setup
        );
        require(
            LoadProfile.MAPS.periodic(carriers, 7L, 5_000).stream().anyMatch(
                command -> command.startsWith("tp @a[limit=")
            ),
            "a sample must move the carriers: " + LoadProfile.MAPS.periodic(carriers, 7L, 5_000)
        );
        final List<String> program = Scenario.program(carriers, LoadProfile.MAPS, 10, 10, 5_000);
        require(
            program.stream().anyMatch(command -> command.contains("weapon.mainhand")),
            "the hashed program must contain the main-hand command"
        );
        require(
            program.stream().anyMatch(command -> command.startsWith("tp @a[limit=")),
            "the hashed program must contain the carrier steps"
        );

        final MapBudget budget = LoadProfile.MAPS.mapBudget(carriers, 5_000);
        require(budget.updatesPerTick() == 4, "four carriers are four update calls per tick");
        require(budget.ticksPerSample() == 100, "a five second sample is a hundred ticks");
        require(budget.rotationUpdatesPerCarrier() == 99L, "all but the step tick compute one band");
        require(budget.cascadeUpdatesPerCarrier() == 1L, "the step tick falls through the whole window");
        require(
            budget.pixelsPerSample() == 4L * (99L * 1_024L + 16_384L),
            "pixels per sample, got " + budget.pixelsPerSample()
        );
        require(budget.bandsPerSample() == 4L * (99L + 16L), "bands per sample, got " + budget.bandsPerSample());
        require(budget.updatesIn(1_800, 5_000) == 4L * 100L * 360L, "updates in a full measurement window");
        require(
            budget.updatesPerTick() > 0 && budget.pixelsPerSample() > 0,
            "a maps run with zero update calls must never be a valid plan"
        );
        final MapBudget five = LoadProfile.MAPS.mapBudget(
            new LoadSpec(2, 9, 1_000, 3, 4, 2, 1, 5, 4, 4, "villager"),
            5_000
        );
        require(five.updatesPerTick() == 5, "the carrier count is the controllable knob");
        require(LoadProfile.MAPS.expectation(carriers).minPlayers() == 4, "the run must expect its carriers");
        require(
            LoadProfile.MAPS.verify(carriers, 2.0d, 0.0d, 200.0d, 0.0d).size() == 1,
            "a maps run without connected carriers must be one reason"
        );
        require(
            LoadProfile.MAPS.verify(carriers, 2.0d, 0.0d, 200.0d, 4.0d).isEmpty(),
            "the planned maps load must pass"
        );
        require(
            !Scenario.fingerprint(carriers, LoadProfile.MAPS, 10, 10, 5_000)
                .equals(Scenario.fingerprint(
                    new LoadSpec(2, 9, 1_000, 3, 4, 2, 1, 5, 4, 4, "villager"),
                    LoadProfile.MAPS, 10, 10, 5_000
                )),
            "one more carrier must change the program hash"
        );
    }
    private static void armReproducible() {
        require(Arm.reproducible("KAIROS", "KAIROS", 2, 6), "a Kairos plan reproduces");
        require(Arm.reproducible("KAIROS", "KAIROS", 2, 2), "a Kairos fund may sit on its floor");
        require(!Arm.reproducible("KAIROS", "KAIROS", 2, 1), "a ceiling below the floor is not a plan");
        require(Arm.reproducible("EDF", "EDF", 2, 2), "an EDF ceiling is its own floor");
        require(!Arm.reproducible("EDF", "EDF", 2, 6), "EDF has no ceiling above its floor");
        require(!Arm.reproducible("EDF", "KAIROS", 2, 6), "EDF cannot have recorded Kairos");
        require(!Arm.reproducible("B", "KAIROS", 2, 2), "the fixed-fund label is gone");
        require(!Arm.reproducible("KAIROS", "KAIROS", 0, 6), "a run without threads is not a plan");

        final Arm.Plan plan = Arm.KAIROS.plan(2, 6, true);
        @SuppressWarnings("unchecked")
        final Map<String, Object> stored = (Map<String, Object>) Json.parse(Json.stringify(plan.toMap()));
        require(
            Arm.reproducible(
                Json.string(stored, "arm", ""),
                Json.string(stored, "scheduler", ""),
                (int) Json.integer(stored, "threads", -1),
                (int) Json.integer(stored, "ceiling", -1)
            ),
            "the manifest must rebuild the arm it recorded"
        );
    }

    private static void analysisWithNewArms() throws IOException {
        final Path benchDir = Files.createTempDirectory("tuff-bench-block");
        try {
            final Map<String, double[]> runsPerArm = new LinkedHashMap<>();
            runsPerArm.put("EDF", new double[] {0.010d, 0.011d});
            runsPerArm.put("EDF2", new double[] {0.010d, 0.012d});
            runsPerArm.put("KAIROS", new double[] {0.004d, 0.005d});
            runsPerArm.put("KAIROS2", new double[] {0.004d, 0.006d});
            for (final Map.Entry<String, double[]> entry : runsPerArm.entrySet()) {
                final Arm arm = Arm.parse(entry.getKey());
                int ordinal = 0;
                for (final double hardMiss : entry.getValue()) {
                    ++ordinal;
                    writeSummary(benchDir, String.format("%s-farm-%02d", arm.label(), ordinal), arm, hardMiss, arm.scheduler());
                }
            }
            final Analysis.Result result = Analysis.run(benchDir, analyzeOptions());
            require(result.gates().containsKey("G1_treatment_non_inferior"), "G1 must be evaluated");
            require(result.gates().containsKey("F1_treatment_worse_than_baseline"), "F1 must be evaluated");
            require(
                "PASS".equals(result.gates().get("G1_treatment_non_inferior")),
                "a clearly better treatment is non-inferior: " + result.gates()
            );
            require(
                "not_triggered".equals(result.gates().get("F1_treatment_worse_than_baseline")),
                "a better treatment must not trigger the stop: " + result.gates()
            );
            final String csv = Files.readString(result.table(), StandardCharsets.UTF_8);
            require(csv.startsWith("metric,arm,baseline,source"), "the table header must stay stable");
            require(csv.contains("KAIROS,EDF,"), "the treatment must be compared with the baseline");
            require(csv.contains("noise_band"), "the repeats must only calibrate");
            final String report = Files.readString(result.report(), StandardCharsets.UTF_8);
            require(report.contains("A/A calibration"), "the report must carry the calibration section");
            require(report.contains("KAIROS vs EDF"), "the report must name the comparison");

            final Path brokenDir = Files.createTempDirectory("tuff-bench-broken");
            try {
                writeSummary(brokenDir, "KAIROS-farm-01", Arm.KAIROS, 0.01d, "EDF");
                try {
                    Analysis.run(brokenDir, analyzeOptions());
                    throw new AssertionError("a Kairos label with an EDF scheduler must be refused");
                } catch (final IOException expected) {
                    require(
                        expected.getMessage().contains("arm_not_reproducible"),
                        "the refusal must name the reason: " + expected.getMessage()
                    );
                }
            } finally {
                TemplateBuilder.deleteTree(brokenDir);
            }
        } finally {
            TemplateBuilder.deleteTree(benchDir);
        }
    }

    private static BenchOptions analyzeOptions() {
        return BenchOptions.parse(new String[] {"analyze", "--bootstrap", "200"});
    }

    private static void writeSummary(
        final Path benchDir,
        final String runId,
        final Arm arm,
        final double hardMiss,
        final String scheduler
    ) throws IOException {
        final Map<String, Object> map = new LinkedHashMap<>();
        map.put("run_id", runId);
        map.put("arm", arm.label());
        map.put("profile", "farm");
        map.put("scheduler", scheduler);
        map.put("elastic", arm.fundHasCeiling());
        map.put("threads", 2);
        map.put("max_threads", arm.fundHasCeiling() ? 6 : 2);
        map.put("bench_id", "self-check");
        map.put("valid", true);
        map.put("invalid_reasons", List.of());
        map.put("hard_miss_source", RunMetrics.JFR_SOURCE);
        map.put("hard_miss_share", hardMiss);
        map.put("proxy_hard_miss_share", hardMiss);
        map.put("ticks", 120);
        map.put("samples", 12);
        map.put("regions_median", 2.0d);
        map.put("tps_min", 20.0d);
        map.put("scenario_sha256", "self-check");
        Json.write(benchDir.resolve("runs").resolve(runId).resolve("summary.json"), map);
    }

    private static void require(final boolean condition, final String what) {
        if (!condition) {
            throw new AssertionError(what);
        }
    }
}
